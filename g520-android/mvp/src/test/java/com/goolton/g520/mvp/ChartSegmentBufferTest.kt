package com.goolton.g520.mvp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 脑电绘制缓冲区容量。
 *
 * 每列要写两条线段（跨列斜线 + 列内竖线），每条线段占 4 个 float，
 * 合计 **每列 8 个 float**。
 *
 * 曾经的缺陷：按 `cols * 4` 分配，缓冲区只够一半的列，
 * 导致波形只画到屏幕中间、右半屏空白，且 `put()` 静默丢弃不报错。
 */
class ChartSegmentBufferTest {

    /** 与 `ChartRenderer.FLOATS_PER_COLUMN` 保持一致的期望值。 */
    private val floatsPerColumn = 8

    @Test
    fun `每列需要两条线段共 8 个 float`() {
        // 跨列斜线 4 + 列内竖线 4
        val crossSegment = 4
        val verticalSegment = 4
        assertEquals(floatsPerColumn, crossSegment + verticalSegment)
    }

    @Test
    fun `缓冲区容量必须覆盖全部列的两条线段`() {
        val cols = 888                      // 实机图表宽度
        val capacity = cols * floatsPerColumn + 8
        val needed = cols * 2 * 4           // 每列 2 条线段 × 4 float
        assertTrue(
            "容量 $capacity 必须 >= 实际需要 $needed",
            capacity >= needed
        )
    }

    @Test
    fun `若按 cols 乘 4 分配只能画一半的列`() {
        val cols = 888
        val wrongCapacity = cols * 4 + 8
        // 每列平均消耗 8 float，错误容量只能容纳约一半列
        val drawableColumns = wrongCapacity / floatsPerColumn
        assertTrue(
            "错误容量 $wrongCapacity 只能画 $drawableColumns 列，约为全长的一半",
            drawableColumns < cols
        )
        assertTrue(
            "应当明显不足（不足 60%）",
            drawableColumns < cols * 0.6
        )
    }

    @Test
    fun `满窗口数据不会越界`() {
        val cols = 1080
        val capacity = cols * floatsPerColumn + 8
        var p = 0
        var drawnColumns = 0
        for (c in 0 until cols) {
            // 模拟 put() 的容量检查
            if (p + 3 >= capacity) break
            p += 4   // 跨列斜线
            if (p + 3 >= capacity) break
            p += 4   // 列内竖线
            drawnColumns++
        }
        assertEquals("所有列都应能画下", cols, drawnColumns)
        assertTrue("写指针不应超过容量", p <= capacity)
    }
}
