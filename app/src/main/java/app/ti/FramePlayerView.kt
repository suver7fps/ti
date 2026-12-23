package app.ti

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.util.LruCache
import android.view.View
import android.view.ViewOutlineProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Plays a [Timeline] live, without rendering a video first: the same frames at the same 24 fps, drawn by the GPU.
 * Photos are loaded ahead of the playback position; if one isn't ready, the clock waits instead of skipping it.
 */
class FramePlayerView(context: Context, private val scope: CoroutineScope) : View(context) {

    /** A frame with all its photos loaded. Holds them, so the cache may drop them while they are on screen. */
    private class Picture(val spec: FrameSpec, val bitmaps: Map<Int, Bitmap>)

    private var reel: Reel? = null
    private var style = VideoStyle()
    private var timeline: Timeline? = null
    private var index = -1
    private var spec: FrameSpec? = null
    private var picture: Picture? = null
    private var waiting = false

    private val bitmaps = LruCache<Int, Bitmap>(CACHED) // by key(photo)
    private val loading = HashSet<Int>()
    private val loader = Dispatchers.IO.limitedParallelism(3)

    /** Seconds from the start. */
    var position = 0.0
        private set
    val duration get() = timeline?.duration ?: 0.0
    var onTick: () -> Unit = {}

    var playing = false
        set(value) {
            field = value
            removeCallbacks(tick)
            if (value) { lastTick = System.nanoTime(); postOnAnimation(tick) }
        }

    private var lastTick = 0L
    private val tick = object : Runnable {
        override fun run() {
            val now = System.nanoTime()
            if (!waiting) {
                position += min(0.1, (now - lastTick) / 1e9)
                if (position >= duration) position = 0.0
            }
            lastTick = now
            update()
            onTick()
            postOnAnimation(this)
        }
    }

    init {
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) =
                outline.setRoundRect(0, 0, view.width, view.height, 8 * resources.displayMetrics.density)
        }
    }

    fun show(reel: Reel, style: VideoStyle, timeline: Timeline, at: Double) {
        this.reel = reel
        this.style = style
        this.timeline = timeline
        index = -1
        spec = null
        seek(at)
    }

    fun seek(seconds: Double) {
        position = seconds.coerceIn(0.0, duration)
        update()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        playing = false
    }

    private fun update() {
        val t = timeline ?: return
        val k = t.indexAt(position)
        if (k == index) return
        index = k
        val next = t.frame(k)
        val before = spec?.photos
        spec = next
        if (next.photos != before) loadAhead(t, k)
        present()
    }

    /** Shows the current frame if everything for it is loaded; otherwise the previous one stays until it is. */
    private fun present() {
        val s = spec ?: return
        val ready = HashMap<Int, Bitmap>()
        for (p in s.photos) bitmaps.get(key(p))?.let { ready[p] = it }
        waiting = ready.size < s.photos.size
        if (waiting) return
        picture = Picture(s, ready)
        invalidate()
    }

    // ---------------------------------------------------------------- photos

    private fun key(photo: Int) = photo * Light.entries.size + style.light.ordinal

    private fun loadAhead(t: Timeline, from: Int) {
        val want = LinkedHashSet<Int>()
        var k = 0
        while (k < t.frames && want.size < AHEAD) want += t.frame((from + k++) % t.frames).photos // playback loops
        want.forEach(::load)
    }

    private fun load(photo: Int) {
        val r = reel ?: return
        val light = style.light
        val key = key(photo)
        if (bitmaps.get(key) != null || !loading.add(key)) return
        scope.launch {
            val bitmap = withContext(loader) { runCatching { prepare(r, photo, light) }.getOrNull() }
            loading.remove(key)
            bitmaps.put(key, bitmap ?: Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)) // black rather than stuck
            if (waiting) present()
        }
    }

    private fun prepare(r: Reel, photo: Int, light: Light): Bitmap {
        val b = FrameStore.preview(context, r.files[photo], r.meta[photo])
        r.tables(photo, light)?.let { (red, green, blue) ->
            val px = IntArray(b.width * b.height)
            b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
            for (i in px.indices) {
                val c = px[i]
                px[i] = (0xFF shl 24) or (red[(c shr 16) and 0xFF] shl 16) or (green[(c shr 8) and 0xFF] shl 8) or blue[c and 0xFF]
            }
            b.setPixels(px, 0, b.width, 0, 0, b.width, b.height)
        }
        return b.copy(Bitmap.Config.HARDWARE, false)?.also { b.recycle() } ?: b // uploaded to the GPU here, not while drawing
    }

    // ---------------------------------------------------------------- drawing

    private val photoPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val linePaint = Paint().apply { color = ImageUtils.YELLOW }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val p = picture ?: return
        val w = width.toFloat(); val h = height.toFloat()
        val full = h * 3 / 4 // width of the whole photo; a 9:16 view shows its middle
        rect.set((w - full) / 2, 0f, (w + full) / 2, h)
        for (band in p.spec.bands) {
            canvas.save()
            canvas.clipRect(band.from * w, 0f, band.to * w, h)
            var sum = 0f
            for (l in band.layers) { // drawing with weight / (sum so far) one over another gives the weighted average
                sum += l.weight
                photoPaint.alpha = (255 * l.weight / sum).roundToInt()
                canvas.drawBitmap(p.bitmaps.getValue(l.photo), null, rect, photoPaint)
            }
            canvas.restore()
        }
        p.spec.divider?.let { canvas.drawRect(it * w - w * DIVIDER / 2, 0f, it * w + w * DIVIDER / 2, h, linePaint) }
        reel?.drawLabels(canvas, p.spec, style, w, h)
    }

    companion object {
        /** Thickness of the line in Ending.SPLIT, as part of the frame width. */
        const val DIVIDER = 1f / 360
        private const val CACHED = 48 // 720×960 bitmaps, 2.8 MB each
        private const val AHEAD = 24  // photos: one second at the highest speed
    }
}
