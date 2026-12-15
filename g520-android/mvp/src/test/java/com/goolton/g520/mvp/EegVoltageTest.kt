package com.goolton.g520.mvp

import com.goolton.g520.core.eeg.EegVoltage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 电压换算：1.8V 总跨度 ÷ 增益 2000 ÷ 4096 格 = 0.2197265625 μV/格。
 *
 * 端点校验基于真实抓包：`samples` 取值范围 `-2048 ~ 2047`。
 */
class EegVoltageTest {

    @Test
    fun `每格电压为 0_2197265625 微伏`() {
        assertEquals(0.2197265625, EegVoltage.MICROVOLTS_PER_COUNT, 1e-15)
    }

    @Test
    fun `每格微伏等于 900 除以 4096`() {
        // 精确性：该值可被二进制精确表示，不存在浮点误差
        assertEquals(900.0 / 4096.0, EegVoltage.MICROVOLTS_PER_COUNT, 1e-15)
    }

    @Test
    fun `满刻度计数是 4096`() {
        assertEquals(4096, EegVoltage.FULL_SCALE_COUNTS)
        assertEquals(1 shl EegVoltage.ADC_BITS, EegVoltage.FULL_SCALE_COUNTS)
    }

    @Test
    fun `增益为 2000 且电极侧总跨度为 900 微伏`() {
        assertEquals(2000.0, EegVoltage.CHIP_GAIN, 1e-9)
        assertEquals(900.0, EegVoltage.FULL_SCALE_SPAN_UV, 1e-9)
    }

    @Test
    fun `负满量程 -2048 对应 -450 微伏`() {
        assertEquals(-450.0, EegVoltage.toMicrovolts(-2048f), 1e-9)
    }

    @Test
    fun `正满量程 2047 略小于 450 微伏`() {
        val uv = EegVoltage.toMicrovolts(2047f)
        assertEquals(449.78, uv, 0.01)
        assertTrue("必须小于 450，否则说明除数或增益用错了", uv < 450.0)
    }

    @Test
    fun `零点对应 0 微伏`() {
        assertEquals(0.0, EegVoltage.toMicrovolts(0f), 1e-12)
    }

    @Test
    fun `实测中位数落在脑电合理量级`() {
        // 实测 |raw| 中位数 177 → 约 38.9 μV，属典型脑电幅度
        val uv = EegVoltage.toMicrovolts(177f)
        assertEquals(38.9, uv, 0.02)
        assertTrue("应落在 10~80 μV 的脑电常见区间", uv in 10.0..80.0)
    }

    @Test
    fun `毫伏与微伏相差 1000 倍`() {
        val raw = 177f
        assertEquals(
            EegVoltage.toMicrovolts(raw) / 1000.0,
            EegVoltage.toMillivolts(raw),
            1e-15
        )
    }

    @Test
    fun `伏特是微伏的百万分之一`() {
        val raw = 2047f
        assertEquals(
            EegVoltage.toMicrovolts(raw) / 1_000_000.0,
            EegVoltage.toVolts(raw),
            1e-18
        )
    }

    @Test
    fun `格式化保留一位小数并带微伏单位`() {
        assertEquals("38.9 μV", EegVoltage.format(177f))
        assertEquals("-450.0 μV", EegVoltage.format(-2048f))
        assertEquals("0.0 μV", EegVoltage.format(0f))
    }

    @Test
    fun `空值与非有限值显示占位符`() {
        assertEquals("—", EegVoltage.format(null))
        assertEquals("—", EegVoltage.format(Float.NaN))
        assertEquals("—", EegVoltage.format(Float.POSITIVE_INFINITY))
    }

    @Test
    fun `不会出现负零`() {
        val text = EegVoltage.format(-0.0f)
        assertTrue("实际：$text", !text.startsWith("-"))
    }

    @Test
    fun `坐标轴范围留 10 百分比余量`() {
        val range = EegVoltage.axisRangeUv(-2048f, 2047f)
        assertTrue("应有值", range != null)
        val (lo, hi) = range!!
        assertTrue("下界应低于 -450", lo < -450f)
        assertTrue("上界应高于 449", hi > 449f)
    }

    @Test
    fun `坐标轴范围对非法输入返回 null`() {
        assertEquals(null, EegVoltage.axisRangeUv(Float.NaN, 1f))
        assertEquals(null, EegVoltage.axisRangeUv(10f, -10f))
    }

    @Test
    fun `若漏掉增益会放大约 2000 倍`() {
        // 反向校验：确保换算里确实除了 CHIP_GAIN
        val withoutGainUv = EegVoltage.FULL_SCALE_SPAN_V * 1_000_000.0 / EegVoltage.FULL_SCALE_COUNTS
        val withGainUv = EegVoltage.MICROVOLTS_PER_COUNT
        assertEquals(2000.0, withoutGainUv / withGainUv, 1e-6)
    }

    @Test
    fun `若误用 2048 做除数会让跨度翻倍`() {
        val wrongSpanUv = EegVoltage.FULL_SCALE_SPAN_UV / 2048.0 * EegVoltage.FULL_SCALE_COUNTS
        assertEquals("误用 2048 时 4096 格映射成 1800 μV", 1800.0, wrongSpanUv, 1e-9)
        assertEquals("正确应为 900 μV", 900.0, EegVoltage.FULL_SCALE_SPAN_UV, 1e-9)
    }
}
