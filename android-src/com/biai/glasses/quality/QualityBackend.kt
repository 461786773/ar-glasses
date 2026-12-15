package com.biai.glasses.quality

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.imgproc.Imgproc
import kotlin.math.max
import kotlin.math.min

/**
 * 图像质量检测后端。
 *
 * 组合 Laplacian 模糊度 + Tenengrad 梯度能量 + 曝光硬门控 + 拖影方向惩罚，
 * 输出 [0.0, 1.0] 质量分与硬门控通过标志。
 *
 * @param exposureDarkMax 过暗像素比例阈值
 * @param exposureBrightMax 过亮像素比例阈值
 * @param blockedLapScale 分块 Laplacian 归一化尺度
 * @param tenengradScale Tenengrad 归一化尺度
 */
class QualityBackend(
    private val exposureDarkMax: Double = 0.85,
    private val exposureBrightMax: Double = 0.85,
    private val blockedLapScale: Double = 80.0,
    private val tenengradScale: Double = 40.0,
) {
    /**
     * 对一张 RGB Mat 跑质量检测。
     *
     * @param rgb RGB 格式的 Mat（channels = 3, type = CV_8UC3）
     */
    fun score(rgb: Mat): QualityResult {
        val gray = Mat()
        Imgproc.cvtColor(rgb, gray, Imgproc.COLOR_RGB2GRAY)

        // --- 基础 OpenCV 特征 ---
        val lap = Mat()
        Imgproc.Laplacian(gray, lap, CvType.CV_64F)
        val laplacianVariance = computeVariance(lap)

        val gx = Mat()
        val gy = Mat()
        Imgproc.Sobel(gray, gx, CvType.CV_64F, 1, 0, 3)
        Imgproc.Sobel(gray, gy, CvType.CV_64F, 0, 1, 3)
        val tenengrad = computeMeanSquare(gx) + computeMeanSquare(gy)

        val darkRatio = computeRatio(gray, threshold = 20.0, lessThan = true)
        val brightRatio = computeRatio(gray, threshold = 235.0, lessThan = false)

        // --- 分块 Laplacian ---
        val (blockedLaplacian, effectiveFraction, fallback) = computeBlockedLaplacian(gray)

        // --- 拖影惩罚 ---
        val motionPenalty = computeMotionDirectionPenalty(gx, gy, gray.rows(), gray.cols())

        // --- 硬门控：只保留曝光；模糊不再是硬条件 ---
        val gateReasons = mutableListOf<String>()
        if (darkRatio > exposureDarkMax) gateReasons.add("severe_dark")
        if (brightRatio > exposureBrightMax) gateReasons.add("severe_bright")

        // --- 复合质量分 ---
        val fallbackPenalty = if (fallback) 0.8 else 1.0
        val clearNorm = min(1.0, Math.log1p(blockedLaplacian) / Math.log1p(blockedLapScale))
        val clearPenalized = clearNorm * fallbackPenalty * (1.0 - motionPenalty * 0.6)
        val tenNorm = min(1.0, Math.log1p(tenengrad) / Math.log1p(tenengradScale))
        val exposNorm = 1.0 - darkRatio - brightRatio
        var score = 0.5 * clearPenalized + 0.3 * tenNorm + 0.2 * exposNorm
        if (gateReasons.isNotEmpty()) score *= 0.1

        return QualityResult(
            score = score,
            gatePass = gateReasons.isEmpty(),
            gateReasons = gateReasons,
            laplacianVariance = laplacianVariance,
            blockedLaplacian = blockedLaplacian,
            tenengrad = tenengrad,
            darkRatio = darkRatio,
            brightRatio = brightRatio,
            motionPenalty = motionPenalty,
            effectiveFraction = effectiveFraction,
            fallback = fallback,
        )
    }

    // --- 分块 Laplacian ---
    private fun computeBlockedLaplacian(
        gray: Mat,
        gridH: Int = 6,
        gridW: Int = 8,
        loQ: Double = 0.15,
        hiQ: Double = 0.85,
        minEffectiveFraction: Double = 0.3,
    ): Triple<Double, Double, Boolean> {
        val h = gray.rows()
        val w = gray.cols()
        val bh = h / gridH
        val bw = w / gridW
        val blockVars = mutableListOf<Double>()
        val highEdgeBlocks = mutableListOf<Int>()

        for (r in 0 until gridH) {
            for (c in 0 until gridW) {
                val tile = gray.submat(r * bh, (r + 1) * bh, c * bw, (c + 1) * bw)
                if (tile.empty() || tile.rows() < 2 || tile.cols() < 2) continue
                val lap = Mat()
                Imgproc.Laplacian(tile, lap, CvType.CV_64F)
                blockVars.add(computeVariance(lap))

                val edge = Mat()
                Imgproc.Sobel(tile, edge, CvType.CV_64F, 1, 0, 3)
                if (computeVariance(edge) > 200.0) highEdgeBlocks.add(blockVars.size - 1)
            }
        }

        if (blockVars.isEmpty()) return Triple(0.0, 0.0, true)

        val arr = blockVars.sorted().toDoubleArray()
        val loIdx = (loQ * arr.size).toInt().coerceAtLeast(0)
        val hiIdx = (hiQ * arr.size).toInt().coerceAtMost(arr.size - 1)
        val lo = arr[loIdx]
        val hi = arr[hiIdx]

        val mask = arr.map { it in lo..hi }
        val effective = mask.count { it }.toDouble() / arr.size

        if (effective < minEffectiveFraction) {
            // 整张图都是低纹理 → 回退到全局 Laplacian 方差
            val globalLap = Mat()
            Imgproc.Laplacian(gray, globalLap, CvType.CV_64F)
            return Triple(computeVariance(globalLap), effective, true)
        }

        val eff = arr.filterIndexed { i, _ -> mask[i] }
        val median = eff.sorted().let { if (it.size % 2 == 1) it[it.size / 2]
            else (it[it.size / 2 - 1] + it[it.size / 2]) / 2.0 }
        return Triple(median, effective, false)
    }

    // --- 拖影方向惩罚 ---
    private fun computeMotionDirectionPenalty(gx: Mat, gy: Mat, h: Int, w: Int): Double {
        // 对角方向梯度
        val gDiag = Mat()
        val gADiag = Mat()
        Core.addWeighted(gx, 1.0 / Math.sqrt(2.0), gy, 1.0 / Math.sqrt(2.0), 0.0, gDiag)
        Core.addWeighted(gx, 1.0 / Math.sqrt(2.0), gy, -1.0 / Math.sqrt(2.0), 0.0, gADiag)

        val energies = listOf(
            computeMeanSquare(gx),
            computeMeanSquare(gy),
            computeMeanSquare(gDiag),
            computeMeanSquare(gADiag),
        )
        val meanE = energies.average()
        if (meanE < 1e-3) return 0.0
        val minE = energies.minOrNull() ?: 0.0
        val maxE = energies.maxOrNull() ?: 1e-9
        val ratio = minE / maxE
        val penalty = max(0.0, 1.0 - ratio / 0.7)
        return min(1.0, penalty)
    }

    // --- 工具函数 ---
    private fun computeVariance(m: Mat): Double {
        val mean = MatOfDouble()
        val stddev = MatOfDouble()
        Core.meanStdDev(m, mean, stddev)
        val s = stddev[0, 0]
        return s[0] * s[0]
    }

    private fun computeMeanSquare(m: Mat): Double {
        val m2 = Mat()
        Core.multiply(m, m, m2)
        return Core.mean(m2).`val`[0]
    }

    private fun computeRatio(gray: Mat, threshold: Double, lessThan: Boolean): Double {
        val total = gray.rows().toLong() * gray.cols().toLong()
        if (total == 0L) return 0.0
        var count = 0L
        // CV_8U 必须用 ByteArray；DoubleArray 会抛 Mat data type is not compatible
        val rowData = ByteArray(gray.cols())
        for (r in 0 until gray.rows()) {
            gray.get(r, 0, rowData)
            for (b in rowData) {
                val v = (b.toInt() and 0xFF).toDouble()
                if (lessThan && v < threshold) count++
                else if (!lessThan && v > threshold) count++
            }
        }
        return count.toDouble() / total.toDouble()
    }
}
