package com.goolton.g520.core.highlight

import com.goolton.g520.core.model.PhotoItem
import com.goolton.g520.qc.EventGroup
import com.goolton.g520.qc.PhotoQc
import com.goolton.g520.qc.QcMetricRow
import com.goolton.g520.qc.QcVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HighlighterTest {

    private fun metrics(): QcMetricRow = QcMetricRow(
        file = "x.jpg",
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

    private fun photo(name: String, tMs: Long, emotion: Int? = 90): PhotoItem = PhotoItem(
        localPath = "/tmp/$name",
        fileName = name,
        mediaId = null,
        photoId = null,
        takenAtMs = tMs,
        emotion = emotion,
        latitude = null,
        longitude = null,
        metaOk = true,
    )

    private fun qc(
        name: String,
        verdict: QcVerdict = QcVerdict.KEEP,
        pSharp: Float = 0.5f,
        tMs: Long = 0,
    ): PhotoQc = PhotoQc(
        fileName = name,
        sizeBytes = 1L,
        takenAtMs = tMs,
        verdict = verdict,
        pSharp = pSharp,
        pMid = 0.05f,
        pBlur = 0.05f,
        reasons = emptyList(),
        metrics = metrics(),
        algo = "D",
        paramsHash = "hash",
    )

    @Test
    fun `emotion wins over sharpness`() {
        val photos = listOf(photo("a.jpg", 1000, 99), photo("b.jpg", 2000, 90))
        val qcMap = mapOf("a.jpg" to qc("a.jpg", pSharp = 0.1f), "b.jpg" to qc("b.jpg", pSharp = 0.99f))
        val events = listOf(EventGroup(0, listOf("a.jpg", "b.jpg"), 1000, 2000))

        val result = Highlighter.select(photos, qcMap, events)
        assertEquals(listOf("a.jpg"), result.picked.map { it.fileName })
    }

    @Test
    fun `pSharp breaks emotion ties`() {
        val photos = listOf(photo("a.jpg", 1000, 95), photo("b.jpg", 2000, 95))
        val qcMap = mapOf("a.jpg" to qc("a.jpg", pSharp = 0.4f), "b.jpg" to qc("b.jpg", pSharp = 0.9f))
        val events = listOf(EventGroup(0, listOf("a.jpg", "b.jpg"), 1000, 2000))

        assertEquals(listOf("b.jpg"), Highlighter.select(photos, qcMap, events).picked.map { it.fileName })
    }

    @Test
    fun `missing emotion always loses to a judged photo`() {
        val photos = listOf(photo("a.jpg", 1000, null), photo("b.jpg", 2000, 10))
        val qcMap = mapOf("a.jpg" to qc("a.jpg", pSharp = 0.99f), "b.jpg" to qc("b.jpg", pSharp = 0.1f))
        val events = listOf(EventGroup(0, listOf("a.jpg", "b.jpg"), 1000, 2000))

        assertEquals(listOf("b.jpg"), Highlighter.select(photos, qcMap, events).picked.map { it.fileName })
    }

    @Test
    fun `rejected photos never enter the result`() {
        val photos = listOf(photo("a.jpg", 1000, 99), photo("b.jpg", 2000, 90))
        val qcMap = mapOf(
            "a.jpg" to qc("a.jpg", verdict = QcVerdict.REJECT, pSharp = 0.99f),
            "b.jpg" to qc("b.jpg", pSharp = 0.1f),
        )
        val events = listOf(EventGroup(0, listOf("a.jpg", "b.jpg"), 1000, 2000))

        val result = Highlighter.select(photos, qcMap, events)
        assertEquals(listOf("b.jpg"), result.picked.map { it.fileName })
        assertEquals(1, result.filtered)
    }

    @Test
    fun `photos without qc record are excluded`() {
        val photos = listOf(photo("a.jpg", 1000, 99), photo("ghost.jpg", 2000, 99))
        val qcMap = mapOf("a.jpg" to qc("a.jpg", pSharp = 0.1f))
        val events = listOf(EventGroup(0, listOf("a.jpg", "ghost.jpg"), 1000, 2000))

        val result = Highlighter.select(photos, qcMap, events)
        assertEquals(listOf("a.jpg"), result.picked.map { it.fileName })
        assertEquals(1, result.candidates)
    }

    @Test
    fun `perEventMax collapses photos within ten seconds`() {
        val photos = listOf(
            photo("p0.jpg", 0, 95),
            photo("p1.jpg", 5_000, 95),
            photo("p2.jpg", 60_000, 95),
        )
        val qcMap = mapOf(
            "p0.jpg" to qc("p0.jpg", pSharp = 0.5f),
            "p1.jpg" to qc("p1.jpg", pSharp = 0.9f),
            "p2.jpg" to qc("p2.jpg", pSharp = 0.6f),
        )
        val events = listOf(EventGroup(0, listOf("p0.jpg", "p1.jpg", "p2.jpg"), 0, 60_000))

        val result = Highlighter.select(photos, qcMap, events, Highlighter.Config(perEventMax = 2))
        assertEquals(2, result.picked.size)
        assertEquals(setOf("p1.jpg", "p2.jpg"), result.picked.map { it.fileName }.toSet())
    }

    @Test
    fun `deterministic tie break by fileName`() {
        val photos = listOf(photo("b.jpg", 1000, 95), photo("a.jpg", 1000, 95))
        val qcMap = mapOf("a.jpg" to qc("a.jpg", pSharp = 0.5f), "b.jpg" to qc("b.jpg", pSharp = 0.5f))
        val events = listOf(EventGroup(0, listOf("b.jpg", "a.jpg"), 1000, 1000))

        assertEquals(listOf("a.jpg"), Highlighter.select(photos, qcMap, events).picked.map { it.fileName })
    }

    @Test
    fun `earlier shot wins when emotion and sharpness tie`() {
        val photos = listOf(photo("late.jpg", 9000, 95), photo("early.jpg", 1000, 95))
        val qcMap = mapOf(
            "late.jpg" to qc("late.jpg", pSharp = 0.5f),
            "early.jpg" to qc("early.jpg", pSharp = 0.5f),
        )
        val events = listOf(EventGroup(0, listOf("late.jpg", "early.jpg"), 1000, 9000))

        assertEquals(listOf("early.jpg"), Highlighter.select(photos, qcMap, events).picked.map { it.fileName })
    }

    @Test
    fun `result is sorted newest first`() {
        val photos = listOf(photo("old.jpg", 1000), photo("new.jpg", 9000))
        val qcMap = mapOf("old.jpg" to qc("old.jpg"), "new.jpg" to qc("new.jpg"))
        val events = listOf(
            EventGroup(0, listOf("old.jpg"), 1000, 1000),
            EventGroup(1, listOf("new.jpg"), 9000, 9000),
        )

        val result = Highlighter.select(photos, qcMap, events)
        assertEquals(listOf("new.jpg", "old.jpg"), result.picked.map { it.fileName })
        assertEquals(2, result.events)
    }

    @Test
    fun `perEventMax one keeps exactly one per event`() {
        val photos = (0..3).map { photo("p$it.jpg", it * 1000L, 90 + it) }
        val qcMap = photos.associate { it.fileName to qc(it.fileName) }
        val events = listOf(EventGroup(0, photos.map { it.fileName }, 0, 3000))

        val result = Highlighter.select(photos, qcMap, events)
        assertEquals(1, result.picked.size)
        assertEquals("p3.jpg", result.picked.first().fileName)
    }

    @Test
    fun `empty events falls back to a single best photo`() {
        val photos = listOf(photo("a.jpg", 0, 80), photo("b.jpg", 5000, 95), photo("c.jpg", 10_000, 90))
        val qcMap = photos.associate { it.fileName to qc(it.fileName) }

        val result = Highlighter.select(photos, qcMap, emptyList())
        assertEquals(listOf("b.jpg"), result.picked.map { it.fileName })
    }

    @Test
    fun `maxResults truncates`() {
        val photos = (0..4).map { photo("p$it.jpg", it * 1000L) }
        val qcMap = photos.associate { it.fileName to qc(it.fileName) }
        val events = photos.mapIndexed { i, p -> EventGroup(i, listOf(p.fileName), i * 1000L, i * 1000L) }

        val result = Highlighter.select(photos, qcMap, events, Highlighter.Config(maxResults = 2))
        assertEquals(2, result.picked.size)
        assertTrue(result.picked.all { it.fileName in photos.map { p -> p.fileName } })
    }
}
