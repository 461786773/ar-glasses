package com.goolton.g520.qc.metrics

import com.goolton.g520.qc.ImageOps
import com.goolton.g520.qc.QcMetricRow
import com.goolton.g520.qc.RgbImage
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 阶段 1：17 维经典指标（零模型）。
 *
 * 逐行对齐 `photo_qc_D/qc.py::metrics_from_bgr`。所有函数都只依赖 JDK，
 * 便于在 JVM 单测里和 Python 版的输出做逐维对比（S1 一致性实验）。
 *
 * 约定：入参 [img] 必须已经缩放到长边 800（用 [ImageOps.resizeLongEdge]），
 * [sourceWidth] / [sourceHeight] 是**降采样解码后**的尺寸（对应 Python 的
 * `IMREAD_REDUCED_COLOR_4`），仅用于 `bpp`。
 *
 * ## 性能要点（不改任何阈值与公式）
 *
 * 1. `gx/gy` 只算一次，同时喂给 `mag`、`aniso`、`tenengrad` 和 [Canny]（原本 Canny 内部
 *    会用另一种边界模式再算一遍 Sobel，NMS 只用内部像素，两者等价）；
 * 2. `mag` / 能量和 / 梯度绝对值之和 / Laplacian 统计在一次遍历里累计，
 *    不再为 `texture` 复制一份 abs 数组（原实现每张图多分配 1.9 MB）；
 * 3. `grad95` 与 16 个分块 `p95` 走直方图定位的精确分位数（见 [Stats.percentile]），
 *    不做 17 次全量排序。
 */
class QcMetrics(
    private val cannyLow: Double = 50.0,
    private val cannyHigh: Double = 150.0,
    private val sharpBlockThreshold: Double = 40.0,
) {

    fun compute(
        img: RgbImage,
        sourceWidth: Int,
        sourceHeight: Int,
        fileSizeBytes: Long,
        name: String = "",
    ): QcMetricRow {
        val gray = ImageOps.rgbToGray(img)
        val w = gray.width
        val h = gray.height

        val lap = Gradients.laplacian(gray)
        val gx = Gradients.sobelX(gray)
        val gy = Gradients.sobelY(gray)

        val mag = FloatArray(w * h)
        var sumGx2 = 0.0
        var sumGy2 = 0.0
        var sumMag2 = 0.0
        for (i in mag.indices) {
            val x = gx[i].toDouble()
            val y = gy[i].toDouble()
            sumGx2 += x * x
            sumGy2 += y * y
            val m = sqrt(x * x + y * y).toFloat()
            mag[i] = m
            sumMag2 += m.toDouble() * m
        }
        val n = (w * h).toDouble()
        val ex = sumGx2 / n
        val ey = sumGy2 / n
        val aniso = max(ex, ey) / max(minOf(ex, ey), 1e-6)

        val grad95 = Stats.percentile(mag, 95.0)

        // Laplacian 三个统计量一次遍历: 方差 / |L| 均值（texture）/ 均值（不单独用，但方差需要）
        var sumLap = 0.0
        var sumLapSq = 0.0
        var sumAbsLap = 0.0
        for (v in lap) {
            val d = v.toDouble()
            sumLap += d
            sumLapSq += d * d
            sumAbsLap += abs(d)
        }
        val lapMean = sumLap / n
        val lapVar = (sumLapSq / n - lapMean * lapMean).coerceAtLeast(0.0)

        // 4x4 分块：与 Python 的 `by * hh // 4` 一致（每块边界独立取整）
        val blockValues = DoubleArray(16)
        for (by in 0 until 4) {
            val y0 = by * h / 4
            val y1 = (by + 1) * h / 4
            for (bx in 0 until 4) {
                val x0 = bx * w / 4
                val x1 = (bx + 1) * w / 4
                blockValues[by * 4 + bx] = Stats.percentileRanged(mag, w, x0, y0, x1, y1, 95.0).toDouble()
            }
        }
        val blockMed = Stats.median(blockValues)
        var sharpBlocks = 0
        for (v in blockValues) if (v >= sharpBlockThreshold) sharpBlocks++

        // 直方图统计
        val hist = LongArray(256)
        val px = gray.pixels
        for (i in px.indices) hist[px[i].toInt() and 0xFF]++
        val total = px.size.toDouble()
        var meanL = 0.0
        for (i in 0 until 256) meanL += hist[i] * i.toDouble()
        meanL /= total
        var varL = 0.0
        for (i in 0 until 256) {
            val d = i - meanL
            varL += hist[i] * d * d
        }
        val stdL = sqrt(varL / total)

        var over = 0L
        for (i in 250 until 256) over += hist[i]
        var under = 0L
        for (i in 0..10) under += hist[i]

        var entropy = 0.0
        for (i in 0 until 256) {
            if (hist[i] > 0) {
                val p = hist[i] / total
                entropy -= p * kotlin.math.log2(p)
            }
        }

        val texture = sumAbsLap / n
        val fine = lapVar / max(grad95.toDouble() * grad95.toDouble(), 1e-6)

        // Hasler-Suesstrunk 色彩丰富度
        val colorfulness = colorfulness(img)

        val bpp = if (sourceWidth > 0 && sourceHeight > 0) {
            fileSizeBytes.toDouble() / (sourceWidth.toDouble() * sourceHeight.toDouble())
        } else 0.0

        return QcMetricRow(
            file = name,
            grad95 = grad95.toDouble(),
            lapVar = lapVar,
            tenengrad = sumMag2 / n,
            meanL = meanL,
            stdL = stdL,
            over = over / total,
            under = under / total,
            entropy = entropy,
            edges = Canny.edgeDensity(gx, gy, w, h, cannyLow, cannyHigh),
            texture = texture,
            colorfulness = colorfulness,
            noiseRatio = texture / max(stdL, 1e-6),
            aniso = aniso,
            blockMed = blockMed,
            sharpFrac = sharpBlocks / 16.0,
            fine = fine,
            bpp = bpp,
        )
    }

    private fun colorfulness(img: RgbImage): Double {
        val n = img.width * img.height
        val px = img.pixels
        var sumRg = 0.0
        var sumYb = 0.0
        var sumRg2 = 0.0
        var sumYb2 = 0.0
        for (i in 0 until n) {
            val r = (px[i * 3].toInt() and 0xFF).toDouble()
            val g = (px[i * 3 + 1].toInt() and 0xFF).toDouble()
            val b = (px[i * 3 + 2].toInt() and 0xFF).toDouble()
            val rg = r - g
            val yb = 0.5 * (r + g) - b
            sumRg += rg
            sumYb += yb
            sumRg2 += rg * rg
            sumYb2 += yb * yb
        }
        val dn = n.toDouble()
        val meanRg = sumRg / dn
        val meanYb = sumYb / dn
        val varRg = (sumRg2 / dn - meanRg * meanRg).coerceAtLeast(0.0)
        val varYb = (sumYb2 / dn - meanYb * meanYb).coerceAtLeast(0.0)
        return sqrt(varRg + varYb) + 0.3 * sqrt(meanRg * meanRg + meanYb * meanYb)
    }
}
