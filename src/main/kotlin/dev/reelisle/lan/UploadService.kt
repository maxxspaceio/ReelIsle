package dev.reelisle.lan

import dev.reelisle.core.MediaTypes
import dev.reelisle.data.LibraryRepository
import dev.reelisle.model.RootFolder
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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
    /** Whole-file SHA-256 (hex) declared at create time; verified at complete. */
    val sha256: String? = null,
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
 * size cap, per-chunk size checks, magic/structure sniffing for every accepted
 * format (no pass-through), sanitised file names, de-duplicated target names
 * reserved atomically with CREATE_NEW (never overwrites, even under concurrent
 * completes), and the assembled file is moved into the inbox only after every
 * chunk is present and the declared whole-file SHA-256 (when given) matches.
 *
 * Resource bounds: sessions expire after [sessionTtlMs] — checked on every
 * access and by a periodic sweeper — each device is capped on concurrent
 * sessions and total declared bytes, and creation requires enough free disk
 * for the file plus a reserve. Partial uploads stay in `<dataDir>/upload-tmp/`.
 */
class UploadService(
    private val dataDir: Path,
    val chunkSize: Int = DEFAULT_CHUNK_SIZE,
    val maxBytes: Long = MAX_UPLOAD_BYTES,
    private val sessionTtlMs: Long = SESSION_TTL_MS,
    private val maxSessionsPerDevice: Int = MAX_SESSIONS_PER_DEVICE,
    private val maxDeclaredBytesPerDevice: Long = MAX_DECLARED_BYTES_PER_DEVICE,
) {
    private val sessions = ConcurrentHashMap<String, UploadSession>()
    /** Serialises complete() so name reservation + move cannot interleave. */
    private val completeLock = Any()
    @Volatile private var lastCleanupAt: Long = 0

    val tmpDir: Path get() = dataDir.resolve("upload-tmp")

    init {
        runCatching { loadPersisted(); cleanupExpired() }
        registerForSweep(this)
    }

    fun create(
        deviceId: Long,
        rawFileName: String,
        sizeBytes: Long,
        sha256: String? = null,
    ): UploadSession {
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
        val normalizedSha = sha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (normalizedSha != null && !normalizedSha.matches(SHA256_HEX)) {
            throw UploadException("文件哈希格式无效")
        }
        cleanupExpiredThrottled()
        // Quota check + session registration must be atomic, otherwise
        // concurrent creates can all pass the quota gate.
        return synchronized(createLock) { createLocked(deviceId, fileName, sizeBytes, normalizedSha) }
    }

    private val createLock = Any()

    private fun createLocked(
        deviceId: Long, fileName: String, sizeBytes: Long, normalizedSha: String?,
    ): UploadSession {
        val mine = sessions.values.filter { it.deviceId == deviceId && !isExpired(it) }
        if (mine.size >= maxSessionsPerDevice) {
            throw UploadException("同时进行的上传过多（最多 $maxSessionsPerDevice 个），请先完成或取消已有上传")
        }
        if (mine.sumOf { it.sizeBytes } + sizeBytes > maxDeclaredBytesPerDevice) {
            throw UploadException("该设备未完成的上传总量超过配额，请先完成已有上传")
        }
        requireDiskSpace(dataDir, sizeBytes)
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
            sha256 = normalizedSha,
        )
        Files.createDirectories(sessionDir(session.uploadId))
        persistMeta(session)
        sessions[session.uploadId] = session
        return session
    }

    fun session(uploadId: String, deviceId: Long): UploadSession? {
        if (!isValidUploadId(uploadId)) return null
        val session = sessions[uploadId] ?: loadOne(uploadId)?.also { sessions[uploadId] = it }
            ?: return null
        if (session.deviceId != deviceId) return null
        if (isExpired(session)) {
            abort(uploadId, deviceId)
            return null
        }
        return session.copy(receivedChunks = receivedChunks(session))
    }

    fun putChunk(
        uploadId: String,
        deviceId: Long,
        index: Int,
        bytes: ByteArray,
        chunkSha256: String? = null,
    ): UploadSession {
        val session = session(uploadId, deviceId) ?: throw UploadException("上传会话不存在或已过期")
        if (index !in 0 until session.chunkCount) throw UploadException("分片序号无效")
        val expected = expectedChunkSize(session, index)
        if (bytes.size.toLong() != expected) {
            throw UploadException("分片大小不符（期望 $expected 字节，收到 ${bytes.size}）")
        }
        if (!chunkSha256.isNullOrBlank()) {
            val declared = chunkSha256.trim().lowercase()
            if (!declared.matches(SHA256_HEX) || sha256Hex(bytes) != declared) {
                throw UploadException("分片哈希校验失败，请重传该分片")
            }
        }
        val dir = sessionDir(uploadId)
        Files.createDirectories(dir)
        // Unique temp name: concurrent retries of the same chunk cannot tear.
        val tmp = dir.resolve("chunk-$index.part.${UUID.randomUUID()}.tmp")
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
     * Assembles all chunks, verifies size + declared SHA-256 + content sniff,
     * and moves the file into [inboxDir] under an atomically reserved
     * de-duplicated name. The session is consumed on success; on a content or
     * hash mismatch it is discarded so a retry starts clean.
     */
    fun complete(uploadId: String, deviceId: Long, inboxDir: Path): UploadResult =
        synchronized(completeLock) {
            val session = session(uploadId, deviceId)
                ?: throw UploadException("上传会话不存在或已过期")
            val received = receivedChunks(session).toSet()
            if (received.size != session.chunkCount) {
                throw UploadException("分片不完整（${received.size}/${session.chunkCount}），请继续上传")
            }
            Files.createDirectories(inboxDir)
            // Assembled copy needs room unless it can move within one filesystem
            // later; require the space up front rather than failing mid-write.
            requireDiskSpace(sessionDir(uploadId), session.sizeBytes, reserveBytes = 0)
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
            if (session.sha256 != null && sha256Hex(assembled) != session.sha256) {
                abort(uploadId, deviceId)
                throw UploadException("文件哈希校验失败（内容与续传记录不一致），已丢弃，请重新上传")
            }
            if (!sniffMatches(session.fileName, assembled)) {
                abort(uploadId, deviceId)
                throw UploadException("文件内容与扩展名不符，已拒绝保存")
            }
            val target = reserveTarget(inboxDir, session.fileName)
            try {
                try {
                    Files.move(assembled, target,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (e: Exception) {
                    // Cross-filesystem: copy onto the reserved placeholder.
                    Files.copy(assembled, target, StandardCopyOption.REPLACE_EXISTING)
                    Files.deleteIfExists(assembled)
                }
            } catch (e: Exception) {
                runCatching { Files.deleteIfExists(target) }
                throw UploadException("保存到导入目录失败：${e.message ?: "未知错误"}")
            }
            abort(uploadId, deviceId)
            UploadResult(target.fileName.toString(), target, actualSize)
        }

    /**
     * Aborts a session owned by [deviceId]. Returns false when the id is
     * malformed, unknown, or belongs to another device (nothing is deleted).
     */
    fun abort(uploadId: String, deviceId: Long): Boolean {
        if (!isValidUploadId(uploadId)) return false
        val session = sessions[uploadId] ?: loadOne(uploadId) ?: return false
        if (session.deviceId != deviceId) return false
        sessions.remove(uploadId)
        runCatching { deleteTree(sessionDir(uploadId)) }
        return true
    }

    /** Aborts every session of a device (device revoked / disconnected). */
    fun abortAllForDevice(deviceId: Long) {
        sessions.values.filter { it.deviceId == deviceId }
            .forEach { abort(it.uploadId, deviceId) }
    }

    fun cleanupExpired() {
        lastCleanupAt = System.currentTimeMillis()
        sessions.values.filter { isExpired(it) }
            .forEach { abort(it.uploadId, it.deviceId) }
    }

    private fun cleanupExpiredThrottled() {
        if (System.currentTimeMillis() - lastCleanupAt > 60_000) {
            runCatching { cleanupExpired() }
        }
    }

    private fun isExpired(session: UploadSession): Boolean =
        System.currentTimeMillis() - session.createdAt > sessionTtlMs

    private fun requireDiskSpace(near: Path, neededBytes: Long, reserveBytes: Long = DISK_RESERVE_BYTES) {
        val usable = runCatching {
            Files.createDirectories(near)
            Files.getFileStore(near).usableSpace
        }.getOrNull() ?: return // cannot tell: do not block the upload
        if (usable < neededBytes + reserveBytes) {
            throw UploadException(
                "电脑磁盘空间不足（可用约 ${usable / (1024 * 1024)} MB），无法接收该文件",
            )
        }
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
        require(isValidUploadId(uploadId)) { "bad upload id" }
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
            session.sha256?.let { setProperty("sha256", it) }
        }
        sessionDir(session.uploadId).resolve("meta.properties").toFile()
            .outputStream().use { props.store(it, "ReelIsle upload session") }
    }

    private fun loadOne(uploadId: String): UploadSession? = runCatching {
        if (!isValidUploadId(uploadId)) return null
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
            sha256 = props.getProperty("sha256")?.takeIf { it.matches(SHA256_HEX) },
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

    private fun deleteTree(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE = 2 * 1024 * 1024
        const val MAX_UPLOAD_BYTES = 2L * 1024 * 1024 * 1024
        const val SESSION_TTL_MS = 7L * 24 * 3600 * 1000
        const val MAX_SESSIONS_PER_DEVICE = 4
        const val MAX_DECLARED_BYTES_PER_DEVICE = 8L * 1024 * 1024 * 1024
        const val DISK_RESERVE_BYTES = 256L * 1024 * 1024

        private val SHA256_HEX = Regex("[0-9a-f]{64}")
        private val UPLOAD_ID = Regex(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}",
        )

        fun isValidUploadId(uploadId: String): Boolean = UPLOAD_ID.matches(uploadId)

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }

        fun sha256Hex(file: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        // Periodic expiry sweeper shared by all instances (weak refs, so test
        // instances are not pinned). Access-time checks remain the hard bound.
        private val sweepTargets =
            java.util.Collections.synchronizedList(mutableListOf<java.lang.ref.WeakReference<UploadService>>())

        init {
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "reelisle-upload-sweeper").apply { isDaemon = true }
            }.scheduleWithFixedDelay(
                {
                    synchronized(sweepTargets) {
                        sweepTargets.removeAll { it.get() == null }
                        sweepTargets.mapNotNull { it.get() }
                            .forEach { runCatching { it.cleanupExpired() } }
                    }
                },
                1, 1, TimeUnit.HOURS,
            )
        }

        private fun registerForSweep(service: UploadService) {
            synchronized(sweepTargets) {
                sweepTargets.removeAll { it.get() == null }
                sweepTargets += java.lang.ref.WeakReference(service)
            }
        }

        fun sanitizeFileName(raw: String): String? {
            val base = raw.replace('\\', '/').substringAfterLast('/').trim()
            val cleaned = base.filter { it.code >= 32 && it !in "<>:\"|?*" }.trim()
            if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return null
            val ext = MediaTypes.extensionOf(cleaned)
            if (ext.isEmpty()) return null
            var stem = cleaned.dropLast(ext.length + 1).trim().ifEmpty { "upload" }
            // Windows reserved device names can never be created.
            if (stem.uppercase() in setOf(
                    "CON", "PRN", "AUX", "NUL",
                    "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
                    "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
                )
            ) stem = "_$stem"
            val limitedStem = if (stem.length > 120) stem.take(120) else stem
            return "$limitedStem.$ext"
        }

        /**
         * Atomically reserves a de-duplicated target by creating an empty
         * placeholder with CREATE_NEW; the caller then moves/copies onto it.
         * Two concurrent completes (or another process) can never pick the
         * same name, and an existing user file is never overwritten.
         */
        fun reserveTarget(dir: Path, fileName: String): Path {
            val ext = MediaTypes.extensionOf(fileName)
            val stem = if (ext.isEmpty()) fileName else fileName.dropLast(ext.length + 1)
            var candidate = dir.resolve(fileName)
            var n = 1
            while (true) {
                try {
                    Files.newOutputStream(candidate, StandardOpenOption.CREATE_NEW).close()
                    return candidate
                } catch (e: FileAlreadyExistsException) {
                    candidate = dir.resolve("$stem ($n).$ext")
                    n++
                }
            }
        }

        /** Non-atomic name preview kept for compatibility; prefer [reserveTarget]. */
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

        /**
         * Magic + minimal structure check for every whitelisted format.
         * Unknown extensions never pass; formats without a stable signature
         * (none in the current whitelist) would need a real decoder probe.
         */
        fun sniffMatches(fileName: String, file: Path): Boolean {
            val ext = MediaTypes.extensionOf(fileName)
            val size = runCatching { Files.size(file) }.getOrDefault(0)
            if (size <= 0) return false
            val head = ByteArray(4096)
            val read = runCatching {
                Files.newInputStream(file).use { input ->
                    var total = 0
                    while (total < head.size) {
                        val r = input.read(head, total, head.size - total)
                        if (r < 0) break
                        total += r
                    }
                    total
                }
            }.getOrDefault(0)
            if (read <= 0) return false
            fun startsWith(vararg bytes: Int): Boolean =
                bytes.indices.all { i -> i < read && head[i] == bytes[i].toByte() }
            fun asciiAt(offset: Int, text: String): Boolean =
                text.indices.all { i ->
                    offset + i < read && head[offset + i] == text[i].code.toByte()
                }
            fun u32be(offset: Int): Long =
                (0..3).fold(0L) { acc, i ->
                    (acc shl 8) or (head[offset + i].toLong() and 0xFF)
                }
            fun u32le(offset: Int): Long =
                (0..3).fold(0L) { acc, i ->
                    acc or ((head[offset + i].toLong() and 0xFF) shl (8 * i))
                }
            fun isTiff(): Boolean =
                startsWith(0x49, 0x49, 0x2A, 0x00) || startsWith(0x4D, 0x4D, 0x00, 0x2A)
            fun isFtyp(vararg brands: String): Boolean {
                if (read < 12 || !asciiAt(4, "ftyp")) return false
                val boxSize = u32be(0)
                if (boxSize < 8 || boxSize > 1024 || boxSize > size) return false
                val brand = String(head, 8, 4, Charsets.US_ASCII)
                return brand in brands
            }
            fun isRiff(form: String): Boolean {
                if (!asciiAt(0, "RIFF") || !asciiAt(8, form)) return false
                val riffSize = u32le(4)
                // RIFF size counts everything after the first 8 bytes; allow
                // trailing padding but not a size beyond the actual file.
                return riffSize in 4..(size - 8 + 1).coerceAtLeast(4)
            }
            return when (ext) {
                // SOI + a marker segment (APPn/DQT/SOF...) — not just FFD8FF.
                "jpg", "jpeg" -> startsWith(0xFF, 0xD8, 0xFF) && read >= 4 &&
                    (head[3].toInt() and 0xFF) in 0xC0..0xFE
                "png" -> startsWith(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) &&
                    asciiAt(12, "IHDR")
                "gif" -> (asciiAt(0, "GIF87a") || asciiAt(0, "GIF89a")) && read >= 13
                "webp" -> isRiff("WEBP")
                "bmp" -> asciiAt(0, "BM") && read >= 26 && (u32le(2) == 0L || u32le(2) in 26..size)
                "tif", "tiff", "raw", "cr2", "nef", "arw", "dng" -> isTiff()
                "heic", "heif" -> isFtyp(
                    "heic", "heix", "hevc", "hevx", "heim", "heis", "mif1", "mif2", "msf1",
                )
                "avif" -> isFtyp("avif", "avis", "mif1", "mif2")
                "cr3" -> isFtyp("crx ")
                "mp4", "m4v" -> isFtyp(
                    "isom", "iso2", "iso3", "iso4", "iso5", "iso6", "iso7", "iso8",
                    "mp41", "mp42", "mp4v", "avc1", "dash", "M4V ", "M4VH", "M4VP",
                    "F4V ", "f4v ", "F4P ", "MSNV", "mmp4", "mp71",
                    "NDAS", "3gp4", "3gp5", "3gp6",
                )
                "mov" -> isFtyp("qt  ", "isom", "iso2", "mp41", "mp42", "M4V ")
                "3gp" -> isFtyp("3gp4", "3gp5", "3gp6", "3gp7", "3gpp", "isom", "iso2")
                "mkv", "webm" -> startsWith(0x1A, 0x45, 0xDF, 0xA3) &&
                    String(head, 0, read, Charsets.US_ASCII).let {
                        it.contains("matroska") || it.contains("webm")
                    }
                "avi" -> isRiff("AVI ")
                "mpg", "mpeg" -> startsWith(0x00, 0x00, 0x01, 0xBA) ||
                    startsWith(0x00, 0x00, 0x01, 0xB3)
                "wmv" -> startsWith(
                    0x30, 0x26, 0xB2, 0x75, 0x8E, 0x66, 0xCF, 0x11,
                )
                "flv" -> asciiAt(0, "FLV") && read >= 9 && head[3].toInt() == 1
                else -> false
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
