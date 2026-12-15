package com.goolton.g520.core.chart

import kotlin.math.abs

/**
 * 单写单读的波形环形缓冲。
 *
 * 写入来自 UDP 线程，读取来自 UI 线程。写指针 [writePos] 用 @Volatile 发布，
 * 读端只复制快照，不做原地消费；单个点的撕裂对波形没有可见影响。
 *
 * 每个点带一个单调时间戳。窗口按「最后一点往前 N 秒」裁剪，**不是按点数**：
 * 包率从 25 Hz 变到 58 Hz 时窗口仍是 30 秒；数据不足窗口时快照只含已有部分，
 * 由图表把左边界贴到最老一点铺满整宽（见 [ChartWindow]）。
 */
class WaveRingBuffer(capacity: Int) {

    private val values = FloatArray(capacity)
    private val timesNs = LongArray(capacity)

    @Volatile
    private var writePos = 0

    @Volatile
    private var count = 0

    /** 最近一次追加的系统纳秒，用于判断断流与定位窗口右边缘。 */
    @Volatile
    var lastWriteNs: Long = 0L
        private set

    val size: Int get() = count
    val capacity: Int get() = values.size

    fun append(value: Float, timeNs: Long = System.nanoTime()) {
        if (!value.isFinite()) return
        val pos = writePos
        values[pos] = value
        timesNs[pos] = timeNs
        lastWriteNs = timeNs
        var next = pos + 1
        if (next >= values.size) next = 0
        writePos = next
        val size = count
        if (size < values.size) count = size + 1
    }

    /**
     * 批量追加一段等间隔采样（`raw` 包整包写入）。
     *
     * 时间戳按 [rateHz] 倒推：最后一个采样点取 [receiveNs]，前面依次往前推。
     * 这样一包 256 点正好铺满 500 ms，与 512 Hz 的固件时间轴对齐。
     */
    fun appendAll(samples: IntArray, rateHz: Int, receiveNs: Long = System.nanoTime()) {
        if (samples.isEmpty()) return
        val rate = rateHz.coerceAtLeast(1)
        val stepNs = 1_000_000_000L / rate
        val n = samples.size
        for (i in 0 until n) {
            val value = samples[i].toFloat()
            if (!value.isFinite()) continue
            val timeNs = receiveNs - (n - 1 - i) * stepNs
            val pos = writePos
            values[pos] = value
            timesNs[pos] = timeNs
            lastWriteNs = timeNs
            var next = pos + 1
            if (next >= values.size) next = 0
            writePos = next
            val size = count
            if (size < values.size) count = size + 1
        }
    }

    fun clear() {
        writePos = 0
        count = 0
        lastWriteNs = 0L
    }

    /**
     * 取最后一点往前 [windowSeconds] 秒的数据，写入调用方提供的数组，返回有效点数。
     *
     * 供图表每帧调用：不分配内存，避免 15360 点规模下的 GC 抖动（§7.5）。
     * [outValues] / [outTimes] 长度需不小于 `capacity + 1`（见下）。
     *
     * ## 为什么多带一个窗口外的点
     *
     * 只取 `time >= cutoff` 的点时，窗口内最老的一点未必正好落在左边缘：
     * 情绪 1 Hz 采样，最坏情况下第一个点晚 1 秒进窗，那条曲线就永远差一截
     * （30 s 窗口差 3%，5 s 窗口差 20%，实测 36 s 时仍空 32 px）。
     *
     * 这里额外带回 **cutoff 之前最后一个点**，由 [ChartRenderer] 把它的 x 钳到 0，
     * 曲线就从左边缘真实地「进入」视口，而不是从半空开始。
     * 点本身是真实采样值，不是伪造的。
     *
     * @param rightNs 窗口右边缘。默认取 [lastWriteNs]；图表传自己读到的同一个值，
     *   避免「取快照」与「绘制」之间又写进一个点导致曲线整体左移一格。
     */
    fun fillLast(
        windowSeconds: Float,
        outValues: FloatArray,
        outTimes: LongArray,
        rightNs: Long = lastWriteNs
    ): Int {
        val total = count
        if (total == 0) return 0
        require(outValues.size > total && outTimes.size > total) {
            "输出数组容量不足：${outValues.size} <= $total"
        }

        val cutoff = rightNs - (windowSeconds * 1_000_000_000f).toLong()
        val start = if (total < values.size) 0 else writePos

        var n = 0
        var beforeCutoff = -1
        for (i in 0 until total) {
            val idx = (start + i) % values.size
            if (timesNs[idx] < cutoff) {
                // 记下最后一个窗口外的点，等窗口内第一个点出现时补进去
                beforeCutoff = idx
                continue
            }
            if (beforeCutoff >= 0) {
                outValues[n] = values[beforeCutoff]
                outTimes[n] = timesNs[beforeCutoff]
                n++
                beforeCutoff = -1
            }
            outValues[n] = values[idx]
            outTimes[n] = timesNs[idx]
            n++
        }
        return n
    }

    /**
     * 取最后一点往前 [windowSeconds] 秒的数据，按时间从旧到新。
     *
     * 右边缘固定为最后一点的时间，而不是 `System.nanoTime()`：断流时波形保持不动
     * （§7.3），不会随着时间流逝滑出屏幕。
     */
    fun snapshotLast(windowSeconds: Float): Snapshot {
        val total = count
        if (total == 0) return Snapshot(FloatArray(0), 0, LongArray(0), 0L)

        val last = lastWriteNs
        val cutoff = last - (windowSeconds * 1_000_000_000f).toLong()
        val start = if (total < values.size) 0 else writePos

        val outValues = FloatArray(total)
        val outTimes = LongArray(total)
        var n = 0
        for (i in 0 until total) {
            val idx = (start + i) % values.size
            if (timesNs[idx] < cutoff) continue
            outValues[n] = values[idx]
            outTimes[n] = timesNs[idx]
            n++
        }
        return Snapshot(outValues, n, outTimes, last)
    }

    /** 倒着数第 [indexFromEnd] 个点（0 = 最新）。 */
    fun valueFromEnd(indexFromEnd: Int): Float? {
        val total = count
        if (indexFromEnd < 0 || indexFromEnd >= total) return null
        val idx = ((writePos - 1 - indexFromEnd) % values.size + values.size) % values.size
        return values[idx]
    }

    /** 距最新点 [secondsAgo] 秒（找时间最接近的一点）的值；超出 1.5 s 误差返回 null。 */
    fun valueSecondsAgo(secondsAgo: Int, nowNs: Long = System.nanoTime()): Float? {
        if (count == 0) return null
        val target = nowNs - secondsAgo * 1_000_000_000L
        var best: Float? = null
        var bestGap = Long.MAX_VALUE
        val total = count
        val start = if (total < values.size) 0 else writePos
        for (i in 0 until total) {
            val idx = (start + i) % values.size
            val gap = abs(timesNs[idx] - target)
            if (gap < bestGap) {
                bestGap = gap
                best = values[idx]
            }
        }
        return if (bestGap <= 1_500_000_000L) best else null
    }

    class Snapshot(
        val values: FloatArray,
        val size: Int,
        val times: LongArray,
        /** 窗口右边缘，等于最后一点的时间。 */
        val lastNs: Long
    ) {
        val isEmpty: Boolean get() = size == 0
    }
}
