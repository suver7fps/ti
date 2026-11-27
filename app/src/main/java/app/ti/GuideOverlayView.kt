package app.ti

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.view.View

/** Schematic face outline: oval, ears, eyes, nose, mouth. Drawn in normalized 3:4 coordinates. */
class GuideOverlayView(context: Context) : View(context) {

    var aligned = false
        set(value) { if (field != value) { field = value; invalidate() } }

    /** Detected eyes (normalized) for live feedback; null if no face. */
    var eyes: Pair<PointF, PointF>? = null
        set(value) { field = value; invalidate() }

    private val dp = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2 * dp; strokeCap = Paint.Cap.ROUND
    }
    private val dashed = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1 * dp
        pathEffect = DashPathEffect(floatArrayOf(6 * dp, 6 * dp), 0f)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.YELLOW }
    private val path = Path()

    /** Smooth Catmull-Rom curve through normalized points [x0,y0,x1,y1,...]. */
    private fun smooth(pts: FloatArray, w: Float, h: Float, closed: Boolean): Path {
        val n = pts.size / 2
        fun px(i: Int) = pts[2 * ((i % n + n) % n)] * w
        fun py(i: Int) = pts[2 * ((i % n + n) % n) + 1] * h
        val p = Path()
        p.moveTo(px(0), py(0))
        val last = if (closed) n else n - 1
        for (i in 0 until last) {
            val i0 = if (!closed && i == 0) 0 else i - 1
            val i3 = if (!closed && i + 2 > n - 1) n - 1 else i + 2
            p.cubicTo(
                px(i) + (px(i + 1) - px(i0)) / 6f, py(i) + (py(i + 1) - py(i0)) / 6f,
                px(i + 1) - (px(i3) - px(i)) / 6f, py(i + 1) - (py(i3) - py(i)) / 6f,
                px(i + 1), py(i + 1)
            )
        }
        if (closed) p.close()
        return p
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val color = if (aligned) Color.argb(230, 0, 230, 118) else Color.argb(190, 255, 255, 255)
        line.color = color; fill.color = color
        dashed.color = Color.argb(110, Color.red(color), Color.green(color), Color.blue(color))
        fun X(v: Float) = v * w
        fun Y(v: Float) = v * h

        // Axes: center line and eye line
        val cx = (FaceTemplate.EYE_L.x + FaceTemplate.EYE_R.x) / 2f
        canvas.drawLine(X(cx), Y(0.10f), X(cx), Y(0.85f), dashed)
        canvas.drawLine(X(0.18f), Y(FaceTemplate.EYE_L.y), X(0.82f), Y(FaceTemplate.EYE_L.y), dashed)

        val t = FaceTemplate

        // Face oval: the original egg shape (hairline to chin), wider at the top
        path.reset()
        path.moveTo(X(0.5f), Y(0.17f))
        path.cubicTo(X(0.65f), Y(0.17f), X(0.75f), Y(0.28f), X(0.75f), Y(0.45f))
        path.cubicTo(X(0.75f), Y(0.62f), X(0.64f), Y(0.77f), X(0.5f), Y(0.77f))
        path.cubicTo(X(0.36f), Y(0.77f), X(0.25f), Y(0.62f), X(0.25f), Y(0.45f))
        path.cubicTo(X(0.25f), Y(0.28f), X(0.35f), Y(0.17f), X(0.5f), Y(0.17f))
        canvas.drawPath(path, line)

        // Eyes, nose, mouth: ML Kit contours of the reference photo
        canvas.drawPath(smooth(t.EYE_L_CONTOUR, w, h, closed = true), line)
        canvas.drawPath(smooth(t.EYE_R_CONTOUR, w, h, closed = true), line)
        for (e in listOf(t.EYE_L, t.EYE_R)) canvas.drawCircle(X(e.x), Y(e.y), 3 * dp, fill)

        val nb = t.NOSE_BRIDGE
        canvas.drawLine(X(nb[0]), Y(nb[1] + 0.04f), X(nb[2]), Y(nb[3]), line)
        canvas.drawPath(smooth(t.NOSE_BOTTOM, w, h, closed = false), line)

        canvas.drawPath(smooth(t.UPPER_LIP_TOP + t.LOWER_LIP_BOTTOM, w, h, closed = true), line)

        // Ears: C-shaped arcs anchored at the ear landmarks
        val e = t.EARS
        path.reset()
        path.moveTo(X(e[0] + 0.006f), Y(e[1] - 0.065f))
        path.cubicTo(X(e[0] - 0.045f), Y(e[1] - 0.08f), X(e[0] - 0.05f), Y(e[1] + 0.05f), X(e[0] + 0.006f), Y(e[1] + 0.07f))
        path.moveTo(X(e[2] - 0.006f), Y(e[3] - 0.065f))
        path.cubicTo(X(e[2] + 0.045f), Y(e[3] - 0.08f), X(e[2] + 0.05f), Y(e[3] + 0.05f), X(e[2] - 0.006f), Y(e[3] + 0.07f))
        canvas.drawPath(path, line)

        // Live detected eyes
        eyes?.let { (l, r) ->
            canvas.drawCircle(X(l.x), Y(l.y), 4 * dp, dot)
            canvas.drawCircle(X(r.x), Y(r.y), 4 * dp, dot)
        }
    }
}
