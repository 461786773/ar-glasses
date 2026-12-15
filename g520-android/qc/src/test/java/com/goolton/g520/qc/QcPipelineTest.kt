package com.goolton.g520.qc

import com.goolton.g520.qc.model.ModelInput
import com.goolton.g520.qc.model.QualityModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QcPipelineTest {

    private val clear = floatArrayOf(0.92f, 0.05f, 0.03f)

    private class FakeModel(private val probs: List<FloatArray>) : QualityModel {
        var calls = 0
        override val classCount: Int = 3
        override val description: String = "fake:D:test"

        override fun predict(inputs: List<ModelInput>): List<FloatArray> = inputs.map {
            val p = probs[minOf(calls, probs.lastIndex)]
            calls++
            p
        }
    }

    private class FakeSource(
        private val images: Map<String, RgbImage>,
        private val failOn: Set<String> = emptySet(),
    ) : QcImageSource {
        var loadCount = 0

        override fun load(input: QcInput): DecodedImage? {
            loadCount++
            if (input.fileName in failOn) return null
            val img = images[input.fileName] ?: return null
            return DecodedImage(img, img.width, img.height, 10_000L)
        }
    }

    private class FakeEncoder(private val vectors: Map<String, FloatArray>) : EventEncoder {
        override fun encodeBatch(items: List<EncodeInput>): List<FloatArray> = items.map {
            vectors[it.fileName] ?: floatArrayOf(0f, 0f, 1f)
        }
    }

    private fun inputs() = listOf(
        QcInput("a1.jpg", "/a1.jpg", 10_000L, 1_000L),
        QcInput("a2.jpg", "/a2.jpg", 10_000L, 6_000L),
        QcInput("blur1.jpg", "/blur1.jpg", 10_000L, 7_000L),
        QcInput("b1.jpg", "/b1.jpg", 10_000L, 11_000L),
        QcInput("blur2.jpg", "/blur2.jpg", 10_000L, 21_000L),
    )

    private fun images(): Map<String, RgbImage> = mapOf(
        "a1.jpg" to TestImages.stripes(64, 64),
        "a2.jpg" to TestImages.stripes(64, 64),
        "blur1.jpg" to TestImages.solid(64, 48, 128),
        "b1.jpg" to TestImages.stripes(64, 64),
        "blur2.jpg" to TestImages.solid(64, 48, 128),
    )

    private fun encoder() = FakeEncoder(
        mapOf(
            "a1.jpg" to floatArrayOf(1f, 0f),
            "a2.jpg" to floatArrayOf(0.99f, 0.05f),
            "b1.jpg" to floatArrayOf(0f, 1f),
        )
    )

    @Test
    fun `pipeline rejects blurry photos and groups the rest`() {
        val pipeline = QcPipeline(
            model = FakeModel(List(5) { clear }),
            encoder = encoder(),
        )
        val result = pipeline.analyze(inputs(), FakeSource(images()))

        assertEquals(5, result.items.size)
        assertEquals(listOf("blur1.jpg", "blur2.jpg"), result.rejected.map { it.fileName })
        assertEquals(2, result.events.size)
        assertEquals(setOf("a1.jpg", "a2.jpg"), result.events[0].files.toSet())
        assertEquals(listOf("b1.jpg"), result.events[1].files)

        val byFile = result.byFile()
        assertEquals(0, byFile.getValue("a1.jpg").eventIndex)
        assertEquals(0, byFile.getValue("a2.jpg").eventIndex)
        assertEquals(1, byFile.getValue("b1.jpg").eventIndex)
        assertNull(byFile.getValue("blur1.jpg").eventIndex)
        assertNull(byFile.getValue("blur2.jpg").eventIndex)
    }

    @Test
    fun `jpeg decode failure is skipped instead of failing the run`() {
        val pipeline = QcPipeline(
            model = FakeModel(List(5) { clear }),
            encoder = encoder(),
        )
        val result = pipeline.analyze(inputs(), FakeSource(images(), failOn = setOf("a2.jpg")))

        assertEquals(4, result.items.size)
        assertNull(result.byFile()["a2.jpg"])
        // a1 与 b1 不再相似，各自成组
        assertEquals(2, result.events.size)
    }

    @Test
    fun `cache avoids decode and inference on the second run`() {
        val cache = QcCache()
        val source = FakeSource(images())
        val pipeline = QcPipeline(FakeModel(List(5) { clear }), encoder = encoder())

        val first = pipeline.analyze(inputs(), source, cache)
        val loadsAfterFirst = source.loadCount
        assertTrue("首轮应至少解码一次", loadsAfterFirst > 0)
        assertEquals(2, first.events.size)

        val second = pipeline.analyze(inputs(), source, cache)
        assertEquals(loadsAfterFirst, source.loadCount)
        assertEquals(2, second.events.size)
        assertEquals(first.rejected.map { it.fileName }, second.rejected.map { it.fileName })
    }

    @Test
    fun `bad list forces reject with manual reason`() {
        val config = QcConfig(badList = setOf("a1.jpg"))
        val pipeline = QcPipeline(
            model = FakeModel(List(5) { clear }),
            encoder = encoder(),
            config = config,
        )
        val result = pipeline.analyze(inputs(), FakeSource(images()))

        val a1 = result.byFile().getValue("a1.jpg")
        assertEquals(QcVerdict.REJECT, a1.verdict)
        assertTrue(a1.reasons.contains("人工确认废片"))
        assertNull(a1.eventIndex)
    }

    @Test
    fun `params hash is stable across items`() {
        val pipeline = QcPipeline(FakeModel(List(5) { clear }), encoder = encoder())
        val result = pipeline.analyze(inputs(), FakeSource(images()))
        val hashes = result.items.map { it.paramsHash }.toSet()
        assertEquals(1, hashes.size)
        assertNotNull(hashes.first())
        assertTrue(hashes.first().isNotBlank())
    }

    @Test
    fun `without encoder only quality verdicts are produced`() {
        val pipeline = QcPipeline(FakeModel(List(5) { clear }), encoder = null)
        val result = pipeline.analyze(inputs(), FakeSource(images()))
        assertTrue(result.events.isEmpty())
        assertTrue(result.items.all { it.eventIndex == null })
        assertEquals(2, result.rejected.size)
    }

    @Test
    fun `empty input is a no-op`() {
        val model = FakeModel(listOf(clear))
        val pipeline = QcPipeline(model, encoder = encoder())
        val result = pipeline.analyze(emptyList(), FakeSource(emptyMap()))
        assertTrue(result.items.isEmpty())
        assertTrue(result.events.isEmpty())
        // 断言「没调用模型」而不是「耗时 0」——后者受 JIT/调度影响会偶发失败
        assertEquals(0, model.calls)
    }

    @Test
    fun `progress reports every input`() {
        val pipeline = QcPipeline(FakeModel(List(5) { clear }), encoder = encoder())
        var last = 0
        var calls = 0
        pipeline.analyze(inputs(), FakeSource(images())) { done, total ->
            assertEquals(inputs().size, total)
            last = done
            calls++
        }
        assertEquals(inputs().size, last)
        assertTrue(calls >= inputs().size)
    }
}
