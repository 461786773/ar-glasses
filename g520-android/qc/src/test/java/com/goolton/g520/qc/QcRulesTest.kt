package com.goolton.g520.qc

import com.goolton.g520.qc.rules.QcRules
import com.goolton.g520.qc.rules.RuleResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QcRulesTest {

    private val t = QcThresholds.photoQcD()
    private val config = QcConfig()

    @Test
    fun `good metrics stay keep`() {
        assertEquals(QcVerdict.KEEP, QcRules.classical(goodMetricRow(), t).verdict)
    }

    @Test
    fun `blur is rejected`() {
        val r = QcRules.classical(goodMetricRow().copy(grad95 = 20.0), t)
        assertEquals(QcVerdict.REJECT, r.verdict)
        assertTrue(r.reasons.contains(QcReasons.BLUR))
    }

    @Test
    fun `dark image is rejected by exposure rule`() {
        val r = QcRules.classical(goodMetricRow().copy(meanL = 40.0), t)
        assertEquals(QcVerdict.REJECT, r.verdict)
        assertTrue(r.reasons.contains(QcReasons.EXPOSURE))
    }

    @Test
    fun `overexposed image is rejected`() {
        val r = QcRules.classical(goodMetricRow().copy(over = 0.02), t)
        assertEquals(QcVerdict.REJECT, r.verdict)
        assertTrue(r.reasons.contains(QcReasons.OVEREXPOSED))
    }

    @Test
    fun `blocked or flat image is rejected`() {
        val r = QcRules.classical(goodMetricRow().copy(edges = 0.001, texture = 1.0), t)
        assertEquals(QcVerdict.REJECT, r.verdict)
        assertTrue(r.reasons.contains(QcReasons.BLOCKED_OR_FLAT))
    }

    @Test
    fun `low information image is rejected`() {
        val r = QcRules.classical(goodMetricRow().copy(entropy = 3.0, stdL = 10.0), t)
        assertEquals(QcVerdict.REJECT, r.verdict)
        assertTrue(r.reasons.contains(QcReasons.LOW_INFO))
    }

    @Test
    fun `noise pretending to be sharp is rejected`() {
        val r = QcRules.classical(goodMetricRow().copy(noiseRatio = 1.0, stdL = 20.0), t)
        assertEquals(QcVerdict.REJECT, r.verdict)
        assertTrue(r.reasons.contains(QcReasons.NOISE_AS_SHARP))
    }

    @Test
    fun `directional motion blur is rejected`() {
        val base = goodMetricRow().copy(aniso = 20.0, blockMed = 100.0)
        val r = QcRules.classical(base, t)
        assertEquals(QcVerdict.REJECT, r.verdict)
        assertTrue(r.reasons.contains(QcReasons.MOTION_BLUR))
    }

    @Test
    fun `high aniso with sharp blocks is not motion blur`() {
        val base = goodMetricRow().copy(aniso = 20.0, blockMed = 200.0)
        assertEquals(QcVerdict.KEEP, QcRules.classical(base, t).verdict)
    }

    @Test
    fun `mild blur becomes review`() {
        val r = QcRules.classical(goodMetricRow().copy(grad95 = 50.0, lapVar = 100.0), t)
        assertEquals(QcVerdict.REVIEW, r.verdict)
        assertEquals(listOf(QcReasons.MILD_BLUR), r.reasons)
    }

    @Test
    fun `model blur above threshold rejects`() {
        val r = QcRules.fuse(
            classical = RuleResult.KEEP,
            m = goodMetricRow(),
            probs = floatArrayOf(0.1f, 0.1f, 0.8f),
            config = config,
        )
        assertEquals(QcVerdict.REJECT, r.verdict)
        assertTrue(r.reasons.contains(QcReasons.MODEL_REJECT))
    }

    @Test
    fun `uncertain blur plus soft blocks rejects`() {
        val m = goodMetricRow().copy(blockMed = 40.0, sharpFrac = 0.5)
        val r = QcRules.fuse(
            classical = RuleResult.KEEP,
            m = m,
            probs = floatArrayOf(0.3f, 0.4f, 0.3f),
            config = config,
        )
        assertEquals(QcVerdict.REJECT, r.verdict)
        assertTrue(r.reasons.contains(QcReasons.MODEL_BLOCK_BLUR))
    }

    @Test
    fun `uncertain blur with sharp blocks does not reject`() {
        val m = goodMetricRow().copy(blockMed = 200.0, sharpFrac = 1.0)
        val r = QcRules.fuse(
            classical = RuleResult.KEEP,
            m = m,
            probs = floatArrayOf(0.6f, 0.1f, 0.3f),
            config = config,
        )
        assertEquals(QcVerdict.KEEP, r.verdict)
        assertTrue(r.reasons.isEmpty())
    }

    @Test
    fun `model mid probability turns keep into review`() {
        val r = QcRules.fuse(
            classical = RuleResult.KEEP,
            m = goodMetricRow(),
            probs = floatArrayOf(0.3f, 0.6f, 0.1f),
            config = config,
        )
        assertEquals(QcVerdict.REVIEW, r.verdict)
        assertEquals(listOf(QcReasons.MODEL_MID), r.reasons)
    }

    @Test
    fun `hard classical reject cannot be rescued by a confident model`() {
        val classical = RuleResult(QcVerdict.REJECT, listOf(QcReasons.BLUR))
        val r = QcRules.fuse(
            classical = classical,
            m = goodMetricRow().copy(grad95 = 10.0),
            probs = floatArrayOf(0.99f, 0.005f, 0.005f),
            config = config,
        )
        assertEquals(QcVerdict.REJECT, r.verdict)
        assertEquals(listOf(QcReasons.BLUR), r.reasons)
    }

    @Test
    fun `confident sharp model overrides classical review`() {
        val classical = RuleResult(QcVerdict.REVIEW, listOf(QcReasons.MILD_BLUR))
        val r = QcRules.fuse(
            classical = classical,
            m = goodMetricRow(),
            probs = floatArrayOf(0.9f, 0.05f, 0.05f),
            config = config,
        )
        assertEquals(QcVerdict.KEEP, r.verdict)
        assertTrue(r.reasons.isEmpty())
    }

    @Test
    fun `unconfident model keeps classical review`() {
        val classical = RuleResult(QcVerdict.REVIEW, listOf(QcReasons.MILD_BLUR))
        val r = QcRules.fuse(
            classical = classical,
            m = goodMetricRow(),
            probs = floatArrayOf(0.3f, 0.3f, 0.4f),
            config = config,
        )
        assertEquals(QcVerdict.REVIEW, r.verdict)
        assertEquals(listOf(QcReasons.MILD_BLUR), r.reasons)
    }

    @Test
    fun `forced keep overrides everything`() {
        val r = QcRules.fuse(
            classical = RuleResult(QcVerdict.REJECT, listOf(QcReasons.BLUR)),
            m = goodMetricRow(),
            probs = floatArrayOf(0f, 0f, 1f),
            config = config,
            forced = QcVerdict.KEEP,
        )
        assertEquals(QcVerdict.KEEP, r.verdict)
        assertTrue(r.reasons.isEmpty())
    }

    @Test
    fun `forced reject appends manual reason`() {
        val r = QcRules.fuse(
            classical = RuleResult.KEEP,
            m = goodMetricRow(),
            probs = floatArrayOf(1f, 0f, 0f),
            config = config,
            forced = QcVerdict.REJECT,
        )
        assertEquals(QcVerdict.REJECT, r.verdict)
        assertTrue(r.reasons.contains("人工确认废片"))
    }
}
