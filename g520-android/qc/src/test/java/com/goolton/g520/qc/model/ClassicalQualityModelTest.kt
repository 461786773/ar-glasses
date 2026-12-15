package com.goolton.g520.qc.model

import com.goolton.g520.qc.QcConfig
import com.goolton.g520.qc.QcMetricRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClassicalQualityModelTest {

    private val model = ClassicalQualityModel()

    private fun metrics(
        grad95: Double = 60.0,
        lapVar: Double = 70.0,
        sharpFrac: Double = 0.8,
    ): FloatArray {
        val row = QcMetricRow(
            file = "x.jpg",
            grad95 = grad95,
            lapVar = lapVar,
            tenengrad = 1.0,
            meanL = 128.0,
            stdL = 40.0,
            over = 0.0,
            under = 0.0,
            entropy = 7.0,
            edges = 0.03,
            texture = 8.0,
            colorfulness = 20.0,
            noiseRatio = 0.2,
            aniso = 1.0,
            blockMed = 120.0,
            sharpFrac = sharpFrac,
            fine = 1.0,
            bpp = 0.5,
        )
        return row.vector()
    }

    @Test
    fun `output is three class probabilities`() {
        val p = model.predict(listOf(ModelInput(FloatArray(3 * 192 * 192), metrics()))).first()
        assertEquals(3, p.size)
        assertEquals(3, model.classCount)
    }

    @Test
    fun `only p_sharp is populated so the model never vetoes`() {
        val p = model.predict(listOf(ModelInput(FloatArray(1), metrics()))).first()
        assertEquals(0f, p[1], 0f)
        assertEquals(0f, p[2], 0f)
        assertTrue("p_sharp 越界：${p[0]}", p[0] in 0f..1f)
    }

    @Test
    fun `sharper photo scores higher`() {
        val blurry = model.predict(listOf(ModelInput(FloatArray(1), metrics(8.0, 12.0, 0.1)))).first()[0]
        val mid = model.predict(listOf(ModelInput(FloatArray(1), metrics(57.0, 64.0, 0.7)))).first()[0]
        val sharp = model.predict(listOf(ModelInput(FloatArray(1), metrics(200.0, 400.0, 0.95)))).first()[0]
        assertTrue("$blurry !< $mid", blurry < mid)
        assertTrue("$mid !< $sharp", mid < sharp)
    }

    @Test
    fun `review threshold lands near one half`() {
        // grad95/lap_var 恰好等于 review 阈值时，q≈1，p≈0.5
        val atThreshold = model.predict(listOf(ModelInput(FloatArray(1), metrics(57.0, 64.0, 1.0)))).first()[0]
        assertEquals(0.5f, atThreshold, 0.1f)
    }

    @Test
    fun `inputs whose metrics are missing are rejected loudly`() {
        val e = runCatching { model.predict(listOf(ModelInput(FloatArray(3), FloatArray(2)))) }
            .exceptionOrNull()
        assertTrue("应当抛 IllegalArgumentException，实际 $e", e is IllegalArgumentException)
    }

    @Test
    fun `classicalOnly config disables the model confident override`() {
        val config = QcConfig.classicalOnly()
        // pSharpConfident 必须大于任何合法概率，否则会把 review 提升成 keep
        assertTrue(config.pSharpConfident > 1f)
        assertEquals(com.goolton.g520.qc.ClassicalQcProfile.COS_THR, config.cosThr, 0f)
        assertTrue(config.useClassicalRules)
    }
}
