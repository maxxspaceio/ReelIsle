package dev.reelisle.lan

import dev.reelisle.data.LibraryRepository
import dev.reelisle.model.Asset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Bitrate presets the phone can pick. [id] is the wire/cache key. */
enum class TranscodePreset(
    val id: String, val label: String, val maxHeight: Int,
    val crf: Int, val maxRate: String?, val audioBitrate: String,
) {
    SMOOTH("smooth", "流畅", 720, 28, "1500k", "96k"),
    BALANCED("balanced", "均衡", 1080, 23, null, "160k"),
    HD("hd", "高清", 1080, 18, "8000k", "160k");

    companion object {
        fun fromId(id: String?): TranscodePreset =
            values().firstOrNull { it.id == id?.lowercase() } ?: BALANCED
    }
}

/** Snapshot of one transcode job. [status]: queued|running|paused|cancelled|done|failed. */
@Serializable
data class TranscodeJob(
    val jobId: String,
    val assetId: Long,
    val status: String,
    val progress: Double = 0.0,
    val error: String? = null,
    val preset: String = TranscodePreset.BALANCED.id,
    val fileName: String = "",
    val createdAt: Long = 0,
    val queuePosition: Int = 0,
) {
    val done: Boolean get() = status == "done"
}

/**
 * Background ffmpeg transcoding queue to H.264/AAC MP4 for phone playback.
 *
 * - One ffmpeg at a time (plus a thread cap) so browsing stays responsive;
 *   further jobs wait as "queued" with a visible position.
 * - Pause: a queued job simply stops being picked up. A running job's ffmpeg
 *   is stopped and resuming re-transcodes from the start — ffmpeg has no
 *   reliable cross-platform suspend/resume, and the UI says so honestly.
 * - Cancel kills ffmpeg and removes the partial file; failed/cancelled jobs
 *   can be retried. Cached results are per asset+preset under
 *   `<dataDir>/transcode-cache/` (balanced keeps the legacy `<id>.mp4` name).
 */
class TranscodeService(
    private val dataDir: Path,
    private val ffmpegPath: String = "ffmpeg",
    private val maxConcurrent: Int = 1,
) : AutoCloseable {

    constructor(repo: LibraryRepository) : this(repo.dataDir)

    constructor() : this(Paths.get(System.getProperty("java.io.tmpdir"), "reelisle"))

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val jobs = ConcurrentHashMap<String, TranscodeJob>()
    private val order = mutableListOf<String>() // jobIds in creation order
    private val assetsByJob = ConcurrentHashMap<String, Asset>()
    private val processes = ConcurrentHashMap<String, Process>()
    private val controlRequests = ConcurrentHashMap<String, String>() // pause|cancel
    private var runningCount = 0
    private var lastEmittedProgress = ConcurrentHashMap<String, Double>()

    /** Notified on status changes and throttled progress (SSE / desktop queue). */
    @Volatile
    var onUpdate: ((TranscodeJob) -> Unit)? = null

    val cacheDir: Path get() = dataDir.resolve("transcode-cache")

    fun cachedFile(assetId: Long, preset: TranscodePreset = TranscodePreset.BALANCED): Path =
        if (preset == TranscodePreset.BALANCED) cacheDir.resolve("$assetId.mp4")
        else cacheDir.resolve("$assetId-${preset.id}.mp4")

    fun isCached(assetId: Long, preset: TranscodePreset = TranscodePreset.BALANCED): Boolean {
        val f = cachedFile(assetId, preset)
        return Files.isRegularFile(f) && runCatching { Files.size(f) > 0 }.getOrDefault(false)
    }

    fun job(jobId: String): TranscodeJob? = jobs[jobId]?.let { withPosition(it) }

    /** All jobs, newest first, with queue positions filled in. */
    fun jobs(): List<TranscodeJob> = synchronized(lock) {
        order.asReversed().mapNotNull { jobs[it] }.map { withPositionLocked(it) }
    }

    private fun withPosition(job: TranscodeJob): TranscodeJob = synchronized(lock) {
        withPositionLocked(job)
    }

    private fun withPositionLocked(job: TranscodeJob): TranscodeJob {
        if (job.status != "queued") return job.copy(queuePosition = 0)
        val queued = order.mapNotNull { jobs[it] }.filter { it.status == "queued" }
        val idx = queued.indexOfFirst { it.jobId == job.jobId }
        return job.copy(queuePosition = if (idx >= 0) idx + 1 else 0)
    }

    /**
     * Enqueues (or reuses) a transcode for [asset] at [preset]. Returns
     * immediately: "done" when cached, the in-flight job when one exists.
     */
    fun start(asset: Asset, preset: TranscodePreset = TranscodePreset.BALANCED): TranscodeJob {
        if (isCached(asset.id, preset)) {
            val done = TranscodeJob(
                newJobId(), asset.id, "done", 1.0,
                preset = preset.id, fileName = asset.fileName,
                createdAt = System.currentTimeMillis(),
            )
            synchronized(lock) { jobs[done.jobId] = done; order += done.jobId }
            emit(done)
            return done
        }
        synchronized(lock) {
            val existing = order.mapNotNull { jobs[it] }.firstOrNull {
                it.assetId == asset.id && it.preset == preset.id &&
                    it.status in setOf("queued", "running", "paused")
            }
            if (existing != null) return withPositionLocked(existing)
            val job = TranscodeJob(
                newJobId(), asset.id, "queued", 0.0,
                preset = preset.id, fileName = asset.fileName,
                createdAt = System.currentTimeMillis(),
            )
            jobs[job.jobId] = job
            order += job.jobId
            assetsByJob[job.jobId] = asset
            emit(job)
            pumpLocked()
            return withPositionLocked(jobs[job.jobId] ?: job)
        }
    }

    /** pause | resume | cancel | retry. Returns the updated job, or null. */
    fun control(jobId: String, action: String): TranscodeJob? {
        val job = jobs[jobId] ?: return null
        when (action) {
            "pause" -> when (job.status) {
                "queued" -> update(jobId) { it.copy(status = "paused") }
                "running" -> {
                    controlRequests[jobId] = "pause"
                    processes[jobId]?.destroyForcibly()
                }
                else -> return withPosition(job)
            }
            "resume" -> {
                if (job.status != "paused") return withPosition(job)
                update(jobId) { it.copy(status = "queued", progress = 0.0, error = null) }
                synchronized(lock) { pumpLocked() }
            }
            "cancel" -> when (job.status) {
                "queued", "paused" -> update(jobId) { it.copy(status = "cancelled", progress = 0.0) }
                "running" -> {
                    controlRequests[jobId] = "cancel"
                    processes[jobId]?.destroyForcibly()
                }
                else -> return withPosition(job)
            }
            "retry" -> {
                if (job.status !in setOf("failed", "cancelled")) return withPosition(job)
                val asset = assetsByJob[jobId] ?: return withPosition(job)
                if (isCached(asset.id, TranscodePreset.fromId(job.preset))) {
                    update(jobId) { it.copy(status = "done", progress = 1.0, error = null) }
                } else {
                    update(jobId) { it.copy(status = "queued", progress = 0.0, error = null) }
                    synchronized(lock) { pumpLocked() }
                }
            }
            else -> return null
        }
        return jobs[jobId]?.let { withPosition(it) }
    }

    /** Caller holds [lock]. Starts queued jobs while a slot is free. */
    private fun pumpLocked() {
        while (runningCount < maxConcurrent.coerceAtLeast(1)) {
            val next = order.mapNotNull { jobs[it] }.firstOrNull { it.status == "queued" }
                ?: return
            val asset = assetsByJob[next.jobId] ?: run {
                update(next.jobId) { it.copy(status = "failed", error = "素材信息丢失") }
                continue
            }
            runningCount++
            update(next.jobId) { it.copy(status = "running") }
            scope.launch { runJob(next.jobId, asset) }
        }
    }

    private suspend fun runJob(jobId: String, asset: Asset) {
        try {
            transcode(jobId, asset)
        } catch (e: Exception) {
            val control = controlRequests.remove(jobId)
            update(jobId) {
                when {
                    it.status == "done" -> it
                    control == "pause" -> it.copy(status = "paused", progress = 0.0, error = null)
                    control == "cancel" -> it.copy(status = "cancelled", progress = 0.0, error = null)
                    else -> it.copy(status = "failed", error = e.message ?: "转码失败")
                }
            }
        } finally {
            processes.remove(jobId)
            synchronized(lock) {
                runningCount = (runningCount - 1).coerceAtLeast(0)
                pumpLocked()
            }
        }
    }

    private suspend fun transcode(jobId: String, asset: Asset) = withContext(Dispatchers.IO) {
        val job = jobs[jobId] ?: return@withContext
        val preset = TranscodePreset.fromId(job.preset)
        val input = Paths.get(asset.absolutePath)
        require(Files.isRegularFile(input)) { "源文件不存在" }
        Files.createDirectories(cacheDir)
        val target = cachedFile(asset.id, preset)
        if (isCached(asset.id, preset)) {
            update(jobId) { it.copy(status = "done", progress = 1.0, error = null) }
            return@withContext
        }
        val tmp = cacheDir.resolve("${asset.id}-${preset.id}.tmp-$jobId.mp4")
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
        val command = mutableListOf(
            ffmpegPath, "-hide_banner", "-nostdin", "-y",
            "-i", input.toString(),
            "-map", "0:v:0", "-map", "0:a?",
            // Cap height per preset, keep aspect, even dimensions for yuv420p.
            "-vf", "scale=w=-2:h='min(${preset.maxHeight},ih)'",
            "-c:v", "libx264", "-preset", "veryfast", "-crf", preset.crf.toString(),
            "-pix_fmt", "yuv420p", "-threads", threads.toString(),
        )
        if (preset.maxRate != null) {
            command += listOf("-maxrate", preset.maxRate, "-bufsize", preset.maxRate)
        }
        command += listOf(
            "-c:a", "aac", "-b:a", preset.audioBitrate,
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
        processes[jobId] = process
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("out_time_us=") && durationUs != null) {
                        val us = line.substringAfter('=').trim().toLongOrNull()
                        if (us != null) {
                            val p = (us.toDouble() / durationUs).coerceIn(0.0, 0.99)
                            update(jobId) {
                                if (it.status == "running") it.copy(progress = p) else it
                            }
                        }
                    }
                }
            }
            val exit = process.waitFor()
            if (controlRequests.containsKey(jobId)) {
                runCatching { Files.deleteIfExists(tmp) }
                throw IllegalStateException("已按用户操作停止")
            }
            if (exit != 0 || !Files.isRegularFile(tmp) || Files.size(tmp) == 0L) {
                Files.deleteIfExists(tmp)
                throw IllegalStateException("ffmpeg 转码失败（退出码 $exit）")
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Exception) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
            update(jobId) { it.copy(status = "done", progress = 1.0, error = null) }
        } catch (e: Exception) {
            if (process.isAlive) process.destroyForcibly()
            runCatching { Files.deleteIfExists(tmp) }
            throw e
        }
    }

    private fun update(jobId: String, transform: (TranscodeJob) -> TranscodeJob) {
        val updated = jobs.computeIfPresent(jobId) { _, current -> transform(current) }
        if (updated != null) emit(updated)
    }

    private fun emit(job: TranscodeJob) {
        val listener = onUpdate ?: return
        // Throttle progress-only updates; status changes always go out.
        val last = lastEmittedProgress[job.jobId]
        val statusChanged = job.status != "running" || last == null
        if (!statusChanged && last != null &&
            kotlin.math.abs(job.progress - last) < 0.02 && job.progress < 1.0
        ) return
        lastEmittedProgress[job.jobId] = job.progress
        runCatching { listener(withPosition(job)) }
    }

    private fun newJobId(): String = UUID.randomUUID().toString()

    override fun close() {
        processes.values.forEach { runCatching { it.destroyForcibly() } }
        scope.cancel()
    }

    /** Alias for [close], matching LanServer's start/stop vocabulary. */
    fun shutdown() = close()

    /** Test/diagnostic helper: waits until no queued/running jobs remain. */
    suspend fun awaitIdle(timeoutMs: Long = 30_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (jobs.values.none { it.status == "queued" || it.status == "running" }) return
            delay(50)
        }
    }
}
