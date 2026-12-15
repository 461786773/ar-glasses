package com.goolton.g520.core.chart

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import kotlin.math.roundToInt

/**
 * 波形绘制核心（§7）。
 *
 * 与 [WaveChartView] 的分工：
 *
 * | 职责 | 谁负责 |
 * | --- | --- |
 * | 生命周期、帧率节流、触发重绘 | [WaveChartView] |
 * | 分桶、坐标映射、画线/画面积 | 本类 |
 *
 * 本类**不持有 View 引用、不调用 invalidate**，只做一次纯绘制，
 * 因此分桶与坐标映射等逻辑可以在 JVM 侧独立验证。
 *
 * ## 绘制要点
 *
 * - 横坐标按**时间**映射：`x = (t - 左边缘) / 窗口 × 图宽`。
 *   左边缘是 `最后一点 - 窗口`；数据不足一个窗口时贴到最老一点（[ChartWindow]），
 *   因此曲线从第 1 秒起就铺满整宽，不会「左边空一半」。右边缘取最后一点时间，
 *   断流时波形不动（§7.3）。
 * - min-max 按像素列分桶，桶内竖线 + **跨桶斜线**，否则 `drawLines` 会画成一排
 *   悬空竖线（像条形码）。
 * - 桶内起点要**就近接**上一桶末值，否则桶边界出现人为锯齿。
 */
internal class ChartRenderer {

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val endDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    // 每列（像素桶）的聚合结果，避免每帧分配
    private var colLo = FloatArray(0)
    private var colHi = FloatArray(0)
    private var colFirst = FloatArray(0)
    private var colUsed = BooleanArray(0)
    /** 每列最后一个采样点的时间（ns），用于判断时间缺口 */
    private var colTime = LongArray(0)
    private var segmentBuffer = FloatArray(0)

    private val linePath = Path()
    private val fillPath = Path()
    private var gradientHeight = -1

    private var width = 0
    private var height = 0
    private var density = 1f

    /** 尺寸或密度变化时重建分桶数组；返回 true 表示有变化。 */
    fun resize(width: Int, height: Int, density: Float): Boolean {
        if (this.width == width && this.height == height && this.density == density) return false
        this.width = width
        this.height = height
        this.density = density
        val cols = width.coerceAtLeast(2)
        colLo = FloatArray(cols)
        colHi = FloatArray(cols)
        colFirst = FloatArray(cols)
        colUsed = BooleanArray(cols)
        colTime = LongArray(cols)
        // 每列最多写两条线段：跨列斜线 + 列内竖线，各占 4 个 float。
        // 曾按 cols*4 分配，导致缓冲区只够画一半的列，右半屏永远画不出来。
        segmentBuffer = FloatArray(cols * FLOATS_PER_COLUMN + 8)
        gradientHeight = -1
        return true
    }

    /**
     * 画一帧。
     *
     * @param values 已按 `spec.valueScale` 缩放过的采样值
     * @param times  与 [values] 对齐的纳秒时间戳
     * @param count  有效点数
     * @param rightNs 窗口右边缘（预览数据为最后一点时间）
     */
    fun draw(
        canvas: Canvas,
        spec: ChartSpec,
        values: FloatArray,
        times: LongArray,
        count: Int,
        rightNs: Long
    ) {
        if (width <= 0 || height <= 0) return
        applyPaint(spec)
        if (gradientHeight != height) buildGradient(spec, height)

        drawGrid(canvas)
        if (count < 2) return

        val w = width
        val h = height

        // ---- 纵轴范围 ----
        val (yMin, range) = computeYRange(spec, values, count)

        // ---- 时间 → 列 ----
        val cols = colLo.size
        java.util.Arrays.fill(colUsed, false)
        val windowNs = (spec.windowSeconds * 1_000_000_000f).toLong().coerceAtLeast(1L)
        // 数据不足一个窗口时：左边界贴到最老一点，跨度换成实际数据跨度，
        // 于是有多少数据就铺满多少宽度（见 ChartWindow）。
        val leftNs = ChartWindow.leftEdgeNs(rightNs, windowNs, times[0])
        val spanNs = ChartWindow.spanNs(rightNs, windowNs, times[0])
        val widthF = (w - 1).toFloat()

        for (i in 0 until count) {
            val t = times[i]
            var frac = (t - leftNs).toFloat() / spanNs
            if (frac < 0f) frac = 0f
            if (frac > 1f) frac = 1f
            val col = (frac * (cols - 1)).roundToInt().coerceIn(0, cols - 1)
            val v = values[i]
            if (!colUsed[col]) {
                colUsed[col] = true
                colLo[col] = v
                colHi[col] = v
                colFirst[col] = v
            } else {
                if (v < colLo[col]) colLo[col] = v
                if (v > colHi[col]) colHi[col] = v
            }
            colTime[col] = t
        }

        fun xOf(col: Int): Float = if (cols == 1) 0f else col * (widthF / (cols - 1))

        /**
         * 判断第 col 列与上一有数据的列之间是否存在「时间缺口」。
         *
         * 缺口来源有两种，都表现为时间跨度异常：
         * - 情绪包 `valid=false`（算法没输出），根本没有写进缓冲
         * - 网络丢包
         *
         * 超过 [ChartSpec.gapThresholdMs] 就认为数据不连续，曲线应断开，
         * 而不是用一条直线把两端连起来伪造连续性（D12）。
         */
        fun gapBefore(col: Int): Boolean {
            var prev = col - 1
            while (prev >= 0 && !colUsed[prev]) prev--
            if (prev < 0) return false
            val gapMs = (colTime[col] - colTime[prev]) / 1_000_000L
            return gapMs > spec.gapThresholdMs
        }
        /**
         * 值 → y 像素。上下各留 [EDGE_INSET_DP] 的内边距。
         *
         * 不留内边距时，量程端点（例如固定 0–100 时的 0）会正好落在视图边界上，
         * 1.5dp 描边有一半被裁掉，看起来像「曲线消失」。固定量程的情绪图尤其明显：
         * `valid=false` 按 0 落点后曲线贴着底边，几乎看不见。
         */
        val inset = dp(EDGE_INSET_DP)
        val topEdge = inset
        val bottomEdge = (h - inset).coerceAtLeast(topEdge + 1f)

        fun yOf(value: Float): Float {
            if (range <= 0f) return (topEdge + bottomEdge) / 2f
            val ratio = ((value - yMin) / range).coerceIn(0f, 1f)
            return bottomEdge - ratio * (bottomEdge - topEdge)
        }

        if (spec.sameXInBucket) {
            drawOscilloscope(canvas, cols, ::xOf, ::yOf)
        } else {
            drawEnvelope(canvas, cols, spec, ::xOf, ::yOf, ::gapBefore)
        }
    }

    /** 画末端空心圆（断流标记）。需在 [draw] 之后调用，复用最后一次的坐标。 */
    fun drawStalledMark(canvas: Canvas, spec: ChartSpec) {
        if (lastX.isNaN()) return
        applyPaint(spec)
        canvas.drawCircle(lastX, lastY, dp(3f), endDotPaint)
    }

    private var lastX = Float.NaN
    private var lastY = Float.NaN

    // ---------- 纵轴 ----------

    private fun computeYRange(spec: ChartSpec, values: FloatArray, count: Int): Pair<Float, Float> {
        var minV = Float.MAX_VALUE
        var maxV = -Float.MAX_VALUE
        for (i in 0 until count) {
            val v = values[i]
            if (v < minV) minV = v
            if (v > maxV) maxV = v
        }
        val fixedMin = spec.fixedMinY
        val fixedMax = spec.fixedMaxY
        var yMin = fixedMin ?: minV
        var yMax = fixedMax ?: maxV
        if (fixedMin == null || fixedMax == null) {
            var pad = (yMax - yMin) * 0.10f
            if (pad < 1e-4f) pad = 1f
            if (fixedMin == null) yMin -= pad
            if (fixedMax == null) yMax += pad
            if (yMax - yMin < 1e-4f) {
                yMin -= 1f
                yMax += 1f
            }
        }
        return yMin to (yMax - yMin)
    }

    // ---------- 网格 ----------

    private fun drawGrid(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawLine(0f, 0f, w, 0f, gridPaint)
        canvas.drawLine(0f, h / 2f, w, h / 2f, gridPaint)
        canvas.drawLine(0f, h - 1f, w, h - 1f, gridPaint)
    }

    // ---------- 脑电：竖向区间 + 跨桶斜线 ----------

    /**
     * 示波器画法：每列画一段竖向 min-max 区间，并在列与列之间补斜线。
     *
     * 两个必须点：
     * 1. **必须补跨列斜线**。`drawLines` 每 4 个 float 是一条独立线段，
     *    只写「(x,min),(x,max)」会得到一排悬空竖线，像条形码。
     * 2. **列内起点要就近接**上一列出口，否则桶边界会出现人为锯齿。
     */
    private fun drawOscilloscope(
        canvas: Canvas,
        cols: Int,
        xOf: (Int) -> Float,
        yOf: (Float) -> Float
    ) {
        var p = 0
        var prevX = Float.NaN
        var prevY = 0f
        lastX = Float.NaN
        lastY = 0f

        fun put(x1: Float, y1: Float, x2: Float, y2: Float) {
            // 容量已在 resize 时按 cols*FLOATS_PER_COLUMN 备足；
            // 这里若真的越界说明公式有误，宁可截断也不写坏内存。
            if (p + 3 >= segmentBuffer.size) return
            segmentBuffer[p++] = x1
            segmentBuffer[p++] = y1
            segmentBuffer[p++] = x2
            segmentBuffer[p++] = y2
        }

        for (c in 0 until cols) {
            if (!colUsed[c]) continue
            val x = xOf(c)
            val yLo = yOf(colLo[c])
            val yHi = yOf(colHi[c])
            val yFirst = yOf(colFirst[c])
            // 跨桶斜线：没有它 drawLines 只会画出一排悬空竖线
            if (!prevX.isNaN()) put(prevX, prevY, x, yFirst)
            // 桶内竖线：起点就近接上一桶末值，避免边界锯齿
            val firstAtBottom = colFirst[c] < (colLo[c] + colHi[c]) / 2f
            if (firstAtBottom) {
                put(x, yLo, x, yHi)
                prevY = yHi
            } else {
                put(x, yHi, x, yLo)
                prevY = yLo
            }
            prevX = x
            lastX = x
            lastY = yFirst
        }
        if (p >= 4) canvas.drawLines(segmentBuffer, 0, p, linePaint)
    }

    // ---------- 情绪：平滑包络 + 渐变面积 ----------

    /**
     * 趋势线画法：沿每列顶部连成平滑曲线，遇到时间缺口**断开**。
     *
     * 断开规则见 [ChartSpec.gapThresholdMs]：`valid=false` 的包不写入缓冲，
     * 时间轴会出现空洞；用直线把两端连起来等于伪造连续性（D12 明确要求留空）。
     *
     * 填充面积时也只填充每段连续区间的下方，不跨越空洞。
     *
     * ## 面积必须跟着曲线走
     *
     * 曾经的实现是 `moveTo(段起点, 最后一点的 y) → 底边 → 回到段尾`，
     * 顶部两点都用**最后一点**的 y，于是填充块是一个矩形：曲线左段很低时，
     * 它下方依然按右端的高值填，看起来「一半有底、一半空着」。
     * 现在填充路径与描边路径同步 `quadTo`，顶部严格贴曲线。
     */
    private fun drawEnvelope(
        canvas: Canvas,
        cols: Int,
        spec: ChartSpec,
        xOf: (Int) -> Float,
        yOf: (Float) -> Float,
        gapBefore: (Int) -> Boolean
    ) {
        val h = height.toFloat()
        lastX = Float.NaN
        lastY = 0f

        linePath.reset()
        fillPath.reset()
        var started = false
        var lastXLocal = 0f
        var lastTop = 0f
        var hasGap = false

        /** 开始一段：线从 (x,y) 起；填充从底边竖直连到 (x,y)。 */
        fun startSegment(x: Float, y: Float) {
            linePath.moveTo(x, y)
            if (spec.fill) {
                fillPath.moveTo(x, h)
                fillPath.lineTo(x, y)
            }
            started = true
            lastXLocal = x
            lastTop = y
        }

        /** 结束当前连续段：把面积沿底边收回来。 */
        fun closeSegment() {
            if (!started) return
            if (spec.fill) {
                fillPath.lineTo(lastXLocal, h)
                fillPath.close()
            }
            started = false
        }

        for (c in 0 until cols) {
            if (!colUsed[c]) continue
            val x = xOf(c)
            val y = yOf(colHi[c])
            val gap = started && gapBefore(c)
            if (!started || gap) {
                if (gap) {
                    closeSegment()
                    hasGap = true
                }
                startSegment(x, y)
            } else {
                val cx = (lastXLocal + x) / 2f
                val cy = (lastTop + y) / 2f
                linePath.quadTo(cx, cy, x, y)
                if (spec.fill) fillPath.quadTo(cx, cy, x, y)
                lastXLocal = x
                lastTop = y
            }
        }
        closeSegment()
        if (linePath.isEmpty) return

        if (spec.fill) canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, linePaint)

        lastX = lastXLocal
        lastY = lastTop
        lastHasGap = hasGap
    }

    /** 上一帧是否出现过数据缺口，供界面提示「等待算法输出」时参考。 */
    var lastHasGap: Boolean = false
        private set

    // ---------- Paint 与渐变 ----------

    private fun applyPaint(spec: ChartSpec) {
        linePaint.color = spec.lineColor
        linePaint.strokeWidth = dp(spec.lineWidthDp)
        gridPaint.color = spec.gridColor
        gridPaint.strokeWidth = dp(1f)
        endDotPaint.color = spec.lineColor
        endDotPaint.strokeWidth = dp(1.5f)
    }

    private fun buildGradient(spec: ChartSpec, h: Int) {
        gradientHeight = h
        if (!spec.fill || h <= 0) return
        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            spec.fillStartColor, spec.fillEndColor, Shader.TileMode.CLAMP
        )
    }

    private fun dp(value: Float): Float = value * density

    private companion object {
        /**
         * 每列占用的 float 数：跨列斜线 4 + 列内竖线 4。
         *
         * `drawLines` 每 4 个 float 是一条独立线段，因此两条线段共 8 个。
         */
        const val FLOATS_PER_COLUMN = 8

        /** 曲线与视图上下边界的最小间距，避免描边被裁。 */
        const val EDGE_INSET_DP = 2f
    }
}
