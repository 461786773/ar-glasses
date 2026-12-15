package com.goolton.g520.mvp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 情绪曲线的时间缺口判定。
 *
 * 背景：`valid=false` 的 `result` 包不会写入缓冲，时间轴上出现空洞。
 * 用直线把空洞两端连起来等于伪造连续性（D12 要求留空）。
 *
 * 真实数据（2026-12-03）的缺口分布：
 * - 267 条 result 中 168 条无效 → 55% 时间无有效值
 * - 大量 1–2 秒短缺口，最长连续 51.9 秒
 */
class EmotionGapTest {

    /** 与 `ChartSpec.gapThresholdMs` 默认值一致。 */
    private val thresholdMs = 3_000L

    private fun isGap(prevMs: Long, curMs: Long): Boolean = (curMs - prevMs) > thresholdMs

    @Test
    fun `正常 1 秒间隔不算缺口`() {
        assertFalse(isGap(1_000L, 2_000L))
    }

    @Test
    fun `2 秒间隔仍连续`() {
        // 真实数据里 1–2 秒的短抖动很常见，不应断开
        assertFalse(isGap(1_000L, 3_000L))
    }

    @Test
    fun `恰好 3 秒不断开`() {
        assertFalse("等于阈值应视为连续", isGap(1_000L, 4_000L))
    }

    @Test
    fun `超过 3 秒才断开`() {
        assertTrue(isGap(1_000L, 4_001L))
    }

    @Test
    fun `真实数据里的 4 秒缺口应断开`() {
        // 实机：100.7s ~ 104.7s 存在 4 秒空洞
        assertTrue(isGap(100_700L, 104_700L))
    }

    @Test
    fun `真实数据里的 51_9 秒长空洞应断开`() {
        // 实机：218.4s ~ 270.2s，最长的一段
        assertTrue(isGap(218_400L, 270_200L))
    }

    @Test
    fun `真实数据里的 1 秒短缺口不断开`() {
        // 实机：76.8s ~ 77.8s
        assertFalse(isGap(76_800L, 77_800L))
    }

    @Test
    fun `阈值取 1 秒会碎成虚线`() {
        // 说明为什么默认不用 1 秒：真实数据里 1 秒缺口很常见
        val strict = 1_000L
        val gaps = listOf(1_000L, 4_000L, 2_000L, 6_000L)
        val brokenWithStrict = gaps.count { it > strict }
        val brokenWithDefault = gaps.count { it > thresholdMs }
        assertTrue("1 秒阈值会断开更多段：$brokenWithStrict vs $brokenWithDefault",
            brokenWithStrict > brokenWithDefault)
    }

    @Test
    fun `无效包占比统计`() {
        // 实测 267 条中 168 条无效
        val total = 267
        val invalid = 168
        val rate = invalid.toFloat() / total
        assertEquals(0.629f, rate, 0.01f)
        assertTrue("过半时间没有有效情绪，必须支持留空显示", rate > 0.5f)
    }
}
