package com.goolton.g520.phone.ui.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 大图手势：双指缩放（上限 5×）、双击 2× 与 1× 切换、缩放态拖拽；
 * 未缩放时左右滑动翻页。缩放态禁止翻页（§6.5）。
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    var onTap: (() -> Unit)? = null
    var onZoomChanged: ((percent: Int) -> Unit)? = null
    var onSwipe: ((direction: Int) -> Unit)? = null

    private val matrix = Matrix()
    private var baseScale = 1f
    private var currentScale = 1f

    private var lastX = 0f
    private var lastY = 0f

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val next = (currentScale * detector.scaleFactor).coerceIn(baseScale, baseScale * MAX_SCALE)
            val factor = next / currentScale
            currentScale = next
            matrix.postScale(factor, factor, detector.focusX, detector.focusY)
            imageMatrix = matrix
            clampTranslation()
            notifyZoom()
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onTap?.invoke()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (drawable == null) return false
            val target = if (currentScale > baseScale * 1.05f) baseScale else baseScale * 2f
            val factor = target / currentScale
            currentScale = target
            matrix.postScale(factor, factor, e.x, e.y)
            imageMatrix = matrix
            clampTranslation()
            notifyZoom()
            return true
        }

        override fun onFling(
            e1: MotionEvent?,
            e2: MotionEvent,
            velocityX: Float,
            velocityY: Float
        ): Boolean {
            if (e1 == null) return false
            if (currentScale > baseScale * 1.05f) return false
            val dx = e2.x - e1.x
            if (abs(dx) < SWIPE_MIN_PX) return false
            onSwipe?.invoke(if (dx < 0) 1 else -1)
            return true
        }
    })

    init {
        scaleType = ScaleType.MATRIX
    }

    fun show(bitmap: Bitmap) {
        setImageBitmap(bitmap)
        post { resetToFit() }
    }

    fun resetToFit() {
        val drawable = drawable ?: return
        if (width == 0 || height == 0) return
        val dw = drawable.intrinsicWidth.toFloat()
        val dh = drawable.intrinsicHeight.toFloat()
        if (dw <= 0f || dh <= 0f) return
        baseScale = min(width / dw, height / dh)
        currentScale = baseScale
        matrix.reset()
        matrix.postScale(baseScale, baseScale)
        matrix.postTranslate(
            (width - dw * baseScale) / 2f,
            (height - dh * baseScale) / 2f
        )
        imageMatrix = matrix
        notifyZoom()
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        post { resetToFit() }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scaleDetector.isInProgress && currentScale > baseScale * 1.01f) {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    matrix.postTranslate(dx, dy)
                    imageMatrix = matrix
                    clampTranslation()
                }
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> performClick()
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun clampTranslation() {
        val drawable = drawable ?: return
        val values = FloatArray(9)
        matrix.getValues(values)
        val scale = values[Matrix.MSCALE_X]
        val dispW = drawable.intrinsicWidth * scale
        val dispH = drawable.intrinsicHeight * scale
        val transX = values[Matrix.MTRANS_X]
        val transY = values[Matrix.MTRANS_Y]

        val minX: Float
        val maxX: Float
        if (dispW <= width) {
            minX = (width - dispW) / 2f
            maxX = minX
        } else {
            minX = width - dispW
            maxX = 0f
        }
        val minY: Float
        val maxY: Float
        if (dispH <= height) {
            minY = (height - dispH) / 2f
            maxY = minY
        } else {
            minY = height - dispH
            maxY = 0f
        }
        val newX = transX.coerceIn(minX, maxX)
        val newY = transY.coerceIn(minY, maxY)
        if (newX != transX || newY != transY) {
            matrix.postTranslate(newX - transX, newY - transY)
            imageMatrix = matrix
        }
    }

    private fun notifyZoom() {
        val percent = if (baseScale <= 0f) 100 else ((currentScale / baseScale) * 100).toInt()
        onZoomChanged?.invoke(max(100, percent))
    }

    private companion object {
        const val MAX_SCALE = 5f
        const val SWIPE_MIN_PX = 120f
    }
}
