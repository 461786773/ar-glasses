package com.goolton.g520.glasses

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** 以佩戴者为中心，红点表示车辆相对位置。上方为前方。 */
class FindCarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var distanceMeters: Int = 28
        private set
    var bearingDegrees: Float = 32f
        private set

    private val rangeMeters = 50f
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#335A6570")
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val selfPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val carPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF3B30")
        style = Paint.Style.FILL
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 28f
        textAlign = Paint.Align.CENTER
    }

    fun setVehicle(distanceMeters: Int, bearingDegrees: Float) {
        this.distanceMeters = distanceMeters
        this.bearingDegrees = bearingDegrees
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(width, height) * 0.38f
        canvas.drawColor(Color.BLACK)
        canvas.drawCircle(cx, cy, radius, ringPaint)
        canvas.drawCircle(cx, cy, radius / 2f, ringPaint)
        canvas.drawCircle(cx, cy, 6f, selfPaint)

        val scale = radius / rangeMeters
        val radians = Math.toRadians(bearingDegrees.toDouble())
        val carX = cx + (sin(radians) * distanceMeters * scale).toFloat()
        val carY = cy - (cos(radians) * distanceMeters * scale).toFloat()
        canvas.drawCircle(carX, carY, 12f, carPaint)
        canvas.drawText("车辆距离 ${distanceMeters} 米", cx, height - 16f, labelPaint)
    }
}
