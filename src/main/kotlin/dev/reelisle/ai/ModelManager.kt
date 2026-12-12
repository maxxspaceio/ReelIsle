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

/** HTTP transport seam so download/resume logic is unit-testable offline. */
fun interface ModelFetcher {
    /** GET [url], with `Range: bytes=<rangeStart>-` when rangeStart > 0. */
    fun fetch(url: String, rangeStart: Long): FetchResponse
}

data class FetchResponse(val statusCode: Int, val body: InputStream)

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
        return FetchResponse(code, stream)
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

    fun deletePack(pack: ModelPack) {
        for (f in pack.files) {
            Files.deleteIfExists(filePath(f))
            Files.deleteIfExists(partPath(f))
        }
    }

    fun deleteAll() {
        if (!Files.isDirectory(modelsDir)) return
        Files.walk(modelsDir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    /**
     * Blocking download of a whole pack. [onProgress] receives
     * (downloadedBytes, totalBytes, currentFileName). Throws IOException
     * with a user-readable message after all attempts fail; partial files
     * are kept so the next try resumes where this one stopped.
     */
    fun download(pack: ModelPack, onProgress: (Long, Long, String) -> Unit = { _, _, _ -> }) {
        Files.createDirectories(modelsDir)
        var doneBefore = 0L
        for (file in pack.files) {
            val final = filePath(file)
            if (Files.isRegularFile(final) && Files.size(final) == file.sizeBytes &&
                sha256(final) == file.sha256
            ) {
                doneBefore += file.sizeBytes
                onProgress(doneBefore, pack.totalBytes, file.fileName)
                continue
            }
            downloadFile(file) { fileDone ->
                onProgress(doneBefore + fileDone, pack.totalBytes, file.fileName)
            }
            doneBefore += file.sizeBytes
            onProgress(doneBefore, pack.totalBytes, file.fileName)
        }
    }

    private fun downloadFile(file: ModelFile, onProgress: (Long) -> Unit) {
        val part = partPath(file)
        var lastError: Exception? = null
        for (attempt in 0 until MAX_ATTEMPTS) {
            val url = file.urls[attempt % file.urls.size]
            try {
                fetchWithResume(url, file, part, onProgress)
                val size = Files.size(part)
                if (size != file.sizeBytes) {
                    throw IOException("下载不完整（$size / ${file.sizeBytes} 字节）")
                }
                val digest = sha256(part)
                if (digest != file.sha256) {
                    Files.deleteIfExists(part)
                    throw IOException("校验和不匹配，已丢弃损坏文件并重试")
                }
                Files.deleteIfExists(filePath(file))
                Files.move(part, filePath(file))
                return
            } catch (e: Exception) {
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
        onProgress: (Long) -> Unit,
    ) {
        var existing = if (Files.isRegularFile(part)) Files.size(part) else 0L
        if (existing > file.sizeBytes) {
            Files.deleteIfExists(part)
            existing = 0L
        }
        if (existing == file.sizeBytes) return
        val response = fetcher.fetch(url, existing)
        val append = when (response.statusCode) {
            HttpURLConnection.HTTP_PARTIAL -> existing > 0
            HttpURLConnection.HTTP_OK -> false // server ignored Range: restart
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
        if (!append) existing = 0L
        var written = existing
        response.body.use { input ->
            FileOutputStream(part.toFile(), append).use { out ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    written += read
                    onProgress(minOf(written, file.sizeBytes))
                }
            }
        }
        if (written < file.sizeBytes) {
            throw IOException("连接中断（$written / ${file.sizeBytes} 字节），将断点续传")
        }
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
