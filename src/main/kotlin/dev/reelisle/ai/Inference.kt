package dev.reelisle.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Shared ONNX Runtime environment; sessions are created per model pack. */
internal object Ort {
    val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    fun session(modelPath: Path): OrtSession {
        val options = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            // Keep the desktop responsive: cap intra-op threads.
            setIntraOpNumThreads(max(1, min(4, Runtime.getRuntime().availableProcessors() / 2)))
        }
        return env.createSession(modelPath.toString(), options)
    }

    fun floatTensor(data: FloatArray, shape: LongArray): OnnxTensor =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)

    fun longTensor(data: LongArray, shape: LongArray): OnnxTensor =
        OnnxTensor.createTensor(env, LongBuffer.wrap(data), shape)

    /** Run and copy out one named float output as [rows][cols]. */
    fun runFloat(
        session: OrtSession,
        inputs: Map<String, OnnxTensor>,
        outputName: String,
    ): Array<FloatArray> {
        session.run(inputs).use { result ->
            val tensor = result.get(outputName)
                .orElseThrow { IllegalStateException("模型缺少输出 $outputName") } as OnnxTensor
            @Suppress("UNCHECKED_CAST")
            return tensor.value as Array<FloatArray>
        }
    }
}

/** Image loading / tensor conversion shared by the engines. */
internal object ImageTensor {
    /**
     * Load and apply EXIF orientation (JPEG APP1 / TIFF IFD0 tag 0x0112),
     * so portrait phone photos are upright for CLIP/face/OCR instead of
     * sideways. Files without EXIF (PNG, generated thumbnails) pass through.
     */
    fun load(file: File): BufferedImage? {
        val image = try {
            ImageIO.read(file)
        } catch (e: Exception) {
            null
        } ?: return null
        val orientation = try {
            ExifOrientation.read(file)
        } catch (e: Exception) {
            1
        }
        return if (orientation in 2..8) ExifOrientation.apply(image, orientation) else image
    }

    fun resize(image: BufferedImage, width: Int, height: Int): BufferedImage {
        if (image.width == width && image.height == height) return toRgb(image)
        val out = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g: Graphics2D = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.drawImage(image, 0, 0, width, height, null)
        g.dispose()
        return out
    }

    fun toRgb(image: BufferedImage): BufferedImage {
        if (image.type == BufferedImage.TYPE_INT_RGB) return image
        val out = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.drawImage(image, 0, 0, null)
        g.dispose()
        return out
    }

    /** Center-crop square then resize (CLIP preprocessing). */
    fun centerCropResize(image: BufferedImage, size: Int): BufferedImage {
        val side = min(image.width, image.height)
        val x = (image.width - side) / 2
        val y = (image.height - side) / 2
        val cropped = image.getSubimage(x, y, side, side)
        return resize(cropped, size, size)
    }

    /**
     * NCHW float tensor data. [bgr] swaps channel order (OpenCV models),
     * [mean]/[std] are per-channel in output channel order, applied to
     * pixels scaled to 0..1 unless [raw255] (YuNet/SFace take raw 0..255).
     */
    fun nchw(
        image: BufferedImage,
        bgr: Boolean = false,
        mean: FloatArray? = null,
        std: FloatArray? = null,
        raw255: Boolean = false,
    ): FloatArray {
        val w = image.width
        val h = image.height
        val pixels = IntArray(w * h)
        image.getRGB(0, 0, w, h, pixels, 0, w)
        val out = FloatArray(3 * w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            var r = (p shr 16) and 0xFF
            var g = (p shr 8) and 0xFF
            var b = p and 0xFF
            if (bgr) {
                val t = r; r = b; b = t
            }
            val channels = intArrayOf(r, g, b)
            for (c in 0..2) {
                var v = if (raw255) channels[c].toFloat() else channels[c] / 255f
                if (mean != null && std != null) v = (v - mean[c]) / std[c]
                out[c * w * h + i] = v
            }
        }
        return out
    }
}

/**
 * BERT WordPiece tokenizer for Chinese-CLIP (vocab.txt, 21128 tokens).
 * Basic tokenization: lowercase, split on whitespace/punctuation, CJK
 * characters become single tokens; then greedy longest-match WordPiece.
 */
class BertTokenizer(vocabFile: Path) {
    private val vocab: Map<String, Int> = run {
        val map = HashMap<String, Int>()
        vocabFile.toFile().readLines(Charsets.UTF_8).forEachIndexed { index, line ->
            map[line.trimEnd('\n', '\r')] = index
        }
        map
    }
    private val unkId = vocab["[UNK]"] ?: 100
    private val clsId = vocab["[CLS]"] ?: 101
    private val sepId = vocab["[SEP]"] ?: 102

    fun encode(text: String, maxLength: Int = 52): LongArray {
        val ids = ArrayList<Long>()
        ids.add(clsId.toLong())
        for (token in basicTokenize(text)) {
            ids.addAll(wordPiece(token).map { it.toLong() })
            if (ids.size >= maxLength - 1) break
        }
        ids.add(sepId.toLong())
        return ids.take(maxLength).toLongArray()
    }

    private fun basicTokenize(text: String): List<String> {
        val out = ArrayList<String>()
        val current = StringBuilder()
        fun flush() {
            if (current.isNotEmpty()) {
                out.add(current.toString())
                current.setLength(0)
            }
        }
        for (ch in text.lowercase()) {
            when {
                ch.isWhitespace() -> flush()
                isCjk(ch) -> {
                    flush()
                    out.add(ch.toString())
                }
                ch.isLetterOrDigit() -> current.append(ch)
                else -> {
                    flush()
                    out.add(ch.toString())
                }
            }
        }
        flush()
        return out
    }

    private fun wordPiece(token: String): List<Int> {
        if (token.length > 100) return listOf(unkId)
        val ids = ArrayList<Int>()
        var start = 0
        while (start < token.length) {
            var end = token.length
            var found: Int? = null
            while (start < end) {
                val sub = (if (start > 0) "##" else "") + token.substring(start, end)
                val id = vocab[sub]
                if (id != null) {
                    found = id
                    break
                }
                end--
            }
            if (found == null) return listOf(unkId)
            ids.add(found)
            start = end
        }
        return ids
    }

    private fun isCjk(ch: Char): Boolean {
        val code = ch.code
        return code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF ||
            code in 0x3040..0x30FF || code in 0xAC00..0xD7AF
    }
}

/**
 * Chinese-CLIP (ViT-B/16, int8 ONNX fused graph). The exported graph takes
 * both towers at once, so image-only / text-only calls feed a dummy row to
 * the other tower and read `image_embeds` / `text_embeds` (512-d).
 */
class ClipEngine(modelPath: Path, vocabPath: Path) : AutoCloseable {
    private val session = Ort.session(modelPath)
    private val tokenizer = BertTokenizer(vocabPath)
    private var categoryEmbeddings: List<FloatArray>? = null

    val modelLabel = "Chinese-CLIP ViT-B/16 int8"

    fun imageEmbedding(image: BufferedImage): FloatArray {
        val resized = ImageTensor.centerCropResize(image, 224)
        val pixels = ImageTensor.nchw(
            resized,
            mean = floatArrayOf(0.48145466f, 0.4578275f, 0.40821073f),
            std = floatArrayOf(0.26862954f, 0.26130258f, 0.27577711f),
        )
        val dummyIds = tokenizer.encode("")
        val inputs = mapOf(
            "input_ids" to Ort.longTensor(dummyIds, longArrayOf(1, dummyIds.size.toLong())),
            "attention_mask" to Ort.longTensor(
                LongArray(dummyIds.size) { 1L }, longArrayOf(1, dummyIds.size.toLong()),
            ),
            "pixel_values" to Ort.floatTensor(pixels, longArrayOf(1, 3, 224, 224)),
        )
        try {
            val embeds = Ort.runFloat(session, inputs, "image_embeds")
            return AiStore.normalize(embeds[0].copyOf())
        } finally {
            inputs.values.forEach { it.close() }
        }
    }

    fun textEmbedding(text: String): FloatArray = textEmbeddings(listOf(text))[0]

    fun textEmbeddings(texts: List<String>): List<FloatArray> {
        val rows = texts.map { tokenizer.encode(it) }
        val length = rows.maxOf { it.size }
        val ids = LongArray(rows.size * length)
        val mask = LongArray(rows.size * length)
        rows.forEachIndexed { r, row ->
            row.copyInto(ids, r * length)
            for (i in row.indices) mask[r * length + i] = 1L
        }
        val dummyPixels = FloatArray(3 * 224 * 224)
        val inputs = mapOf(
            "input_ids" to Ort.longTensor(ids, longArrayOf(rows.size.toLong(), length.toLong())),
            "attention_mask" to Ort.longTensor(mask, longArrayOf(rows.size.toLong(), length.toLong())),
            "pixel_values" to Ort.floatTensor(dummyPixels, longArrayOf(1, 3, 224, 224)),
        )
        try {
            val embeds = Ort.runFloat(session, inputs, "text_embeds")
            return embeds.map { AiStore.normalize(it.copyOf()) }
        } finally {
            inputs.values.forEach { it.close() }
        }
    }

    /**
     * Zero-shot category scores for an image embedding: list of
     * (label, confidence, similarity) sorted by confidence. Confidence is a
     * temperature softmax over category similarities — a relative score
     * among the offered categories, not an absolute probability.
     */
    fun classify(imageEmbedding: FloatArray): List<Triple<String, Double, Double>> {
        // Each category has several prompt sentences: encode them all in
        // one batch, then average + renormalize per category.
        val catEmbs = categoryEmbeddings ?: run {
            val flat = textEmbeddings(AiCategories.prompts.flatMap { it.second })
            var offset = 0
            AiCategories.prompts.map { (_, sentences) ->
                averageNormalizedEmbeddings(flat.subList(offset, offset + sentences.size))
                    .also { offset += sentences.size }
            }
        }.also { categoryEmbeddings = it }
        val sims = catEmbs.map { AiStore.cosine(imageEmbedding, it) }
        val temperature = 30.0
        val maxSim = sims.max()
        val exps = sims.map { exp((it - maxSim) * temperature) }
        val sum = exps.sum()
        return AiCategories.labels.indices
            .map { i -> Triple(AiCategories.labels[i], exps[i] / sum, sims[i]) }
            .sortedByDescending { it.second }
    }

    override fun close() {
        try { session.close() } catch (ignored: Exception) {}
    }
}

/** One detected face in original-image pixel coordinates. */
data class DetectedFace(
    val x: Float, val y: Float, val w: Float, val h: Float,
    val score: Double,
    val landmarks: FloatArray, // 5 points x,y
)

/**
 * YuNet detection (640x640 letterbox, BGR raw pixels) + SFace embedding
 * (112x112 similarity-aligned crop, BGR raw). Cosine >= 0.363 is the
 * OpenCV Zoo same-person threshold for SFace.
 */
class FaceEngine(yunetPath: Path, sfacePath: Path) : AutoCloseable {
    private val detector = Ort.session(yunetPath)
    private val recognizer = Ort.session(sfacePath)

    val modelLabel = "YuNet + SFace (OpenCV Zoo)"

    fun detect(image: BufferedImage, scoreThreshold: Double = 0.6): List<DetectedFace> {
        val scale = min(640f / image.width, 640f / image.height)
        val newW = max(1, (image.width * scale).roundToInt())
        val newH = max(1, (image.height * scale).roundToInt())
        val canvas = BufferedImage(640, 640, BufferedImage.TYPE_INT_RGB)
        val g = canvas.createGraphics()
        g.drawImage(ImageTensor.resize(image, newW, newH), 0, 0, null)
        g.dispose()
        val input = Ort.floatTensor(
            ImageTensor.nchw(canvas, bgr = true, raw255 = true), longArrayOf(1, 3, 640, 640),
        )
        val outputs = HashMap<String, Array<FloatArray>>()
        try {
            detector.run(mapOf("input" to input)).use { result ->
                for (name in listOf("cls", "obj", "bbox", "kps")) {
                    for (stride in listOf(8, 16, 32)) {
                        val key = "${name}_$stride"
                        val tensor = result.get(key).orElse(null) as? OnnxTensor ?: continue
                        @Suppress("UNCHECKED_CAST")
                        val value = tensor.value as Array<Array<FloatArray>>
                        outputs[key] = value[0]
                    }
                }
            }
        } finally {
            input.close()
        }
        val candidates = ArrayList<DetectedFace>()
        for (stride in listOf(8, 16, 32)) {
            val cls = outputs["cls_$stride"] ?: continue
            val obj = outputs["obj_$stride"] ?: continue
            val bbox = outputs["bbox_$stride"] ?: continue
            val kps = outputs["kps_$stride"] ?: continue
            val cols = 640 / stride
            for (i in cls.indices) {
                val score = sqrt(
                    cls[i][0].coerceIn(0f, 1f).toDouble() * obj[i][0].coerceIn(0f, 1f).toDouble(),
                )
                if (score < scoreThreshold) continue
                val row = i / cols
                val col = i % cols
                val cx = (col + bbox[i][0]) * stride
                val cy = (row + bbox[i][1]) * stride
                val w = exp(bbox[i][2].toDouble()).toFloat() * stride
                val h = exp(bbox[i][3].toDouble()).toFloat() * stride
                val landmarks = FloatArray(10)
                for (j in 0 until 5) {
                    landmarks[j * 2] = (col + kps[i][j * 2]) * stride / scale
                    landmarks[j * 2 + 1] = (row + kps[i][j * 2 + 1]) * stride / scale
                }
                candidates.add(
                    DetectedFace(
                        x = (cx - w / 2) / scale, y = (cy - h / 2) / scale,
                        w = w / scale, h = h / scale,
                        score = score, landmarks = landmarks,
                    ),
                )
            }
        }
        // Non-maximum suppression by IoU.
        val kept = ArrayList<DetectedFace>()
        for (cand in candidates.sortedByDescending { it.score }) {
            val suppressed = kept.any { other ->
                AiStore.iou(
                    floatArrayOf(cand.x, cand.y, cand.w, cand.h),
                    floatArrayOf(other.x, other.y, other.w, other.h),
                ) > 0.3f
            }
            if (!suppressed) kept.add(cand)
        }
        return kept
    }

    /** 128-d normalized identity embedding for a detected face. */
    fun embedding(image: BufferedImage, face: DetectedFace): FloatArray {
        val aligned = alignFace(image, face.landmarks)
        val input = Ort.floatTensor(
            ImageTensor.nchw(aligned, bgr = true, raw255 = true), longArrayOf(1, 3, 112, 112),
        )
        try {
            val out = Ort.runFloat(recognizer, mapOf("data" to input), "fc1")
            return AiStore.normalize(out[0].copyOf())
        } finally {
            input.close()
        }
    }

    /** Similarity-transform warp to the standard 112x112 five-point template. */
    private fun alignFace(image: BufferedImage, landmarks: FloatArray): BufferedImage {
        val template = floatArrayOf(
            38.2946f, 51.6963f, 73.5318f, 51.5014f, 56.0252f, 71.7366f,
            41.5493f, 92.3655f, 70.7299f, 92.2041f,
        )
        // Umeyama similarity transform (scale + rotation + translation),
        // solved in closed form for 2D.
        var msx = 0.0; var msy = 0.0; var mdx = 0.0; var mdy = 0.0
        for (i in 0 until 5) {
            msx += landmarks[i * 2]; msy += landmarks[i * 2 + 1]
            mdx += template[i * 2]; mdy += template[i * 2 + 1]
        }
        msx /= 5; msy /= 5; mdx /= 5; mdy /= 5
        var sxx = 0.0; var sxy = 0.0; var varSrc = 0.0
        for (i in 0 until 5) {
            val xs = landmarks[i * 2] - msx
            val ys = landmarks[i * 2 + 1] - msy
            val xd = template[i * 2] - mdx
            val yd = template[i * 2 + 1] - mdy
            sxx += xd * xs + yd * ys
            sxy += xd * ys - yd * xs
            varSrc += xs * xs + ys * ys
        }
        if (varSrc < 1e-9) {
            // Degenerate landmarks: fall back to a plain crop.
            val x = max(0, landmarks[0].toInt() - 40)
            val y = max(0, landmarks[1].toInt() - 40)
            val w = min(112, image.width - x)
            val h = min(112, image.height - y)
            return ImageTensor.resize(image.getSubimage(x, y, max(1, w), max(1, h)), 112, 112)
        }
        // A = [[a,-b],[b,a]] mapping source -> template.
        val a = sxx / varSrc
        val b = -sxy / varSrc
        val tx = mdx - (a * msx - b * msy)
        val ty = mdy - (b * msx + a * msy)
        // Invert for output->source sampling.
        val det = a * a + b * b
        val ia = a / det
        val ib = b / det
        val src = ImageTensor.toRgb(image)
        val out = BufferedImage(112, 112, BufferedImage.TYPE_INT_RGB)
        for (oy in 0 until 112) {
            for (ox in 0 until 112) {
                val dx = ox - tx
                val dy = oy - ty
                val sx = ia * dx + ib * dy
                val sy = -ib * dx + ia * dy
                out.setRGB(ox, oy, bilinear(src, sx, sy))
            }
        }
        return out
    }

    private fun bilinear(image: BufferedImage, x: Double, y: Double): Int {
        val x0 = kotlin.math.floor(x).toInt()
        val y0 = kotlin.math.floor(y).toInt()
        val fx = x - x0
        val fy = y - y0
        fun pixel(px: Int, py: Int): Int =
            if (px in 0 until image.width && py in 0 until image.height) image.getRGB(px, py) else 0
        val p00 = pixel(x0, y0); val p10 = pixel(x0 + 1, y0)
        val p01 = pixel(x0, y0 + 1); val p11 = pixel(x0 + 1, y0 + 1)
        var rgb = 0
        for (shift in intArrayOf(16, 8, 0)) {
            val c00 = (p00 shr shift) and 0xFF
            val c10 = (p10 shr shift) and 0xFF
            val c01 = (p01 shr shift) and 0xFF
            val c11 = (p11 shr shift) and 0xFF
            val top = c00 + (c10 - c00) * fx
            val bottom = c01 + (c11 - c01) * fx
            val value = (top + (bottom - top) * fy).roundToInt().coerceIn(0, 255)
            rgb = rgb or (value shl shift)
        }
        return rgb
    }

    override fun close() {
        try { detector.close() } catch (ignored: Exception) {}
        try { recognizer.close() } catch (ignored: Exception) {}
    }

    companion object {
        /** OpenCV Zoo SFace same-person cosine threshold. */
        const val SAME_PERSON_THRESHOLD = 0.363
    }
}

/**
 * PP-OCRv4 (Chinese) detection + recognition.
 * Detection: DB probability map -> threshold -> connected components ->
 * same-line box merging -> expanded crops. Recognition: height-48 crops,
 * CTC greedy decode over the 6623-char dictionary (+blank+space).
 * Axis-aligned boxes: good for documents/screenshots; strongly rotated
 * text may be missed (documented limitation).
 */
class OcrEngine(detPath: Path, recPath: Path, keysPath: Path) : AutoCloseable {
    private val detector = Ort.session(detPath)
    private val recognizer = Ort.session(recPath)
    private val keys: List<String> = keysPath.toFile().readLines(Charsets.UTF_8)

    val modelLabel = "PP-OCRv4 中文"

    data class Line(val text: String, val confidence: Double)

    fun recognize(image: BufferedImage): List<Line> {
        val boxes = detectBoxes(image)
        return boxes.mapNotNull { box ->
            val crop = cropBox(image, box) ?: return@mapNotNull null
            decodeLine(crop)
        }.filter { it.text.isNotBlank() }
    }

    private data class Box(val x1: Int, val y1: Int, val x2: Int, val y2: Int)

    private fun detectBoxes(image: BufferedImage): List<Box> {
        val scale = min(1.0, 960.0 / max(image.width, image.height))
        val newW = max(32, (image.width * scale / 32).roundToInt() * 32)
        val newH = max(32, (image.height * scale / 32).roundToInt() * 32)
        val resized = ImageTensor.resize(image, newW, newH)
        val input = Ort.floatTensor(
            ImageTensor.nchw(
                resized,
                mean = floatArrayOf(0.485f, 0.456f, 0.406f),
                std = floatArrayOf(0.229f, 0.224f, 0.225f),
            ),
            longArrayOf(1, 3, newH.toLong(), newW.toLong()),
        )
        val prob: Array<FloatArray>
        try {
            detector.run(mapOf("x" to input)).use { result ->
                val tensor = result.get(0) as OnnxTensor
                @Suppress("UNCHECKED_CAST")
                val value = tensor.value as Array<Array<Array<FloatArray>>>
                prob = value[0][0]
            }
        } finally {
            input.close()
        }
        // Connected components over the thresholded probability map.
        val visited = Array(newH) { BooleanArray(newW) }
        val boxes = ArrayList<Box>()
        val queue = ArrayDeque<Int>()
        for (y in 0 until newH) {
            for (x in 0 until newW) {
                if (visited[y][x] || prob[y][x] <= 0.3f) continue
                var minX = x; var maxX = x; var minY = y; var maxY = y; var count = 0
                queue.clear()
                queue.add(y * newW + x)
                visited[y][x] = true
                while (queue.isNotEmpty()) {
                    val idx = queue.removeFirst()
                    val cy = idx / newW
                    val cx = idx % newW
                    count++
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy
                    val neighbors = intArrayOf(idx - newW, idx + newW, idx - 1, idx + 1)
                    for ((ni, nIdx) in neighbors.withIndex()) {
                        val ny = when (ni) { 0 -> cy - 1; 1 -> cy + 1; else -> cy }
                        val nx = when (ni) { 2 -> cx - 1; 3 -> cx + 1; else -> cx }
                        if (ny in 0 until newH && nx in 0 until newW &&
                            !visited[ny][nx] && prob[ny][nx] > 0.3f
                        ) {
                            visited[ny][nx] = true
                            queue.add(nIdx)
                        }
                    }
                }
                if (count >= 20 && maxX > minX && maxY > minY) {
                    boxes.add(Box(minX, minY, maxX, maxY))
                }
            }
        }
        // Merge fragments on the same text line.
        val merged = ArrayList<Box>()
        for (box in boxes.sortedWith(compareBy({ it.y1 }, { it.x1 }))) {
            val target = merged.firstOrNull { m ->
                val overlap = min(m.y2, box.y2) - max(m.y1, box.y1)
                overlap > 0.5 * min(m.y2 - m.y1, box.y2 - box.y1) && box.x1 - m.x2 < 40
            }
            if (target == null) {
                merged.add(box)
            } else {
                val idx = merged.indexOf(target)
                merged[idx] = Box(
                    min(target.x1, box.x1), min(target.y1, box.y1),
                    max(target.x2, box.x2), max(target.y2, box.y2),
                )
            }
        }
        // Map back to original coordinates with DB-style box expansion.
        return merged.sortedBy { it.y1 }.map { box ->
            val bh = (box.y2 - box.y1).toDouble()
            val padX = bh * 0.6
            val padY = bh * 0.35
            Box(
                x1 = max(0, ((box.x1 - padX) / newW * image.width).toInt()),
                y1 = max(0, ((box.y1 - padY) / newH * image.height).toInt()),
                x2 = min(image.width, ((box.x2 + padX) / newW * image.width).toInt()),
                y2 = min(image.height, ((box.y2 + padY) / newH * image.height).toInt()),
            )
        }.filter { it.x2 > it.x1 && it.y2 > it.y1 }
    }

    private fun cropBox(image: BufferedImage, box: Box): BufferedImage? {
        val w = box.x2 - box.x1
        val h = box.y2 - box.y1
        if (w < 4 || h < 4) return null
        return image.getSubimage(box.x1, box.y1, w, h)
    }

    private fun decodeLine(crop: BufferedImage): Line? {
        val targetW = max(16, (48.0 * crop.width / max(1, crop.height)).roundToInt())
            .coerceAtMost(1600)
        val resized = ImageTensor.resize(crop, targetW, 48)
        val input = Ort.floatTensor(
            ImageTensor.nchw(
                resized,
                mean = floatArrayOf(0.5f, 0.5f, 0.5f),
                std = floatArrayOf(0.5f, 0.5f, 0.5f),
            ),
            longArrayOf(1, 3, 48, targetW.toLong()),
        )
        val output: Array<FloatArray>
        try {
            recognizer.run(mapOf("x" to input)).use { result ->
                val tensor = result.get(0) as OnnxTensor
                @Suppress("UNCHECKED_CAST")
                val value = tensor.value as Array<Array<FloatArray>>
                output = value[0]
            }
        } finally {
            input.close()
        }
        val text = StringBuilder()
        var prev = -1
        var confSum = 0.0
        var confCount = 0
        for (step in output) {
            var best = 0
            var bestValue = step[0]
            for (i in 1 until step.size) {
                if (step[i] > bestValue) {
                    bestValue = step[i]
                    best = i
                }
            }
            if (best != prev && best != 0) {
                text.append(
                    when {
                        best - 1 < keys.size -> keys[best - 1]
                        else -> " "
                    },
                )
                confSum += bestValue
                confCount++
            }
            prev = best
        }
        val trimmed = text.toString().trim()
        if (trimmed.isEmpty()) return null
        return Line(trimmed, if (confCount > 0) confSum / confCount else 0.0)
    }

    override fun close() {
        try { detector.close() } catch (ignored: Exception) {}
        try { recognizer.close() } catch (ignored: Exception) {}
    }
}

/**
 * Mask long digit sequences (bank card / ID numbers) before OCR text is
 * stored or shown. Sequences of 12+ digits keep only the last 4 digits;
 * CN mobile numbers (continuous or grouped) keep first 3 + last 4.
 *
 * OCR of Chinese documents routinely emits full-width digits (０-９),
 * full-width spaces, tabs, line breaks inside a number, dot separators
 * (6222.0212.3456.7890) and grouped mobiles (138 0013 8000) — all of
 * these are normalised/treated as part of the run so nothing leaks.
 * Shorter numbers (amounts, dates) stay readable: a run is only masked
 * at 12+ digits, and a date like 2026-12-12 (8 digits) is untouched.
 */
object SensitiveMask {
    // ONE separator character that may appear inside a printed number:
    // space, tab, newline/CR, full-width space, dash (half/full width),
    // slash, dot (half/full width), middle dot, underscore.
    // NOTE: SEP must stay a bare character class with no quantifier of
    // its own — writing SEP as "[...]{1,3}" and then "SEP?" makes the
    // "?" a lazy-quantifier marker, not "optional", so a separator
    // became mandatory between EVERY digit and continuous/grouped
    // card numbers (6222021234567890123, 6222.0212.3456.7890) leaked
    // unmasked. Quantifiers belong at each use site below.
    private const val SEP = """[ \t\r\n\u3000\-－/／.．·_]"""
    private const val DIGIT = "[0-9]"
    // A digit run of 12+ digits: starts and ends with a digit, with
    // 0-3 separator chars between consecutive digits (0 = continuous,
    // 1 = grouped 6222 0212 / 6222.0212 / tab / newline / full-width
    // space, up to 3 = "6222 - 0212" or a CRLF line break). Shorter
    // runs (dates 2026-12-12, amounts 1234.56, 8-digit ids) never
    // reach 12 digits and stay readable.
    private val longDigits = Regex("""$DIGIT(?:${SEP}{0,3}$DIGIT){11,}""")
    // CN mobile: 11 digits starting 1[3-9], continuous or grouped with
    // the same separators in ANY grouping (138 0013 8000, 138-0013-8000,
    // 1380013 8000, full-width digits/spaces after normalisation).
    // Runs after longDigits, so an 11-digit prefix of a 12+ digit
    // card/ID number is already masked and cannot match here.
    private val mobile = Regex("""(?<![0-9])1[3-9](?:${SEP}{0,3}$DIGIT){9}(?![0-9])""")

    /** Full-width digits/punctuation -> half-width, for matching only. */
    internal fun normalizeFullWidth(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            sb.append(
                when (ch) {
                    in '０'..'９' -> '0' + (ch - '０')
                    '．' -> '.'
                    '－' -> '-'
                    '／' -> '/'
                    else -> ch
                },
            )
        }
        return sb.toString()
    }

    fun mask(text: String): String {
        // Match on the normalised text; masked output uses half-width
        // digits, unmasked spans keep the normalised form (full-width
        // digits elsewhere become half-width — acceptable for an index).
        var out = normalizeFullWidth(text)
        out = longDigits.replace(out) { match ->
            val digits = match.value.filter { it.isDigit() }
            if (digits.length >= 12) "**** **** **** " + digits.takeLast(4) else match.value
        }
        out = mobile.replace(out) { match ->
            val digits = match.value.filter { it.isDigit() }
            if (digits.length == 11) digits.take(3) + "****" + digits.takeLast(4) else match.value
        }
        return out
    }
}

/**
 * Minimal EXIF orientation reader/applier (no external dependency):
 * parses JPEG APP1 "Exif\0\0" TIFF header, IFD0 tag 0x0112.
 */
object ExifOrientation {
    fun read(file: File): Int {
        file.inputStream().buffered().use { input ->
            val head = ByteArray(2)
            if (input.read(head) != 2) return 1
            // JPEG SOI
            if (head[0] != 0xFF.toByte() || head[1] != 0xD8.toByte()) return 1
            while (true) {
                var marker = input.read()
                if (marker < 0) return 1
                if (marker != 0xFF) return 1
                marker = input.read()
                if (marker < 0) return 1
                // Standalone markers without length.
                if (marker == 0xD8 || marker in 0xD0..0xD7 || marker == 0x01) continue
                if (marker == 0xDA) return 1 // start of scan: no EXIF found
                val lenBytes = ByteArray(2)
                if (input.read(lenBytes) != 2) return 1
                val length = ((lenBytes[0].toInt() and 0xFF) shl 8) or (lenBytes[1].toInt() and 0xFF)
                if (length < 2) return 1
                val payload = ByteArray(length - 2)
                var read = 0
                while (read < payload.size) {
                    val n = input.read(payload, read, payload.size - read)
                    if (n < 0) return 1
                    read += n
                }
                if (marker == 0xE1 && payload.size > 6 &&
                    payload[0] == 'E'.code.toByte() && payload[1] == 'x'.code.toByte() &&
                    payload[2] == 'i'.code.toByte() && payload[3] == 'f'.code.toByte() &&
                    payload[4] == 0.toByte() && payload[5] == 0.toByte()
                ) {
                    return parseTiff(payload, 6)
                }
            }
        }
    }

    private fun parseTiff(bytes: ByteArray, offset: Int): Int {
        if (offset + 8 > bytes.size) return 1
        val littleEndian = when {
            bytes[offset] == 'I'.code.toByte() && bytes[offset + 1] == 'I'.code.toByte() -> true
            bytes[offset] == 'M'.code.toByte() && bytes[offset + 1] == 'M'.code.toByte() -> false
            else -> return 1
        }
        fun u16(at: Int): Int {
            if (at + 2 > bytes.size) return -1
            val a = bytes[at].toInt() and 0xFF
            val b = bytes[at + 1].toInt() and 0xFF
            return if (littleEndian) a or (b shl 8) else (a shl 8) or b
        }
        fun u32(at: Int): Long {
            if (at + 4 > bytes.size) return -1
            var v = 0L
            for (i in 0 until 4) {
                val byte = bytes[at + i].toLong() and 0xFF
                v = if (littleEndian) v or (byte shl (8 * i)) else (v shl 8) or byte
            }
            return v
        }
        if (u16(offset + 2) != 42) return 1
        val ifd0 = offset + u32(offset + 4).toInt()
        if (ifd0 < offset || ifd0 + 2 > bytes.size) return 1
        val entries = u16(ifd0)
        if (entries < 0 || entries > 512) return 1
        for (i in 0 until entries) {
            val entry = ifd0 + 2 + i * 12
            if (entry + 12 > bytes.size) break
            if (u16(entry) == 0x0112) {
                val value = u16(entry + 8) // SHORT stored inline
                return if (value in 1..8) value else 1
            }
        }
        return 1
    }

    /** Return an upright copy for EXIF orientation 2..8 (1 = unchanged). */
    fun apply(image: BufferedImage, orientation: Int): BufferedImage {
        if (orientation !in 2..8) return image
        val w = image.width
        val h = image.height
        val swap = orientation in 5..8
        val outW = if (swap) h else w
        val outH = if (swap) w else h
        val out = BufferedImage(outW, outH, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        // Affine transform mapping source pixels to upright destination.
        val transform = when (orientation) {
            2 -> java.awt.geom.AffineTransform(-1.0, 0.0, 0.0, 1.0, w.toDouble(), 0.0)
            3 -> java.awt.geom.AffineTransform(-1.0, 0.0, 0.0, -1.0, w.toDouble(), h.toDouble())
            4 -> java.awt.geom.AffineTransform(1.0, 0.0, 0.0, -1.0, 0.0, h.toDouble())
            5 -> java.awt.geom.AffineTransform(0.0, 1.0, 1.0, 0.0, 0.0, 0.0)
            6 -> java.awt.geom.AffineTransform(0.0, 1.0, -1.0, 0.0, h.toDouble(), 0.0)
            7 -> java.awt.geom.AffineTransform(0.0, -1.0, -1.0, 0.0, h.toDouble(), w.toDouble())
            8 -> java.awt.geom.AffineTransform(0.0, -1.0, 1.0, 0.0, 0.0, w.toDouble())
            else -> java.awt.geom.AffineTransform()
        }
        g.transform = transform
        g.drawImage(image, 0, 0, null)
        g.dispose()
        return out
    }
}
