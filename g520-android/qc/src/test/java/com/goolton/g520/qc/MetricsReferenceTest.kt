package com.goolton.g520.qc

import com.goolton.g520.qc.metrics.QcMetrics
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.GZIPInputStream
import kotlin.math.abs

/**
 * S1：17 维指标的 Python ↔ Kotlin 一致性测试。
 *
 * ## fixture 怎么来的
 *
 * `qc/tools/gen_s1_fixtures.py` 用真实照片跑 Python 的 `qc.metrics_from_bgr`，
 * 并把**喂给它的那张 800 长边图原样存成 PNG**（无损），期望值一并写进 `index.json`。
 * 所以这里的输入逐像素等于 Python 看到的输入，差异只可能来自算法实现。
 *
 * ## 为什么在单测里能跑
 *
 * `QcMetrics` 只吃 [RgbImage]，不依赖 Android；PNG 用 `javax.imageio` 解。
 * 只有解码路径（`BitmapFactory(inSampleSize=4)` vs `IMREAD_REDUCED_COLOR_4`）
 * 复制不了，所以 `source_w/source_h` 直接从 fixture 注入，绕开解码。
 *
 * ## 容差说明
 *
 * - 实测：16 维偏差 < 0.002%（Python float64 累加 vs Kotlin Double 累加，只剩浮点末位差），
 *   因此默认容差取 0.2%，比实测宽两个数量级，但足以拦住任何真实回归。
 * - [Canny] 是近似实现（Sobel + NMS + 双阈值 + 8 邻域 BFS）。NMS 采用与 `cv2.Canny`
 *   一致的**不对称**比较（`> 前驱 && >= 后继`）：用全严格会让纯色块/台阶边缘的整条边
 *   被全部删掉（合成图实测 0.0），用全宽松会留下双份（实测 +100%）。实测 8 张照片
 *   偏差 -1% ~ +13.2%，容差取 18%。`edges` 的判据是 `< 0.005`，而实测值在 0.02~0.07，
 *   有 4~14 倍余量，这点偏差不影响判定（`verdicts agree...` 逐张校验过）。
 * - `bpp` 是纯算术，两侧输入相同，容差取 1e-12。
 */
class MetricsReferenceTest {

    private val metrics = QcMetrics()

    /** 逐维相对容差；`edges` 见类注释。 */
    private val relTolerance = mapOf(
        "edges" to 0.18,
        "bpp" to 1e-12,
    )

    private val defaultRelTolerance = 0.002

    /** 绝对容差下限：避免期望值接近 0 时相对误差失去意义。 */
    private val absFloor = 1e-6

    private data class Entry(
        val file: String,
        val sourceName: String,
        val sourceW: Int,
        val sourceH: Int,
        val sizeBytes: Long,
        val width: Int,
        val height: Int,
        val expected: Map<String, Double>,
        val expectedVerdict: QcVerdict,
        val expectedReasons: List<String>,
    )

    private fun loadIndex(): List<Entry> {
        val stream = javaClass.getResourceAsStream("/s1/index.json")
            ?: error("缺少 fixture：qc/src/test/resources/s1/index.json，先跑 qc/tools/gen_s1_fixtures.py")
        val root = JSONObject(stream.bufferedReader().use { it.readText() })
        val entries = root.getJSONArray("entries")
        return (0 until entries.length()).map { i ->
            val e = entries.getJSONObject(i)
            val m = e.getJSONObject("metrics")
            Entry(
                file = e.getString("file"),
                sourceName = e.getString("source_name"),
                sourceW = e.getInt("source_w"),
                sourceH = e.getInt("source_h"),
                sizeBytes = e.getLong("size_bytes"),
                width = e.getInt("width"),
                height = e.getInt("height"),
                expected = QcMetricRow.METRIC_KEYS.associateWith { m.getDouble(it) },
                expectedVerdict = when (e.getString("verdict")) {
                    "keep" -> QcVerdict.KEEP
                    "review" -> QcVerdict.REVIEW
                    else -> QcVerdict.REJECT
                },
                expectedReasons = e.getJSONArray("reasons").let { arr ->
                    (0 until arr.length()).map { arr.getString(it) }
                },
            )
        }
    }

    private fun loadRgb(name: String, width: Int, height: Int): RgbImage {
        val stream = javaClass.getResourceAsStream("/s1/$name")
            ?: error("缺少 fixture 图片：$name")
        val bytes = stream.use { raw ->
            GZIPInputStream(raw).use { it.readBytes() }
        }
        check(bytes.size == width * height * 3) {
            "$name 像素数不符：${bytes.size} != ${width}x$height x3"
        }
        return RgbImage(width, height, bytes)
    }

    private fun relDeviation(got: Double, want: Double): Double {
        val denom = maxOf(abs(want), absFloor)
        return abs(got - want) / denom
    }

    @Test
    fun `metrics match python reference within tolerance`() {
        val entries = loadIndex()
        assertTrue("fixture 不能为空", entries.isNotEmpty())

        val rows = ArrayList<String>()
        var worstKey = ""
        var worstDev = 0.0

        for (e in entries) {
            val got = metrics.compute(
                img = loadRgb(e.file, e.width, e.height),
                sourceWidth = e.sourceW,
                sourceHeight = e.sourceH,
                fileSizeBytes = e.sizeBytes,
                name = e.file,
            )
            for (key in QcMetricRow.METRIC_KEYS) {
                val want = e.expected.getValue(key)
                val actual = got[key]
                val dev = relDeviation(actual, want)
                if (dev > worstDev) {
                    worstDev = dev
                    worstKey = key
                }
                val tol = relTolerance[key] ?: defaultRelTolerance
                rows += "%-12s %-11s python=%-14.6f kotlin=%-14.6f dev=%6.2f%% tol=%5.1f%%"
                    .format(e.sourceName, key, want, actual, dev * 100, tol * 100)
                assertTrue(
                    "${e.sourceName} 的 $key 偏差过大：python=$want kotlin=$actual " +
                        "dev=${"%.2f".format(dev * 100)}% > ${"%.1f".format(tol * 100)}%",
                    dev <= tol,
                )
            }
        }

        println("S1 指标对比（${entries.size} 张 × ${QcMetricRow.METRIC_KEYS.size} 维）：")
        rows.forEach(::println)
        println("最大偏差：$worstKey ${"%.3f".format(worstDev * 100)}%")
    }

    @Test
    fun `verdicts agree with python rules on the same metrics`() {
        // 指标一致但规则写错，端侧照样会错判；这里要求逐张、逐原因完全一致
        val entries = loadIndex()
        for (e in entries) {
            val row = metrics.compute(
                img = loadRgb(e.file, e.width, e.height),
                sourceWidth = e.sourceW,
                sourceHeight = e.sourceH,
                fileSizeBytes = e.sizeBytes,
                name = e.file,
            )
            val got = com.goolton.g520.qc.rules.QcRules.classical(row)
            assertTrue(
                "${e.sourceName} 判定不一致：python=${e.expectedVerdict}${e.expectedReasons} " +
                    "kotlin=${got.verdict}${got.reasons}",
                got.verdict == e.expectedVerdict && got.reasons == e.expectedReasons,
            )
        }
    }
}
