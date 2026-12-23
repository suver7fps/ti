package app.ti

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaScannerConnection
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The timelapse: a live preview on top, its style below. Every change is visible at once, nothing is rendered until
 * «Сохранить», which writes the same frames to Movies/ and plays the file.
 */
class VideoActivity : ComponentActivity() {

    private var reel: Reel? = null
    private lateinit var style: VideoStyle
    private var export: Job? = null
    private var resumePlaying = true
    private var unseen: File? = null // saved while the app was in the background

    private lateinit var player: FramePlayerView
    private lateinit var status: TextView
    private lateinit var playBtn: PlayButton
    private lateinit var seek: SeekBar
    private lateinit var time: TextView
    private lateinit var saveBtn: TextView
    private lateinit var busy: View
    private lateinit var busyText: TextView
    private lateinit var busyBar: ProgressBar

    /** Bring the controls in line with [style]; one per control. */
    private val refreshers = mutableListOf<() -> Unit>()

    private val prefs by lazy { getSharedPreferences("ti", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val forced = intent.getStringExtra("style") // debug hook, see MainActivity.handleDebugIntent
        style = VideoStyle.decode(forced ?: prefs.getString("videoStyle", null))
        setContentView(buildUi())
        refreshers.forEach { it() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (export?.isActive == true) export?.cancel() else finish()
            }
        })
        lifecycleScope.launch {
            if (load() && intent.getBooleanExtra("save", false)) save()
        }
    }

    override fun onResume() {
        super.onResume()
        if (reel != null && export?.isActive != true) setPlaying(resumePlaying)
        unseen?.let { unseen = null; open(it) }
    }

    override fun onPause() {
        super.onPause()
        resumePlaying = player.playing || reel == null
        player.playing = false
    }

    /** Collects the photos. Only new ones take time, the rest is in [FrameStore]'s cache. */
    private suspend fun load(): Boolean {
        val files = withContext(Dispatchers.IO) { Storage.photos() }
        val jobs = files.map { FrameStore.meta(this, it) }
        while (true) { // counted rather than awaited one by one: they finish in no particular order
            val done = jobs.count { it.isCompleted }
            if (done == files.size) break
            status.text = "Готовлю снимки: $done из ${files.size}"
            delay(100)
        }
        val good = mutableListOf<Pair<File, FrameStore.Meta>>()
        jobs.forEachIndexed { i, job ->
            try {
                good += files[i] to job.await()
            } catch (e: Exception) {
                lifecycleScope.ensureActive() // closing the screen is not a broken photo
                android.util.Log.e("ti", "skipped ${files[i].name}", e)
            }
        }
        if (good.isEmpty()) { status.text = "Пока нет ни одного снимка"; return false }
        if (good.size < files.size) toast("Не прочитались снимки: ${files.size - good.size}")
        status.visibility = View.GONE
        reel = Reel(good.map { it.first }, good.map { it.second })
        saveBtn.isEnabled = true; saveBtn.alpha = 1f
        apply(style, From.START)
        return true
    }

    // ---------------------------------------------------------------- style

    private enum class From { START, SAME_PLACE, ENDING }

    private fun change(new: VideoStyle, from: From = From.SAME_PLACE) {
        prefs.edit().putString("videoStyle", new.encode()).apply()
        apply(new, from)
    }

    private fun apply(new: VideoStyle, from: From) {
        val progress = if (player.duration > 0) player.position / player.duration else 0.0
        style = new
        refreshers.forEach { it() }
        val r = reel ?: return
        val timeline = Timeline(new, r.shotAt)
        player.show(r, new, timeline, when (from) {
            From.START -> 0.0
            From.SAME_PLACE -> progress * timeline.duration
            From.ENDING -> timeline.endingPreview
        })
        player.layoutParams = player.layoutParams.apply {
            width = (height * if (new.crop == Crop.TALL) 9f / 16 else 3f / 4).roundToInt()
        }
        if (from != From.SAME_PLACE) setPlaying(true)
        showTime()
    }

    private fun setPlaying(on: Boolean) {
        player.playing = on && reel != null
        playBtn.playing = player.playing
        playBtn.contentDescription = if (player.playing) "Пауза" else "Играть"
    }

    private fun showTime() {
        val d = player.duration
        if (d <= 0) return
        seek.progress = (player.position / d * seek.max).roundToInt()
        time.text = "%.1f / %.1f с".format(RU, player.position, d)
    }

    private fun rateText(): String {
        val r = style.rate
        val what = if (style.pace != Pace.CALENDAR) "фото" else when {
            r % 10 == 1 && r != 11 -> "день"
            r % 10 in 2..4 && r !in 12..14 -> "дня"
            else -> "дней"
        }
        return "$r $what в секунду"
    }

    private fun lengthText(): String {
        fun f(s: Double) = when {
            s < 10 -> "%.1f с".format(RU, s)
            s < 60 -> "${s.roundToInt()} с"
            else -> "${s.roundToInt() / 60} мин ${s.roundToInt() % 60} с"
        }
        val now = reel?.let { "Сейчас ролик на ${f(Timeline(style, it.shotAt).duration)}, з" } ?: "З"
        return "${now}а год ежедневных снимков выйдет ${f(Timeline.estimate(style, 365))}."
    }

    // ---------------------------------------------------------------- saving

    private fun save() {
        val r = reel ?: return
        if (export?.isActive == true) return
        setPlaying(false)
        busy.visibility = View.VISIBLE
        showProgress(0f)
        export = lifecycleScope.launch {
            val movies = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES).apply { mkdirs() }
            val out = File(movies, "ti_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4")
            val part = File(movies, ".${out.name}.part") // renamed only when complete
            try {
                withContext(Dispatchers.Default) {
                    // left behind if the app was killed in the middle of a save
                    movies.listFiles { f -> f.name.startsWith(".ti_") && f.name.endsWith(".part") }?.forEach { it.delete() }
                    VideoRenderer(r, style).render(part) { p -> runOnUiThread { showProgress(p) } }
                }
                check(part.renameTo(out)) { "файл не переименовался" }
                android.util.Log.i("ti", "video ok: $out ${out.length()}")
                MediaScannerConnection.scanFile(this@VideoActivity, arrayOf(out.path), arrayOf("video/mp4"), null)
                if (inFront()) open(out) else unseen = out // Android doesn't let a background app open a screen
            } catch (e: CancellationException) {
                android.util.Log.i("ti", "video cancelled")
                throw e
            } catch (e: Exception) {
                android.util.Log.e("ti", "video failed", e)
                toast("Ошибка видео: ${e.message}")
            } finally {
                part.delete()
                busy.visibility = View.GONE
                if (inFront()) setPlaying(true) else resumePlaying = true
            }
        }
    }

    private fun inFront() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun open(video: File) = startActivity(Intent(this, PlayerActivity::class.java).putExtra("path", video.path))

    private fun showProgress(p: Float) {
        busyBar.progress = (p * busyBar.max).roundToInt()
        busyText.text = "Сохраняю видео: ${(p * 100).roundToInt()}%"
    }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun pill(color: Int, radius: Int = 18, stroke: Int = 0) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat(); setColor(color)
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    private fun label(sp: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        textSize = sp; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun chip(text: String, onClick: () -> Unit) = label(15f).apply {
        this.text = text
        gravity = Gravity.CENTER
        minHeight = dp(44)
        setPadding(dp(11), dp(8), dp(11), dp(8))
        setOnClickListener { onClick() }
    }

    private fun mark(chip: TextView, on: Boolean) = chip.run {
        isSelected = on
        background = if (on) pill(ImageUtils.YELLOW, 8) else pill(0xFF242424.toInt(), 8, 0xFF3C3C3C.toInt())
        setTextColor(if (on) Color.BLACK else Color.WHITE)
    }

    private fun chips(items: List<TextView>) = FlowLayout(this, dp(8)).apply { items.forEach { addView(it) } }

    private fun yellowSeekBar(max: Int, onUser: (Int) -> Unit) = SeekBar(this).apply {
        this.max = max
        val tint = ColorStateList.valueOf(ImageUtils.YELLOW)
        progressTintList = tint; thumbTintList = tint
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) onUser(p) }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
    }

    /** One group of chips with a title and an explanation of what is chosen. */
    private fun <T : Option> LinearLayout.addChoice(title: String, options: List<T>, get: () -> T, set: (T) -> Unit) {
        val items = options.map { o -> chip(o.title) { set(o) } }
        val hint = label(14f, GREY)
        addView(label(16f, bold = true).apply { text = title }, block(22))
        addView(chips(items), block(8))
        addView(hint, block(8))
        refreshers += {
            val now = get()
            items.forEachIndexed { i, c -> mark(c, options[i] == now) }
            hint.text = now.hint
        }
    }

    private fun block(top: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }

    private fun buildControls() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(28))

        val presets = VideoStyle.PRESETS.map { (name, preset) -> chip(name) { change(preset, From.START) } }
        refreshers += { presets.forEachIndexed { i, c -> mark(c, VideoStyle.PRESETS[i].second == style) } }
        addView(chips(presets), block(0))

        val rate = label(16f, bold = true)
        val length = label(14f, GREY)
        val slider = yellowSeekBar(VideoStyle.RATES.size - 1) { change(style.copy(rate = VideoStyle.RATES[it])) }
        addView(LinearLayout(context).apply {
            addView(label(16f, bold = true).apply { text = "Скорость" }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(rate)
        }, block(22))
        addView(slider, block(10))
        addView(length, block(8))
        refreshers += {
            slider.progress = VideoStyle.RATES.indexOf(style.rate)
            slider.stateDescription = rateText()
            rate.text = rateText()
            length.text = lengthText()
        }

        addChoice("Переход", Transition.entries, { style.transition }) { change(style.copy(transition = it)) }
        addChoice("Свет", Light.entries, { style.light }) { change(style.copy(light = it)) }
        addChoice("Ритм", Pace.entries, { style.pace }) { change(style.copy(pace = it)) }
        addChoice("Финал", Ending.entries, { style.ending }) { change(style.copy(ending = it), From.ENDING) }
        addChoice("Подпись", Caption.entries, { style.caption }) { change(style.copy(caption = it)) }
        addChoice("Кадр", Crop.entries, { style.crop }) { change(style.copy(crop = it)) }
    }

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(column, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.setOnApplyWindowInsetsListener { _, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            column.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }

        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(12), dp(4))
        }
        bar.addView(label(20f).apply {
            text = "←"; contentDescription = "Назад"; gravity = Gravity.CENTER; minWidth = dp(48); minHeight = dp(48)
            setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        })
        bar.addView(label(18f).apply { text = "Видео"; setPadding(dp(8), 0, 0, 0) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        saveBtn = label(15f, Color.BLACK).apply {
            text = "Сохранить"; gravity = Gravity.CENTER
            background = pill(ImageUtils.YELLOW); setPadding(dp(16), dp(8), dp(16), dp(8))
            isEnabled = false; alpha = 0.4f
            setOnClickListener { save() }
        }
        bar.addView(saveBtn)
        column.addView(bar, block(0))

        // The preview stays in place while the controls scroll under it.
        val stage = FrameLayout(this)
        val height = (resources.displayMetrics.heightPixels * 0.42f).toInt()
        player = FramePlayerView(this, lifecycleScope).apply {
            contentDescription = "Превью ролика"
            onTick = ::showTime
            setOnClickListener { setPlaying(!playing) }
        }
        status = label(16f, GREY).apply { text = "Готовлю снимки…"; gravity = Gravity.CENTER }
        stage.addView(player, FrameLayout.LayoutParams(height * 3 / 4, height, Gravity.CENTER))
        stage.addView(status, FrameLayout.LayoutParams(MATCH_PARENT, height, Gravity.CENTER))
        column.addView(stage, block(4))

        val transport = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        playBtn = PlayButton(this).apply { setOnClickListener { setPlaying(!player.playing) } }
        seek = yellowSeekBar(1000) { p ->
            setPlaying(false)
            player.seek(p / 1000.0 * player.duration)
            time.text = "%.1f / %.1f с".format(RU, player.position, player.duration)
        }.apply { contentDescription = "Перемотка" }
        time = label(14f, GREY).apply { gravity = Gravity.END; minWidth = dp(84) }
        transport.addView(playBtn, LinearLayout.LayoutParams(dp(44), dp(44)))
        transport.addView(seek, LinearLayout.LayoutParams(0, dp(44), 1f))
        transport.addView(time)
        column.addView(transport, block(0))

        column.addView(ScrollView(this).apply { addView(buildControls()) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        busyText = label(18f).apply { gravity = Gravity.CENTER }
        busyBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; progressTintList = ColorStateList.valueOf(ImageUtils.YELLOW)
        }
        busy = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setBackgroundColor(0xDD000000.toInt()); visibility = View.GONE; isClickable = true
            setPadding(dp(40), 0, dp(40), 0)
            addView(busyText, block(0))
            addView(busyBar, block(16))
            addView(label(15f).apply {
                text = "Отмена"; gravity = Gravity.CENTER
                background = pill(0x33FFFFFF); setPadding(dp(20), dp(10), dp(20), dp(10))
                setOnClickListener { export?.cancel() }
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(24) })
        }
        root.addView(busy, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        return root
    }

    private companion object {
        val RU: Locale = Locale.forLanguageTag("ru")
        const val GREY = 0xFFB0B0B0.toInt()
    }
}

/** Yellow circle with a play or a pause sign. */
private class PlayButton(context: Context) : View(context) {
    var playing = false
        set(value) { field = value; invalidate() }

    private val circle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ImageUtils.YELLOW }
    private val sign = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val triangle = Path()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = triangle.run {
        val c = w / 2f; val u = w / 44f
        rewind(); moveTo(c - 5 * u, c - 9 * u); lineTo(c + 10 * u, c); lineTo(c - 5 * u, c + 9 * u); close()
    }

    override fun onDraw(canvas: Canvas) {
        val c = width / 2f; val u = width / 44f
        canvas.drawCircle(c, height / 2f, c, circle)
        if (playing) {
            canvas.drawRect(c - 7 * u, c - 8 * u, c - 2 * u, c + 8 * u, sign)
            canvas.drawRect(c + 2 * u, c - 8 * u, c + 7 * u, c + 8 * u, sign)
        } else canvas.drawPath(triangle, sign)
    }
}

/** Lays children out in rows and wraps to the next row when one is full. */
private class FlowLayout(context: Context, private val gap: Int) : ViewGroup(context) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        measureChildren(widthMeasureSpec, heightMeasureSpec)
        val width = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(width, place(width) { _, _, _ -> })
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        place(r - l) { child, x, y -> child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight) }
    }

    /** Calls [put] with the position of every child and returns the total height. */
    private inline fun place(width: Int, put: (View, Int, Int) -> Unit): Int {
        var x = 0; var y = 0; var row = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (x > 0 && x + c.measuredWidth > width) { x = 0; y += row + gap; row = 0 }
            put(c, x, y)
            x += c.measuredWidth + gap
            row = maxOf(row, c.measuredHeight)
        }
        return y + row
    }
}
