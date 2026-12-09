package dev.reelisle.lan

import dev.reelisle.data.LibraryRepository
import dev.reelisle.model.Asset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Snapshot of one transcode job. [status]: queued | running | done | failed. */
@Serializable
data class TranscodeJob(
    val jobId: String,
    val assetId: Long,
    val status: String,
    val progress: Double = 0.0,
    val error: String? = null,
) {
    val done: Boolean get() = status == "done"
}

/**
 * Background ffmpeg transcoding to H.264/AAC MP4 for phone playback (spec 7.5).
 *
 * Output is cached at `<dataDir>/transcode-cache/<assetId>.mp4` and reused across
 * requests/restarts: a non-empty cache file means "done" even with no in-memory job.
 * Job state itself is in-memory only. At most [maxConcurrent] ffmpeg processes run
 * at once; further jobs stay "queued".
 */
class TranscodeService(
    private val dataDir: Path,
    private val ffmpegPath: String = "ffmpeg",
    private val maxConcurrent: Int = 1,
) : AutoCloseable {

    constructor(repo: LibraryRepository) : this(repo.dataDir)

    constructor() : this(Paths.get(System.getProperty("java.io.tmpdir"), "reelisle"))

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val semaphore = Semaphore(maxConcurrent.coerceAtLeast(1))
    private val jobs = ConcurrentHashMap<String, TranscodeJob>()
    private val processes: MutableSet<Process> = ConcurrentHashMap.newKeySet()
    private val activeByAsset = ConcurrentHashMap<Long, String>()

    val cacheDir: Path get() = dataDir.resolve("transcode-cache")

    fun cachedFile(assetId: Long): Path = cacheDir.resolve("$assetId.mp4")

    fun isCached(assetId: Long): Boolean {
        val f = cachedFile(assetId)
        return Files.isRegularFile(f) && runCatching { Files.size(f) > 0 }.getOrDefault(false)
    }

    fun job(jobId: String): TranscodeJob? = jobs[jobId]

    /**
     * Starts (or reuses) a transcode for [asset]. Returns immediately with a job
     * snapshot: "done" when the cache already holds the result, the existing
     * queued/running job when one is in flight, otherwise a new "queued" job.
     */
    fun start(asset: Asset): TranscodeJob {
        if (isCached(asset.id)) {
            val done = TranscodeJob(newJobId(), asset.id, "done", 1.0)
            jobs[done.jobId] = done
            return done
        }
        activeByAsset[asset.id]?.let { existingId ->
            jobs[existingId]?.let { existing ->
                if (existing.status == "queued" || existing.status == "running") return existing
            }
        }
        val job = TranscodeJob(newJobId(), asset.id, "queued", 0.0)
        jobs[job.jobId] = job
        activeByAsset[asset.id] = job.jobId
        scope.launch { runJob(job, asset) }
        return job
    }

    private suspend fun runJob(job: TranscodeJob, asset: Asset) {
        try {
            semaphore.withPermit {
                update(job.jobId) { it.copy(status = "running") }
                transcode(job, asset)
            }
        } catch (e: Exception) {
            // Includes cancellation on shutdown; a half-written temp file is removed in transcode().
            update(job.jobId) {
                if (it.status == "done") it
                else it.copy(status = "failed", error = e.message ?: "转码失败")
            }
        } finally {
            activeByAsset.remove(asset.id, job.jobId)
        }
    }

    private suspend fun transcode(job: TranscodeJob, asset: Asset) = withContext(Dispatchers.IO) {
        val input = Paths.get(asset.absolutePath)
        require(Files.isRegularFile(input)) { "源文件不存在" }
        Files.createDirectories(cacheDir)
        val target = cachedFile(asset.id)
        if (isCached(asset.id)) {
            update(job.jobId) { it.copy(status = "done", progress = 1.0) }
            return@withContext
        }
        // Write to a temp name in the same directory, then move into place, so a
        // killed ffmpeg never leaves a playable-looking partial cache file.
        val tmp = cacheDir.resolve("${asset.id}.tmp-${job.jobId}.mp4")
        val command = listOf(
            ffmpegPath, "-hide_banner", "-nostdin", "-y",
            "-i", input.toString(),
            "-map", "0:v:0", "-map", "0:a?",
            // Cap width at 1920 (spec 12.2: 1080p ceiling), keep aspect, even height for yuv420p.
            "-vf", "scale=w='min(1920,iw)':h=-2",
            "-c:v", "libx264", "-preset", "veryfast", "-crf", "23", "-pix_fmt", "yuv420p",
            "-c:a", "aac", "-b:a", "160k",
            "-movflags", "+faststart",
            "-progress", "pipe:1", "-nostats",
            tmp.toString(),
        )
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (e: Exception) {
            throw IllegalStateException("无法启动 ffmpeg", e)
        }
        val durationUs = asset.durationMs?.takeIf { it > 0 }?.times(1000)
        processes += process
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    // ffmpeg -progress emits out_time_us (microseconds) / progress=end.
                    if (line.startsWith("out_time_us=") && durationUs != null) {
                        val us = line.substringAfter('=').trim().toLongOrNull()
                        if (us != null) {
                            val p = (us.toDouble() / durationUs).coerceIn(0.0, 0.99)
                            update(job.jobId) { if (it.status == "running") it.copy(progress = p) else it }
                        }
                    }
                }
            }
            val exit = process.waitFor()
            if (exit != 0 || !Files.isRegularFile(tmp) || Files.size(tmp) == 0L) {
                Files.deleteIfExists(tmp)
                throw IllegalStateException("ffmpeg 转码失败（退出码 $exit）")
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Exception) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
            update(job.jobId) { it.copy(status = "done", progress = 1.0, error = null) }
        } catch (e: Exception) {
            if (process.isAlive) process.destroyForcibly()
            runCatching { Files.deleteIfExists(tmp) }
            throw e
        } finally {
            processes -= process
        }
    }

    private fun update(jobId: String, transform: (TranscodeJob) -> TranscodeJob) {
        jobs.computeIfPresent(jobId) { _, current -> transform(current) }
    }

    private fun newJobId(): String = UUID.randomUUID().toString()

    override fun close() {
        processes.forEach { runCatching { it.destroyForcibly() } }
        scope.cancel()
    }

    /** Alias for [close], matching LanServer's start/stop vocabulary. */
    fun shutdown() = close()
}
