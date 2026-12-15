package com.goolton.g520.qc.metrics

import com.goolton.g520.qc.GrayImage
import kotlin.math.abs

/**
 * Canny 边缘检测，语义对齐 `cv2.Canny(gray, 50, 150)`（`aperture=3`，`L2gradient=False`）。
 *
 * 与 OpenCV 的差异：
 * - 梯度用 3x3 Sobel + REPLICATE 边界（OpenCV Canny 内部同样是 replicate）；
 * - 方向量化用 `tan(22.5°)` / `tan(67.5°)` 分区，与 OpenCV 的整数比较等价；
 * - hysteresis 用 8 邻域 BFS。
 *
 * 结果不会与 OpenCV 逐像素相同，但 `edges` 只用于 `edges < 0.005` 的遮挡判据，
 * 差异量级在 S1 一致性实验里量化（阈值 0.5% 有较大余量）。
 *
 * **复用梯度**：NMS 只在 `1..h-2 / 1..w-2` 上取邻域，边缘一圈的边界模式（REFLECT_101
 * 还是 REPLICATE）对输出没有任何影响。因此调用方可以把阶段 1 已经算好的 `gx/gy`
 * 直接传进来，省掉重复的两遍 Sobel——这是单图指标里最贵的一块。
 */
internal object Canny {

    private const val TG22 = 0.41421356237
    private const val TG67 = 2.41421356237

    /** 自给自足版本：自带一遍 Sobel（REPLICATE 边界）。 */
    fun edgeDensity(gray: GrayImage, low: Double = 50.0, high: Double = 150.0): Double =
        edgeDensity(
            Gradients.sobelX(gray, Stats::replicate),
            Gradients.sobelY(gray, Stats::replicate),
            gray.width,
            gray.height,
            low,
            high,
        )

    /** 复用外部梯度。要求 `gx/gy` 与 `gray` 同尺寸；边缘一圈的边界模式不影响结果。 */
    fun edgeDensity(
        gx: FloatArray,
        gy: FloatArray,
        w: Int,
        h: Int,
        low: Double = 50.0,
        high: Double = 150.0,
    ): Double {
        if (w < 3 || h < 3) return 0.0

        // L1 幅值（cv2.Canny 默认 L2gradient=False）
        val mag = FloatArray(w * h)
        for (i in mag.indices) mag[i] = abs(gx[i]) + abs(gy[i])

        // 非极大值抑制
        val nms = FloatArray(w * h)
        for (y in 1 until h - 1) {
            val base = y * w
            for (x in 1 until w - 1) {
                val i = base + x
                val m = mag[i]
                if (m <= 0f) continue
                val ax = abs(gx[i])
                val ay = abs(gy[i])
                val dir: Int = when {
                    ay > TG67 * ax -> 1  // 垂直
                    ay < TG22 * ax -> 0  // 水平
                    (gx[i] >= 0f) == (gy[i] >= 0f) -> 2  // 45°
                    else -> 3                            // 135°
                }
                val (i1, i2) = when (dir) {
                    0 -> (i - 1) to (i + 1)
                    1 -> (i - w) to (i + w)
                    2 -> (i - w - 1) to (i + w + 1)
                    else -> (i - w + 1) to (i + w - 1)
                }
                // 与 cv2.Canny 的 NMS 一致的**不对称**比较：
                // 一个方向上两块梯度相等时（纯色块、台阶边缘、合成棋盘格都会出现），
                // 必须只保留其中一个，否则整条边要么被全删（全严格）要么被留双份（全宽松）。
                if (m > mag[i1] && m >= mag[i2]) nms[i] = m
            }
        }

        // 双阈值 + 8 邻域连通
        val strong = ByteArray(w * h)
        val weak = BooleanArray(w * h)
        val stack = IntArray(w * h)
        var sp = 0
        for (i in nms.indices) {
            val v = nms[i]
            if (v >= high) {
                strong[i] = 1
                stack[sp++] = i
            } else if (v >= low) {
                weak[i] = true
            }
        }
        while (sp > 0) {
            val i = stack[--sp]
            val x = i % w
            val y = i / w
            for (dy in -1..1) {
                val ny = y + dy
                if (ny < 0 || ny >= h) continue
                val rowBase = ny * w
                for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx
                    if (nx < 0 || nx >= w) continue
                    val j = rowBase + nx
                    if (weak[j]) {
                        weak[j] = false
                        strong[j] = 1
                        stack[sp++] = j
                    }
                }
            }
        }

        var count = 0
        for (i in strong.indices) if (strong[i].toInt() != 0) count++
        return count.toDouble() / (w.toDouble() * h.toDouble())
    }
}
