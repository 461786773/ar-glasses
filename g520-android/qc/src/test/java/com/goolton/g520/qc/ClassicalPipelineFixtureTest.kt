package com.goolton.g520.qc

import com.goolton.g520.qc.cluster.DctThumbnailEncoder
import com.goolton.g520.qc.model.ClassicalQualityModel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.GZIPInputStream

/**
 * 无模型流水线的端到端测试：真实照片 → 判废 → 聚类。
 *
 * 用的是 S1 那套 fixture（800 长边、逐像素等于 Python 看到的输入），
 * 因此除了「解码」以外，整条链路都是生产代码。
 */
class ClassicalPipelineFixtureTest {

    private data class Fixture(
        val name: String,
        val sizeBytes: Long,
        val rgb: RgbImage,
    )

    private fun fixtures(): List<Fixture> {
        val stream = javaClass.getResourceAsStream("/s1/index.json") ?: return emptyList()
        val entries = JSONObject(stream.bufferedReader().use { it.readText() }).getJSONArray("entries")
        return (0 until entries.length()).map { i ->
            val e = entries.getJSONObject(i)
            val w = e.getInt("width")
            val h = e.getInt("height")
            val bytes = javaClass.getResourceAsStream("/s1/${e.getString("file")}")!!
                .use { raw -> GZIPInputStream(raw).use { it.readBytes() } }
            Fixture(e.getString("source_name"), e.getLong("size_bytes"), RgbImage(w, h, bytes))
        }
    }

    @Test
    fun `pipeline runs end to end and clusters similar photos`() {
        val items = fixtures()
        if (items.isEmpty()) return

        val byName = items.associateBy { it.name }
        val source = object : QcImageSource {
            override fun load(input: QcInput): DecodedImage? {
                val f = byName[input.fileName] ?: return null
                return DecodedImage(
                    rgb = f.rgb,
                    sourceWidth = f.rgb.width,
                    sourceHeight = f.rgb.height,
                    fileSizeBytes = f.sizeBytes,
                )
            }
        }

        val pipeline = QcPipeline(
            model = ClassicalQualityModel(),
            encoder = DctThumbnailEncoder(),
            config = QcConfig.classicalOnly(),
        )
        // 全部放在同一个会话内（间隔 2 秒），这样分组只由外观决定
        val inputs = items.mapIndexed { i, f ->
            QcInput(f.name, "/fixture/${f.name}", f.sizeBytes, takenAtMs = 1_000L + i * 2_000L)
        }

        val result = pipeline.analyze(inputs, source)

        println("端到端结果：")
        for (qc in result.items.sortedBy { it.fileName }) {
            println(
                "  ${qc.fileName}  verdict=${qc.verdict}  pSharp=%.3f  event=%s  %s"
                    .format(qc.pSharp, qc.eventIndex, qc.reasons)
            )
        }
        println("  事件组数=${result.events.size}  分组=${result.events.map { it.files.size }}")

        assertEquals(inputs.size, result.items.size)
        assertTrue("废片必须带原因", result.items.filter { it.verdict == QcVerdict.REJECT }
            .all { it.reasons.isNotEmpty() })
        // 存活图必须都被分进某个事件组
        val survivors = result.items.count { it.verdict != QcVerdict.REJECT }
        assertEquals(survivors, result.events.sumOf { it.files.size })
        // 至少存在一个多图事件组：4 张连拍的那组必须被合并，否则等于没做聚类
        assertTrue(
            "没有形成任何多图事件组：${result.events.map { it.files.size }}",
            result.events.any { it.files.size > 1 },
        )
    }
}
