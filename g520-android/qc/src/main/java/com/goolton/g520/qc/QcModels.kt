package com.goolton.g520.qc

/**
 * 一张照片的质量判定，语义与 `photo_qc_D/qc.py` 的 `verdict` 完全一致。
 */
enum class QcVerdict {
    /** 清晰、可用。 */
    KEEP,

    /** 轻度模糊嫌疑：可展示，但排序时优先级低于 [KEEP]。 */
    REVIEW,

    /** 废片：不进入高光候选。 */
    REJECT,
}

/**
 * 判废原因文案，逐字对齐 Python 版，便于和 `qc_results.csv` / `results.json` 直接对比。
 */
object QcReasons {
    const val BLUR = "模糊"
    const val EXPOSURE = "曝光"
    const val OVEREXPOSED = "过曝"
    const val BLOCKED_OR_FLAT = "遮挡/纯色"
    const val LOW_INFO = "低信息量"
    const val NOISE_AS_SHARP = "噪声伪清晰"
    const val MOTION_BLUR = "方向性运动模糊"
    const val MILD_BLUR = "轻度模糊嫌疑"
    const val MODEL_REJECT = "模型判废"
    const val MODEL_BLOCK_BLUR = "模型+分块模糊"
    const val MODEL_MID = "模型中间"
}

/**
 * 17 维经典指标，字段顺序与 `photo_qc_D/qc.py` 的 `METRIC_KEYS` 一致。
 *
 * 所有字段用 Double 保存：Python 侧是 float64 计算，端侧若用 Float 累计会放大
 * 指标偏差，而 D 模型的指标分支对分布很敏感。
 */
data class QcMetricRow(
    val file: String,
    val grad95: Double,
    val lapVar: Double,
    val tenengrad: Double,
    val meanL: Double,
    val stdL: Double,
    val over: Double,
    val under: Double,
    val entropy: Double,
    val edges: Double,
    val texture: Double,
    val colorfulness: Double,
    val noiseRatio: Double,
    val aniso: Double,
    val blockMed: Double,
    val sharpFrac: Double,
    val fine: Double,
    val bpp: Double,
) {
    /** 按 `METRIC_KEYS` 顺序导出的 17 维向量（喂给模型指标分支）。 */
    fun vector(): FloatArray = FloatArray(METRIC_KEYS.size) { get(METRIC_KEYS[it]).toFloat() }

    fun asMap(): Map<String, Double> = linkedMapOf(
        "grad95" to grad95,
        "lap_var" to lapVar,
        "tenengrad" to tenengrad,
        "mean_l" to meanL,
        "std_l" to stdL,
        "over" to over,
        "under" to under,
        "entropy" to entropy,
        "edges" to edges,
        "texture" to texture,
        "colorfulness" to colorfulness,
        "noise_ratio" to noiseRatio,
        "aniso" to aniso,
        "block_med" to blockMed,
        "sharp_frac" to sharpFrac,
        "fine" to fine,
        "bpp" to bpp,
    )

    operator fun get(key: String): Double = when (key) {
        "grad95" -> grad95
        "lap_var" -> lapVar
        "tenengrad" -> tenengrad
        "mean_l" -> meanL
        "std_l" -> stdL
        "over" -> over
        "under" -> under
        "entropy" -> entropy
        "edges" -> edges
        "texture" -> texture
        "colorfulness" -> colorfulness
        "noise_ratio" -> noiseRatio
        "aniso" -> aniso
        "block_med" -> blockMed
        "sharp_frac" -> sharpFrac
        "fine" -> fine
        "bpp" -> bpp
        else -> error("未知指标: $key")
    }

    companion object {
        /** 指标固定顺序：训练 / 推理 / CSV 必须共用，避免字典顺序漂移。 */
        val METRIC_KEYS: List<String> = listOf(
            "grad95", "lap_var", "tenengrad", "mean_l", "std_l", "over", "under",
            "entropy", "edges", "texture", "colorfulness", "noise_ratio", "aniso",
            "block_med", "sharp_frac", "fine", "bpp",
        )

        /** 正值、重尾分布、融合前需要 log1p 的列（与 qc.METRIC_LOG_KEYS 一致）。 */
        val METRIC_LOG_KEYS: Set<String> = setOf(
            "grad95", "lap_var", "tenengrad", "texture", "colorfulness",
            "noise_ratio", "aniso", "block_med", "fine", "bpp",
        )
    }
}

/** 一张照片的完整质检结果。 */
data class PhotoQc(
    val fileName: String,
    val sizeBytes: Long,
    val takenAtMs: Long,
    val verdict: QcVerdict,
    val pSharp: Float,
    val pMid: Float,
    val pBlur: Float,
    val reasons: List<String>,
    val metrics: QcMetricRow,
    /** 事件组下标；null 表示废片或未参与聚类。 */
    val eventIndex: Int? = null,
    val algo: String = "",
    val paramsHash: String = "",
) {
    val pBad: Float get() = pBlur
}

/** 一个事件组（外观相似 + 会话内）。`index` 只在本次运行内有效，不能持久化。 */
data class EventGroup(
    val index: Int,
    val files: List<String>,
    val startMs: Long,
    val endMs: Long,
) {
    val count: Int get() = files.size
}

/** 阶段耗时，单位毫秒。 */
data class QcTimings(
    val decodeMs: Long = 0,
    val metricsMs: Long = 0,
    val modelMs: Long = 0,
    val embedMs: Long = 0,
    val clusterMs: Long = 0,
) {
    val totalMs: Long get() = decodeMs + metricsMs + modelMs + embedMs + clusterMs
}

data class QcResult(
    val runId: String,
    val items: List<PhotoQc>,
    val events: List<EventGroup>,
    val timings: QcTimings,
) {
    fun byFile(): Map<String, PhotoQc> = items.associateBy { it.fileName }

    val rejected: List<PhotoQc> get() = items.filter { it.verdict == QcVerdict.REJECT }
}

/** 待分析的一张照片：文件名是 App 侧的主键，size/takenAt 用于缓存失效。 */
data class QcInput(
    val fileName: String,
    val path: String,
    val sizeBytes: Long,
    val takenAtMs: Long,
)

/** 解码结果。`rgb` 必须已经缩放成长边 800（用 ImageOps 保证与 Python 一致）。 */
data class DecodedImage(
    val rgb: RgbImage,
    /** 降采样解码后的宽高（对应 Python 的 `IMREAD_REDUCED_COLOR_4` 尺寸），用于 bpp。 */
    val sourceWidth: Int,
    val sourceHeight: Int,
    val fileSizeBytes: Long,
)

/**
 * 宿主提供的解码入口。
 *
 * Android 侧实现建议：`BitmapFactory.decodeFile` + `inSampleSize=4`，再按 EXIF
 * Orientation 转正，最后 `ImageOps.resizeLongEdge` 到 800。
 */
interface QcImageSource {
    fun load(input: QcInput): DecodedImage?
}

/**
 * 事件编码器的输入：文件名 + 已解码图像。
 *
 * 带上文件名是为了让实现侧可以按名字做缓存/日志，而不是依赖调用顺序。
 */
data class EncodeInput(val fileName: String, val image: RgbImage)

/**
 * 事件编码器（MobileNetV3 嵌入 + event_head 投影）。
 *
 * 输出向量会被 L2 归一化后参与余弦聚类；维度不做限制（576 或 128 都可以）。
 */
interface EventEncoder {
    fun encodeBatch(items: List<EncodeInput>): List<FloatArray>
}
