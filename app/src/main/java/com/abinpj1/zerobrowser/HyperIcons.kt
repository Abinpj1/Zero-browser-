package com.abinpj1.zerobrowser

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

// Small icons drawn with code on a 24 x 24 grid. No image files, so no extra app size.
class HyperIconView(context: Context, private val kind: Int, tint: Int) : View(context) {

    companion object {
        const val BACK = 0
        const val FORWARD = 1
        const val HOME = 2
        const val MENU = 3
        const val RELOAD = 4
        const val SHIELD = 5
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val arcRect = RectF(5f, 5f, 19f, 19f)

    init {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        paint.color = tint
        buildPath()
    }

    fun setTint(color: Int) {
        paint.color = color
        invalidate()
    }

    private fun buildPath() {
        when (kind) {
            BACK -> {
                path.moveTo(15f, 5f)
                path.lineTo(8f, 12f)
                path.lineTo(15f, 19f)
            }
            FORWARD -> {
                path.moveTo(9f, 5f)
                path.lineTo(16f, 12f)
                path.lineTo(9f, 19f)
            }
            HOME -> {
                path.moveTo(4f, 11f)
                path.lineTo(12f, 4f)
                path.lineTo(20f, 11f)
                path.moveTo(6f, 9.5f)
                path.lineTo(6f, 20f)
                path.lineTo(10f, 20f)
                path.lineTo(10f, 14f)
                path.lineTo(14f, 14f)
                path.lineTo(14f, 20f)
                path.lineTo(18f, 20f)
                path.lineTo(18f, 9.5f)
            }
            MENU -> {
                path.moveTo(4f, 6f)
                path.lineTo(20f, 6f)
                path.moveTo(4f, 12f)
                path.lineTo(20f, 12f)
                path.moveTo(4f, 18f)
                path.lineTo(20f, 18f)
            }
            RELOAD -> {
                path.moveTo(18f, 3.5f)
                path.lineTo(18f, 8.5f)
                path.lineTo(13f, 8.5f)
            }
            SHIELD -> {
                path.moveTo(12f, 3f)
                path.lineTo(19f, 6f)
                path.lineTo(19f, 12f)
                path.cubicTo(19f, 16.5f, 16f, 19.5f, 12f, 21f)
                path.cubicTo(8f, 19.5f, 5f, 16.5f, 5f, 12f)
                path.lineTo(5f, 6f)
                path.close()
                path.moveTo(9f, 12f)
                path.lineTo(11f, 14f)
                path.lineTo(15f, 10f)
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val availW = width - paddingLeft - paddingRight
        val availH = height - paddingTop - paddingBottom
        val size = minOf(availW, availH).toFloat()
        if (size <= 0f) return
        val s = size / 24f
        canvas.save()
        canvas.translate(paddingLeft + (availW - size) / 2f, paddingTop + (availH - size) / 2f)
        canvas.scale(s, s)
        canvas.drawPath(path, paint)
        if (kind == RELOAD) {
            canvas.drawArc(arcRect, -30f, 310f, false, paint)
        }
        canvas.restore()
    }
}
