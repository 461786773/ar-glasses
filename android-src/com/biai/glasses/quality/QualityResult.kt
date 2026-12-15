package com.biai.glasses.quality

/**
 * 质量检测返回结果。
 *
 * @property score 综合质量分，范围 0.0 - 1.0，越高越好
 * @property gatePass 是否通过硬门控（无严重曝光问题）
 * @property gateReasons 触发的硬门控原因列表
 * @property laplacianVariance 全局 Laplacian 方差
 * @property blockedLaplacian 分块 Laplacian 中位数（有效块）
 * @property tenengrad Tenengrad 梯度能量
 * @property darkRatio 过暗像素比例
 * @property brightRatio 过亮像素比例
 * @property motionPenalty 拖影方向惩罚，0.0 = 无拖影，1.0 = 严重
 * @property effectiveFraction 分块有效比例
 * @property fallback 是否 fallback 到全局 Laplacian（整张图低纹理时）
 */
data class QualityResult(
    val score: Double,
    val gatePass: Boolean,
    val gateReasons: List<String>,
    val laplacianVariance: Double,
    val blockedLaplacian: Double,
    val tenengrad: Double,
    val darkRatio: Double,
    val brightRatio: Double,
    val motionPenalty: Double,
    val effectiveFraction: Double,
    val fallback: Boolean,
)
