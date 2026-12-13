package dev.reelisle.core

import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipInputStream

data class ToolStatus(
    val name: String,
    val found: Boolean,
    val path: String?,
    val source: String,
    val version: String?,
)

data class ToolDownloadSpec(
    val version: String,
    val url: String,
    val bytes: Long,
    val sha256: String,
    val license: String,
)

/**
 * FFmpeg/ffprobe resolution and guided download.
 *
 * Resolution order: explicit environment override, ReelIsle's own
 * data-dir `tools/` (where the guided download installs), then PATH.
 * The installer deliberately does not bundle FFmpeg: the smallest
 * official Windows essentials build is ~110 MB compressed / ~345 MB
 * extracted, which would erase the ONNX package slimming. Instead the
 * settings page shows an explicit missing state and offers a pinned,
 * checksum-verified download with resume.
 */
object ExternalTools {
    @Volatile
    private var dataDir: Path? = null

    fun configure(dir: Path) {
        dataDir = dir
    }

    private val isWindows: Boolean
        get() = System.getProperty("os.name").orEmpty().lowercase().contains("win")

    private fun exeName(name: String): String = if (isWindows) "$name.exe" else name

    fun toolsDir(): Path? = dataDir?.resolve("tools")

    private fun resolve(name: String, env: String): Pair<String, String> {
        System.getenv(env)?.takeIf { it.isNotBlank() }?.let { return it to "环境变量 $env" }
        toolsDir()?.resolve(exeName(name))?.takeIf { Files.isRegularFile(it) }
            ?.let { return it.toString() to "ReelIsle 数据目录" }
        // PATH lookup so the UI can show a real path instead of a guess.
        val pathEnv = System.getenv("PATH").orEmpty()
        for (entry in pathEnv.split(java.io.File.pathSeparator)) {
            if (entry.isBlank()) continue
            val candidate = Path.of(entry).resolve(exeName(name))
            if (Files.isExecutable(candidate)) return candidate.toString() to "系统 PATH"
        }
        return exeName(name) to "未找到"
    }

    val ffmpeg: String get() = resolve("ffmpeg", "REELISLE_FFMPEG").first
    val ffprobe: String get() = resolve("ffprobe", "REELISLE_FFPROBE").first

    fun status(name: String): ToolStatus {
        val env = if (name == "ffmpeg") "REELISLE_FFMPEG" else "REELISLE_FFPROBE"
        val (path, source) = resolve(name, env)
        val found = source != "未找到" && runCatching {
            Files.isExecutable(Path.of(path)) || source.startsWith("环境变量")
        }.getOrDefault(false)
        val version = if (found) {
            val result = runProcess(listOf(path, "-version"), timeoutSeconds = 10, captureStdout = true)
            result.stdout.lineSequence().firstOrNull()?.trim()?.take(120)
        } else null
        return ToolStatus(name, found && version != null, if (found) path else null, source, version)
    }

    fun statuses(): List<ToolStatus> = listOf(status("ffmpeg"), status("ffprobe"))

    /** Pinned Gyan essentials build (ffmpeg.org links gyan.dev for Windows). */
    val downloadSpec = ToolDownloadSpec(
        version = "8.1.2 essentials",
        url = "https://www.gyan.dev/ffmpeg/builds/packages/ffmpeg-8.1.2-essentials_build.zip",
        bytes = 109_728_040L,
        sha256 = "db580001caa24ac104c8cb856cd113a87b0a443f7bdf47d8c12b1d740584a2ec",
        license = "GPLv3（gyan.dev essentials 构建；下载包内含 LICENSE）",
    )

    /**
     * Download + verify + extract only ffmpeg/ffprobe and licence files
     * into dataDir/tools. Supports Range resume via a `.part` file and
     * cancellation. Returns installed tool paths.
     */
    fun downloadAndInstall(
        spec: ToolDownloadSpec = downloadSpec,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): List<Path> {
        val dir = toolsDir() ?: error("数据目录未配置")
        Files.createDirectories(dir)
        val part = dir.resolve("ffmpeg-download.zip.part")
        downloadWithResume(spec, part, onProgress, isCancelled)
        val actualSha = sha256(part)
        require(actualSha.equals(spec.sha256, ignoreCase = true)) {
            Files.deleteIfExists(part)
            "SHA-256 校验失败，已删除下载文件"
        }
        val installed = extractWhitelist(part, dir)
        Files.deleteIfExists(part)
        require(installed.any { it.fileName.toString().startsWith("ffmpeg") }) {
            "下载包中未找到 ffmpeg"
        }
        return installed
    }

    internal fun downloadWithResume(
        spec: ToolDownloadSpec,
        part: Path,
        onProgress: (Long, Long) -> Unit,
        isCancelled: () -> Boolean,
    ) {
        var lastError: Exception? = null
        repeat(4) { attempt ->
            try {
                val existing = if (Files.exists(part)) Files.size(part) else 0L
                if (existing == spec.bytes) return
                if (existing > spec.bytes) Files.delete(part)
                val conn = URL(spec.url).openConnection()
                conn.connectTimeout = 20_000
                conn.readTimeout = 60_000
                if (conn is HttpURLConnection) {
                    conn.instanceFollowRedirects = true
                    conn.setRequestProperty("User-Agent", "ReelIsle/1.0")
                    if (existing > 0) conn.setRequestProperty("Range", "bytes=$existing-")
                }
                val append = existing > 0 && conn is HttpURLConnection &&
                    conn.responseCode == HttpURLConnection.HTTP_PARTIAL
                if (conn is HttpURLConnection && conn.responseCode !in 200..299) {
                    error("下载失败 HTTP ${conn.responseCode}")
                }
                BufferedInputStream(conn.getInputStream()).use { input ->
                    Files.newOutputStream(
                        part,
                        java.nio.file.StandardOpenOption.CREATE,
                        if (append) java.nio.file.StandardOpenOption.APPEND
                        else java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                    ).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var downloaded = if (append) existing else 0L
                        while (true) {
                            if (isCancelled()) error("已取消")
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            onProgress(downloaded, spec.bytes)
                        }
                    }
                }
                if (Files.size(part) == spec.bytes) return
                error("下载不完整：${Files.size(part)}/${spec.bytes}")
            } catch (e: Exception) {
                if (e.message == "已取消") throw e
                lastError = e
                if (attempt < 3) Thread.sleep(1000L * (attempt + 1))
            }
        }
        throw IllegalStateException("FFmpeg 下载失败：${lastError?.message}", lastError)
    }

    internal fun extractWhitelist(zip: Path, dir: Path): List<Path> {
        val installed = mutableListOf<Path>()
        val wanted = setOf("ffmpeg.exe", "ffprobe.exe", "ffmpeg", "ffprobe")
        ZipInputStream(BufferedInputStream(Files.newInputStream(zip))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name.replace('\\', '/')
                val base = name.substringAfterLast('/')
                val isTool = base in wanted && name.contains("/bin/")
                val isLicense = base.equals("LICENSE", true) ||
                    base.equals("LICENSE.txt", true) || base.equals("README.txt", true)
                if (!entry.isDirectory && (isTool || isLicense)) {
                    val targetName = if (isTool) base else "FFMPEG-$base"
                    val target = dir.resolve(targetName).normalize()
                    require(target.parent == dir.normalize()) { "压缩包路径非法" }
                    val tmp = dir.resolve("$targetName.tmp")
                    Files.newOutputStream(tmp).use { zis.copyTo(it) }
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
                    runCatching { target.toFile().setExecutable(true) }
                    installed.add(target)
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return installed
    }

    fun sha256(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun deleteDownloadedTools(): Long {
        val dir = toolsDir() ?: return 0
        var freed = 0L
        listOf("ffmpeg.exe", "ffprobe.exe", "ffmpeg", "ffprobe",
            "ffmpeg-download.zip.part").forEach { name ->
            val file = dir.resolve(name)
            if (Files.isRegularFile(file)) {
                freed += Files.size(file)
                Files.deleteIfExists(file)
            }
        }
        return freed
    }
}
