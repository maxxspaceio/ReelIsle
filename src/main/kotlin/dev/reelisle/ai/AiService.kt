package dev.reelisle.ai

import dev.reelisle.data.LibraryRepository
import dev.reelisle.model.Asset
import dev.reelisle.model.AssetFilter
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Background AI indexing: classification suggestions, face clustering,
 * OCR and CLIP embeddings, all local. A single worker thread drains the
 * persisted queue in [AiStore]; it can be paused, resumes after restart,
 * and only processes new/changed assets (mtime+size fingerprint).
 *
 * Nothing here touches original files or formal tags: suggestions and
 * person groups live in the AI index until the user confirms them.
 */
class AiService(
    private val repo: LibraryRepository,
    val models: ModelManager,
) : AutoCloseable {
    val store = AiStore(repo.dataDir)

    @Volatile
    var enabled: Boolean = false
        private set

    @Volatile
    var paused: Boolean = store.getMeta("paused") == "1"
        private set

    @Volatile
    var currentLabel: String? = null
        private set

    /** Called (on the worker thread) after queue/state changes. */
    @Volatile
    var onStateChanged: (() -> Unit)? = null

    private val running = AtomicBoolean(false)
    private var worker: Thread? = null

    private var clipEngine: ClipEngine? = null
    private var faceEngine: FaceEngine? = null
    private var ocrEngine: OcrEngine? = null
    private val engineLock = Any()

    fun setEnabled(value: Boolean) {
        enabled = value
        if (value) {
            enqueueMissing()
            startWorker()
        }
        notifyChanged()
    }

    fun setPaused(value: Boolean) {
        paused = value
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

    /**
     * Queue new/changed assets for every installed pack. Cheap enough to
     * call after each library scan/refresh; already-processed assets at the
     * same file version are skipped.
     */
    fun enqueueMissing() {
        if (!enabled) return
        val kinds = availableKinds()
        if (kinds.isEmpty()) return
        val assets = repo.assets(AssetFilter(limit = 100_000))
            .filter { it.status == "active" }
            .map { Triple(it.id, it.mtimeMs, it.sizeBytes) }
        // OCR only makes sense for still images; handled at process time.
        val added = store.enqueueChanged(assets, kinds)
        if (added > 0) startWorker()
        notifyChanged()
    }

    /** Re-queue failed jobs (user action from Settings). */
    fun retryFailed() {
        store.requeueFailed()
        startWorker()
        notifyChanged()
    }

    fun queueStats(): QueueStats = store.queueStats()

    private fun startWorker() {
        if (!enabled || paused) return
        if (!running.compareAndSet(false, true)) return
        worker = thread(name = "reelisle-ai", isDaemon = true) {
            try {
                while (enabled && !paused) {
                    val job = store.nextJob() ?: break
                    process(job)
                    notifyChanged()
                }
            } finally {
                running.set(false)
                currentLabel = null
                notifyChanged()
                // A job may have been queued while we were finishing.
                if (enabled && !paused && store.queueStats().queued > 0) startWorker()
            }
        }
    }

    private fun process(job: AiJob) {
        val asset = repo.asset(job.assetId)
        if (asset == null || asset.status != "active") {
            store.finishJob(job, 0, 0, null)
            return
        }
        currentLabel = "AI 索引 ${kindLabel(job.kind)} · ${asset.fileName}"
        try {
            when (job.kind) {
                "clip" -> processClip(asset)
                "face" -> processFace(asset)
                "ocr" -> processOcr(asset)
                else -> Unit
            }
            store.finishJob(job, asset.mtimeMs, asset.sizeBytes, null)
        } catch (e: Exception) {
            store.finishJob(job, asset.mtimeMs, asset.sizeBytes, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun kindLabel(kind: String): String = when (kind) {
        "clip" -> "分类"
        "face" -> "人脸"
        "ocr" -> "OCR"
        else -> kind
    }

    /** Decodable image for an asset: the file itself, or a video cover frame. */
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

    private fun clip(): ClipEngine? = synchronized(engineLock) {
        if (!models.isInstalled(ModelCatalog.clip)) return null
        clipEngine ?: ClipEngine(
            models.filePath(ModelCatalog.clip.files[0]),
            models.filePath(ModelCatalog.clip.files[1]),
        ).also { clipEngine = it }
    }

    private fun face(): FaceEngine? = synchronized(engineLock) {
        if (!models.isInstalled(ModelCatalog.face)) return null
        faceEngine ?: FaceEngine(
            models.filePath(ModelCatalog.face.files[0]),
            models.filePath(ModelCatalog.face.files[1]),
        ).also { faceEngine = it }
    }

    private fun ocr(): OcrEngine? = synchronized(engineLock) {
        if (!models.isInstalled(ModelCatalog.ocr)) return null
        ocrEngine ?: OcrEngine(
            models.filePath(ModelCatalog.ocr.files[0]),
            models.filePath(ModelCatalog.ocr.files[1]),
            models.filePath(ModelCatalog.ocr.files[2]),
        ).also { ocrEngine = it }
    }

    /** Release engines (after model deletion / AI wipe). */
    fun releaseEngines() = synchronized(engineLock) {
        clipEngine?.close(); clipEngine = null
        faceEngine?.close(); faceEngine = null
        ocrEngine?.close(); ocrEngine = null
    }

    private fun processClip(asset: Asset) {
        val engine = clip() ?: return
        val image = loadImage(asset) ?: throw IllegalStateException("无法解码图片")
        val embedding = engine.imageEmbedding(image)
        store.saveEmbedding(asset.id, embedding, engine.modelLabel)
        val scored = engine.classify(embedding)
        // Keep the top-3 suggestions above a minimal relative confidence.
        val now = System.currentTimeMillis()
        val suggestions = scored.take(3)
            .filter { it.second >= 0.08 }
            .map { (label, confidence, similarity) ->
                Suggestion(asset.id, label, confidence, similarity, "pending", engine.modelLabel, now)
            }
        store.saveSuggestions(asset.id, suggestions)
    }

    private fun processFace(asset: Asset) {
        val engine = face() ?: return
        val image = loadImage(asset) ?: throw IllegalStateException("无法解码图片")
        val detected = engine.detect(image)
        if (detected.isEmpty()) {
            store.replaceFaces(asset.id, emptyList(), emptyList())
            return
        }
        val centroids = store.personCentroids().toMutableMap()
        val records = ArrayList<FaceRecord>()
        val embeddings = ArrayList<FloatArray?>()
        for (det in detected) {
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
        store.replaceFaces(asset.id, records, embeddings)
    }

    private fun processOcr(asset: Asset) {
        if (asset.mediaType == "video") return // cover-frame OCR would mislead
        val engine = ocr() ?: return
        val image = loadImage(asset) ?: throw IllegalStateException("无法解码图片")
        val lines = engine.recognize(image)
        val text = SensitiveMask.mask(lines.joinToString("\n") { it.text })
        val confidence = if (lines.isEmpty()) 0.0 else lines.map { it.confidence }.average()
        store.saveOcr(asset.id, text, confidence, engine.modelLabel)
    }

    // ------------------------------------------------------------ queries

    /**
     * Semantic search: CLIP text embedding vs stored image embeddings.
     * Returns assetId -> cosine, best first. Empty when the CLIP model or
     * embeddings are unavailable — never faked with filename matching.
     */
    fun semanticSearch(query: String, limit: Int = 200): List<Pair<Long, Double>> {
        if (!enabled) return emptyList()
        val engine = clip() ?: return emptyList()
        val embeddings = store.allEmbeddings()
        if (embeddings.isEmpty()) return emptyList()
        val queryVec = engine.textEmbedding(query)
        return embeddings
            .map { (assetId, vec) -> assetId to AiStore.cosine(queryVec, vec) }
            .filter { it.second >= 0.28 }
            .sortedByDescending { it.second }
            .take(limit)
    }

    fun ocrSearch(query: String): List<Long> =
        if (enabled) store.searchOcr(query) else emptyList()

    /** One-click off: stop, wipe the AI index and delete every model file. */
    fun wipeAll() {
        enabled = false
        releaseEngines()
        store.clearAll()
        models.deleteAll()
        notifyChanged()
    }

    private fun notifyChanged() {
        try {
            onStateChanged?.invoke()
        } catch (ignored: Exception) {
        }
    }

    override fun close() {
        enabled = false
        releaseEngines()
        store.close()
    }
}
