package app.ti

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import java.io.File
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Builds an H.264 timelapse: 8 photos per second (24 fps, 3 frames each) with a short cross-fade.
 * Every photo is aligned by the eyes to FaceTemplate, then the date is drawn bottom-left.
 */
class VideoRenderer {
    private val W = 1080
    private val H = 1440
    private val FPS = 24
    private val FADE = floatArrayOf(0.45f, 0.85f, 1f) // alpha of the new photo on each of its frames
    private val HOLD_LAST = FPS                         // keep the last photo for 1 s

    private val detector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .build()
    )

    private lateinit var codec: MediaCodec
    private lateinit var muxer: MediaMuxer
    private var track = -1
    private var muxing = false
    private var frameIndex = 0L
    private val ZOOM = 1.05f // slight zoom so rotation for alignment never shows black corners
    private val pixels = IntArray(W * H)
    private val yPlane = ByteArray(W * H)
    private val uPlane = ByteArray(W * H / 4)
    private val vPlane = ByteArray(W * H / 4)
    private val cRow = ByteArray(W)

    fun render(photos: List<File>, out: File, progress: (Int, Int) -> Unit) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, W, H).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 12_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        val canvasBmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBmp)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        var prev: Bitmap? = null
        try {
            photos.forEachIndexed { i, file ->
                val cur = alignedFrame(file)
                var converted = false
                for (alpha in FADE) {
                    when {
                        prev != null && alpha < 1f -> {
                            canvas.drawBitmap(prev!!, 0f, 0f, null)
                            paint.alpha = (alpha * 255).toInt()
                            canvas.drawBitmap(cur, 0f, 0f, paint)
                            convert(canvasBmp)
                            converted = false
                        }
                        !converted -> { convert(cur); converted = true }
                    }
                    submit()
                }
                prev?.recycle()
                prev = cur
                progress(i + 1, photos.size)
            }
            repeat(HOLD_LAST) { submit() } // planes still hold the last photo
            finish()
        } finally {
            prev?.recycle()
            canvasBmp.recycle()
            runCatching { codec.stop() }; codec.release()
            runCatching { if (muxing) muxer.stop() }; muxer.release()
            detector.close()
        }
    }

    /** Photo scaled/rotated so the eyes land on the template, with the date in the corner. */
    private fun alignedFrame(file: File): Bitmap {
        val src = Storage.decode(Storage.sourceFor(file), W) ?: error("не читается ${file.name}")
        val frame = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(frame)
        c.drawColor(Color.BLACK)

        val fit = Matrix().apply {
            setRectToRect(RectF(0f, 0f, src.width.toFloat(), src.height.toFloat()),
                RectF(0f, 0f, W.toFloat(), H.toFloat()), Matrix.ScaleToFit.CENTER)
        }
        val fitScale = minOf(W.toFloat() / src.width, H.toFloat() / src.height)
        val m = eyeMatrix(src, fitScale) ?: fit.apply { postScale(ZOOM, ZOOM, W / 2f, H / 2f) }
        c.drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        src.recycle()
        ImageUtils.drawDate(c, W, H, Storage.dateOf(file))
        return frame
    }

    private fun eyeMatrix(src: Bitmap, fitScale: Float): Matrix? {
        val faces = runCatching { Tasks.await(detector.process(InputImage.fromBitmap(src, 0))) }.getOrNull()
        val face = faces?.maxByOrNull { it.boundingBox.width() } ?: return null
        val a = face.getLandmark(FaceLandmark.LEFT_EYE)?.position ?: return null
        val b = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position ?: return null
        val (sl, sr) = if (a.x < b.x) a to b else b to a
        val mx = (FaceTemplate.EYE_L.x + FaceTemplate.EYE_R.x) / 2f * W; val my = FaceTemplate.EYE_L.y * H
        val tl = PointF(mx + (FaceTemplate.EYE_L.x * W - mx) * ZOOM, my)
        val tr = PointF(mx + (FaceTemplate.EYE_R.x * W - mx) * ZOOM, my)

        val scale = hypot(tr.x - tl.x, tr.y - tl.y) / hypot(sr.x - sl.x, sr.y - sl.y)
        if (scale < fitScale * 0.6f || scale > fitScale * 1.6f) return null // implausible detection
        val angle = Math.toDegrees(
            (atan2(tr.y - tl.y, tr.x - tl.x) - atan2(sr.y - sl.y, sr.x - sl.x)).toDouble()
        ).toFloat()
        return Matrix().apply {
            postTranslate(-sl.x, -sl.y)
            postRotate(angle)
            postScale(scale, scale)
            postTranslate(tl.x, tl.y)
        }
    }

    // ---------------------------------------------------------------- encoding

    /** Queues the frame currently held in yPlane/uPlane/vPlane. */
    private fun submit() {
        while (true) {
            val idx = codec.dequeueInputBuffer(10_000)
            if (idx >= 0) {
                val img = codec.getInputImage(idx) ?: error("encoder has no input image")
                writePlanes(img)
                codec.queueInputBuffer(idx, 0, W * H * 3 / 2, frameIndex * 1_000_000L / FPS, 0)
                frameIndex++
                break
            }
            drain(false)
        }
        drain(false)
    }

    private fun finish() {
        while (true) {
            val idx = codec.dequeueInputBuffer(10_000)
            if (idx >= 0) {
                codec.queueInputBuffer(idx, 0, 0, frameIndex * 1_000_000L / FPS, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                break
            }
            drain(false)
        }
        drain(true)
    }

    private fun drain(endOfStream: Boolean) {
        val info = MediaCodec.BufferInfo()
        var idle = 0
        while (true) {
            val o = codec.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
            when {
                o == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream || ++idle > 500) return
                }
                o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start(); muxing = true
                }
                o >= 0 -> {
                    val buf = codec.getOutputBuffer(o)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && muxing) {
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        muxer.writeSampleData(track, buf, info)
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    /** ARGB → planar YUV420 (BT.601 limited range) into yPlane/uPlane/vPlane. */
    private fun convert(bmp: Bitmap) {
        bmp.getPixels(pixels, 0, W, 0, 0, W, H)
        for (k in 0 until W * H) {
            val c = pixels[k]
            val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
            yPlane[k] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte()
        }
        val cw = W / 2
        for (j in 0 until H / 2) {
            var p = 2 * j * W
            for (i in 0 until cw) {
                val c0 = pixels[p]; val c1 = pixels[p + 1]; val c2 = pixels[p + W]; val c3 = pixels[p + W + 1]
                val r = (((c0 shr 16) and 0xFF) + ((c1 shr 16) and 0xFF) + ((c2 shr 16) and 0xFF) + ((c3 shr 16) and 0xFF)) shr 2
                val g = (((c0 shr 8) and 0xFF) + ((c1 shr 8) and 0xFF) + ((c2 shr 8) and 0xFF) + ((c3 shr 8) and 0xFF)) shr 2
                val b = ((c0 and 0xFF) + (c1 and 0xFF) + (c2 and 0xFF) + (c3 and 0xFF)) shr 2
                uPlane[j * cw + i] = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte()
                vPlane[j * cw + i] = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte()
                p += 2
            }
        }
    }

    /** Copies the planes into the encoder image, honoring its row/pixel strides. */
    private fun writePlanes(img: Image) {
        val yP = img.planes[0]; val uP = img.planes[1]; val vP = img.planes[2]
        val yb = yP.buffer
        for (j in 0 until H) {
            if (yP.pixelStride == 1) { yb.position(j * yP.rowStride); yb.put(yPlane, j * W, W) }
            else for (i in 0 until W) yb.put(j * yP.rowStride + i * yP.pixelStride, yPlane[j * W + i])
        }
        val cw = W / 2
        val ub = uP.buffer; val vb = vP.buffer
        val ups = uP.pixelStride; val vps = vP.pixelStride
        val semiPlanar = ups == 2 && vps == 2 && aliasOffset(ub, vb) != 0
        if (semiPlanar) {
            // NV12 (U first, offset +1) or NV21 (V first, offset -1): write interleaved rows in one go.
            val uFirst = aliasOffset(ub, vb) == 1
            val base = if (uFirst) ub else vb
            val rs = if (uFirst) uP.rowStride else vP.rowStride
            val len = minOf(2 * cw - 1, base.capacity())
            for (j in 0 until H / 2) {
                val o = j * cw
                for (i in 0 until cw) {
                    cRow[2 * i] = if (uFirst) uPlane[o + i] else vPlane[o + i]
                    if (2 * i + 1 < W) cRow[2 * i + 1] = if (uFirst) vPlane[o + i] else uPlane[o + i]
                }
                val n = minOf(len, base.capacity() - j * rs)
                base.position(j * rs); base.put(cRow, 0, n)
            }
        } else {
            for (j in 0 until H / 2) for (i in 0 until cw) {
                ub.put(j * uP.rowStride + i * ups, uPlane[j * cw + i])
                vb.put(j * vP.rowStride + i * vps, vPlane[j * cw + i])
            }
        }
    }

    /** +1 if V aliases U shifted by one byte (NV12), -1 if U aliases V (NV21), 0 if separate planes. */
    private var alias: Int? = null
    private fun aliasOffset(ub: java.nio.ByteBuffer, vb: java.nio.ByteBuffer): Int {
        alias?.let { return it }
        val u0 = ub.get(1); val v0 = vb.get(0)
        ub.put(1, 0x5A); val nv12 = vb.get(0) == 0x5A.toByte(); ub.put(1, u0); vb.put(0, v0)
        val r = if (nv12) 1 else {
            val v1 = vb.get(1); val u00 = ub.get(0)
            vb.put(1, 0x5A); val nv21 = ub.get(0) == 0x5A.toByte(); vb.put(1, v1); ub.put(0, u00)
            if (nv21) -1 else 0
        }
        alias = r
        return r
    }
}
