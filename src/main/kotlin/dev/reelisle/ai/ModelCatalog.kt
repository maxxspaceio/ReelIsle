package dev.reelisle.ai

/**
 * Local AI model packs. Models are NOT bundled in the repository or the
 * installer; the user downloads them from Settings into the data directory
 * (`<dataDir>/ai-models/`), and can delete them at any time. Inference is
 * fully local (ONNX Runtime CPU) — no image ever leaves the machine.
 *
 * Every file is pinned by size + SHA-256 and lists several sources with a
 * mirror first: direct HuggingFace access is unreliable from some networks,
 * so the downloader rotates sources and resumes with HTTP Range requests.
 */
data class ModelFile(
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
    /** Download URLs in preference order (mirror first). */
    val urls: List<String>,
)

data class ModelPack(
    val id: String, // clip | face | ocr
    val title: String,
    val purpose: String,
    val modelName: String,
    val license: String,
    val sourcePage: String,
    val files: List<ModelFile>,
) {
    val totalBytes: Long get() = files.sumOf { it.sizeBytes }
}

object ModelCatalog {
    private fun hf(repo: String, path: String): List<String> = listOf(
        "https://hf-mirror.com/$repo/resolve/main/$path",
        "https://huggingface.co/$repo/resolve/main/$path",
    )

    val clip = ModelPack(
        id = "clip",
        title = "自动分类与语义搜索",
        purpose = "中文 CLIP 零样本分类建议（风景/人物/食物…）与中文语义搜索",
        modelName = "Chinese-CLIP ViT-B/16（OFA-Sys，Xenova ONNX int8 量化融合图）",
        license = "Apache-2.0",
        sourcePage = "https://huggingface.co/Xenova/chinese-clip-vit-base-patch16",
        files = listOf(
            ModelFile(
                "cnclip_quantized.onnx", 190_842_404L,
                "a2c2849329eafb24100acec5a9421a39f8cb445296444c5c98855b69e5e7a751",
                hf("Xenova/chinese-clip-vit-base-patch16", "onnx/model_quantized.onnx"),
            ),
            ModelFile(
                "cnclip_vocab.txt", 109_540L,
                "45bbac6b341c319adc98a532532882e91a9cefc0329aa57bac9ae761c27b291c",
                hf("Xenova/chinese-clip-vit-base-patch16", "vocab.txt"),
            ),
        ),
    )

    val face = ModelPack(
        id = "face",
        title = "人脸聚类",
        purpose = "本地人脸检测（YuNet）+ 特征聚类（SFace），按人物分组",
        modelName = "YuNet face_detection_yunet_2023mar + SFace face_recognition_sface_2021dec（OpenCV Zoo）",
        license = "YuNet MIT · SFace Apache-2.0",
        sourcePage = "https://github.com/opencv/opencv_zoo",
        files = listOf(
            ModelFile(
                "yunet.onnx", 232_589L,
                "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4",
                listOf(
                    "https://hf-mirror.com/opencv/face_detection_yunet/resolve/main/face_detection_yunet_2023mar.onnx",
                    "https://github.com/opencv/opencv_zoo/raw/main/models/face_detection_yunet/face_detection_yunet_2023mar.onnx",
                    "https://huggingface.co/opencv/face_detection_yunet/resolve/main/face_detection_yunet_2023mar.onnx",
                ),
            ),
            ModelFile(
                "sface.onnx", 38_696_353L,
                "0ba9fbfa01b5270c96627c4ef784da859931e02f04419c829e83484087c34e79",
                listOf(
                    "https://hf-mirror.com/opencv/face_recognition_sface/resolve/main/face_recognition_sface_2021dec.onnx",
                    "https://github.com/opencv/opencv_zoo/raw/main/models/face_recognition_sface/face_recognition_sface_2021dec.onnx",
                    "https://huggingface.co/opencv/face_recognition_sface/resolve/main/face_recognition_sface_2021dec.onnx",
                ),
            ),
        ),
    )

    val ocr = ModelPack(
        id = "ocr",
        title = "OCR 文字识别",
        purpose = "识别图片中的中英文文字并建索引，可按文字搜索（长卡号/证件号自动遮蔽）",
        modelName = "PP-OCRv4 中文检测+识别（PaddleOCR，ONNX 转换）",
        license = "Apache-2.0",
        sourcePage = "https://huggingface.co/webnn/PP-OCRv4-ONNX",
        files = listOf(
            ModelFile(
                "ocr_det.onnx", 4_745_517L,
                "30a86f5731181461d08021402766601e4302a9b9b9666be8aff402696339cdff",
                hf("webnn/PP-OCRv4-ONNX", "ch_PP-OCRv4_det.onnx"),
            ),
            ModelFile(
                "ocr_rec.onnx", 10_822_323L,
                "06b3e6af6c59a1ba5d53790ed8c2e4b2de389870b6cf5a97f349f3412cb269c0",
                hf("webnn/PP-OCRv4-ONNX", "ch_PP-OCRv4_rec.onnx"),
            ),
            ModelFile(
                "ocr_keys.txt", 26_249L,
                "28b2362ad4ab2dc38769aa72feb535e3a9ddb3fd2a7585a05920e6393b1dc7f7",
                hf("webnn/PP-OCRv4-ONNX", "ch_PP-OCR_keys_v1.txt"),
            ),
        ),
    )

    val packs: List<ModelPack> = listOf(clip, face, ocr)

    fun pack(id: String): ModelPack = packs.first { it.id == id }
}

/**
 * Chinese zero-shot categories: display label -> CLIP prompt sentences.
 *
 * Two descriptive sentences per category, text vectors averaged and
 * renormalized (see [averageNormalizedEmbeddings]); descriptive prompts
 * separate better than a single short phrase for this model (measured in
 * PicNest, same Chinese-CLIP pack). Label names and order are unchanged
 * so existing category counts and accepted tags keep their meaning.
 */
object AiCategories {
    val prompts: List<Pair<String, List<String>>> = listOf(
        "风景" to listOf("美丽的自然风景照片", "山水风光景色"),
        "人物" to listOf("一个人的肖像照片", "人物特写照片"),
        "食物" to listOf("美味的食物和饮品", "一桌丰盛的菜肴"),
        "建筑" to listOf("建筑物和楼房", "城市建筑外观"),
        "动物" to listOf("一只可爱的动物", "猫狗等宠物动物"),
        "文档" to listOf("一份纸质文档", "文件和票据特写"),
        "截图" to listOf("手机或电脑屏幕截图", "应用界面截图"),
        "交通" to listOf("汽车和交通工具", "一辆汽车"),
        "植物" to listOf("绿色的植物和花朵", "树木花草"),
        "夜景" to listOf("夜晚的城市夜景", "夜空和灯光"),
    )
    val labels: List<String> get() = prompts.map { it.first }
}
