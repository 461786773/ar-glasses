package com.goolton.g520.qc

import com.goolton.g520.qc.metrics.QcMetrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QcMetricsTest {

    private val metrics = QcMetrics()

    private fun compute(
        img: RgbImage,
        sourceWidth: Int = img.width,
        sourceHeight: Int = img.height,
        fileSize: Long = 1000L,
    ): QcMetricRow = metrics.compute(img, sourceWidth, sourceHeight, fileSize, "test.jpg")

    @Test
    fun `uniform gray has zero detail`() {
        val m = compute(TestImages.solid(64, 48, 128))
        assertEquals(0.0, m.grad95, 1e-6)
        assertEquals(0.0, m.lapVar, 1e-6)
        assertEquals(0.0, m.texture, 1e-6)
        assertEquals(0.0, m.entropy, 1e-6)
        assertEquals(0.0, m.edges, 1e-9)
        assertEquals(0.0, m.blockMed, 1e-6)
        assertEquals(0.0, m.sharpFrac, 1e-9)
        assertEquals(0.0, m.colorfulness, 1e-6)
        assertEquals(0.0, m.aniso, 1e-9)
        assertEquals(128.0, m.meanL, 1e-6)
        assertEquals(0.0, m.stdL, 1e-6)
        assertEquals(0.0, m.over, 1e-9)
        assertEquals(0.0, m.under, 1e-9)
    }

    @Test
    fun `checkerboard is sharp with maximum entropy`() {
        val m = compute(TestImages.checker(64, 64, 8))
        assertTrue("grad95 应远高于清晰阈值: ${m.grad95}", m.grad95 > 100)
        assertTrue("lapVar 应远高于清晰阈值: ${m.lapVar}", m.lapVar > 1000)
        assertEquals(1.0, m.entropy, 1e-6)
        assertTrue("edges 应有明显边缘: ${m.edges}", m.edges > 0.05)
        assertEquals(1.0, m.sharpFrac, 1e-9)
        assertTrue("blockMed 应很高: ${m.blockMed}", m.blockMed > 100)
    }

    @Test
    fun `white image is fully overexposed`() {
        val m = compute(TestImages.solid(32, 32, 255))
        assertEquals(255.0, m.meanL, 1e-6)
        assertEquals(1.0, m.over, 1e-9)
        assertEquals(0.0, m.under, 1e-9)
        assertEquals(0.0, m.entropy, 1e-6)
    }

    @Test
    fun `black image is fully underexposed`() {
        val m = compute(TestImages.solid(32, 32, 0))
        assertEquals(0.0, m.meanL, 1e-6)
        assertEquals(1.0, m.under, 1e-9)
        assertEquals(0.0, m.over, 1e-9)
    }

    @Test
    fun `bpp uses source dimensions not resized dimensions`() {
        val img = TestImages.solid(800, 600, 128)
        val m = compute(img, sourceWidth = 200, sourceHeight = 100, fileSize = 4000L)
        assertEquals(4000.0 / (200.0 * 100.0), m.bpp, 1e-9)
    }

    @Test
    fun `stripes pass the sharpness bar but have high anisotropy`() {
        val m = compute(TestImages.stripes(64, 64, 4, 60, 190))
        assertTrue("grad95: ${m.grad95}", m.grad95 > 100)
        assertTrue("aniso: ${m.aniso}", m.aniso > 12)
        assertTrue("blockMed 应够高，避免被判方向性运动模糊: ${m.blockMed}", m.blockMed > 130)
        assertTrue("meanL 居中: ${m.meanL}", m.meanL in 100.0..160.0)
        assertEquals(0.0, m.over, 1e-9)
    }

    @Test
    fun `step edge has lower edge density than checkerboard`() {
        val edge = compute(TestImages.stepEdge(64, 48, 32))
        val checker = compute(TestImages.checker(64, 64, 8))
        assertTrue(edge.edges > 0.0)
        assertTrue(edge.edges < checker.edges)
    }

    @Test
    fun `colorfulness is zero for gray and positive for colored blocks`() {
        assertEquals(0.0, compute(TestImages.solid(16, 16, 120)).colorfulness, 1e-6)
        val colored = TestImages.solid(16, 16, 200, 60, 40)
        assertTrue(compute(colored).colorfulness > 10.0)
    }

    @Test
    fun `metric vector follows fixed key order`() {
        val m = goodMetricRow()
        val v = m.vector()
        assertEquals(QcMetricRow.METRIC_KEYS.size, v.size)
        assertEquals(80f, v[0], 1e-6f)   // grad95
        assertEquals(200f, v[1], 1e-6f)  // lap_var
        assertEquals(0.5f, v[16], 1e-6f) // bpp
    }
}
