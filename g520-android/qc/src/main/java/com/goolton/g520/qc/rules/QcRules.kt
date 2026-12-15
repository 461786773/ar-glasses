package com.goolton.g520.qc.rules

import com.goolton.g520.qc.QcConfig
import com.goolton.g520.qc.QcMetricRow
import com.goolton.g520.qc.QcReasons
import com.goolton.g520.qc.QcThresholds
import com.goolton.g520.qc.QcVerdict

data class RuleResult(val verdict: QcVerdict, val reasons: List<String>) {
    companion object {
        val KEEP = RuleResult(QcVerdict.KEEP, emptyList())
    }
}

/**
 * 阶段 1 规则 + 阶段 1.5 融合，逐行对齐 `qc.py::verdict` 与 `pipeline.py` 的融合分支。
 *
 * 顺序很重要（Python 里就是 elif 链）：
 * 1. `p_blur` 高 → 直接判废
 * 2. `p_blur` 不确定区 + 分块指标软 → 判废
 * 3. 经典硬判废保留（模型救不回）
 * 4. `p_mid` 高 → 复检
 * 5. 经典复检 + 模型不确信清晰 → 保留复检
 * 6. 其余 → 模型确信清晰，覆盖经典复检（保护暗光好图）
 */
object QcRules {

    /** 阶段 1：零模型规则判废。 */
    fun classical(m: QcMetricRow, t: QcThresholds = QcThresholds.photoQcD()): RuleResult {
        val reasons = ArrayList<String>(4)

        if (m.grad95 < t.grad95 || m.lapVar < t.lap) reasons += QcReasons.BLUR
        if (m.meanL < t.meanLo || m.meanL > t.meanHi) reasons += QcReasons.EXPOSURE
        if (m.over > t.over) reasons += QcReasons.OVEREXPOSED
        if (m.edges < t.edges && m.texture < t.texture) reasons += QcReasons.BLOCKED_OR_FLAT
        if (m.entropy < t.entropy && m.stdL < t.stdLow) reasons += QcReasons.LOW_INFO
        if (m.stdL > 0.0 && m.noiseRatio > t.noise && m.stdL < t.stdCap) {
            reasons += QcReasons.NOISE_AS_SHARP
        }
        if (m.aniso > t.aniso && m.blockMed < t.anisoBlockMed) reasons += QcReasons.MOTION_BLUR

        if (reasons.isNotEmpty()) return RuleResult(QcVerdict.REJECT, reasons)
        if (m.grad95 < t.reviewGrad95 || m.lapVar < t.reviewLap) {
            return RuleResult(QcVerdict.REVIEW, listOf(QcReasons.MILD_BLUR))
        }
        return RuleResult.KEEP
    }

    /**
     * 阶段 1.5：把模型三分类概率融合进经典判定。
     *
     * @param probs `[p_sharp, p_mid, p_blur]`，顺序必须与训练时一致
     * @param forced 人工名单强制结果（`keepList` / `badList`）；非空时直接返回它
     */
    fun fuse(
        classical: RuleResult,
        m: QcMetricRow,
        probs: FloatArray,
        config: QcConfig = QcConfig(),
        forced: QcVerdict? = null,
    ): RuleResult {
        if (forced != null) {
            return when (forced) {
                QcVerdict.KEEP -> RuleResult.KEEP
                QcVerdict.REJECT -> RuleResult(
                    QcVerdict.REJECT,
                    classical.reasons + "人工确认废片",
                )
                QcVerdict.REVIEW -> RuleResult(QcVerdict.REVIEW, classical.reasons)
            }
        }
        require(probs.size >= 3) { "D 模型输出必须是 3 类概率，实际 ${probs.size}" }

        val pSharp = probs[0]
        val pMid = probs[1]
        val pBlur = probs[2]
        val hard = classical.verdict == QcVerdict.REJECT
        val classicalReview = classical.verdict == QcVerdict.REVIEW

        if (pBlur > config.pBlurReject) {
            return RuleResult(QcVerdict.REJECT, classical.reasons + QcReasons.MODEL_REJECT)
        }

        if (pBlur > config.pBlurUncertain && pBlur <= config.pBlurReject) {
            val blockSoft = (m.blockMed < 50.0 && m.sharpFrac < 0.7) ||
                (m.blockMed < 70.0 && m.sharpFrac >= 0.6 && m.sharpFrac < 0.8)
            if (blockSoft) {
                return RuleResult(
                    QcVerdict.REJECT,
                    classical.reasons + QcReasons.MODEL_BLOCK_BLUR,
                )
            }
        }

        if (hard) return classical
        if (pMid > config.pMidReview) {
            return RuleResult(QcVerdict.REVIEW, listOf(QcReasons.MODEL_MID))
        }
        if (classicalReview && pSharp < config.pSharpConfident) return classical
        return RuleResult.KEEP
    }
}
