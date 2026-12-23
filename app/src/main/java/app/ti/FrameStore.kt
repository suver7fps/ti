package app.ti

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import java.io.File

/**
 * What the video needs to know about each photo, computed once and kept in the app's private cache:
 * where the eyes are, how the face is lit, and a small eye-aligned copy for the live preview.
 * Photos never change after saving, so the file name is the key.
 */
object FrameStore {
    const val W = 720
    const val H = 960
    private const val DETECT_W = 480
    private const val VERSION = 3 // bump when alignment, preview size or the meta format changes

    /** eyes: lx, ly, rx, ry in 0..1 of the source photo, or null if no face was found. skin: median r, g, b of the face, 0..1. */
    class Meta(val eyes: FloatArray?, val skin: FloatArray)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(3))
    private val metas = HashMap<String, Deferred<Meta>>()

    private fun dir(context: Context) = File(context.cacheDir, "frames_v$VERSION").apply { mkdirs() }
    private fun imageFile(context: Context, photo: File) = File(dir(context), photo.name)
    private fun metaFile(context: Context, photo: File) = File(dir(context), photo.name + ".txt")

    /** Starts preparing a photo, or returns the work already started. Shared by all screens. */
    fun meta(context: Context, photo: File): Deferred<Meta> {
        val app = context.applicationContext
        return synchronized(metas) {
            metas[photo.name]?.takeIf { !it.isCancelled } // a failed one is tried again
                ?: scope.async { read(app, photo) ?: build(app, photo) }.also { metas[photo.name] = it }
        }
    }

    /** Drops everything that belongs to photos that no longer exist: a deleted photo must not live on in the cache. */
    fun prune(context: Context, photos: List<File>) {
        val keep = photos.mapTo(HashSet()) { it.name }
        synchronized(metas) { metas.keys.retainAll(keep) }
        context.cacheDir.listFiles()?.filter { it.name.startsWith("frames_v") && it != dir(context) }?.forEach { it.deleteRecursively() }
        dir(context).listFiles()?.forEach { if (it.name.removeSuffix(".tmp").removeSuffix(".txt") !in keep) it.delete() }
    }

    /** Aligned W×H copy of a photo. Rebuilt if the system has cleared the cache. */
    fun preview(context: Context, photo: File, meta: Meta): Bitmap {
        val options = BitmapFactory.Options().apply { inMutable = true }
        return BitmapFactory.decodeFile(imageFile(context, photo).path, options) ?: align(photo, meta.eyes).also { writeImage(context, photo, it) }
    }

    // ---------------------------------------------------------------- building

    private fun build(context: Context, photo: File): Meta {
        val t0 = System.nanoTime()
        val src = Storage.decode(Storage.sourceFor(photo), 1080) ?: error("не читается ${photo.name}")
        val t1 = System.nanoTime()
        val eyes = findEyes(src)
        val t2 = System.nanoTime()
        val frame = align(src, eyes)
        val meta = Meta(eyes, skin(frame))
        writeImage(context, photo, frame)
        writeMeta(context, photo, meta)
        android.util.Log.i("ti", "frame ${photo.name}: decode ${(t1 - t0) / 1_000_000} ms, eyes ${(t2 - t1) / 1_000_000} ms, rest ${(System.nanoTime() - t2) / 1_000_000} ms, face=${eyes != null}")
        return meta
    }

    private fun align(photo: File, eyes: FloatArray?): Bitmap =
        align(Storage.decode(Storage.sourceFor(photo), 1080) ?: error("не читается ${photo.name}"), eyes)

    private fun align(src: Bitmap, eyes: FloatArray?): Bitmap {
        val frame = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        FaceAlign.draw(Canvas(frame), src, FaceAlign.matrix(src.width, src.height, eyes, W, H))
        src.recycle()
        return frame
    }

    /** Median colour between the eyes and the moustache, where there is only skin on an aligned frame. */
    private fun skin(frame: Bitmap): FloatArray {
        val x = (W * 0.33f).toInt(); val y = (H * 0.42f).toInt()
        val w = (W * 0.34f).toInt(); val h = (H * 0.15f).toInt()
        val px = IntArray(w * h).also { frame.getPixels(it, 0, w, x, y, w, h) }
        return FloatArray(3) { channel ->
            val histogram = IntArray(256)
            for (c in px) histogram[(c shr (16 - 8 * channel)) and 0xFF]++
            var seen = 0
            histogram.indexOfFirst { seen += it; seen * 2 >= px.size } / 255f
        }
    }

    /** Works on a small copy: the detector's time grows with the image, and its precision hardly does. */
    private fun findEyes(photo: Bitmap): FloatArray? {
        val src = Bitmap.createScaledBitmap(photo, DETECT_W, photo.height * DETECT_W / photo.width, true)
        val faces = withDetector { runCatching { Tasks.await(it.process(InputImage.fromBitmap(src, 0))) }.getOrNull() }
        val face = faces?.maxByOrNull { it.boundingBox.width() } ?: return null
        val a = face.getLandmark(FaceLandmark.LEFT_EYE)?.position ?: return null
        val b = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position ?: return null
        val (l, r) = if (a.x < b.x) a to b else b to a
        return floatArrayOf(l.x / src.width, l.y / src.height, r.x / src.width, r.y / src.height)
    }

    // The accurate detector is heavy, so it lives only while photos are being prepared.
    private var detector: FaceDetector? = null
    private var detectorUsers = 0

    private fun <T> withDetector(block: (FaceDetector) -> T): T {
        val d = synchronized(this) {
            detectorUsers++
            detector ?: FaceDetection.getClient(
                FaceDetectorOptions.Builder()
                    .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                    .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                    .build()
            ).also { detector = it }
        }
        try {
            return block(d)
        } finally {
            synchronized(this) { if (--detectorUsers == 0) { detector?.close(); detector = null } }
        }
    }

    // ---------------------------------------------------------------- files

    /** Null if the photo has not been prepared yet or the cache was cleared. */
    private fun read(context: Context, photo: File): Meta? = runCatching {
        val v = metaFile(context, photo).readText().trim().split(" ").map { it.toFloat() }
        require(v.size == 7 && imageFile(context, photo).exists())
        Meta(if (v[0].isNaN()) null else v.subList(0, 4).toFloatArray(), v.subList(4, 7).toFloatArray())
    }.getOrNull()

    private fun writeMeta(context: Context, photo: File, m: Meta) =
        replace(metaFile(context, photo)) { f -> f.writeText(((m.eyes ?: FloatArray(4) { Float.NaN }) + m.skin).joinToString(" ")) }

    private fun writeImage(context: Context, photo: File, frame: Bitmap) =
        replace(imageFile(context, photo)) { f -> f.outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 90, it) } }

    /** Readers never see a half-written file. */
    private fun replace(file: File, write: (File) -> Unit) {
        val tmp = File(file.path + ".tmp")
        write(tmp)
        if (!tmp.renameTo(file)) tmp.delete()
    }
}
