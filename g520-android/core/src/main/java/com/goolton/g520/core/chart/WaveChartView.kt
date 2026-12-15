package com.goolton.g520.core.chart

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.View

/**
 * 实时波形视图（§7）。
 *
 * 只负责视图层面的三件事：**帧率节流、取窗口快照、触发重绘**；
 * 具体怎么画（分桶、坐标映射、画线/画面积）全部交给 [ChartRenderer]。
 *
 * 与数据侧的约定：
 * - 数据由 `EegSession` 直接写进 [WaveRingBuffer]，本视图**不被告知**有新数据；
 *   因此重绘完全由帧率驱动，而不是由 `append()` 的脏标记驱动。
 * - 窗口与单位通过 [ChartSpec] 注入，视图本身不感知"秒"和"μV"以外的语义。
 */
class WaveChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var spec = ChartSpec()
    private var buffer: WaveRingBuffer? = null

    private val renderer = ChartRenderer()

    // 快照复用缓冲：512 Hz × 30 s = 15360 点，每帧新分配会产生约 1.9 MB/s 垃圾
    private var snapValues = FloatArray(0)
    private var snapTimes = LongArray(0)

    /**
     * 0.1–45 Hz 带通（见 [com.goolton.g520.core.eeg.EegBandpassFilter]）。
     *
     * 与 Python 验证图同算法：频域硬截断、零相位。只在 [spec] 配了
     * [ChartSpec.bandLowHz] / [ChartSpec.bandHighHz] 时启用。
     */
    private val bandFilter = com.goolton.g520.core.eeg.EegBandpassFilter()

    /** 滤波结果（未缩放，仍是 ADC 原始值域）。 */
    private var filtered = FloatArray(0)

    /**
     * 当前窗口内**带通后信号**的 RMS，单位 μV（与 [ChartSpec.valueScale] 一致）。
     *
     * 为什么要 RMS 而不是瞬时值：脑电在 512 Hz 下每个采样点都在剧烈跳动，
     * 取「最新一个点」显示出来是一个随机数，每秒都在几十 μV 之间乱窜，
     * 既读不出趋势，也没法和 PowerLab / Python 端（`rms()`）的结果对照。
     * RMS 是这一段时间内的能量水平，与 Python 验证图上的「RMS 83 μV」同口径。
     *
     * 只有配置了带通（[ChartSpec.bandLowHz]）时才有值——情绪图不计算。
     */
    @Volatile
    var windowRmsUv: Float? = null
        private set

    // 上次滤波的输入指纹：数据、点数、通带、采样率任一变化才重算
    private var filterStamp = Long.MIN_VALUE
    private var filterCount = -1
    private var filterLow = Float.NaN
    private var filterHigh = Float.NaN
    private var filterRate = Float.NaN

    private var running = false

    var showStalledMark: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    fun setSpec(spec: ChartSpec) {
        this.spec = spec
        invalidateFilter()
        invalidate()
    }

    fun setBuffer(buffer: WaveRingBuffer) {
        this.buffer = buffer
        // 按缓冲容量 + 1 分配：fillLast 会额外带回窗口左边缘前的一个点，
        // 让曲线从左边缘进入视口；之后每帧复用
        val capacity = buffer.capacity + 1
        snapValues = FloatArray(capacity)
        snapTimes = LongArray(capacity)
        filtered = FloatArray(capacity)
        invalidateFilter()
        invalidate()
    }

    /**
     * 只写缓冲，**不触发重绘**。
     *
     * 重绘节奏统一由 [scheduleNextFrame] 按 `refreshFps` 控制；
     * 若这里再 invalidate，同一帧会被画两次，帧率翻倍且与节流打架。
     */
    fun append(value: Float) {
        buffer?.append(value)
    }

    fun clear() {
        buffer?.clear()
        windowRmsUv = null
        invalidateFilter()
        invalidate()
    }

    /** 让下一帧必定重算滤波（清空、换配置、换缓冲时调用）。 */
    private fun invalidateFilter() {
        filterStamp = Long.MIN_VALUE
        filterCount = -1
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        // 约 128 KB 的 FFT 工作区，视图离开窗口就还回去
        bandFilter.release()
        invalidateFilter()
    }

    fun start() {
        running = true
        // 立刻画一帧，之后由 scheduleNextFrame 按刷新率续帧
        invalidate()
    }

    fun stop() {
        running = false
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        renderer.resize(w, h, resources.displayMetrics.density)
    }

    override fun onDraw(canvas: Canvas) {
        // 关键：这里**不做节流 return**。
        //
        // onDraw 一旦返回而不绘制，且本视图背景透明，这一帧就会露出窗口底色。
        // 10 fps 下每 100 ms 才画一次，中间 5–6 帧全空白，屏幕会以 60 Hz 在
        // 「有图 / 空白」之间切换，表现为强烈闪烁。
        //
        // 正确做法：每次进入 onDraw 都完整绘制，用 postInvalidateDelayed 控制
        // 下一帧的时机（见 scheduleNextFrame）。
        val buf = buffer ?: run { scheduleNextFrame(); return }
        if (snapValues.isEmpty()) {
            scheduleNextFrame()
            return
        }

        // 右边缘只读一次：取快照和绘制必须用同一个值。两次读取之间若有新点写进来，
        // 曲线会整体左移一格，右边空出一截（情绪 1 Hz 时实测空 39 px）。
        val rightNs = buf.lastWriteNs
        val count = buf.fillLast(spec.windowSeconds, snapValues, snapTimes, rightNs)

        // 0.1–45 Hz 带通：在**原始值域**做，之后统乘 valueScale 换成 μV。
        // 只在收到新 raw 包时重算（约 2 次/秒），10 fps 的其余帧直接复用上次结果。
        val low = spec.bandLowHz
        val high = spec.bandHighHz
        var banded = false
        if (low != null && high != null && count > 0) {
            banded = true
            if (count != filterCount ||
                rightNs != filterStamp ||
                low != filterLow ||
                high != filterHigh ||
                spec.sampleRateHz != filterRate
            ) {
                bandFilter.process(snapValues, count, spec.sampleRateHz, low, high, filtered)
                filterCount = count
                filterStamp = rightNs
                filterLow = low
                filterHigh = high
                filterRate = spec.sampleRateHz
            }
        }

        // 数值缩放（ADC 原始值 → μV）在视图侧完成，绘制核心只画已经换算好的量
        val scale = spec.valueScale
        if (banded) {
            if (scale == 1f) {
                System.arraycopy(filtered, 0, snapValues, 0, count)
            } else {
                for (i in 0 until count) snapValues[i] = filtered[i] * scale
            }
            // 顺带算窗口 RMS：此时 snapValues 已是带通后的 μV，与绘制用的是同一份数据，
            // 不额外遍历一次原始缓冲，也不产生第二个「带通实现」。
            var sum = 0.0
            for (i in 0 until count) {
                val v = snapValues[i].toDouble()
                sum += v * v
            }
            windowRmsUv = Math.sqrt(sum / count).toFloat()
        } else if (scale != 1f) {
            for (i in 0 until count) snapValues[i] *= scale
        }

        renderer.draw(canvas, spec, snapValues, snapTimes, count, rightNs)
        if (showStalledMark) renderer.drawStalledMark(canvas, spec)

        scheduleNextFrame()
    }

    /** 按刷新率安排下一帧；不用 postInvalidateOnAnimation（那是按屏幕 16 ms 刷）。 */
    private fun scheduleNextFrame() {
        if (!running) return
        val intervalMs = (1000L / spec.refreshFps.coerceAtLeast(1)).coerceAtLeast(1L)
        postInvalidateDelayed(intervalMs)
    }
}
