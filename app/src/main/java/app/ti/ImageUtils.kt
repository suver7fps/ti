package app.ti

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

object ImageUtils {
    const val YELLOW = 0xFFFFD600.toInt()

    fun dateText(date: Date): String = SimpleDateFormat("dd.MM.yyyy", Locale.US).format(date)

    /** Draws the small yellow date in the bottom-left corner of a canvas of size w×h. */
    fun drawDate(canvas: Canvas, w: Int, h: Int, date: Date) {
        val margin = w * 0.03f
        drawLabel(canvas, dateText(date), margin, h - margin, h * 0.022f)
    }

    /** Small yellow text with a soft shadow. [x] is its left edge, or the right one if [right]. */
    fun drawLabel(canvas: Canvas, text: String, x: Float, baseline: Float, size: Float, right: Boolean = false, alpha: Float = 1f) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = YELLOW
            this.alpha = (255 * alpha).toInt()
            textSize = size
            textAlign = if (right) Paint.Align.RIGHT else Paint.Align.LEFT
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setShadowLayer(size * 0.15f, 0f, 0f, Color.argb((0xAA * alpha).toInt(), 0, 0, 0))
        }
        canvas.drawText(text, x, baseline, p)
    }

    fun watermark(src: Bitmap, date: Date): Bitmap {
        val b = src.copy(Bitmap.Config.ARGB_8888, true)
        drawDate(Canvas(b), b.width, b.height, date)
        return b
    }

    /** Edge map of a photo: cyan lines on transparent background, at reduced resolution. */
    fun contour(src: Bitmap): Bitmap {
        val w = min(540, src.width)
        val h = src.height * w / src.width
        val small = Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== src) small.recycle()

        var g = FloatArray(w * h) { i ->
            val c = px[i]
            0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)
        }
        repeat(2) { g = boxBlur(g, w, h, 2) }

        val mag = FloatArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val gx = -g[i - w - 1] - 2 * g[i - 1] - g[i + w - 1] + g[i - w + 1] + 2 * g[i + 1] + g[i + w + 1]
            val gy = -g[i - w - 1] - 2 * g[i - w] - g[i - w + 1] + g[i + w - 1] + 2 * g[i + w] + g[i + w + 1]
            mag[i] = abs(gx) + abs(gy)
        }
        val sorted = mag.copyOf().also { it.sort() }
        val thr = sorted[(sorted.size * 0.90f).toInt()].coerceAtLeast(20f)
        val edge = 0xFF00E5FF.toInt()
        for (i in px.indices) px[i] = if (mag[i] > thr) edge else 0
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(src.size)
        val out = FloatArray(src.size)
        val n = 2 * r + 1
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (k in -r..r) s += src[y * w + (x + k).coerceIn(0, w - 1)]
            tmp[y * w + x] = s / n
        }
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (k in -r..r) s += tmp[(y + k).coerceIn(0, h - 1) * w + x]
            out[y * w + x] = s / n
        }
        return out
    }
}
