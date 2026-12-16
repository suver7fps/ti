package app.ti

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * /storage/emulated/0/ti/ti_yyyyMMdd_HHmmss.jpg   — photos with date watermark
 * /storage/emulated/0/ti/.src/<same name>          — clean copies (overlay + video)
 * /storage/emulated/0/ti/.nomedia                  — hides the folder from gallery apps
 */
object Storage {
    val dir = File(Environment.getExternalStorageDirectory(), "ti")
    private val srcDir = File(dir, ".src")
    private val nameFmt get() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    /**
     * Reference photo for the static "Эталон" contour: 3:4, mirrored like the preview.
     * Bundled as assets/reference.jpg (not in git), otherwise read from /storage/emulated/0/ti/reference.jpg.
     */
    fun loadReference(context: android.content.Context): Bitmap? =
        runCatching { context.assets.open("reference.jpg").use { BitmapFactory.decodeStream(it) } }.getOrNull()
            ?: File(dir, "reference.jpg").takeIf { it.exists() }?.let { decode(it, 1080) }

    /** Bumped whenever photos are added or removed, so screens know to reload. */
    @Volatile var version = 0
        private set

    /** Deletes a photo and its clean copy. Returns true if the photo is gone. */
    fun delete(photo: File): Boolean {
        File(srcDir, photo.name).delete()
        val gone = photo.delete() || !photo.exists()
        version++
        return gone
    }

    fun ensure() {
        srcDir.mkdirs()
        File(dir, ".nomedia").let { if (!it.exists()) it.createNewFile() }
    }

    fun save(clean: Bitmap, date: Date): File {
        ensure()
        val name = "ti_${nameFmt.format(date)}.jpg"
        File(srcDir, name).outputStream().use { clean.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        val marked = ImageUtils.watermark(clean, date)
        val out = File(dir, name)
        out.outputStream().use { marked.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        marked.recycle()
        version++
        return out
    }

    fun photos(): List<File> =
        (dir.listFiles { f -> f.isFile && f.name.startsWith("ti_") && f.name.endsWith(".jpg") }
            ?: emptyArray()).sortedBy { it.name }

    /** Clean copy if present, otherwise the watermarked photo. */
    fun sourceFor(photo: File): File = File(srcDir, photo.name).takeIf { it.exists() } ?: photo

    fun dateOf(photo: File): Date =
        runCatching { nameFmt.parse(photo.name.removePrefix("ti_").removeSuffix(".jpg")) }.getOrNull()
            ?: Date(photo.lastModified())

    fun decode(file: File, targetWidth: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, o)
        if (o.outWidth <= 0) return null
        var sample = 1
        while (o.outWidth / (sample * 2) >= targetWidth) sample *= 2
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}
