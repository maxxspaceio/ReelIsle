package dev.reelisle.ai

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** HTTP transport seam so download/resume logic is unit-testable offline. */
fun interface ModelFetcher {
    /** GET [url], with `Range: bytes=<rangeStart>-` when rangeStart > 0. */
    fun fetch(url: String, rangeStart: Long): FetchResponse
}

data class FetchResponse(
    val statusCode: Int,
    val body: InputStream,
    /** Raw `Content-Range` header for 206 responses, e.g. "bytes 100-999/1000". */
    val contentRange: String? = null,
    /** `Content-Length` of this response body, -1 when unknown. */
    val contentLength: Long = -1L,
)

/** Parsed `Content-Range: bytes <start>-<end>/<total|*>`. */
data class ContentRange(val start: Long, val end: Long, val total: Long?)

fun parseContentRange(header: String): ContentRange? {
    val match = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""").matchEntire(header.trim()) ?: return null
    val start = match.groupValues[1].toLongOrNull() ?: return null
    val end = match.groupValues[2].toLongOrNull() ?: return null
    val totalText = match.groupValues[3]
    val total = if (totalText == "*") null else totalText.toLongOrNull() ?: return null
    return ContentRange(start, end, total)
}

/**
 * Validate a 206 response against the resume offset we asked for and the
 * pinned file size. Returns null when the range is trustworthy, else a
 * human-readable reason. A mismatched range must never be appended: it
 * would silently corrupt the partial file.
 */
fun validateContentRange(header: String?, expectedStart: Long, fileSize: Long): String? {
    // null = transport did not report headers (test fakes); the real HTTP
    // fetcher always reports, using "" when the server omitted the header.
    if (header == null) return null
    if (header.isBlank()) return "服务器未返回 Content-Range，无法确认续传位置"
    val parsed = parseContentRange(header) ?: return "Content-Range 无法解析：$header"
    if (parsed.start != expectedStart) {
        return "Content-Range 起点 ${parsed.start} 与断点 $expectedStart 不一致"
    }
    if (parsed.end < parsed.start || parsed.end >= fileSize) {
        return "Content-Range 终点 ${parsed.end} 超出文件大小 $fileSize"
    }
    if (parsed.total != null && parsed.total != fileSize) {
        return "Content-Range 总大小 ${parsed.total} 与预期 $fileSize 不一致"
    }
    return null
}

object HttpModelFetcher : ModelFetcher {
    override fun fetch(url: String, rangeStart: Long): FetchResponse {
        val conn = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ReelIsle/0.1 (local AI model download)")
            if (rangeStart > 0) setRequestProperty("Range", "bytes=$rangeStart-")
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream
        else ByteArrayInputStream(ByteArray(0))
        return FetchResponse(
            code, stream,
            contentRange = conn.getHeaderField("Content-Range") ?: "",
            contentLength = conn.contentLengthLong,
        )
    }
}

/**
 * Downloads / verifies / deletes model packs under `<dataDir>/ai-models/`.
 *
 * Download behaviour (learned the hard way on flaky networks):
 * - mirror source first, then rotate through the remaining sources;
 * - HTTP Range resume: a partial `.part` file is continued, not restarted,
 *   even when the retry switches to another source (files are pinned by
 *   SHA-256, so mixing sources is safe);
 * - up to [MAX_ATTEMPTS] attempts per file with backoff;
 * - SHA-256 verified before the file is promoted from `.part` to final;
 *   a checksum mismatch discards the partial file and retries.
 */
class ModelManager(
    dataDir: Path,
    private val fetcher: ModelFetcher = HttpModelFetcher,
) {
    val modelsDir: Path = dataDir.resolve("ai-models")

    /**
     * Serialises download / delete / wipe: a wipe or delete can never run
     * concurrently with a download writing the same files. [generation]
     * is bumped by every delete/wipe so an in-flight download that was
     * queued before it aborts instead of resurrecting deleted models.
     */
    private val mutationLock = ReentrantLock()
    @Volatile
    var generation: Long = 0L
        private set

    fun filePath(file: ModelFile): Path = modelsDir.resolve(file.fileName)

    private fun partPath(file: ModelFile): Path = modelsDir.resolve(file.fileName + ".part")

    /** True when every file of the pack is present with the pinned size. */
    fun isInstalled(pack: ModelPack): Boolean =
        pack.files.all { f ->
            val p = filePath(f)
            Files.isRegularFile(p) && Files.size(p) == f.sizeBytes
        }

    /** Bytes already on disk for a pack (final + partial), for progress UI. */
    fun downloadedBytes(pack: ModelPack): Long = pack.files.sumOf { f ->
        val final = filePath(f)
        val part = partPath(f)
        when {
            Files.isRegularFile(final) -> minOf(Files.size(final), f.sizeBytes)
            Files.isRegularFile(part) -> minOf(Files.size(part), f.sizeBytes)
            else -> 0L
        }
    }

    /**
     * Full integrity check of an installed pack: every file present with
     * the pinned size AND SHA-256. Returns the list of broken/missing
     * file names (empty = healthy). [isInstalled] stays the cheap
     * size-only check for hot paths; this is the explicit verify/repair
     * entry point (Settings "校验并修复").
     */
    fun verifyPack(pack: ModelPack): List<String> = pack.files.mapNotNull { f ->
        val p = filePath(f)
        when {
            !Files.isRegularFile(p) -> f.fileName
            Files.size(p) != f.sizeBytes -> f.fileName
            sha256(p) != f.sha256 -> f.fileName
            else -> null
        }
    }

    fun isVerified(pack: ModelPack): Boolean = verifyPack(pack).isEmpty()

    /**
     * Repair a pack: delete every file that fails verification (so the
     * next download re-fetches it) and re-download. Healthy files are
     * kept. Returns the names that had to be repaired.
     */
    fun repairPack(pack: ModelPack, onProgress: (Long, Long, String) -> Unit = { _, _, _ -> }): List<String> {
        val broken = verifyPack(pack)
        if (broken.isEmpty()) return emptyList()
        mutationLock.withLock {
            for (f in pack.files) {
                if (f.fileName in broken) {
                    Files.deleteIfExists(filePath(f))
                    Files.deleteIfExists(partPath(f))
                }
            }
        }
        download(pack, onProgress)
        return broken
    }

    fun deletePack(pack: ModelPack) {
        // Bump first so an in-flight download aborts promptly, then take
        // the lock so file deletion never races a writer.
        generation++
        mutationLock.withLock {
            for (f in pack.files) {
                Files.deleteIfExists(filePath(f))
                Files.deleteIfExists(partPath(f))
            }
        }
    }

    fun deleteAll() {
        generation++
        mutationLock.withLock {
            if (!Files.isDirectory(modelsDir)) return
            Files.walk(modelsDir).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    /**
     * Blocking download of a whole pack. [onProgress] receives
     * (downloadedBytes, totalBytes, currentFileName). Throws IOException
     * with a user-readable message after all attempts fail; partial files
     * are kept so the next try resumes where this one stopped.
     */
    fun download(pack: ModelPack, onProgress: (Long, Long, String) -> Unit = { _, _, _ -> }) {
        val startGeneration = generation
        mutationLock.withLock {
            checkGeneration(startGeneration)
            Files.createDirectories(modelsDir)
            var doneBefore = 0L
            for (file in pack.files) {
                checkGeneration(startGeneration)
                val final = filePath(file)
                if (Files.isRegularFile(final) && Files.size(final) == file.sizeBytes &&
                    sha256(final) == file.sha256
                ) {
                    doneBefore += file.sizeBytes
                    onProgress(doneBefore, pack.totalBytes, file.fileName)
                    continue
                }
                downloadFile(file, startGeneration) { fileDone ->
                    onProgress(doneBefore + fileDone, pack.totalBytes, file.fileName)
                }
                doneBefore += file.sizeBytes
                onProgress(doneBefore, pack.totalBytes, file.fileName)
            }
        }
    }

    private fun checkGeneration(startGeneration: Long) {
        if (generation != startGeneration) {
            throw IOException("下载已取消（模型数据已被删除）")
        }
    }

    private fun downloadFile(file: ModelFile, startGeneration: Long, onProgress: (Long) -> Unit) {
        val part = partPath(file)
        var lastError: Exception? = null
        for (attempt in 0 until MAX_ATTEMPTS) {
            checkGeneration(startGeneration)
            val url = file.urls[attempt % file.urls.size]
            try {
                fetchWithResume(url, file, part, startGeneration, onProgress)
                val size = Files.size(part)
                if (size != file.sizeBytes) {
                    throw IOException("下载不完整（$size / ${file.sizeBytes} 字节）")
                }
                val digest = sha256(part)
                if (digest != file.sha256) {
                    Files.deleteIfExists(part)
                    throw IOException("校验和不匹配，已丢弃损坏文件并重试")
                }
                checkGeneration(startGeneration)
                Files.deleteIfExists(filePath(file))
                Files.move(part, filePath(file))
                return
            } catch (e: Exception) {
                if (generation != startGeneration) throw e // cancelled by delete/wipe
                lastError = e
                if (attempt < MAX_ATTEMPTS - 1) {
                    Thread.sleep(minOf(1_000L shl attempt, 8_000L))
                }
            }
        }
        throw IOException(
            "模型文件 ${file.fileName} 下载失败（已重试 $MAX_ATTEMPTS 次，断点已保留，可稍后再试）：" +
                (lastError?.message ?: "网络错误"),
            lastError,
        )
    }

    private fun fetchWithResume(
        url: String,
        file: ModelFile,
        part: Path,
        startGeneration: Long,
        onProgress: (Long) -> Unit,
    ) {
        var existing = if (Files.isRegularFile(part)) Files.size(part) else 0L
        if (existing > file.sizeBytes) {
            Files.deleteIfExists(part)
            existing = 0L
        }
        if (existing == file.sizeBytes) return
        val response = fetcher.fetch(url, existing)
        when (response.statusCode) {
            HttpURLConnection.HTTP_PARTIAL -> {
                // Never append blindly: the returned range must start
                // exactly at our breakpoint and fit the pinned size.
                val problem = validateContentRange(response.contentRange, existing, file.sizeBytes)
                if (problem != null) {
                    response.body.close()
                    throw IOException("$problem（$url），断点保留，换源重试")
                }
                val range = response.contentRange?.let { parseContentRange(it) }
                val rangeLength = range?.let { it.end - it.start + 1 } ?: (file.sizeBytes - existing)
                if (response.contentLength > rangeLength) {
                    response.body.close()
                    throw IOException("响应长度超过 Content-Range（$url），断点保留，换源重试")
                }
                appendCapped(response.body, part, existing, file, startGeneration, onProgress)
            }
            HttpURLConnection.HTTP_OK -> {
                if (response.contentLength > file.sizeBytes) {
                    response.body.close()
                    throw IOException("响应大小超过预期文件大小（$url），断点保留，换源重试")
                }
                if (existing == 0L) {
                    appendCapped(response.body, part, 0L, file, startGeneration, onProgress)
                } else {
                    // Server ignored Range. Do NOT truncate the breakpoint:
                    // stream the full body to a temp file and only replace
                    // the partial file once the body arrived complete; an
                    // interrupted 200 keeps the old breakpoint intact.
                    val tmp = part.resolveSibling(part.fileName.toString() + ".full")
                    try {
                        val written = writeCapped(
                            response.body, tmp, file.sizeBytes, startGeneration,
                        ) { onProgress(it) }
                        if (written < file.sizeBytes) {
                            throw IOException(
                                "服务器不支持续传且连接中断（$written / ${file.sizeBytes} 字节），原断点 $existing 字节已保留",
                            )
                        }
                        Files.deleteIfExists(part)
                        Files.move(tmp, part)
                    } finally {
                        Files.deleteIfExists(tmp)
                    }
                }
            }
            416 -> {
                response.body.close()
                if (existing == file.sizeBytes) return
                throw IOException("HTTP 416（$url）")
            }
            else -> {
                response.body.close()
                throw IOException("HTTP ${response.statusCode}（$url）")
            }
        }
        val sizeNow = if (Files.isRegularFile(part)) Files.size(part) else 0L
        if (sizeNow < file.sizeBytes) {
            throw IOException("连接中断（$sizeNow / ${file.sizeBytes} 字节），将断点续传")
        }
    }

    /** Append [body] to [part] starting at [existing], never writing past the pinned size. */
    private fun appendCapped(
        body: InputStream,
        part: Path,
        existing: Long,
        file: ModelFile,
        startGeneration: Long,
        onProgress: (Long) -> Unit,
    ) {
        val remaining = file.sizeBytes - existing
        var written = 0L
        var overflow = false
        body.use { input ->
            FileOutputStream(part.toFile(), existing > 0).use { out ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    checkGeneration(startGeneration)
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (written + read > remaining) {
                        overflow = true
                        break
                    }
                    out.write(buffer, 0, read)
                    written += read
                    onProgress(existing + written)
                }
            }
        }
        if (overflow) {
            // Roll the partial file back to the breakpoint: bytes beyond
            // the pinned size mean this source served the wrong content.
            java.io.RandomAccessFile(part.toFile(), "rw").use { it.setLength(existing) }
            throw IOException("响应超过预期文件大小，断点已回滚保留，换源重试")
        }
    }

    /** Write [body] to [target] (truncating), capped at [cap] bytes. Returns bytes written. */
    private fun writeCapped(
        body: InputStream,
        target: Path,
        cap: Long,
        startGeneration: Long,
        onProgress: (Long) -> Unit,
    ): Long {
        var written = 0L
        body.use { input ->
            FileOutputStream(target.toFile(), false).use { out ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    checkGeneration(startGeneration)
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (written + read > cap) {
                        throw IOException("响应超过预期文件大小，断点保留，换源重试")
                    }
                    out.write(buffer, 0, read)
                    written += read
                    onProgress(written)
                }
            }
        }
        return written
    }

    companion object {
        const val MAX_ATTEMPTS = 6

        fun sha256(path: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path).use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun sha256(file: File): String = sha256(file.toPath())
    }
}
