package com.goolton.g520.qc

/**
 * 阶段 1 的经典判废阈值。
 *
 * **与解码方式绑定**：以下默认值按 1/4 DCT 解码（`inSampleSize=4`）校准。
 * 若宿主改成全尺寸解码后 resize，需要换用文档给出的另一组值
 * （`lap=50 / texture=5 / grad95=25 / review 60,100`）。
 */
data class QcThresholds(
    val grad95: Double = 24.0,
    val lap: Double = 32.0,
    val meanLo: Double = 50.0,
    val meanHi: Double = 200.0,
    val over: Double = 0.01,
    val edges: Double = 0.005,
    val texture: Double = 4.0,
    val entropy: Double = 5.0,
    val stdLow: Double = 15.0,
    val noise: Double = 0.8,
    val stdCap: Double = 25.0,
    val aniso: Double = 12.0,
    val anisoBlockMed: Double = 130.0,
    val reviewGrad95: Double = 57.0,
    val reviewLap: Double = 64.0,
) {
    companion object {
        /** photo_qc_D 交付包里的默认阈值（1/4 解码校准）。 */
        fun photoQcD(): QcThresholds = QcThresholds()

        /**
         * 全尺寸解码后再 resize 到长边 800 时使用的阈值。
         *
         * 仅当 S1 指标一致性实验确认端侧走全尺寸解码时使用。
         */
        fun fullDecode(): QcThresholds = QcThresholds(
            grad95 = 25.0,
            lap = 50.0,
            texture = 5.0,
            reviewGrad95 = 60.0,
            reviewLap = 100.0,
        )
    }
}

/**
 * 质检 + 事件分组的全部可调参数。
 *
 * 默认值来自 `photo_qc_D/tuned_params.json` 与 `pipeline.py` 的融合阈值，
 * 详见方案文档；换数据集前必须在真实照片上重标（S5）。
 */
data class QcConfig(
    /** `p_blur > 该值` → reject。 */
    val pBlurReject: Float = 0.4f,
    /** 模型不确定区下界：`pBlurUncertain < p_blur <= pBlurReject` 时走分块二次裁决。 */
    val pBlurUncertain: Float = 0.24f,
    /** `p_mid > 该值` → review。 */
    val pMidReview: Float = 0.4f,
    /** 模型确信清晰时覆盖经典 review 的门槛。 */
    val pSharpConfident: Float = 0.4f,

    /** 事件聚类余弦阈值：`distance_threshold = 1 - cosThr`。 */
    val cosThr: Float = 0.54f,
    /** 会话切分间隔：相邻两张超过该间隔即断开。 */
    val sessionGapMs: Long = 900_000L,
    /** 单会话照片上限，防止 O(N^2) 相似度矩阵把内存打爆。 */
    val maxSessionPhotos: Int = 300,
    /** 单会话总时间跨度上限：`sessionGapMs` 只约束「相邻」，不约束「总长」。 */
    val maxEventSpanMs: Long = 2 * 60 * 60 * 1000L,

    /** 指标与模型输入统一的长边。 */
    val longEdge: Int = 800,
    /** D 模型输入边长（192）。 */
    val modelInputSize: Int = 192,
    /** 批量推理大小。 */
    val batchSize: Int = 8,
    /**
     * 「解码 + 17 维指标」的按图并行度。`<= 0` 表示自动（`min(核数, 4)`），
     * `1` 表示串行。只影响耗时，不影响任何判定结果，因此不进 [paramsHash]。
     */
    val parallelism: Int = 0,
    /** 是否启用阶段 1 经典规则（关闭后只依赖模型）。 */
    val useClassicalRules: Boolean = true,
    /**
     * 人工覆盖名单。生产默认留空：`photo_qc_D` 自带的 keep/bad_list 是测试集文件名，
     * 直接沿用会把 `IMG_0053.jpg` 这类名字误杀。
     */
    val keepList: Set<String> = emptySet(),
    val badList: Set<String> = emptySet(),
    /** 模型版本 + 阈值的指纹；缓存按它失效。为空时由 [QcFingerprint] 推导。 */
    val paramsHash: String = "",
) {
    init {
        require(pBlurReject > pBlurUncertain) { "pBlurReject 必须大于 pBlurUncertain" }
        require(cosThr in 0f..1f) { "cosThr 必须在 [0,1]" }
        require(sessionGapMs > 0) { "sessionGapMs 必须为正" }
        require(maxSessionPhotos >= 2) { "maxSessionPhotos 必须 >= 2" }
        require(batchSize >= 1) { "batchSize 必须 >= 1" }
        require(parallelism >= 0) { "parallelism 不能为负（0 表示自动）：$parallelism" }
    }

    companion object {
        /**
         * 「没有学习模型」时的配置：判定权完全交给经典规则，模型只提供排序分。
         *
         * 与默认值的两处差异，都是为 [ClassicalQualityModel] 服务的：
         *
         * 1. `pSharpConfident = 2`（大于任何合法概率）——让 `QcRules.fuse` 里
         *    「模型确信清晰 → 把 review 提升为 keep」这条规则失效。我们手上的 p_sharp
         *    是排序分而不是校准概率，不能拿它推翻经典规则给出的 review 判定。
         * 2. `cosThr` 换成 DCT 描述子的经验值——默认 0.54 是按 MobileNetV3 嵌入校准的，
         *    换描述子后距离分布完全不同，必须重标（见 [ClassicalQcProfile]）。
         */
        fun classicalOnly(cosThr: Float = ClassicalQcProfile.COS_THR): QcConfig = QcConfig(
            pSharpConfident = 2f,
            cosThr = cosThr,
            paramsHash = "classical-v1-$cosThr",
        )
    }
}

/**
 * 无模型方案的实测参数。
 *
 * [COS_THR] 用 `g520-photos-20261204` 的 8 张真实照片标定（距离矩阵见
 * `DctThumbnailEncoderTest.real photo distance matrix`）：
 *
 * | | 余弦距离 |
 * | --- | --- |
 * | 同一次连拍内部（4 张一组） | 0.0125 ~ 0.2780 |
 * | 不同场景之间 | 0.4298 ~ 1.3205 |
 *
 * 两簇之间没有重叠，取中值 **0.35**（`cosThr = 0.65`）。
 *
 * 为什么偏向「少合并」：把两张不同场景错并成一张，用户会直接丢掉一张照片；
 * 把同一场景多留几张，用户只是多滑一下。所以宁可让阈值靠近连拍簇的上界。
 *
 * 注意这与默认 `QcConfig.cosThr = 0.54`（按 MobileNetV3 嵌入校准）不是一回事：
 * 换描述子后距离分布整体变大，直接沿用会让几乎所有照片各自成组、等于没做事件聚类。
 */
object ClassicalQcProfile {
    /** 余弦相似度阈值；对应距离阈值 0.35。 */
    const val COS_THR: Float = 0.65f
}

/** 参数指纹：配置 + 模型描述，用于缓存失效。 */
object QcFingerprint {
    fun of(config: QcConfig, modelDescription: String): String {
        if (config.paramsHash.isNotBlank()) return config.paramsHash
        val raw = listOf(
            modelDescription,
            config.pBlurReject, config.pBlurUncertain, config.pMidReview, config.pSharpConfident,
            config.cosThr, config.sessionGapMs, config.maxSessionPhotos, config.maxEventSpanMs,
            config.longEdge, config.modelInputSize,
            config.useClassicalRules, config.keepList.sorted(), config.badList.sorted(),
        ).joinToString("|")
        // Kotlin String.hashCode 是确定性的（跨进程一致），足够做缓存键。
        return Integer.toHexString(raw.hashCode())
    }
}
