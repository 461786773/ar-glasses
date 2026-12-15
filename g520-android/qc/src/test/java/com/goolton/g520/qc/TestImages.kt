package com.goolton.g520.qc

import com.goolton.g520.qc.metrics.Stats

/** 测试用图像构造器：不依赖 Android / OpenCV。 */
object TestImages {

    fun solid(width: Int, height: Int, r: Int, g: Int = r, b: Int = r): RgbImage =
        RgbImage.uniform(width, height, r, g, b)

    /** 棋盘格：`cell` 像素一格，黑白交替。用于构造“清晰、有大量边缘”的图。 */
    fun checker(width: Int = 64, height: Int = 64, cell: Int = 8): RgbImage {
        val px = ByteArray(width * height * 3)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val white = ((x / cell) + (y / cell)) % 2 == 0
                val v = if (white) 255 else 0
                val i = (y * width + x) * 3
                px[i] = v.toByte()
                px[i + 1] = v.toByte()
                px[i + 2] = v.toByte()
            }
        }
        return RgbImage(width, height, px)
    }

    /** 清晰但低频的图：一条竖直边界。边缘密度低，便于验证 `edges` 指标。 */
    fun stepEdge(width: Int = 64, height: Int = 48, edgeX: Int = 32): RgbImage {
        val px = ByteArray(width * height * 3)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val v = if (x < edgeX) 30 else 220
                val i = (y * width + x) * 3
                px[i] = v.toByte()
                px[i + 1] = v.toByte()
                px[i + 2] = v.toByte()
            }
        }
        return RgbImage(width, height, px)
    }

    /** 水平渐变：可用于 bpp / 亮度均值断言。 */
    fun horizontalGradient(width: Int = 64, height: Int = 48): RgbImage {        val px = ByteArray(width * height * 3)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val v = (x * 255 / (width - 1)).coerceIn(0, 255)
                val i = (y * width + x) * 3
                px[i] = v.toByte()
                px[i + 1] = v.toByte()
                px[i + 2] = v.toByte()
            }
        }
        return RgbImage(width, height, px)
    }

    /**
     * 竖向条纹：能通过阶段 1 的“清晰”判定（高梯度、亮度居中、不过曝），
     * 但同时 `aniso` 很大——用于构造“经典规则放过、模型判废”的对照。
     */
    fun stripes(width: Int = 64, height: Int = 64, period: Int = 4, lo: Int = 60, hi: Int = 190): RgbImage {
        val px = ByteArray(width * height * 3)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val v = if ((x / period) % 2 == 0) lo else hi
                val i = (y * width + x) * 3
                px[i] = v.toByte()
                px[i + 1] = v.toByte()
                px[i + 2] = v.toByte()
            }
        }
        return RgbImage(width, height, px)
    }

    fun grayWithValues(width: Int, height: Int, values: IntArray): GrayImage {
        require(values.size == width * height)
        return GrayImage(width, height, ByteArray(values.size) { values[it].toByte() })
    }
}

/** 阶段 1 的“好图”基线，供规则测试按需 copy 覆盖单项。 */
fun goodMetricRow(file: String = "good.jpg"): QcMetricRow = QcMetricRow(
    file = file,
    grad95 = 80.0,
    lapVar = 200.0,
    tenengrad = 5000.0,
    meanL = 130.0,
    stdL = 50.0,
    over = 0.0,
    under = 0.0,
    entropy = 7.0,
    edges = 0.05,
    texture = 10.0,
    colorfulness = 30.0,
    noiseRatio = 0.2,
    aniso = 2.0,
    blockMed = 90.0,
    sharpFrac = 1.0,
    fine = 0.5,
    bpp = 0.5,
)

/** numpy percentile 的线性插值语义。 */
class StatsTest {

    @org.junit.Test
    fun `percentile uses linear interpolation like numpy`() {
        val v = floatArrayOf(0f, 10f, 20f, 30f)
        org.junit.Assert.assertEquals(28.5f, Stats.percentile(v, 95.0), 1e-4f)
        org.junit.Assert.assertEquals(15f, Stats.percentile(v, 50.0), 1e-4f)
        org.junit.Assert.assertEquals(0f, Stats.percentile(v, 0.0), 1e-4f)
        org.junit.Assert.assertEquals(30f, Stats.percentile(v, 100.0), 1e-4f)
    }

    @org.junit.Test
    fun `variance is population variance`() {
        val v = floatArrayOf(1f, 2f, 3f, 4f)
        org.junit.Assert.assertEquals(1.25, Stats.variance(v), 1e-9)
    }

    @org.junit.Test
    fun `reflect101 matches opencv border convention`() {
        org.junit.Assert.assertEquals(1, Stats.reflect101(-1, 5))
        org.junit.Assert.assertEquals(2, Stats.reflect101(-2, 5))
        org.junit.Assert.assertEquals(3, Stats.reflect101(5, 5))
        org.junit.Assert.assertEquals(2, Stats.reflect101(6, 5))
        org.junit.Assert.assertEquals(0, Stats.reflect101(0, 5))
    }
}
