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
    /** Owning paired device; null for desktop-started jobs. LAN clients only
     *  ever see/control their own jobs. */
    val deviceId: Long? = null,
    /** When a terminal status was reached, for TTL eviction. */
    val finishedAt: Long = 0,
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
    private val ffmpegPath: String? = null,
    private val maxConcurrent: Int = 1,
    private val maxCacheBytes: Long = MAX_CACHE_BYTES,
    private val terminalTtlMs: Long = TERMINAL_TTL_MS,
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

    private fun fingerprintFile(assetId: Long, preset: TranscodePreset): Path =
        cacheDir.resolve("${cachedFile(assetId, preset).fileName}.meta")

    /**
     * Cache validity against the *current* source fingerprint (size + mtime
     * recorded in a sidecar at transcode time). A replaced/edited source — or
     * a legacy cache with no sidecar — is stale and must be re-transcoded
     * rather than served.
     */
    fun isCached(asset: Asset, preset: TranscodePreset = TranscodePreset.BALANCED): Boolean {
        if (!isCached(asset.id, preset)) return false
        val meta = runCatching {
            Files.readString(fingerprintFile(asset.id, preset)).trim().split(':')
        }.getOrNull() ?: return false
        if (meta.size != 2) return false
        return meta[0].toLongOrNull() == asset.sizeBytes &&
            meta[1].toLongOrNull() == asset.mtimeMs
    }

    private fun writeFingerprint(asset: Asset, preset: TranscodePreset) {
        runCatching {
            Files.writeString(
                fingerprintFile(asset.id, preset),
                "${asset.sizeBytes}:${asset.mtimeMs}",
            )
        }
    }

    /**
     * Removes every cached preset for [assetId] and drops/cancels its jobs
     * (asset trashed: LAN must not keep serving its transcoded bytes).
     */
    fun purgeAsset(assetId: Long) {
        TranscodePreset.values().forEach { preset ->
            runCatching { Files.deleteIfExists(cachedFile(assetId, preset)) }
            runCatching { Files.deleteIfExists(fingerprintFile(assetId, preset)) }
        }
        val doomed = jobs.values.filter { it.assetId == assetId }.map { it.jobId }
        doomed.forEach { jobId ->
            controlRequests[jobId] = "cancel"
            processes[jobId]?.destroyForcibly()
        }
        synchronized(lock) {
            doomed.forEach { jobId ->
                jobs.remove(jobId); assetsByJob.remove(jobId)
                order.remove(jobId); lastEmittedProgress.remove(jobId)
            }
        }
    }

    /** Evicts oldest cache files (by mtime) until under [maxCacheBytes]. */
    fun evictCacheIfNeeded(keep: Path? = null) {
        runCatching {
            if (!Files.isDirectory(cacheDir)) return
            val files = Files.list(cacheDir).use { stream ->
                stream.filter {
                    Files.isRegularFile(it) && it.fileName.toString().endsWith(".mp4") &&
                        !it.fileName.toString().contains(".tmp-")
                }.toList()
            }
            var total = files.sumOf { runCatching { Files.size(it) }.getOrDefault(0) }
            if (total <= maxCacheBytes) return
            val oldestFirst = files.sortedBy {
                runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(0)
            }
            for (file in oldestFirst) {
                if (total <= maxCacheBytes) break
                if (keep != null && file == keep) continue
                val size = runCatching { Files.size(file) }.getOrDefault(0)
                if (Files.deleteIfExists(file)) {
                    total -= size
                    runCatching {
                        Files.deleteIfExists(cacheDir.resolve("${file.fileName}.meta"))
                    }
                }
            }
        }
    }

    /** Drops terminal jobs past their TTL and caps retained job history. */
    fun pruneTerminalJobs() {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val expired = order.mapNotNull { jobs[it] }.filter { job ->
                job.status in TERMINAL_STATUSES &&
                    (job.finishedAt.takeIf { it > 0 } ?: job.createdAt)
                        .let { it > 0 && now - it > terminalTtlMs }
            }.map { it.jobId }
            expired.forEach { jobId ->
                jobs.remove(jobId); assetsByJob.remove(jobId)
                order.remove(jobId); lastEmittedProgress.remove(jobId)
                controlRequests.remove(jobId)
            }
            // Hard cap on history even inside the TTL.
            while (order.size > MAX_RETAINED_JOBS) {
                val oldestTerminal = order.firstOrNull {
                    jobs[it]?.status in TERMINAL_STATUSES
                } ?: break
                jobs.remove(oldestTerminal); assetsByJob.remove(oldestTerminal)
                order.remove(oldestTerminal); lastEmittedProgress.remove(oldestTerminal)
            }
        }
    }

    fun job(jobId: String): TranscodeJob? = jobs[jobId]?.let { withPosition(it) }

    /** All jobs, newest first, with queue positions filled in. */
    fun jobs(): List<TranscodeJob> {
        pruneTerminalJobs()
        return synchronized(lock) {
            order.asReversed().mapNotNull { jobs[it] }.map { withPositionLocked(it) }
        }
    }

    /** Jobs owned by one paired device (LAN view); desktop jobs stay hidden. */
    fun jobsForDevice(deviceId: Long): List<TranscodeJob> =
        jobs().filter { it.deviceId == deviceId }

    fun jobForDevice(jobId: String, deviceId: Long): TranscodeJob? =
        job(jobId)?.takeIf { it.deviceId == deviceId }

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
    fun start(
        asset: Asset,
        preset: TranscodePreset = TranscodePreset.BALANCED,
        deviceId: Long? = null,
    ): TranscodeJob {
        pruneTerminalJobs()
        if (isCached(asset, preset)) {
            val now = System.currentTimeMillis()
            val done = TranscodeJob(
                newJobId(), asset.id, "done", 1.0,
                preset = preset.id, fileName = asset.fileName,
                createdAt = now, deviceId = deviceId, finishedAt = now,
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
            if (existing != null && (deviceId == null || existing.deviceId == deviceId)) {
                return withPositionLocked(existing)
            }
            if (existing != null && existing.deviceId == null && deviceId != null) {
                // Desktop-started work for the same asset: adopt visibility
                // instead of queueing a duplicate transcode. A job owned by
                // another device is never handed out; this device queues its
                // own (it will finish instantly from cache).
                val adopted = existing.copy(deviceId = deviceId)
                jobs[existing.jobId] = adopted
                return withPositionLocked(adopted)
            }
            val active = order.mapNotNull { jobs[it] }
                .filter { it.status in setOf("queued", "running", "paused") }
            if (active.size >= MAX_ACTIVE_JOBS) {
                throw IllegalStateException("转码队列已满（最多 $MAX_ACTIVE_JOBS 个），请稍后再试")
            }
            if (deviceId != null &&
                active.count { it.deviceId == deviceId } >= MAX_ACTIVE_JOBS_PER_DEVICE
            ) {
                throw IllegalStateException(
                    "该设备同时进行的转码过多（最多 $MAX_ACTIVE_JOBS_PER_DEVICE 个）",
                )
            }
            val job = TranscodeJob(
                newJobId(), asset.id, "queued", 0.0,
                preset = preset.id, fileName = asset.fileName,
                createdAt = System.currentTimeMillis(), deviceId = deviceId,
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
        pruneTerminalJobs()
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
                controlRequests.remove(jobId)
                update(jobId) { it.copy(status = "queued", progress = 0.0, error = null, finishedAt = 0) }
                synchronized(lock) { pumpLocked() }
            }
            "cancel" -> when (job.status) {
                "queued", "paused" -> update(jobId) {
                    it.copy(status = "cancelled", progress = 0.0, finishedAt = System.currentTimeMillis())
                }
                "running" -> {
                    controlRequests[jobId] = "cancel"
                    processes[jobId]?.destroyForcibly()
                }
                else -> return withPosition(job)
            }
            "retry" -> {
                if (job.status !in setOf("failed", "cancelled")) return withPosition(job)
                val asset = assetsByJob[jobId] ?: return withPosition(job)
                controlRequests.remove(jobId)
                if (isCached(asset, TranscodePreset.fromId(job.preset))) {
                    update(jobId) {
                        it.copy(status = "done", progress = 1.0, error = null, finishedAt = System.currentTimeMillis())
                    }
                } else {
                    update(jobId) { it.copy(status = "queued", progress = 0.0, error = null, finishedAt = 0) }
                    synchronized(lock) { pumpLocked() }
                }
            }
            else -> return null
        }
        return jobs[jobId]?.let { withPosition(it) }
    }

    /** [control] restricted to the owning device; null when not theirs. */
    fun controlForDevice(jobId: String, action: String, deviceId: Long): TranscodeJob? {
        if (jobs[jobId]?.deviceId != deviceId) return null
        return control(jobId, action)
    }

    /** Cancels queued/paused and running jobs of a revoked device. */
    fun cancelJobsForDevice(deviceId: Long) {
        jobs.values.filter {
            it.deviceId == deviceId && it.status in setOf("queued", "running", "paused")
        }.forEach { control(it.jobId, "cancel") }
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
                    control == "cancel" -> it.copy(
                        status = "cancelled", progress = 0.0, error = null,
                        finishedAt = System.currentTimeMillis(),
                    )
                    else -> it.copy(
                        status = "failed", error = e.message ?: "转码失败",
                        finishedAt = System.currentTimeMillis(),
                    )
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
        if (isCached(asset, preset)) {
            update(jobId) {
                it.copy(status = "done", progress = 1.0, error = null, finishedAt = System.currentTimeMillis())
            }
            return@withContext
        }
        if (controlRequests.containsKey(jobId)) {
            throw IllegalStateException("已按用户操作停止")
        }
        val tmp = cacheDir.resolve("${asset.id}-${preset.id}.tmp-$jobId.mp4")
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
        val command = mutableListOf(
            ffmpegPath ?: dev.reelisle.core.ExternalTools.ffmpeg, "-hide_banner", "-nostdin", "-y",
            "-i", input.toString(),
            "-map", "0:v:0", "-map", "0:a?",
            // Cap height per preset, keep aspect, BOTH dimensions even
            // for yuv420p (odd source height < cap used to fail outright).
            "-vf", "scale=w=-2:h='trunc(min(${preset.maxHeight},ih)/2)*2'",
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
        // Pause/cancel may have landed while ffmpeg was starting (no process
        // was registered for control() to kill): re-check now that it is.
        if (controlRequests.containsKey(jobId)) process.destroyForcibly()
        // Watchdog: a hung ffmpeg must not block the single queue forever.
        val timeoutMs = ((asset.durationMs ?: 0) * 4).coerceIn(600_000L, 6 * 3600_000L)
        val watchdog = Thread {
            try {
                Thread.sleep(timeoutMs)
                if (process.isAlive) process.destroyForcibly()
            } catch (_: InterruptedException) {
            }
        }.apply { isDaemon = true; start() }
        val stderrTail = ArrayDeque<String>()
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (!line.contains('=') || line.startsWith("frame=")) {
                        if (line.isNotBlank()) {
                            stderrTail.addLast(line.take(300))
                            while (stderrTail.size > 12) stderrTail.removeFirst()
                        }
                    }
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
                val tail = stderrTail.takeLast(3).joinToString(" / ")
                throw IllegalStateException(
                    "ffmpeg 转码失败（退出码 $exit）" + if (tail.isBlank()) "" else "：$tail",
                )
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Exception) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
            writeFingerprint(asset, preset)
            evictCacheIfNeeded(keep = target)
            update(jobId) {
                it.copy(status = "done", progress = 1.0, error = null, finishedAt = System.currentTimeMillis())
            }
        } catch (e: Exception) {
            if (process.isAlive) process.destroyForcibly()
            runCatching { Files.deleteIfExists(tmp) }
            throw e
        } finally {
            watchdog.interrupt()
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

    companion object {
        const val MAX_ACTIVE_JOBS = 20
        const val MAX_ACTIVE_JOBS_PER_DEVICE = 5
        const val MAX_RETAINED_JOBS = 200
        const val TERMINAL_TTL_MS = 24L * 3600 * 1000
        const val MAX_CACHE_BYTES = 2L * 1024 * 1024 * 1024
        private val TERMINAL_STATUSES = setOf("done", "failed", "cancelled")
    }

    /** Test/diagnostic helper: waits until no queued/running jobs remain. */
    suspend fun awaitIdle(timeoutMs: Long = 30_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (jobs.values.none { it.status == "queued" || it.status == "running" }) return
            delay(50)
        }
    }
}
