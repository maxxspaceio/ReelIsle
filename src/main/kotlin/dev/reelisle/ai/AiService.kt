package dev.reelisle.ai

import dev.reelisle.data.LibraryRepository
import dev.reelisle.model.Asset
import dev.reelisle.model.AssetFilter
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.thread
import kotlin.concurrent.write

/**
 * Background AI indexing: classification suggestions, face clustering,
 * OCR and CLIP embeddings, all local. A single worker thread drains the
 * persisted queue in [AiStore]; it can be paused, resumes after restart,
 * and only processes new/changed assets (mtime+size fingerprint).
 *
 * Nothing here touches original files or formal tags: suggestions and
 * person groups live in the AI index until the user confirms them.
 *
 * Concurrency invariants:
 * - engines are used under a read lock and released under the write lock,
 *   so release/wipe can never close a session mid-inference;
 * - [generation] is bumped by wipe/close; a job that finishes after a
 *   wipe does not write its result back into the cleared store;
 * - a job whose model pack is missing is deferred (stays queued), never
 *   marked done, and the worker stops instead of spinning on it;
 * - failed jobs retry with bounded attempts + backoff (see
 *   [AiRetryPolicy]); the worker sleeps until the next job is due.
 */
class AiService(
    private val repo: LibraryRepository,
    val models: ModelManager,
) : AutoCloseable {
    /**
     * Lazy: constructing AiService happens during first composition,
     * and opening a second SQLite database + schema DDL there stalls
     * first frame even when AI was never enabled. The store opens on
     * first real use (background refresh / enabling AI).
     */
    private val storeDelegate = lazy { AiStore(repo.dataDir) }
    val store: AiStore by storeDelegate

    /** True when an AI database already exists (no need to open it). */
    val storeFileExists: Boolean
        get() = java.nio.file.Files.exists(repo.dataDir.resolve("ai.db"))

    @Volatile
    var enabled: Boolean = false
        private set

    @Volatile
    private var pausedCache: Boolean? = null

    val paused: Boolean
        get() = pausedCache ?: (store.getMeta("paused") == "1").also { pausedCache = it }

    @Volatile
    var currentLabel: String? = null
        private set

    /** Called (on the worker thread) after queue/state changes. */
    @Volatile
    var onStateChanged: (() -> Unit)? = null

    private val running = AtomicBoolean(false)
    @Volatile
    private var worker: Thread? = null
    @Volatile
    private var generation: Long = 0L

    private var clipEngine: ClipEngine? = null
    private var faceEngine: FaceEngine? = null
    private var ocrEngine: OcrEngine? = null
    private val engineLock = ReentrantReadWriteLock()

    fun setEnabled(value: Boolean) {
        enabled = value
        if (value) {
            enqueueMissing(force = true)
            startWorker()
        }
        notifyChanged()
    }

    fun setPaused(value: Boolean) {
        pausedCache = value
        store.setMeta("paused", if (value) "1" else "0")
        if (!value) startWorker()
        notifyChanged()
    }

    /** Kinds whose model pack is installed right now. */
    fun availableKinds(): List<String> = buildList {
        if (models.isInstalled(ModelCatalog.clip)) add("clip")
        if (models.isInstalled(ModelCatalog.face)) add("face")
        if (models.isInstalled(ModelCatalog.ocr)) add("ocr")
    }

    // enqueueMissing is called on every UI refresh; skip the full-library
    // scan when neither the library version nor the installed kinds changed
    // recently. (The store side is batched; this avoids even listing assets.)
    @Volatile
    private var lastEnqueueAtMs: Long = 0L
    @Volatile
    private var lastEnqueueVersion: Long = -1L
    @Volatile
    private var lastEnqueueKinds: List<String> = emptyList()

    /**
     * Queue new/changed assets for every installed pack. Already-processed
     * assets at the same file version are skipped; terminally failed jobs
     * for the same version are not auto re-queued.
     */
    fun enqueueMissing(force: Boolean = false) {
        if (!enabled) return
        val kinds = availableKinds()
        if (kinds.isEmpty()) return
        val now = System.currentTimeMillis()
        val version = repo.version.value
        if (!force && kinds == lastEnqueueKinds && version == lastEnqueueVersion &&
            now - lastEnqueueAtMs < ENQUEUE_THROTTLE_MS
        ) {
            return
        }
        lastEnqueueAtMs = now
        lastEnqueueVersion = version
        lastEnqueueKinds = kinds
        val assets = repo.assets(AssetFilter(limit = 100_000))
            .filter { it.status == "active" }
            .map { Triple(it.id, it.mtimeMs, it.sizeBytes) }
        // OCR only makes sense for still images; handled at process time.
        val added = store.enqueueChanged(assets, kinds)
        if (added > 0) startWorker()
        notifyChanged()
    }

    /** Re-queue failed jobs (user action from Settings; resets attempts). */
    fun retryFailed() {
        store.requeueFailed()
        startWorker()
        notifyChanged()
    }

    fun queueStats(): QueueStats = store.queueStats()

    private fun startWorker() {
        if (!enabled || paused) return
        if (!running.compareAndSet(false, true)) return
        val gen = generation
        worker = thread(name = "reelisle-ai", isDaemon = true) {
            var stoppedForMissingModel = false
            try {
                while (enabled && !paused && generation == gen) {
                    val job = store.nextJob()
                    if (job == null) {
                        // Nothing due: sleep until the next backoff expires
                        // (bounded, so pause/disable/wipe stay responsive).
                        val dueAt = store.nextDueAt() ?: break
                        val waitMs = (dueAt - System.currentTimeMillis()).coerceIn(50L, 5_000L)
                        if (dueAt <= System.currentTimeMillis()) continue
                        Thread.sleep(waitMs)
                        continue
                    }
                    val keepGoing = process(job, gen)
                    notifyChanged()
                    if (!keepGoing) {
                        stoppedForMissingModel = true
                        break // model missing: wait for download/enable
                    }
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                running.set(false)
                currentLabel = null
                notifyChanged()
                // A job may have been queued while we were finishing.
                if (!stoppedForMissingModel && enabled && !paused && generation == gen &&
                    store.queueStats().queued > 0 &&
                    availableKinds().isNotEmpty()
                ) {
                    startWorker()
                }
            }
        }
    }

    /** Wait (bounded) for the worker to stop; used by wipe/close. */
    private fun stopWorkerAndWait(timeoutMs: Long = 15_000L) {
        val t = worker ?: return
        if (t === Thread.currentThread()) return
        t.interrupt()
        try {
            t.join(timeoutMs)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private class ModelMissingException(kind: String) :
        Exception("模型未下载（$kind），任务保留待模型就绪")

    /**
     * Process one job. Returns false when the worker should stop (model
     * missing — the job stays queued and must not be retried in a spin).
     */
    private fun process(job: AiJob, gen: Long): Boolean {
        val asset = repo.asset(job.assetId)
        if (asset == null || asset.status != "active") {
            if (generation == gen) store.finishJob(job, 0, 0, null)
            return true
        }
        currentLabel = "AI 索引 ${kindLabel(job.kind)} · ${asset.fileName}"
        return try {
            when (job.kind) {
                "clip" -> processClip(asset, gen)
                "face" -> processFace(asset, gen)
                "ocr" -> processOcr(asset, gen)
                else -> Unit
            }
            if (generation == gen) store.finishJob(job, asset.mtimeMs, asset.sizeBytes, null)
            true
        } catch (e: ModelMissingException) {
            // Not done, not failed: deferred 60s so other kinds proceed;
            // the worker stops only when no kind has a model at all.
            if (generation == gen) store.deferJob(job, e.message ?: "模型未下载")
            currentLabel = null
            availableKinds().isNotEmpty()
        } catch (e: Throwable) {
            if (e is InterruptedException) throw e
            if (generation == gen) {
                store.finishJob(job, asset.mtimeMs, asset.sizeBytes, e.message ?: e.javaClass.simpleName)
            }
            true
        }
    }

    private fun kindLabel(kind: String): String = when (kind) {
        "clip" -> "分类"
        "face" -> "人脸"
        "ocr" -> "OCR"
        else -> kind
    }

    /** Decodable upright image: the file itself, or a video cover frame. */
    private fun loadImage(asset: Asset): java.awt.image.BufferedImage? {
        if (asset.mediaType == "video") {
            val frame = repo.thumbnailPath(asset, 1024) ?: repo.previewPath(asset) ?: return null
            return ImageTensor.load(frame.toFile())
        }
        val direct = ImageTensor.load(File(asset.absolutePath))
        if (direct != null) return direct
        // HEIC/RAW etc.: fall back to the generated preview/thumbnail.
        val preview = repo.previewPath(asset) ?: repo.thumbnailPath(asset, 1024) ?: return null
        return ImageTensor.load(preview.toFile())
    }

    /**
     * Run [block] with the engine for a pack, creating it on first use.
     * The engine is only ever closed under the write lock in
     * [releaseEngines], which waits for in-flight readers — no
     * use-after-close. Returns null when the pack is not installed (or
     * was released concurrently).
     */
    private fun <T : AutoCloseable, R> withEngine(
        get: () -> T?,
        set: (T?) -> Unit,
        create: () -> T?,
        block: (T) -> R,
    ): R? {
        engineLock.write {
            if (get() == null) {
                val created = create() ?: return null
                set(created)
            }
        }
        return engineLock.read {
            val engine = get() ?: return null
            block(engine)
        }
    }

    private fun <R> withClip(block: (ClipEngine) -> R): R? = withEngine(
        get = { clipEngine },
        set = { clipEngine = it },
        create = {
            if (!models.isInstalled(ModelCatalog.clip)) null
            else ClipEngine(
                models.filePath(ModelCatalog.clip.files[0]),
                models.filePath(ModelCatalog.clip.files[1]),
            )
        },
        block = block,
    )

    private fun <R> withFace(block: (FaceEngine) -> R): R? = withEngine(
        get = { faceEngine },
        set = { faceEngine = it },
        create = {
            if (!models.isInstalled(ModelCatalog.face)) null
            else FaceEngine(
                models.filePath(ModelCatalog.face.files[0]),
                models.filePath(ModelCatalog.face.files[1]),
            )
        },
        block = block,
    )

    private fun <R> withOcr(block: (OcrEngine) -> R): R? = withEngine(
        get = { ocrEngine },
        set = { ocrEngine = it },
        create = {
            if (!models.isInstalled(ModelCatalog.ocr)) null
            else OcrEngine(
                models.filePath(ModelCatalog.ocr.files[0]),
                models.filePath(ModelCatalog.ocr.files[1]),
                models.filePath(ModelCatalog.ocr.files[2]),
            )
        },
        block = block,
    )

    /** Release engines (after model deletion / AI wipe); waits for in-flight inference. */
    fun releaseEngines() {
        engineLock.write {
            clipEngine?.close(); clipEngine = null
            faceEngine?.close(); faceEngine = null
            ocrEngine?.close(); ocrEngine = null
        }
    }

    private fun processClip(asset: Asset, gen: Long) {
        val done = withClip { engine ->
            val image = loadImage(asset) ?: throw IllegalStateException("无法解码图片")
            val embedding = engine.imageEmbedding(image)
            if (generation != gen) return@withClip // wiped mid-inference
            store.saveEmbedding(asset.id, embedding, engine.modelLabel)
            val scored = engine.classify(embedding)
            // Absolute similarity floor first (see SuggestionGate): an
            // image unrelated to every category gets no suggestion,
            // however the relative softmax happens to spread.
            val now = System.currentTimeMillis()
            val suggestions = SuggestionGate.select(scored)
                .map { (label, confidence, similarity) ->
                    Suggestion(
                        asset.id, label, confidence, similarity, "pending",
                        engine.modelLabel, now, asset.mtimeMs, asset.sizeBytes,
                    )
                }
            // Bind suggestions to the file version they were computed for.
            store.saveSuggestions(asset.id, suggestions, asset.mtimeMs, asset.sizeBytes)
        }
        if (done == null) throw ModelMissingException("clip")
    }

    private fun processFace(asset: Asset, gen: Long) {
        val done = withFace { engine ->
            val image = loadImage(asset) ?: throw IllegalStateException("无法解码图片")
            val detected = engine.detect(image)
            // Match user exclusions BEFORE clustering: an excluded face must
            // not create a new person group or join one, only to be
            // suppressed later in replaceFaces (leaving orphan persons).
            val excluded = store.excludedBoxes(asset.id)
            val kept = detected.filter { det ->
                val box = floatArrayOf(
                    det.x / image.width, det.y / image.height,
                    det.w / image.width, det.h / image.height,
                )
                excluded.none { (excludedBox, _) -> AiStore.iou(excludedBox, box) > 0.3f }
            }
            if (kept.isEmpty()) {
                store.replaceFaces(asset.id, emptyList(), emptyList())
                return@withFace
            }
            if (generation != gen) return@withFace // wiped mid-inference
            val centroids = store.personCentroids().toMutableMap()
            val records = ArrayList<FaceRecord>()
            val embeddings = ArrayList<FloatArray?>()
            for (det in kept) {
                val embedding = engine.embedding(image, det)
                // Assign to the closest known person, else start a new group.
                var bestId: Long? = null
                var bestScore = FaceEngine.SAME_PERSON_THRESHOLD
                for ((personId, centroid) in centroids) {
                    val score = AiStore.cosine(embedding, centroid)
                    if (score >= bestScore) {
                        bestScore = score
                        bestId = personId
                    }
                }
                val personId = bestId ?: store.createPerson().also { newId ->
                    centroids[newId] = embedding
                }
                records.add(
                    FaceRecord(
                        id = 0, assetId = asset.id, personId = personId,
                        x = det.x / image.width, y = det.y / image.height,
                        w = det.w / image.width, h = det.h / image.height,
                        score = det.score, excluded = false,
                    ),
                )
                embeddings.add(embedding)
            }
            if (generation != gen) return@withFace
            store.replaceFaces(asset.id, records, embeddings)
        }
        if (done == null) throw ModelMissingException("face")
    }

    private fun processOcr(asset: Asset, gen: Long) {
        if (asset.mediaType == "video") return // cover-frame OCR would mislead
        val done = withOcr { engine ->
            val image = loadImage(asset) ?: throw IllegalStateException("无法解码图片")
            val lines = engine.recognize(image)
            val text = SensitiveMask.mask(lines.joinToString("\n") { it.text })
            val confidence = if (lines.isEmpty()) 0.0 else lines.map { it.confidence }.average()
            if (generation != gen) return@withOcr // wiped mid-inference
            store.saveOcr(asset.id, text, confidence, engine.modelLabel)
        }
        if (done == null) throw ModelMissingException("ocr")
    }

    // ------------------------------------------------------------ queries

    /**
     * Semantic search: CLIP text embedding vs stored image embeddings.
     * Returns assetId -> cosine, best first. Empty when the CLIP model or
     * embeddings are unavailable — never faked with filename matching.
     */
    fun semanticSearch(query: String, limit: Int = 200): List<Pair<Long, Double>> {
        if (!enabled) return emptyList()
        val embeddings = store.allEmbeddings()
        if (embeddings.isEmpty()) return emptyList()
        val queryVec = withClip { it.textEmbedding(query) } ?: return emptyList()
        return embeddings
            .map { (assetId, vec) -> assetId to AiStore.cosine(queryVec, vec) }
            .filter { it.second >= 0.28 }
            .sortedByDescending { it.second }
            .take(limit)
    }

    fun ocrSearch(query: String): List<Long> =
        if (enabled) store.searchOcr(query) else emptyList()

    /**
     * One-click off: stop the worker (waiting for it), clear the paused
     * flag, wipe the AI index and delete every model file. Download/wipe
     * mutual exclusion for model files lives in [ModelManager]; the
     * generation bump stops any late job result resurrecting wiped rows.
     */
    fun wipeAll() {
        generation++
        enabled = false
        pausedCache = false
        stopWorkerAndWait()
        releaseEngines()
        store.clearAll() // also clears persisted paused flag
        models.deleteAll()
        lastEnqueueVersion = -1L
        lastEnqueueKinds = emptyList()
        notifyChanged()
    }

    private fun notifyChanged() {
        try {
            onStateChanged?.invoke()
        } catch (ignored: Exception) {
        }
    }

    override fun close() {
        generation++
        enabled = false
        stopWorkerAndWait()
        releaseEngines()
        if (storeDelegate.isInitialized()) store.close()
    }

    private companion object {
        const val ENQUEUE_THROTTLE_MS = 5_000L
    }
}
