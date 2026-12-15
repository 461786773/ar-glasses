package com.goolton.g520.qc.model

import com.goolton.g520.qc.QcMetricRow
import com.goolton.g520.qc.QcThresholds
import kotlin.math.ln

/**
 * 无权重版本的「质量三分类」：用经典清晰度指标算出一个单调的清晰度分。
 *
 * ## 为什么需要它
 *
 * 原来的 D 模型（`quality_d.onnx`）由 PyTorch 权重导出，而这台机器装不上 PyTorch
 * （Intel Mac + Python 3.13 官方已停发 x86 wheel），导不出 ONNX。但 [QualityModel]
 * 只是一个三分类接口，**没有任何地方要求它必须是个神经网络**。
 *
 * ## 它是什么，不是什么
 *
 * - 它**是**一个清晰度排序分：`p_sharp` 随 grad95 / lap_var / sharp_frac 单调上升，
 *   因此 `Highlighter` 的字典序（emotion → p_sharp）重排后仍是「同样情绪取更清晰的」。
 * - 它**不是**校准过的概率，也不具备 D 模型「学到的人类审美偏好」。
 *   所以判定权必须完全交给 `QcRules.classical`，见 [com.goolton.g520.qc.QcConfig.classicalOnly]。
 *
 * `p_mid` 与 `p_blur` 恒为 0：这两个值会触发 `QcRules.fuse` 的模型判废分支，
 * 而我们没有依据去下这种判断。填 0 等价于「模型不说话」，只留排序分。
 */
class ClassicalQualityModel(
    private val thresholds: QcThresholds = QcThresholds.photoQcD(),
) : QualityModel {

    override val classCount: Int = 3

    /** 只用指标里的清晰度分，不需要 192×192 像素张量。 */
    override val needsPixels: Boolean = false

    override val description: String = "classical:sharpness-v1"

    override fun predict(inputs: List<ModelInput>): List<FloatArray> =
        inputs.map { floatArrayOf(sharpness(it.metrics), 0f, 0f) }

    /**
     * 清晰度分，值域 (0, 1)。
     *
     * 三项各自相对「review 阈值」归一化，于是 **q ≈ 1 恰好落在 `QcRules` 的
     * 可疑线与清晰线之间**；再经 `q/(1+q)` 压到 0~1，保证「刚好达标」时约 0.48。
     */
    fun sharpness(metrics: FloatArray): Float {
        require(metrics.size >= QcMetricRow.METRIC_KEYS.size) {
            "指标维度不足：${metrics.size} < ${QcMetricRow.METRIC_KEYS.size}"
        }
        val g = ratio(metrics[I_GRAD95], thresholds.reviewGrad95)
        val l = ratio(metrics[I_LAP_VAR], thresholds.reviewLap)
        val sharpFrac = metrics[I_SHARP_FRAC].toDouble().coerceIn(0.0, 1.0)
        val q = 0.40 * g + 0.35 * l + 0.25 * sharpFrac
        return (q / (1.0 + q)).toFloat().coerceIn(0f, 1f)
    }

    /** `log1p(v) / log1p(参考值)`，重尾指标不至于被单个极值压垮。 */
    private fun ratio(value: Float, reference: Double): Double {
        if (reference <= 0.0) return 0.0
        return ln(1.0 + value.toDouble().coerceAtLeast(0.0)) / ln(1.0 + reference)
    }

    private companion object {
        // 按名字取下标，避免 METRIC_KEYS 顺序调整后静默错位
        val I_GRAD95 = QcMetricRow.METRIC_KEYS.indexOf("grad95")
        val I_LAP_VAR = QcMetricRow.METRIC_KEYS.indexOf("lap_var")
        val I_SHARP_FRAC = QcMetricRow.METRIC_KEYS.indexOf("sharp_frac")
    }
}
