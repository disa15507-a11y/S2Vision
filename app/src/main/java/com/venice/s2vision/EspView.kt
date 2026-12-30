package com.venice.s2vision

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

class EspView(context: Context) : View(context) {
    var imgW: Int = 1
    var imgH: Int = 1
    var thickness: Float = 3f
    var lines: Boolean = true
    var color: Int = Color.GREEN
    var boxes: List<Vision.Box> = emptyList()

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    init {
        setWillNotDraw(false)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f || imgW <= 0 || imgH <= 0) return

        val sx = vw / imgW
        val sy = vh / imgH
        paint.color = color
        paint.strokeWidth = thickness

        val cxScreen = vw / 2f
        val cyScreen = vh / 2f

        for (b in boxes) {
            val l = b.l * sx
            val t = b.t * sy
            val r = b.r * sx
            val bt = b.b * sy
            canvas.drawRect(l, t, r, bt, paint)
            if (lines) {
                val bcx = (l + r) / 2f
                val bcy = (t + bt) / 2f
                canvas.drawLine(bcx, bcy, cxScreen, cyScreen, paint)
            }
        }
    }
}
