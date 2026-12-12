package dev.reelisle.lan

import dev.reelisle.core.MediaTypes
import dev.reelisle.data.LibraryRepository
import dev.reelisle.model.RootFolder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One in-progress phone upload. Chunks live on disk so uploads resume across
 *  network drops, PWA restarts and desktop restarts. */
data class UploadSession(
    val uploadId: String,
    val deviceId: Long,
    val fileName: String,
    val sizeBytes: Long,
    val chunkSize: Int,
    val chunkCount: Int,
    val receivedChunks: List<Int>,
    val createdAt: Long,
)

data class UploadResult(
    val fileName: String,
    val savedPath: Path,
    val sizeBytes: Long,
)

class UploadException(message: String) : Exception(message)

/**
 * Chunked, resumable phone uploads (2 MiB chunks by default).
 *
 * Safety: extension whitelist (same media types the scanner indexes), declared
 * size cap, per-chunk size checks, magic-byte sniffing for common formats,
 * sanitised file names, de-duplicated target names (never overwrites), and the
 * assembled file is moved into the inbox only after every chunk is present.
 * Partial uploads stay in `<dataDir>/upload-tmp/` and expire after 7 days.
 */
class UploadService(
    private val dataDir: Path,
    val chunkSize: Int = DEFAULT_CHUNK_SIZE,
    val maxBytes: Long = MAX_UPLOAD_BYTES,
) {
    private val sessions = ConcurrentHashMap<String, UploadSession>()

    val tmpDir: Path get() = dataDir.resolve("upload-tmp")

    init {
        runCatching { loadPersisted(); cleanupExpired() }
    }

    fun create(deviceId: Long, rawFileName: String, sizeBytes: Long): UploadSession {
        val fileName = sanitizeFileName(rawFileName)
            ?: throw UploadException("文件名无效")
        val ext = MediaTypes.extensionOf(fileName)
        if (MediaTypes.mediaTypeOf(ext) == null) {
            throw UploadException("不支持的文件类型（.$ext），仅可上传图片与视频")
        }
        if (sizeBytes <= 0) throw UploadException("文件为空")
        if (sizeBytes > maxBytes) {
            throw UploadException("文件超过上限（最大 ${maxBytes / (1024 * 1024)} MB）")
        }
        val chunkCount = ((sizeBytes + chunkSize - 1) / chunkSize).toInt()
        val session = UploadSession(
            uploadId = UUID.randomUUID().toString(),
            deviceId = deviceId,
            fileName = fileName,
            sizeBytes = sizeBytes,
            chunkSize = chunkSize,
            chunkCount = chunkCount,
            receivedChunks = emptyList(),
            createdAt = System.currentTimeMillis(),
        )
        Files.createDirectories(sessionDir(session.uploadId))
        persistMeta(session)
        sessions[session.uploadId] = session
        return session
    }

    fun session(uploadId: String, deviceId: Long): UploadSession? {
        val session = sessions[uploadId] ?: loadOne(uploadId)?.also { sessions[uploadId] = it }
            ?: return null
        if (session.deviceId != deviceId) return null
        return session.copy(receivedChunks = receivedChunks(session))
    }

    fun putChunk(uploadId: String, deviceId: Long, index: Int, bytes: ByteArray): UploadSession {
        val session = session(uploadId, deviceId) ?: throw UploadException("上传会话不存在或已过期")
        if (index !in 0 until session.chunkCount) throw UploadException("分片序号无效")
        val expected = expectedChunkSize(session, index)
        if (bytes.size.toLong() != expected) {
            throw UploadException("分片大小不符（期望 $expected 字节，收到 ${bytes.size}）")
        }
        val dir = sessionDir(uploadId)
        Files.createDirectories(dir)
        val tmp = dir.resolve("chunk-$index.part.tmp")
        Files.write(tmp, bytes)
        try {
            Files.move(tmp, dir.resolve("chunk-$index.part"),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            Files.move(tmp, dir.resolve("chunk-$index.part"), StandardCopyOption.REPLACE_EXISTING)
        }
        return session.copy(receivedChunks = receivedChunks(session))
    }

    /**
     * Assembles all chunks, sniffs the content, and moves the file into
     * [inboxDir] under a de-duplicated name. The session is consumed either way
     * on success; on a content mismatch it is discarded so a retry starts clean.
     */
    fun complete(uploadId: String, deviceId: Long, inboxDir: Path): UploadResult {
        val session = session(uploadId, deviceId) ?: throw UploadException("上传会话不存在或已过期")
        val received = receivedChunks(session).toSet()
        if (received.size != session.chunkCount) {
            throw UploadException("分片不完整（${received.size}/${session.chunkCount}），请继续上传")
        }
        Files.createDirectories(inboxDir)
        val assembled = sessionDir(uploadId).resolve("assembled.tmp")
        Files.newOutputStream(assembled).use { out ->
            for (i in 0 until session.chunkCount) {
                Files.copy(sessionDir(uploadId).resolve("chunk-$i.part"), out)
            }
        }
        val actualSize = Files.size(assembled)
        if (actualSize != session.sizeBytes) {
            throw UploadException("文件大小校验失败，请重新上传")
        }
        if (!sniffMatches(session.fileName, assembled)) {
            abort(uploadId, deviceId)
            throw UploadException("文件内容与扩展名不符，已拒绝保存")
        }
        val target = dedupeTarget(inboxDir, session.fileName)
        try {
            Files.move(assembled, target, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            Files.copy(assembled, target)
            Files.deleteIfExists(assembled)
        }
        abort(uploadId, deviceId)
        return UploadResult(target.fileName.toString(), target, actualSize)
    }

    fun abort(uploadId: String, deviceId: Long) {
        val session = sessions[uploadId]
        if (session != null && session.deviceId != deviceId) return
        sessions.remove(uploadId)
        runCatching { deleteTree(sessionDir(uploadId)) }
    }

    // ------------------------------------------------------------------

    private fun expectedChunkSize(session: UploadSession, index: Int): Long =
        if (index < session.chunkCount - 1) session.chunkSize.toLong()
        else session.sizeBytes - session.chunkSize.toLong() * (session.chunkCount - 1)

    private fun receivedChunks(session: UploadSession): List<Int> {
        val dir = sessionDir(session.uploadId)
        return (0 until session.chunkCount).filter { i ->
            val f = dir.resolve("chunk-$i.part")
            Files.isRegularFile(f) &&
                runCatching { Files.size(f) == expectedChunkSize(session, i) }.getOrDefault(false)
        }
    }

    private fun sessionDir(uploadId: String): Path {
        // uploadId is server-generated UUID; still refuse path separators.
        require(uploadId.all { it.isLetterOrDigit() || it == '-' }) { "bad upload id" }
        return tmpDir.resolve(uploadId)
    }

    private fun persistMeta(session: UploadSession) {
        val props = Properties().apply {
            setProperty("deviceId", session.deviceId.toString())
            setProperty("fileName", session.fileName)
            setProperty("sizeBytes", session.sizeBytes.toString())
            setProperty("chunkSize", session.chunkSize.toString())
            setProperty("chunkCount", session.chunkCount.toString())
            setProperty("createdAt", session.createdAt.toString())
        }
        sessionDir(session.uploadId).resolve("meta.properties").toFile()
            .outputStream().use { props.store(it, "ReelIsle upload session") }
    }

    private fun loadOne(uploadId: String): UploadSession? = runCatching {
        val meta = sessionDir(uploadId).resolve("meta.properties")
        if (!Files.isRegularFile(meta)) return null
        val props = Properties()
        meta.toFile().inputStream().use { props.load(it) }
        UploadSession(
            uploadId = uploadId,
            deviceId = props.getProperty("deviceId").toLong(),
            fileName = props.getProperty("fileName"),
            sizeBytes = props.getProperty("sizeBytes").toLong(),
            chunkSize = props.getProperty("chunkSize").toInt(),
            chunkCount = props.getProperty("chunkCount").toInt(),
            receivedChunks = emptyList(),
            createdAt = props.getProperty("createdAt").toLong(),
        )
    }.getOrNull()

    private fun loadPersisted() {
        if (!Files.isDirectory(tmpDir)) return
        Files.list(tmpDir).use { stream ->
            stream.filter { Files.isDirectory(it) }.forEach { dir ->
                loadOne(dir.fileName.toString())?.let { sessions[it.uploadId] = it }
            }
        }
    }

    private fun cleanupExpired() {
        val cutoff = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
        sessions.values.filter { it.createdAt < cutoff }
            .forEach { abort(it.uploadId, it.deviceId) }
    }

    private fun deleteTree(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE = 2 * 1024 * 1024
        const val MAX_UPLOAD_BYTES = 2L * 1024 * 1024 * 1024

        fun sanitizeFileName(raw: String): String? {
            val base = raw.replace('\\', '/').substringAfterLast('/').trim()
            val cleaned = base.filter { it.code >= 32 && it !in "<>:\"|?*" }.trim()
            if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return null
            val ext = MediaTypes.extensionOf(cleaned)
            if (ext.isEmpty()) return null
            val stem = cleaned.dropLast(ext.length + 1).trim().ifEmpty { "upload" }
            val limitedStem = if (stem.length > 120) stem.take(120) else stem
            return "$limitedStem.$ext"
        }

        fun dedupeTarget(dir: Path, fileName: String): Path {
            val ext = MediaTypes.extensionOf(fileName)
            val stem = if (ext.isEmpty()) fileName else fileName.dropLast(ext.length + 1)
            var candidate = dir.resolve(fileName)
            var n = 1
            while (Files.exists(candidate)) {
                candidate = dir.resolve("$stem ($n).$ext")
                n++
            }
            return candidate
        }

        /** Magic-byte check for formats with a stable signature; others pass. */
        fun sniffMatches(fileName: String, file: Path): Boolean {
            val ext = MediaTypes.extensionOf(fileName)
            val head = ByteArray(16)
            val read = runCatching {
                Files.newInputStream(file).use { it.read(head) }
            }.getOrDefault(0)
            if (read <= 0) return false
            fun startsWith(vararg bytes: Int): Boolean =
                bytes.indices.all { i -> i < read && head[i] == bytes[i].toByte() }
            fun asciiAt(offset: Int, text: String): Boolean =
                text.indices.all { i ->
                    offset + i < read && head[offset + i] == text[i].code.toByte()
                }
            return when (ext) {
                "jpg", "jpeg" -> startsWith(0xFF, 0xD8, 0xFF)
                "png" -> startsWith(0x89, 0x50, 0x4E, 0x47)
                "gif" -> asciiAt(0, "GIF8")
                "webp" -> asciiAt(0, "RIFF") && asciiAt(8, "WEBP")
                "bmp" -> asciiAt(0, "BM")
                "avi" -> asciiAt(0, "RIFF") && asciiAt(8, "AVI ")
                "mkv", "webm" -> startsWith(0x1A, 0x45, 0xDF, 0xA3)
                "mp4", "mov", "m4v", "heic", "heif", "avif", "3gp" -> asciiAt(4, "ftyp")
                "tif", "tiff" -> startsWith(0x49, 0x49, 0x2A, 0x00) ||
                    startsWith(0x4D, 0x4D, 0x00, 0x2A)
                else -> true // raw camera formats etc.: extension whitelist only
            }
        }
    }
}

/** Where phone uploads land, and making sure that folder is indexed. */
object UploadInbox {
    const val SETTING_KEY = "upload_inbox_dir"

    /**
     * Configured folder when set; otherwise `Inbox` inside the first library
     * root (already indexed), or `<dataDir>/Inbox` when the library is empty
     * (added as a root on first upload).
     */
    fun resolve(repo: LibraryRepository): Path {
        repo.getSetting(SETTING_KEY)?.takeIf { it.isNotBlank() }?.let {
            return Path.of(it).toAbsolutePath().normalize()
        }
        val firstRoot = repo.roots().firstOrNull()
        return if (firstRoot != null) {
            val rootPath = Path.of(firstRoot.absPath).toAbsolutePath().normalize()
            // After the first upload the auto-created Inbox is itself a root;
            // don't nest Inbox/Inbox on the next upload.
            if (rootPath.fileName?.toString() == "Inbox") rootPath
            else rootPath.resolve("Inbox")
        } else {
            repo.dataDir.resolve("Inbox").toAbsolutePath().normalize()
        }
    }

    fun isCustom(repo: LibraryRepository): Boolean =
        !repo.getSetting(SETTING_KEY).isNullOrBlank()

    /** Ensures [dir] exists, belongs to a root, and is scanned into the index. */
    fun ensureIndexed(repo: LibraryRepository, dir: Path): RootFolder {
        Files.createDirectories(dir)
        val normalized = dir.toAbsolutePath().normalize()
        val containing = repo.roots().firstOrNull { root ->
            normalized.startsWith(Path.of(root.absPath).toAbsolutePath().normalize())
        }
        val root = containing ?: repo.addRoot(normalized)
        repo.scanRoot(root.id)
        return root
    }

    /** Human label for the phone: root display name + relative path, no absolute path leak. */
    fun label(repo: LibraryRepository, dir: Path): String {
        val normalized = dir.toAbsolutePath().normalize()
        val root = repo.roots().firstOrNull {
            normalized.startsWith(Path.of(it.absPath).toAbsolutePath().normalize())
        }
        return if (root != null) {
            val rel = Path.of(root.absPath).toAbsolutePath().normalize()
                .relativize(normalized).toString().replace('\\', '/')
            if (rel.isEmpty()) root.displayName else "${root.displayName}/$rel"
        } else {
            normalized.fileName?.toString() ?: normalized.toString()
        }
    }
}
