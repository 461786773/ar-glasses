package com.biai.glasses.dedup

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * 感知哈希计算与汉明距离。
 */
object HashComputer {

    /**
     * 计算感知哈希（DCT aHash，256-bit）。
     *
     * @param rgb RGB 格式 OpenCV Mat
     * @return Pair<bitVector, hashLabel>
     */
    fun compute(rgb: Mat): Pair<BooleanArray, String> {
        val gray = Mat()
        Imgproc.cvtColor(rgb, gray, Imgproc.COLOR_RGB2GRAY)
        return computeAHash(gray) to "dct_ahash_256bit"
    }

    /** 汉明距离。 */
    fun hamming(a: BooleanArray, b: BooleanArray): Int {
        val n = minOf(a.size, b.size)
        var count = 0
        for (i in 0 until n) if (a[i] != b[i]) count++
        return count
    }

    /** 归一化汉明距离。 */
    fun normalizedHamming(a: BooleanArray, b: BooleanArray): Double {
        val n = minOf(a.size, b.size)
        return hamming(a, b).toDouble() / n.toDouble()
    }

    private fun computeAHash(gray: Mat): BooleanArray {
        val small = Mat()
        Imgproc.resize(gray, small, Size(32.0, 32.0), 0.0, 0.0, Imgproc.INTER_AREA)

        val floatMat = Mat()
        small.convertTo(floatMat, CvType.CV_32F)
        val dct = Mat()
        Core.dct(floatMat, dct)

        val dctLowFreq = Mat(dct, org.opencv.core.Rect(1, 1, 16, 16))
        val mean = Core.mean(dctLowFreq).`val`[0]

        val bits = BooleanArray(256)
        val data = FloatArray(256)
        dctLowFreq.get(0, 0, data)
        for (i in data.indices) bits[i] = data[i] > mean.toFloat()
        return bits
    }
}
