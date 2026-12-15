package com.goolton.g520.qc.cluster

import com.goolton.g520.qc.EncodeInput
import com.goolton.g520.qc.RgbImage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.sqrt

class DctThumbnailEncoderTest {

    private val encoder = DctThumbnailEncoder()

    /** 8 个方向的条纹图：结构相近但不同。 */
    private fun stripes(width: Int, height: Int, period: Int): RgbImage {
        val px = ByteArray(width * height * 3)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val v = if ((x / period) % 2 == 0) 230 else 20
                val i = (y * width + x) * 3
                px[i] = v.toByte(); px[i + 1] = v.toByte(); px[i + 2] = v.toByte()
            }
        }
        return RgbImage(width, height, px)
    }

    private fun uniform(width: Int, height: Int, value: Int): RgbImage {
        val px = ByteArray(width * height * 3)
        for (i in px.indices) px[i] = value.toByte()
        return RgbImage(width, height, px)
    }

    /** 黑底中央一个大白方块：结构上与条纹完全不同。 */
    private fun blocks(width: Int, height: Int): RgbImage {
        val px = ByteArray(width * height * 3)
        val x0 = width / 3
        val x1 = width * 2 / 3
        val y0 = height / 3
        val y1 = height * 2 / 3
        for (y in 0 until height) {
            for (x in 0 until width) {
                val v = if (x in x0 until x1 && y in y0 until y1) 240.toByte() else 10.toByte()
                val i = (y * width + x) * 3
                px[i] = v; px[i + 1] = v; px[i + 2] = v
            }
        }
        return RgbImage(width, height, px)
    }

    private fun norm(v: FloatArray): Double {
        var s = 0.0
        for (x in v) s += x.toDouble() * x
        return sqrt(s)
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        var d = 0.0
        for (i in a.indices) d += a[i].toDouble() * b[i]
        return d
    }

    @Test
    fun `dimension is block squared minus dc`() {
        assertEquals(63, encoder.dimension)
        assertEquals(15, DctThumbnailEncoder(thumbSize = 16, block = 4).dimension)
    }

    @Test
    fun `descriptor is unit length`() {
        val v = encoder.encode(stripes(200, 120, period = 7))
        assertEquals(1.0, norm(v), 1e-5)
    }

    @Test
    fun `identical images have zero distance`() {
        val a = encoder.encode(stripes(160, 160, period = 5))
        val b = encoder.encode(stripes(160, 160, period = 5))
        assertEquals(1.0, cosine(a, b), 1e-6)
    }

    @Test
    fun `different structure is far apart`() {
        val bars = encoder.encode(stripes(160, 160, period = 4))
        val square = encoder.encode(blocks(160, 160))
        val sim = cosine(bars, square)
        assertTrue("相似度过高：$sim", sim < 0.9)
    }

    @Test
    fun `uniform image yields zero vector instead of NaN`() {
        val v = encoder.encode(uniform(64, 64, 128))
        assertEquals(0.0, norm(v), 1e-12)
        // 零向量经 Agglomerative.normalize 原样保留，余弦距离=1，自然独立成组
        assertTrue(v.all { abs(it) < 1e-12f })
    }

    @Test
    fun `brightness shift does not change structure`() {
        val px = ByteArray(120 * 120 * 3)
        for (y in 0 until 120) for (x in 0 until 120) {
            val v = if ((x / 8) % 2 == 0) 200 else 40
            val i = (y * 120 + x) * 3
            val vv = v.toByte()
            px[i] = vv; px[i + 1] = vv; px[i + 2] = vv
        }
        val base = RgbImage(120, 120, px)
        // 整体提亮 40：结构不变，描述子应当几乎不变
        val bright = RgbImage(120, 120, ByteArray(px.size) { i -> (px[i] + 40).toByte() })
        val sim = cosine(encoder.encode(base), encoder.encode(bright))
        assertTrue("亮度变化影响了结构描述子：$sim", sim > 0.98)
    }

    @Test
    fun `encodeBatch keeps order and matches single encodes`() {
        val a = stripes(80, 80, 3)
        val b = stripes(80, 80, 11)
        val batch = encoder.encodeBatch(listOf(EncodeInput("a.jpg", a), EncodeInput("b.jpg", b)))
        assertEquals(2, batch.size)
        assertTrue(batch[0].contentEquals(encoder.encode(a)))
        assertTrue(batch[1].contentEquals(encoder.encode(b)))
    }

    /**
     * 在真实照片上打印距离矩阵，用于标定 [com.goolton.g520.qc.ClassicalQcProfile.COS_THR]。
     *
     * 打印而非断言：真实照片的「是否同一场景」没有标注，只能人工看分布决定阈值；
     * 断言的部分是必然成立的性质（自距离为 0、对称、值域）。
     */
    @Test
    fun `real photo distance matrix`() {
        val root = javaClass.getResourceAsStream("/s1/index.json") ?: return
        val entries = JSONObject(root.bufferedReader().use { it.readText() })
            .getJSONArray("entries")
        val names = ArrayList<String>()
        val images = ArrayList<RgbImage>()
        for (i in 0 until entries.length()) {
            val e = entries.getJSONObject(i)
            val w = e.getInt("width")
            val h = e.getInt("height")
            val bytes = javaClass.getResourceAsStream("/s1/${e.getString("file")}")!!
                .use { raw -> GZIPInputStream(raw).use { it.readBytes() } }
            names += e.getString("source_name")
            images += RgbImage(w, h, bytes)
        }
        val vecs = images.map { encoder.encode(it) }

        println("DCT 描述子距离矩阵（1-cos）：")
        print("        ")
        for (n in names) print(String.format("%8s", n.substringAfterLast('_').take(6)))
        println()
        var minOff = 1.0
        var maxOn = 0.0
        for (i in vecs.indices) {
            print(String.format("%8s", names[i].substringAfterLast('_').take(6)))
            for (j in vecs.indices) {
                val d = 1.0 - cosine(vecs[i], vecs[j])
                if (i == j) assertEquals(0.0, d, 1e-6)
                if (i != j) {
                    minOff = minOf(minOff, d)
                    maxOn = maxOf(maxOn, d)
                    print(String.format("%8.4f", d))
                } else {
                    print("       -")
                }
            }
            println()
        }
        println("非对角距离范围：${"%.4f".format(minOff)} ~ ${"%.4f".format(maxOn)}")
    }
}
