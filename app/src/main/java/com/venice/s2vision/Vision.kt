package com.venice.s2vision

import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

object Vision {

    data class Box(val l: Float, val t: Float, val r: Float, val b: Float) {
        val cx: Float get() = (l + r) / 2f
        val cy: Float get() = (t + b) / 2f
        val area: Float get() = (r - l) * (b - t)
    }

    private val rgba = Mat()
    private val rgb = Mat()
    private val hsv = Mat()
    private val mask = Mat()
    private val mask2 = Mat()
    private val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))

    @Synchronized
    fun detect(bmp: Bitmap, minArea: Double, hMin: Int, hMax: Int, sMin: Int, vMin: Int): List<Box> {
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        if (w < 16f || h < 16f) return emptyList()

        Utils.bitmapToMat(bmp, rgba)
        Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
        Imgproc.cvtColor(rgb, hsv, Imgproc.COLOR_RGB2HSV)

        // Не даём sMin=0/vMin=0 ловить серые стены и HUD
        val sFloor = sMin.coerceAtLeast(110).toDouble()
        val vFloor = vMin.coerceAtLeast(100).toDouble()

        if (hMin <= hMax) {
            Core.inRange(
                hsv,
                Scalar(hMin.toDouble(), sFloor, vFloor),
                Scalar(hMax.toDouble(), 255.0, 255.0),
                mask
            )
        } else {
            // красный контур врага переходит через 0/180
            Core.inRange(
                hsv,
                Scalar(0.0, sFloor, vFloor),
                Scalar(hMax.toDouble(), 255.0, 255.0),
                mask
            )
            Core.inRange(
                hsv,
                Scalar(hMin.toDouble(), sFloor, vFloor),
                Scalar(180.0, 255.0, 255.0),
                mask2
            )
            Core.bitwise_or(mask, mask2, mask)
        }

        Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, kernel)
        Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_OPEN, kernel)

        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(mask, contours, Mat(), Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)

        val out = ArrayList<Box>()
        for (c in contours) {
            val r: Rect = Imgproc.boundingRect(c)
            c.release()

            if (r.area() < minArea) continue

            val l = r.x.toFloat()
            val t = r.y.toFloat()
            val bw = r.width.toFloat()
            val bh = r.height.toFloat()
            val rr = l + bw
            val bb = t + bh

            // Отсекаем верхний HUD/счёт, нижнее оружие/кнопки и правый верх
            if (bb < h * 0.16f) continue
            if (t > h * 0.78f) continue
            if (rr < w * 0.22f && bb < h * 0.35f) continue // миникарта
            if (l > w * 0.78f && t < h * 0.45f) continue  // верхние кнопки/киллфид

            // Силуэт человека: вертикальный, не слишком широкий/узкий
            if (bh < h * 0.10f) continue
            if (bh > h * 0.75f) continue
            if (bw < w * 0.025f) continue
            if (bw > w * 0.40f) continue

            val aspect = bw / bh
            if (aspect < 0.18f || aspect > 1.1f) continue

            out.add(Box(l, t, rr, bb))
        }

        // Оставляем максимум 8 самых крупных кандидатов
        out.sortByDescending { it.area }
        return if (out.size > 8) out.subList(0, 8) else out
    }
}
