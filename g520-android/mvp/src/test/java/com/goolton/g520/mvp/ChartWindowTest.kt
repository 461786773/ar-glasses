package com.goolton.g520.mvp

import com.goolton.g520.core.chart.ChartWindow
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 图表时间窗口左边界。
 *
 * 背景（2026-12-10 Pad 实机回放）：数据不足一个窗口时，按「右边缘 - 窗口」
 * 定位会让曲线只占右侧——6 s 时情绪图填充 13%、脑电图 19%，16 s 时 47% / 52%，
 * 看起来就是「卡片里一半空着」。
 */
class ChartWindowTest {

    private val secondNs = 1_000_000_000L

    @Test
    fun `数据不足一个窗口时从最老一点开始`() {
        // 只采到 5 秒，窗口 30 秒
        val left = ChartWindow.leftEdgeNs(
            rightNs = 5 * secondNs,
            windowNs = 30 * secondNs,
            oldestNs = 0L,
        )
        assertEquals("左边界应贴到第一点，曲线从 x=0 开始", 0L, left)
    }

    @Test
    fun `数据够一个窗口后恢复滑动`() {
        val left = ChartWindow.leftEdgeNs(
            rightNs = 60 * secondNs,
            windowNs = 30 * secondNs,
            oldestNs = 20 * secondNs,
        )
        assertEquals(30 * secondNs, left)
    }

    @Test
    fun `窗口内最老一点永远画在最左端`() {
        // 1 Hz 情绪点最坏晚 1 秒进窗：仍以窗口起点为左边界，
        // 由 fillLast 补回的窗口外那一点负责填满这 1 秒
        val left = ChartWindow.leftEdgeNs(
            rightNs = 31 * secondNs,
            windowNs = 30 * secondNs,
            oldestNs = 1 * secondNs,
        )
        assertEquals(1 * secondNs, left)
    }

    @Test
    fun `恰好等于窗口边界时仍按窗口定位`() {
        val left = ChartWindow.leftEdgeNs(
            rightNs = 30 * secondNs,
            windowNs = 30 * secondNs,
            oldestNs = 0L,
        )
        assertEquals(0L, left)
    }

    @Test
    fun `跨度随数据量增长，数据够窗口后固定为窗口长度`() {
        // 满窗口：跨度 = 窗口
        assertEquals(
            30 * secondNs,
            ChartWindow.spanNs(60 * secondNs, 30 * secondNs, 20 * secondNs),
        )
        // 只有 5 秒数据：跨度 = 5 秒 → 曲线铺满整宽
        assertEquals(
            5 * secondNs,
            ChartWindow.spanNs(5 * secondNs, 30 * secondNs, 0L),
        )
        // 数据不足窗口且最老点与右边缘重合时，跨度兜底为 1ns，避免除零
        assertEquals(
            1L,
            ChartWindow.spanNs(7 * secondNs, 30 * secondNs, 7 * secondNs),
        )
    }
}
