package com.goolton.g520.qc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImagesTest {

    @Test
    fun `rgbToGray matches opencv bt601 fixed point`() {
        assertEquals(76, ImageOps.rgbToGray(TestImages.solid(1, 1, 255, 0, 0)).at(0, 0))
        assertEquals(150, ImageOps.rgbToGray(TestImages.solid(1, 1, 0, 255, 0)).at(0, 0))
        assertEquals(29, ImageOps.rgbToGray(TestImages.solid(1, 1, 0, 0, 255)).at(0, 0))
        assertEquals(255, ImageOps.rgbToGray(TestImages.solid(1, 1, 255, 255, 255)).at(0, 0))
        assertEquals(0, ImageOps.rgbToGray(TestImages.solid(1, 1, 0, 0, 0)).at(0, 0))
    }

    @Test
    fun `resizeLongEdge truncates like python int`() {
        val img = RgbImage.uniform(1000, 750, 10, 20, 30)
        val out = ImageOps.resizeLongEdge(img, 800)
        assertEquals(800, out.width)
        assertEquals(600, out.height)
    }

    @Test
    fun `resizeLongEdge keeps small images untouched`() {
        val img = RgbImage.uniform(320, 240, 10, 10, 10)
        val out = ImageOps.resizeLongEdge(img, 800)
        assertTrue(out === img)
    }

    @Test
    fun `resizeArea averages exact 2x2 blocks`() {
        // 4x4 灰度，每个 2x2 块分别取 0/10/20/30 的平均
        val values = IntArray(16) { i ->
            val x = i % 4
            val y = i / 4
            when {
                y < 2 && x < 2 -> 0
                y < 2 -> 100
                x < 2 -> 40
                else -> 200
            }
        }
        val src = TestImages.grayWithValues(4, 4, values)
        val out = ImageOps.resizeGray(src, 2, 2)
        assertEquals(2, out.width)
        assertEquals(0, out.at(0, 0))
        assertEquals(100, out.at(1, 0))
        assertEquals(40, out.at(0, 1))
        assertEquals(200, out.at(1, 1))
    }

    @Test
    fun `resizeArea handles fractional scale`() {
        // 3x1 -> 2x1：目标 0 覆盖 [0,1.5)，目标 1 覆盖 [1.5,3)
        val src = TestImages.grayWithValues(3, 1, intArrayOf(0, 100, 200))
        val out = ImageOps.resizeGray(src, 2, 1)
        assertEquals(33, out.at(0, 0))   // (0*1 + 100*0.5) / 1.5
        assertEquals(167, out.at(1, 0))  // (100*0.5 + 200*1) / 1.5
    }

    @Test
    fun `resizeRgb keeps channel independence`() {
        val src = TestImages.solid(8, 8, 10, 20, 30)
        val out = ImageOps.resizeRgb(src, 4, 4)
        assertEquals(10, out.r(0, 0))
        assertEquals(20, out.g(0, 0))
        assertEquals(30, out.b(0, 0))
    }

    @Test
    fun `fromArgb unpacks channels`() {
        val argb = intArrayOf(
            0xFF000000.toInt(),
            0xFFFF0000.toInt(),
            0xFF00FF00.toInt(),
            0xFF0000FF.toInt(),
        )
        val img = RgbImage.fromArgb(2, 2, argb)
        assertEquals(0, img.r(0, 0))
        assertEquals(255, img.r(1, 0))
        assertEquals(0, img.g(1, 0))
        assertEquals(0, img.b(1, 0))
        assertEquals(255, img.g(0, 1))
        assertEquals(255, img.b(1, 1))
    }
}
