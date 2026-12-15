package com.goolton.g520.mvp

import com.goolton.g520.core.chart.ChartSizing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 图表高度自适应：应用可用高度 ÷ 6，并钳在 [100dp, 190dp]。
 *
 * 基准来自实机实测：HUAWEI EML-AL00 应用区高 2159 px @3x，
 * 360 px = 120 dp，与设计稿图表高度一致。
 */
class ChartSizingTest {

    private val density = 3f

    @Test
    fun `本机应用区 2159px 得到 120dp`() {
        val px = ChartSizing.chartHeightPx(2159, density, landscape = false)
        assertEquals(359, px)                      // 2159/6 = 359.8 → 截断 359
        assertEquals(119.7f, px / density, 0.4f)   // 约 120 dp
    }

    @Test
    fun `高屏按比例变大`() {
        val mid = ChartSizing.chartHeightPx(2159, density, false)
        val tall = ChartSizing.chartHeightPx(2400, density, false)
        assertTrue("更高的屏应得到更高的图表：$tall vs $mid", tall > mid)
    }

    @Test
    fun `矮屏按比例变小`() {
        val mid = ChartSizing.chartHeightPx(2159, density, false)
        val short = ChartSizing.chartHeightPx(1836, density, false)
        assertTrue("更矮的屏应得到更矮的图表：$short vs $mid", short < mid)
    }

    @Test
    fun `极小屏被下限托住`() {
        // 应用区只有 300px 时，÷6 = 50px，低于 100dp(300px) 下限
        val px = ChartSizing.chartHeightPx(300, density, false)
        assertEquals((ChartSizing.PORTRAIT_MIN_DP * density).toInt(), px)
    }

    @Test
    fun `极大屏被上限封住`() {
        // 4000px ÷ 6 = 666px，超过 190dp(570px) 上限
        val px = ChartSizing.chartHeightPx(4000, density, false)
        assertEquals((ChartSizing.PORTRAIT_MAX_DP * density).toInt(), px)
    }

    @Test
    fun `横屏高度明显大于竖屏`() {
        val portrait = ChartSizing.chartHeightPx(2159, density, false)
        val landscape = ChartSizing.chartHeightPx(1080, density, true)  // 横屏时高度是短边
        assertTrue("横屏应更高：$landscape vs $portrait", landscape > portrait)
    }

    @Test
    fun `横屏同样受上下限约束`() {
        val px = ChartSizing.chartHeightPx(400, density, true)
        assertEquals((ChartSizing.LANDSCAPE_MIN_DP * density).toInt(), px)
    }

    @Test
    fun `非法输入返回 0`() {
        assertEquals(0, ChartSizing.chartHeightPx(0, density, false))
        assertEquals(0, ChartSizing.chartHeightPx(-100, density, false))
        assertEquals(0, ChartSizing.chartHeightPx(2159, 0f, false))
    }

    @Test
    fun `相同物理尺寸在不同密度下 dp 结果一致`() {
        // 同一块 640dp 高的屏幕：2x → 1280px，3x → 1920px
        val at2x = ChartSizing.chartHeightDp(1280, 2f, false)
        val at3x = ChartSizing.chartHeightDp(1920, 3f, false)
        assertEquals("相同 dp 屏幕应得到相同 dp 结果", at2x, at3x, 0.5f)
        assertTrue("应约等于 640/6 ≈ 106.7dp，实际 $at2x", at2x in 105f..108f)
    }

    @Test
    fun `比例常量为六分之一`() {
        assertEquals(1f / 6f, ChartSizing.PORTRAIT_RATIO, 1e-9f)
        assertEquals(100, ChartSizing.PORTRAIT_MIN_DP)
        assertEquals(190, ChartSizing.PORTRAIT_MAX_DP)
    }
}
