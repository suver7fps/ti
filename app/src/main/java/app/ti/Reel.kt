package app.ti

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** The photos of one video with everything needed to draw them. Shared by the live preview and [VideoRenderer]. */
class Reel(val files: List<File>, val meta: List<FrameStore.Meta>) {
    val size = files.size
    val shotAt = files.map { Storage.dateOf(it).time }
    private val curves = LightCurves(meta.map { it.skin })
    private val dates = files.map { ImageUtils.dateText(Storage.dateOf(it)) }

    /** A day starts at 5 am: most shots are taken after midnight and belong to the evening before. */
    private val days = shotAt.map {
        Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDateTime().minusHours(5).toLocalDate().toEpochDay()
    }

    /** Colour tables (r, g, b) to run a photo through, or null to leave it as it is. */
    fun tables(photo: Int, light: Light): Array<IntArray>? = if (light == Light.RAW) null else curves.tables(meta[photo].skin)

    /** Draws the captions onto a [w]×[h] frame. */
    fun drawLabels(canvas: Canvas, spec: FrameSpec, style: VideoStyle, w: Float, h: Float) {
        for (l in spec.labels) {
            val text = if (style.caption == Caption.DAY) "День ${days[l.photo] - days[0] + 1}" else dates[l.photo]
            val margin = labelMargin(style, w)
            ImageUtils.drawLabel(canvas, text, if (l.right) w - margin else margin, labelBaseline(style, w, h), labelSize(style, h), l.right, l.alpha)
        }
    }

    companion object {
        // Stories and Reels cover the bottom of a 9:16 video with their own buttons, so the caption sits higher there.
        private fun labelMargin(s: VideoStyle, w: Float) = w * if (s.crop == Crop.TALL) 0.05f else 0.03f
        fun labelSize(s: VideoStyle, h: Float) = h * if (s.crop == Crop.TALL) 0.026f else 0.022f
        fun labelBaseline(s: VideoStyle, w: Float, h: Float) = if (s.crop == Crop.TALL) h * 0.86f else h - labelMargin(s, w)
    }
}

object FaceAlign {
    private const val ZOOM = 1.05f // hides most of the edges that alignment shifts into view

    /** Draws [src] with the [matrix] below. Past the edge of the photo it continues mirrored: a black gap would flicker. */
    fun draw(canvas: Canvas, src: Bitmap, matrix: Matrix) = canvas.drawPaint(Paint(Paint.FILTER_BITMAP_FLAG).apply {
        shader = BitmapShader(src, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR).apply { setLocalMatrix(matrix) }
    })

    /**
     * Puts a photo into a [w]×[h] frame (3:4) so that its eyes land on [FaceTemplate].
     * Without eyes, or if they look implausible, the photo is just fitted.
     */
    fun matrix(srcW: Int, srcH: Int, eyes: FloatArray?, w: Int, h: Int): Matrix {
        val fitScale = min(w.toFloat() / srcW, h.toFloat() / srcH)
        if (eyes != null) {
            val lx = eyes[0] * srcW; val ly = eyes[1] * srcH
            val dx = eyes[2] * srcW - lx; val dy = eyes[3] * srcH - ly
            val mx = (FaceTemplate.EYE_L.x + FaceTemplate.EYE_R.x) / 2f * w
            val tx = mx + (FaceTemplate.EYE_L.x * w - mx) * ZOOM // the template eyes are level
            val target = FaceTemplate.EYE_DIST * w * ZOOM
            val scale = target / hypot(dx, dy)
            if (scale in fitScale * 0.6f..fitScale * 1.6f) return Matrix().apply {
                postTranslate(-lx, -ly)
                postRotate(-Math.toDegrees(atan2(dy, dx).toDouble()).toFloat())
                postScale(scale, scale)
                postTranslate(tx, FaceTemplate.EYE_L.y * h)
            }
        }
        return Matrix().apply {
            setRectToRect(RectF(0f, 0f, srcW.toFloat(), srcH.toFloat()), RectF(0f, 0f, w.toFloat(), h.toFloat()), Matrix.ScaleToFit.CENTER)
            postScale(ZOOM, ZOOM, w / 2f, h / 2f)
        }
    }
}

/**
 * Evens out the light on the face across all photos, without touching the photos themselves:
 * 1. white balance: a gain per channel brings the skin hue to the common one, brightness unchanged;
 * 2. brightness: one soft curve for all channels, y = 1-(1-x)^k. It lifts shadows like a gain but never clips highlights.
 *    (A gamma curve per channel was tried first: it left shadows hazy and tinted them green.)
 */
class LightCurves(skins: List<FloatArray>) {
    private val commonHue: FloatArray
    private val commonLuma: Float

    init {
        val hues = skins.map { hue(it) }
        val h = FloatArray(3) { c -> percentile(hues.map { it[c] }, 0.5f) }
        commonHue = h.map { it / luma(h) }.toFloatArray()
        commonLuma = percentile(skins.map { luma(it) }, 0.65f) // a little above the middle, so bright photos aren't dulled
    }

    fun tables(skin: FloatArray): Array<IntArray> {
        val hue = hue(skin)
        val now = luma(skin)
        val goal = now + (commonLuma - now) * LUMA_STRENGTH
        val k = (ln(1 - goal) / ln(1 - now)).coerceIn(0.5f, 2.6f)
        return Array(3) { c ->
            val gain = (commonHue[c] / hue[c]).pow(HUE_STRENGTH).coerceIn(0.6f, 1.7f)
            IntArray(256) { x -> (255 * (1 - (1 - min(x / 255f * gain, 1f)).pow(k))).roundToInt() }
        }
    }

    private companion object {
        // Not all the way: a little of the room's own light should remain.
        const val HUE_STRENGTH = 0.8f
        const val LUMA_STRENGTH = 0.9f

        fun luma(rgb: FloatArray) = (0.299f * rgb[0] + 0.587f * rgb[1] + 0.114f * rgb[2]).coerceIn(0.02f, 0.98f)
        fun hue(rgb: FloatArray) = FloatArray(3) { (rgb[it] / luma(rgb)).coerceAtLeast(0.05f) }
        fun percentile(values: List<Float>, q: Float): Float {
            val s = values.sorted()
            val at = q * (s.size - 1); val i = at.toInt()
            return if (i + 1 < s.size) s[i] + (s[i + 1] - s[i]) * (at - i) else s[i]
        }
    }
}
