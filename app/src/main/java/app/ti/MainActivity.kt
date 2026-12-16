package app.ti

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.drawable.GradientDrawable
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var ghost: ImageView
    private lateinit var guide: GuideOverlayView
    private lateinit var frozenView: ImageView
    private lateinit var hint: TextView
    private lateinit var slider: SeekBar
    private lateinit var modeBtn: TextView
    private lateinit var guideBtn: TextView
    private lateinit var shutter: View
    private lateinit var btnCancel: TextView
    private lateinit var btnSave: TextView
    private lateinit var btnVideo: TextView
    private lateinit var btnGallery: TextView
    private lateinit var gate: View
    private lateinit var busy: View
    private lateinit var busyText: TextView
    private lateinit var busyBar: ProgressBar

    private var imageCapture: ImageCapture? = null
    private var cameraStarted = false
    private var askedCamera = false
    private var frozen: Bitmap? = null

    /** Capture flow: LIVE → CAPTURING → FROZEN → (✓) SAVING → LIVE, or (✕ / back) FROZEN → LIVE. */
    private enum class Shot { LIVE, CAPTURING, FROZEN, SAVING }
    private var shot = Shot.LIVE
    private var shotId = 0          // bumped on every capture/cancel; stale async results are dropped
    private var ghostVersion = -1   // Storage.version the ghost overlay was built from
    private var ghostPhoto: Bitmap? = null
    private var ghostContour: Bitmap? = null
    private var refContour: Bitmap? = null

    private val prefs by lazy { getSharedPreferences("ti", MODE_PRIVATE) }
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val detector by lazy {
        FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                .build()
        )
    }

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok) startCamera() else toast("Без камеры приложение не работает")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildUi())
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when (shot) {
                    Shot.FROZEN -> cancelShot("back")
                    Shot.CAPTURING, Shot.SAVING -> Unit // wait until it settles
                    Shot.LIVE -> { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })
        loadReferenceContour()
        handleDebugIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDebugIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        checkPermissions()
    }

    /** Debug builds only: `adb shell am start -n app.ti/.MainActivity --ez renderVideo true` */
    private fun handleDebugIntent(i: Intent) {
        val debuggable = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (debuggable && i.getBooleanExtra("renderVideo", false)) {
            i.removeExtra("renderVideo")
            makeVideo()
        }
        if (debuggable && i.getBooleanExtra("calibrate", false)) {
            i.removeExtra("calibrate")
            lifecycleScope.launch(Dispatchers.Default) { calibrate() }
        }
    }

    /** Debug: logs normalized landmarks/contours of the bundled reference photo (tag "ti-cal"). */
    private fun calibrate() {
        Storage.loadReference(this)?.let { calibrateOne("reference", it) }
        Storage.photos().forEach { f -> Storage.decode(Storage.sourceFor(f), 810)?.let { calibrateOne(f.name, it) } }
    }

    private fun calibrateOne(name: String, bmp: Bitmap) {
        android.util.Log.i("ti-cal", "=== $name")
        val w = bmp.width.toFloat(); val h = bmp.height.toFloat()
        val det = FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                .setContourMode(FaceDetectorOptions.CONTOUR_MODE_ALL)
                .build()
        )
        val faces = com.google.android.gms.tasks.Tasks.await(det.process(InputImage.fromBitmap(bmp, 0)))
        val tag = "ti-cal"
        android.util.Log.i(tag, "size ${bmp.width}x${bmp.height} faces=${faces.size}")
        fun f(p: PointF) = "%.4f,%.4f".format(Locale.US, p.x / w, p.y / h)
        faces.forEach { face ->
            android.util.Log.i(tag, "box ${face.boundingBox} roll=${face.headEulerAngleZ} yaw=${face.headEulerAngleY} pitch=${face.headEulerAngleX}")
            face.allLandmarks.forEach { android.util.Log.i(tag, "L ${it.landmarkType} ${f(it.position)}") }
            face.allContours.forEach { c ->
                android.util.Log.i(tag, "C ${c.faceContourType} " + c.points.joinToString(" ") { f(it) })
            }
        }
        det.close()
    }

    /** Static contour from the bundled reference photo: never changes, so framing never drifts. */
    private fun loadReferenceContour() {
        lifecycleScope.launch {
            refContour = withContext(Dispatchers.Default) {
                runCatching {
                    Storage.loadReference(this@MainActivity)?.let { ImageUtils.contour(it) }
                }.getOrNull()
            }
            applyGhost()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        detector.close()
        analysisExecutor.shutdown()
    }

    // ---------------------------------------------------------------- permissions

    private fun checkPermissions() {
        if (!Environment.isExternalStorageManager()) {
            gate.visibility = View.VISIBLE
            return
        }
        gate.visibility = View.GONE
        Storage.ensure()
        if (ghostVersion != Storage.version) loadGhost()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            if (!cameraStarted) startCamera()
        } else if (!askedCamera) {
            askedCamera = true
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    // ---------------------------------------------------------------- camera

    private fun startCamera() {
        cameraStarted = true
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({ previewView.post { bind(future.get()) } }, mainExecutor)
    }

    private fun bind(provider: ProcessCameraProvider) {
        val ratio = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        val preview = Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build())
            .build()
        preview.setSurfaceProvider(previewView.surfaceProvider)

        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(ratio)
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                    .build()
            )
            .build()

        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(ratio)
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    )
                    .build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(analysisExecutor, ::analyze)

        val group = UseCaseGroup.Builder().apply {
            previewView.viewPort?.let { setViewPort(it) }
            addUseCase(preview); addUseCase(capture); addUseCase(analysis)
        }.build()

        try {
            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, group)
            imageCapture = capture
        } catch (e: Exception) {
            toast("Камера: ${e.message}")
        }
    }

    @OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        val media = proxy.image ?: run { proxy.close(); return }
        val rot = proxy.imageInfo.rotationDegrees
        val w = if (rot % 180 == 0) proxy.width else proxy.height
        val h = if (rot % 180 == 0) proxy.height else proxy.width
        detector.process(InputImage.fromMediaImage(media, rot))
            .addOnSuccessListener { faces -> onFaces(faces, w, h) }
            .addOnCompleteListener { proxy.close() }
    }

    private fun onFaces(faces: List<Face>, w: Int, h: Int) {
        if (shot != Shot.LIVE) return
        val face = faces.maxByOrNull { it.boundingBox.width() }
        val l = face?.getLandmark(FaceLandmark.LEFT_EYE)?.position
        val r = face?.getLandmark(FaceLandmark.RIGHT_EYE)?.position
        if (face == null || l == null || r == null) {
            guide.eyes = null; guide.aligned = false
            hint.text = "лицо не найдено"; hint.setTextColor(Color.WHITE)
            return
        }
        // Analysis frames are not mirrored; preview is. Mirror x to match the screen.
        val a = PointF(1f - l.x / w, l.y / h)
        val b = PointF(1f - r.x / w, r.y / h)
        val (el, er) = if (a.x < b.x) a to b else b to a
        // Analysis frames are unmirrored: yaw flips sign on screen, pitch does not.
        val st = FaceTemplate.evaluate(el, er, face.headEulerAngleZ, -face.headEulerAngleY, face.headEulerAngleX)
        guide.eyes = el to er
        guide.aligned = st.aligned
        hint.text = st.hint
        hint.setTextColor(if (st.aligned) Color.rgb(0, 230, 118) else Color.WHITE)
    }

    // ---------------------------------------------------------------- capture / save

    private fun log(msg: String) = android.util.Log.i("ti", "shot#$shotId $shot: $msg")

    private fun capture() {
        val cap = imageCapture ?: return
        if (shot != Shot.LIVE) { log("shutter ignored"); return }
        shot = Shot.CAPTURING
        val id = ++shotId
        log("capture")
        shutter.isEnabled = false
        cap.takePicture(mainExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                lifecycleScope.launch {
                    val bmp = withContext(Dispatchers.Default) { toUprightMirrored(image) }
                    if (id != shotId || shot != Shot.CAPTURING) { log("stale capture dropped"); bmp.recycle(); return@launch }
                    showFrozen(bmp)
                }
            }

            override fun onError(exception: ImageCaptureException) {
                if (id == shotId) { shot = Shot.LIVE; shutter.isEnabled = true }
                toast("Ошибка съёмки: ${exception.message}")
            }
        })
    }

    private fun toUprightMirrored(image: ImageProxy): Bitmap = image.use {
        val raw = it.toBitmap()
        val crop = it.cropRect
        val cropped = if (!crop.isEmpty && crop.right <= raw.width && crop.bottom <= raw.height &&
            (crop.width() != raw.width || crop.height() != raw.height)
        ) Bitmap.createBitmap(raw, crop.left, crop.top, crop.width(), crop.height()) else raw
        val m = Matrix().apply {
            postRotate(it.imageInfo.rotationDegrees.toFloat())
            postScale(-1f, 1f) // save as seen in the preview (mirror)
        }
        Bitmap.createBitmap(cropped, 0, 0, cropped.width, cropped.height, m, true)
    }

    private fun showFrozen(bmp: Bitmap) {
        shot = Shot.FROZEN
        log("frozen")
        frozen = bmp
        frozenView.setImageBitmap(bmp)
        frozenView.visibility = View.VISIBLE
        ghost.visibility = View.GONE
        guide.visibility = View.GONE
        hint.visibility = View.GONE
        btnVideo.visibility = View.INVISIBLE
        btnGallery.visibility = View.INVISIBLE
        btnCancel.visibility = View.VISIBLE
        btnSave.visibility = View.VISIBLE
        btnCancel.isEnabled = true; btnSave.isEnabled = true
        btnCancel.alpha = 1f; btnSave.alpha = 1f
        shutter.alpha = 0.3f
    }

    /** ✕ or back: discard the frozen frame. Never writes anything. */
    private fun cancelShot(source: String) {
        if (shot != Shot.FROZEN) { log("cancel ignored ($source)"); return }
        log("cancel ($source) — nothing saved")
        shotId++
        backToLive()
    }

    private fun backToLive() {
        shot = Shot.LIVE
        frozen = null
        frozenView.setImageDrawable(null)
        frozenView.visibility = View.GONE
        guide.visibility = if (prefs.getBoolean("guide", true)) View.VISIBLE else View.GONE
        hint.visibility = guide.visibility
        btnVideo.visibility = View.VISIBLE
        btnGallery.visibility = View.VISIBLE
        btnCancel.visibility = View.GONE
        btnSave.visibility = View.GONE
        shutter.alpha = 1f
        shutter.isEnabled = true
        applyGhost()
    }

    /** ✓: the only place a photo is written. */
    private fun save() {
        if (shot != Shot.FROZEN) { log("save ignored"); return }
        val bmp = frozen ?: return
        shot = Shot.SAVING
        log("save")
        // Both buttons locked while writing, so ✕ can't look like it "cancelled" a save in progress.
        btnSave.isEnabled = false; btnCancel.isEnabled = false
        btnSave.alpha = 0.4f; btnCancel.alpha = 0.4f
        lifecycleScope.launch {
            val ok = runCatching { withContext(Dispatchers.IO) { Storage.save(bmp, Date()) } }
            ok.onSuccess {
                log("saved ${it.name}")
                toast("Сохранено")
                val small = withContext(Dispatchers.Default) { Bitmap.createScaledBitmap(bmp, 1080, 1080 * bmp.height / bmp.width, true) }
                setGhost(small)
                ghostVersion = Storage.version
            }.onFailure { toast("Не удалось сохранить: ${it.message}") }
            backToLive()
        }
    }

    // ---------------------------------------------------------------- ghost overlay

    private fun loadGhost() {
        ghostVersion = Storage.version
        lifecycleScope.launch {
            val last = withContext(Dispatchers.IO) {
                Storage.photos().lastOrNull()?.let { Storage.decode(Storage.sourceFor(it), 1080) }
            }
            setGhost(last)
        }
    }

    private suspend fun setGhost(bmp: Bitmap?) {
        ghostPhoto = bmp
        ghostContour = bmp?.let { withContext(Dispatchers.Default) { ImageUtils.contour(it) } }
        applyGhost()
    }

    /** 0 = previous photo, 1 = previous photo contour, 2 = static reference contour. */
    private val ghostMode get() = prefs.getInt("ghostMode", 0)

    private fun applyGhost() {
        val mode = ghostMode
        modeBtn.text = when (mode) { 0 -> "Фото"; 1 -> "Контур"; else -> "Эталон" }
        val bmp = when (mode) { 0 -> ghostPhoto; 1 -> ghostContour; else -> refContour }
        ghost.setImageBitmap(bmp)
        ghost.alpha = slider.progress / 100f
        ghost.visibility = if (shot == Shot.LIVE && bmp != null && slider.progress > 0) View.VISIBLE else View.GONE
    }

    // ---------------------------------------------------------------- video

    private fun makeVideo() {
        val photos = Storage.photos()
        android.util.Log.i("ti", "makeVideo: ${photos.size} photos")
        if (photos.isEmpty()) { toast("Пока нет ни одного фото"); return }
        busy.visibility = View.VISIBLE
        busyBar.max = photos.size
        busyBar.progress = 0
        busyText.text = "Готовлю видео…"
        lifecycleScope.launch {
            val movies = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES).apply { mkdirs() }
            val out = File(movies, "ti_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4")
            val part = File(movies, ".${out.name}.part") // renamed only when complete
            val result = runCatching {
                withContext(Dispatchers.Default) {
                    VideoRenderer().render(photos, part) { done, total ->
                        runOnUiThread { busyBar.progress = done; busyText.text = "Видео: $done / $total" }
                    }
                }
            }
            busy.visibility = View.GONE
            if (result.isSuccess && !part.renameTo(out)) part.delete()
            result.onSuccess {
                android.util.Log.i("ti", "video ok: $out ${out.length()}")
                MediaScannerConnection.scanFile(this@MainActivity, arrayOf(out.path), arrayOf("video/mp4"), null)
                startActivity(Intent(this@MainActivity, PlayerActivity::class.java).putExtra("path", out.path))
            }.onFailure {
                part.delete()
                android.util.Log.e("ti", "video failed", it)
                toast("Ошибка видео: ${it.message}")
            }
        }
    }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String?) = Toast.makeText(this, msg ?: "", Toast.LENGTH_SHORT).show()

    private fun circle(color: Int, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
        if (stroke > 0) setStroke(stroke, strokeColor)
    }

    private fun pill(color: Int) = GradientDrawable().apply {
        cornerRadius = dp(18).toFloat(); setColor(color)
    }

    private fun roundButton(text: String, bg: Int, size: Int, textSp: Float) = TextView(this).apply {
        this.text = text
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = textSp
        background = circle(bg)
        layoutParams = FrameLayout.LayoutParams(dp(size), dp(size), Gravity.CENTER)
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

        // Camera area: fixed 3:4 so preview, overlays and saved photo share one coordinate frame.
        val frame = AspectFrame(this)
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        ghost = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_XY; visibility = View.GONE }
        guide = GuideOverlayView(this)
        frozenView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY; visibility = View.GONE; setBackgroundColor(Color.BLACK)
        }
        hint = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 16f
            background = pill(0x88000000.toInt())
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        frame.addView(previewView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        frame.addView(ghost, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        frame.addView(guide, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        frame.addView(frozenView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        frame.addView(hint, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(12) })
        column.addView(frame, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        }
        column.addView(controls, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // Overlay row: mode toggle + opacity slider + guide toggle
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
        }
        modeBtn = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 14f; gravity = Gravity.CENTER
            background = pill(0x33FFFFFF); setPadding(dp(14), dp(8), dp(14), dp(8)); minWidth = dp(84)
            setOnClickListener {
                prefs.edit().putInt("ghostMode", (ghostMode + 1) % 3).apply()
                applyGhost()
            }
        }
        slider = SeekBar(this).apply {
            max = 100
            progress = prefs.getInt("opacity", 35)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    prefs.edit().putInt("opacity", p).apply(); applyGhost()
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        guideBtn = TextView(this).apply {
            text = "◎"; setTextColor(Color.WHITE); textSize = 22f; gravity = Gravity.CENTER
            background = circle(0x33FFFFFF)
            setOnClickListener {
                val on = !prefs.getBoolean("guide", true)
                prefs.edit().putBoolean("guide", on).apply()
                guide.visibility = if (on) View.VISIBLE else View.GONE
                this@MainActivity.hint.visibility = guide.visibility
                alpha = if (on) 1f else 0.4f
            }
        }
        val guideOn = prefs.getBoolean("guide", true)
        guide.visibility = if (guideOn) View.VISIBLE else View.GONE
        hint.visibility = guide.visibility
        guideBtn.alpha = if (guideOn) 1f else 0.4f
        row.addView(modeBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        row.addView(slider, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(guideBtn, LinearLayout.LayoutParams(dp(44), dp(44)))
        controls.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Shutter row
        val buttons = FrameLayout(this)
        shutter = View(this).apply {
            background = circle(Color.WHITE, dp(5), 0xFF888888.toInt())
            layoutParams = FrameLayout.LayoutParams(dp(78), dp(78), Gravity.CENTER)
            setOnClickListener { capture() }
        }
        btnCancel = roundButton("✕", 0x99E53935.toInt(), 62, 26f).apply {
            translationX = -dp(105).toFloat(); visibility = View.GONE
            setOnClickListener { cancelShot("✕") }
        }
        btnSave = roundButton("✓", 0x9900C853.toInt(), 62, 28f).apply {
            translationX = dp(105).toFloat(); visibility = View.GONE
            setOnClickListener { save() }
        }
        btnVideo = roundButton("🎬", 0x33FFFFFF, 54, 22f).apply {
            (layoutParams as FrameLayout.LayoutParams).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL; marginStart = dp(24)
            }
            setOnClickListener { makeVideo() }
        }
        btnGallery = roundButton("▦", 0x33FFFFFF, 54, 24f).apply {
            (layoutParams as FrameLayout.LayoutParams).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL; marginEnd = dp(24)
            }
            contentDescription = "Снимки"
            setOnClickListener { startActivity(Intent(this@MainActivity, GalleryActivity::class.java)) }
        }
        buttons.addView(btnVideo); buttons.addView(btnGallery); buttons.addView(shutter); buttons.addView(btnCancel); buttons.addView(btnSave)
        controls.addView(buttons, LinearLayout.LayoutParams(MATCH_PARENT, dp(110)).apply { topMargin = dp(8) })

        // Busy overlay (video rendering)
        busyText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER }
        busyBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        busy = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setBackgroundColor(0xDD000000.toInt()); visibility = View.GONE; isClickable = true
            setPadding(dp(40), 0, dp(40), 0)
            addView(busyText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(busyBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })
        }
        root.addView(busy, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // Permission gate (all files access)
        gate = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK); visibility = View.GONE; isClickable = true
            setPadding(dp(32), 0, dp(32), 0)
            addView(TextView(context).apply {
                text = "Фото хранятся в папке «ti» в корне памяти телефона.\n\nДля этого нужно разрешение «Доступ ко всем файлам»."
                setTextColor(Color.WHITE); textSize = 17f; gravity = Gravity.CENTER
            })
            addView(TextView(context).apply {
                text = "Открыть настройки"
                setTextColor(Color.BLACK); textSize = 16f; gravity = Gravity.CENTER
                background = pill(ImageUtils.YELLOW); setPadding(dp(24), dp(12), dp(24), dp(12))
                setOnClickListener {
                    startActivity(
                        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
                    )
                }
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(24) })
        }
        root.addView(gate, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        return root
    }

    /** Keeps a 3:4 (portrait) box, as wide as possible. */
    private class AspectFrame(context: Context) : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            var w = MeasureSpec.getSize(widthMeasureSpec)
            var h = w * 4 / 3
            val maxH = MeasureSpec.getSize(heightMeasureSpec)
            if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED && h > maxH) {
                h = maxH; w = h * 3 / 4
            }
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
            )
        }
    }
}
