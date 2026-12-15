package com.goolton.g520.mvp

import com.goolton.g520.core.chart.WaveRingBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `WaveRingBuffer` 的窗口裁剪与时间戳行为。
 *
 * 新 UDP 协议下数据以 `raw` 整包到达（512 Hz、每包 256 点），
 * 图表按时间而非点数定位，这两个前提都在这里固定下来。
 */
class WaveRingBufferTest {

    private val secondNs = 1_000_000_000L

    @Test
    fun `empty 缓冲返回 0 点`() {
        val buffer = WaveRingBuffer(16)
        val values = FloatArray(16)
        val times = LongArray(16)
        assertEquals(0, buffer.fillLast(30f, values, times))
        assertTrue(buffer.snapshotLast(30f).isEmpty)
        assertEquals(0L, buffer.lastWriteNs)
    }

    @Test
    fun `窗口外的旧点被裁掉`() {
        val buffer = WaveRingBuffer(100)
        // 0..9 秒各一个点，窗口只留最后 3 秒
        for (i in 0..9) buffer.append(i.toFloat(), timeNs = i * secondNs)
        val values = FloatArray(100)
        val times = LongArray(100)
        val n = buffer.fillLast(3f, values, times)
        // 时间轴右边缘 = 9s，cutoff = 6s → 6,7,8,9，外加左边缘前最后一点 5
        assertEquals(5, n)
        assertEquals(5f, values[0], 1e-6f)
        assertEquals(6f, values[1], 1e-6f)
        assertEquals(9f, values[n - 1], 1e-6f)
    }

    @Test
    fun `窗口左边缘前会补一个点，曲线从左边界进入`() {
        val buffer = WaveRingBuffer(64)
        // 情绪节奏：1 Hz，窗口 30 s，右边缘 40s → cutoff 10s
        for (i in 0..40) buffer.append(i.toFloat(), timeNs = i * secondNs)
        val values = FloatArray(65)
        val times = LongArray(65)
        val n = buffer.fillLast(30f, values, times)
        // 补的点必须是 9s（cutoff 之前最后一个）
        assertEquals(9f, values[0], 1e-6f)
        assertEquals(9 * secondNs, times[0])
        // 窗口内第一个点仍是 10s
        assertEquals(10f, values[1], 1e-6f)
        // 9 + (10..40) = 32 点
        assertEquals(32, n)
    }

    @Test
    fun `数据不足一个窗口时全部返回`() {
        val buffer = WaveRingBuffer(64)
        // 只有 5 秒数据，窗口 30 秒：没有窗口外的点可补
        for (i in 0..5) buffer.append(i.toFloat(), timeNs = i * secondNs)
        val values = FloatArray(65)
        val times = LongArray(65)
        val n = buffer.fillLast(30f, values, times)
        assertEquals(6, n)
        assertEquals(0f, values[0], 1e-6f)
        assertEquals(5 * secondNs, times[n - 1])
    }

    @Test
    fun `环形绕回后顺序仍从旧到新`() {
        val buffer = WaveRingBuffer(8)
        for (i in 0 until 20) buffer.append(i.toFloat(), timeNs = i * secondNs)
        // fillLast 会额外带回窗口外的一个点，因此输出数组要比容量多 1
        val values = FloatArray(9)
        val times = LongArray(9)
        val n = buffer.fillLast(100f, values, times)
        // 容量 8，只剩 12..19
        assertEquals(8, n)
        assertEquals(12f, values[0], 1e-6f)
        assertEquals(19f, values[7], 1e-6f)
        for (i in 1 until n) {
            assertTrue("时间应递增：$i", times[i] > times[i - 1])
        }
    }

    @Test
    fun `右边缘等于最后一点而不是当前时间`() {
        val buffer = WaveRingBuffer(16)
        buffer.append(1f, timeNs = 5 * secondNs)
        assertEquals(5 * secondNs, buffer.lastWriteNs)
        // 即使过了很久，窗口仍以最后一点为右边缘，波形不会滑出屏幕
        val values = FloatArray(16)
        val times = LongArray(16)
        assertEquals(1, buffer.fillLast(30f, values, times))
        assertEquals(5 * secondNs, buffer.lastWriteNs)
    }

    @Test
    fun `整包写入按采样率铺开时间戳`() {
        val buffer = WaveRingBuffer(1024)
        val receiveNs = 10 * secondNs
        val samples = IntArray(256) { it }
        buffer.appendAll(samples, rateHz = 512, receiveNs = receiveNs)

        assertEquals(256, buffer.size)
        // 最后一点取到达时刻
        assertEquals(receiveNs, buffer.lastWriteNs)

        val values = FloatArray(1024)
        val times = LongArray(1024)
        val n = buffer.fillLast(30f, values, times)
        assertEquals(256, n)
        // 255 个间隔 × (1e9/512) ≈ 498 ms
        val span = times[n - 1] - times[0]
        val expectedSpan = 255L * (secondNs / 512)
        assertEquals(expectedSpan, span)
        assertTrue("整包跨度应接近 500ms，实际 $span", span in 490_000_000..500_000_000)
    }

    @Test
    fun `连续两包时间轴相接`() {
        val buffer = WaveRingBuffer(2048)
        val first = IntArray(256) { 1 }
        val secondSamples = IntArray(256) { 2 }
        buffer.appendAll(first, 512, receiveNs = 10 * secondNs)
        buffer.appendAll(secondSamples, 512, receiveNs = 10 * secondNs + secondNs / 2)

        assertEquals(512, buffer.size)
        val values = FloatArray(2048)
        val times = LongArray(2048)
        val n = buffer.fillLast(30f, values, times)
        assertEquals(512, n)
        // 第一包最后一点是 10s，第二包第一点是 10.5s - 255/512s ≈ 10.0019s，间隙很小
        val gap = times[256] - times[255]
        assertTrue("包间间隙应小于一个采样间隔的 2 倍，实际 $gap", gap < 2 * (secondNs / 512))
    }

    @Test
    fun `valueSecondsAgo 取时间最接近的点`() {
        val buffer = WaveRingBuffer(64)
        for (i in 0..10) buffer.append(i * 10f, timeNs = i * secondNs)
        val now = 10 * secondNs
        // 5 秒前应是 50
        assertEquals(50f, buffer.valueSecondsAgo(5, now)!!, 1e-6f)
    }

    @Test
    fun `valueSecondsAgo 超出误差范围返回 null`() {
        val buffer = WaveRingBuffer(16)
        buffer.append(1f, timeNs = 0)
        // 目标时刻在 49 秒前，而唯一的点在 0 秒，误差远超 1.5 秒容差
        assertNull(buffer.valueSecondsAgo(50, nowNs = 99 * secondNs))
    }

    @Test
    fun `非有限值不写入`() {
        val buffer = WaveRingBuffer(16)
        buffer.append(Float.NaN)
        buffer.append(Float.POSITIVE_INFINITY)
        assertEquals(0, buffer.size)
    }

    @Test
    fun `clear 之后回到初始状态`() {
        val buffer = WaveRingBuffer(16)
        buffer.append(1f, timeNs = secondNs)
        buffer.clear()
        assertEquals(0, buffer.size)
        assertEquals(0L, buffer.lastWriteNs)
        val values = FloatArray(16)
        val times = LongArray(16)
        assertEquals(0, buffer.fillLast(30f, values, times))
    }
}
