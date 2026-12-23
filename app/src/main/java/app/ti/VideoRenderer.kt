package app.ti

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Writes the video file: H.264, 24 fps, 1080×1440 or 1080×1920. The frames come from [Timeline], the same ones the
 * live preview plays.
 *
 * Each photo is aligned, colour-corrected and converted to YUV only once, in the background and ahead of time.
 * Frames are then blended directly in YUV: the conversion is linear, so the result is the same as blending RGB,
 * with less than half the data and no conversion per frame.
 */
class VideoRenderer(private val reel: Reel, private val style: VideoStyle) {
    private val W = 1080
    private val H = if (style.crop == Crop.TALL) 1920 else 1440
    private val PHOTO_W = H * 3 / 4 // width of the whole 3:4 photo; a 9:16 frame takes its middle

    /** 4:2:0 planes, BT.709 limited range. */
    private class Yuv(pixels: Int) {
        val y = ByteArray(pixels)
        val u = ByteArray(pixels / 4)
        val v = ByteArray(pixels / 4)
    }

    private lateinit var codec: MediaCodec
    private lateinit var muxer: MediaMuxer
    private var track = -1
    private var muxing = false
    private var frameIndex = 0L
    private val picture = Yuv(W * H) // the frame being encoded
    private val cRow = ByteArray(W)

    /** [progress] gets 0..1. Cancelling the coroutine stops the work; the caller removes the unfinished file. */
    suspend fun render(out: File, progress: (Float) -> Unit) = coroutineScope {
        val t0 = System.nanoTime()
        val timeline = Timeline(style, reel.shotAt)
        val photos = LinkedHashMap<Int, Deferred<Yuv>>()
        open(out)
        try {
            var shown: FrameSpec? = null
            for (f in 0 until timeline.frames) {
                ensureActive()
                val spec = timeline.frame(f)
                if (spec != shown) { // a still frame is just sent again
                    if (spec.photos != shown?.photos) loadAhead(timeline, f, photos)
                    compose(spec, spec.photos.associateWith { photos.getValue(it).await() })
                    shown = spec
                }
                submit()
                if (f % 4 == 0) progress(f.toFloat() / timeline.frames)
            }
            finish()
            android.util.Log.i("ti", "rendered ${style.encode()}: ${timeline.frames} frames ${W}x$H in ${(System.nanoTime() - t0) / 1_000_000} ms")
        } finally {
            photos.values.forEach { it.cancel() }
            runCatching { codec.stop() }; codec.release()
            runCatching { if (muxing) muxer.stop() }; muxer.release()
        }
    }

    private fun open(out: File) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, W, H).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 8 * W * H) // about 12 Mbit/s for 3:4
            setInteger(MediaFormat.KEY_FRAME_RATE, Timeline.FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // Without these players have to guess, and skin tones shift.
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    // ---------------------------------------------------------------- photos

    private val workers = Dispatchers.Default.limitedParallelism(3)

    /** Keeps the photos needed from frame [f] on, starts loading the next ones and drops the rest. */
    private fun CoroutineScope.loadAhead(timeline: Timeline, f: Int, photos: MutableMap<Int, Deferred<Yuv>>) {
        val want = LinkedHashSet<Int>()
        var k = f
        while (k < timeline.frames && want.size < AHEAD) want += timeline.frame(k++).photos
        photos.keys.filter { it !in want }.forEach { photos.remove(it)?.cancel() }
        for (i in want) photos.getOrPut(i) { async(workers) { load(i) } }
    }

    /** Big buffers, reused between photos. */
    private inner class Scratch {
        val bitmap: Bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val pixels = IntArray(W * H)
    }
    private val scratches = ConcurrentLinkedQueue<Scratch>()

    private fun load(i: Int): Yuv {
        val file = reel.files[i]
        val src = Storage.decode(Storage.sourceFor(file), PHOTO_W) ?: error("не читается ${file.name}")
        val s = scratches.poll() ?: Scratch()
        val m = FaceAlign.matrix(src.width, src.height, reel.meta[i].eyes, PHOTO_W, H)
        m.postTranslate((W - PHOTO_W) / 2f, 0f)
        FaceAlign.draw(s.canvas, src, m)
        src.recycle()
        s.bitmap.getPixels(s.pixels, 0, W, 0, 0, W, H)
        reel.tables(i, style.light)?.let { (red, green, blue) ->
            val px = s.pixels
            for (k in px.indices) {
                val c = px[k]
                px[k] = (red[(c shr 16) and 0xFF] shl 16) or (green[(c shr 8) and 0xFF] shl 8) or blue[c and 0xFF]
            }
        }
        return convert(s.pixels).also { scratches.add(s) }
    }

    private fun convert(px: IntArray): Yuv {
        val out = Yuv(W * H)
        for (k in px.indices) out.y[k] = luma(px[k]).toByte()
        var o = 0
        for (j in 0 until H step 2) {
            var p = j * W
            repeat(W / 2) {
                val a = px[p]; val b = px[p + 1]; val c = px[p + W]; val d = px[p + W + 1]
                // Average of the 2×2 block: red and blue together, green on its own; the sums don't overlap.
                val rb = (a and 0xFF00FF) + (b and 0xFF00FF) + (c and 0xFF00FF) + (d and 0xFF00FF)
                val g = (a and 0xFF00) + (b and 0xFF00) + (c and 0xFF00) + (d and 0xFF00)
                val mean = ((rb shr 2) and 0xFF00FF) or ((g shr 2) and 0xFF00)
                out.u[o] = chromaU(mean).toByte()
                out.v[o] = chromaV(mean).toByte()
                o++; p += 2
            }
        }
        return out
    }

    // ---------------------------------------------------------------- frame

    private suspend fun compose(spec: FrameSpec, photos: Map<Int, Yuv>) {
        coroutineScope {
            for (part in 0 until PARTS) launch(Dispatchers.Default) {
                blend(spec, photos, H / 2 * part / PARTS, H / 2 * (part + 1) / PARTS)
            }
        }
        spec.divider?.let(::drawDivider)
        drawLabels(spec)
    }

    /** Blends chroma rows [from] until [to] and the luma rows that go with them. */
    private fun blend(spec: FrameSpec, photos: Map<Int, Yuv>, from: Int, to: Int) {
        val sums = IntArray(W)
        for (band in spec.bands) {
            val c0 = (band.from * W / 2).roundToInt(); val c1 = (band.to * W / 2).roundToInt() // whole chroma pixels
            if (c0 >= c1) continue
            val src = band.layers.map { photos.getValue(it.photo) }
            val weights = IntArray(src.size) { (band.layers[it].weight * 65536).roundToInt() }
            weights[0] += 65536 - weights.sum()
            blendPlane(picture.y, src.map { it.y }, weights, W, 2 * c0, 2 * c1, 2 * from, 2 * to, sums)
            blendPlane(picture.u, src.map { it.u }, weights, W / 2, c0, c1, from, to, sums)
            blendPlane(picture.v, src.map { it.v }, weights, W / 2, c0, c1, from, to, sums)
        }
    }

    private fun blendPlane(dst: ByteArray, src: List<ByteArray>, weights: IntArray, stride: Int, x0: Int, x1: Int, y0: Int, y1: Int, sums: IntArray) {
        for (row in y0 until y1) {
            val o = row * stride
            if (src.size == 1) { System.arraycopy(src[0], o + x0, dst, o + x0, x1 - x0); continue }
            sums.fill(32768, x0, x1)
            for (k in src.indices) {
                val s = src[k]; val w = weights[k]
                for (x in x0 until x1) sums[x] += (s[o + x].toInt() and 0xFF) * w
            }
            for (x in x0 until x1) dst[o + x] = (sums[x] ushr 16).toByte()
        }
    }

    private fun drawDivider(at: Float) {
        val width = (W * FramePlayerView.DIVIDER).roundToInt()
        val x0 = (at * W - width / 2f).roundToInt().coerceIn(0, W - width)
        for (x in x0 until x0 + width) for (j in 0 until H) picture.y[j * W + x] = luma(ImageUtils.YELLOW).toByte()
        for (x in x0 / 2..(x0 + width - 1) / 2) for (j in 0 until H / 2) {
            picture.u[j * W / 2 + x] = chromaU(ImageUtils.YELLOW).toByte()
            picture.v[j * W / 2 + x] = chromaV(ImageUtils.YELLOW).toByte()
        }
    }

    // The caption takes a thin strip, so it is drawn on a small bitmap and only that is converted.
    private val strip = run {
        val size = Reel.labelSize(style, H.toFloat()); val base = Reel.labelBaseline(style, W.toFloat(), H.toFloat())
        val top = (base - 1.2f * size).toInt() and 1.inv()
        top until min(H, top + ((1.8f * size).toInt() and 1.inv()))
    }
    private val stripHeight = strip.last - strip.first + 1
    private val stripBitmap = Bitmap.createBitmap(W, stripHeight, Bitmap.Config.ARGB_8888)
    private val stripPixels = IntArray(W * stripHeight)
    private var stripLabels: List<Label> = emptyList()

    private fun drawLabels(spec: FrameSpec) {
        if (spec.labels.isEmpty()) return
        if (spec.labels != stripLabels) {
            stripBitmap.eraseColor(Color.TRANSPARENT)
            val c = Canvas(stripBitmap).apply { translate(0f, -strip.first.toFloat()) }
            reel.drawLabels(c, spec, style, W.toFloat(), H.toFloat())
            stripBitmap.getPixels(stripPixels, 0, W, 0, 0, W, stripHeight)
            stripLabels = spec.labels
        }
        for (j in 0 until stripHeight step 2) for (i in 0 until W step 2) {
            var alpha = 0; var u = 0; var v = 0
            for (dy in 0..1) for (dx in 0..1) {
                val c = stripPixels[(j + dy) * W + i + dx]
                val a = c ushr 24
                if (a == 0) continue
                val o = (strip.first + j + dy) * W + i + dx
                picture.y[o] = (((picture.y[o].toInt() and 0xFF) * (255 - a) + luma(c) * a + 127) / 255).toByte()
                alpha += a; u += chromaU(c) * a; v += chromaV(c) * a
            }
            if (alpha == 0) continue
            val o = (strip.first + j) / 2 * (W / 2) + i / 2
            picture.u[o] = (((picture.u[o].toInt() and 0xFF) * (1020 - alpha) + u + 510) / 1020).toByte()
            picture.v[o] = (((picture.v[o].toInt() and 0xFF) * (1020 - alpha) + v + 510) / 1020).toByte()
        }
    }

    // ---------------------------------------------------------------- encoding

    /** Queues the frame currently held in [picture]. */
    private fun submit() {
        while (true) {
            val idx = codec.dequeueInputBuffer(10_000)
            if (idx >= 0) {
                val img = codec.getInputImage(idx) ?: error("encoder has no input image")
                writePlanes(img)
                codec.queueInputBuffer(idx, 0, W * H * 3 / 2, frameIndex * 1_000_000L / Timeline.FPS, 0)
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
                codec.queueInputBuffer(idx, 0, 0, frameIndex * 1_000_000L / Timeline.FPS, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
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

    /** Copies [picture] into the encoder image, honoring its row/pixel strides. */
    private fun writePlanes(img: Image) {
        val yP = img.planes[0]; val uP = img.planes[1]; val vP = img.planes[2]
        val yb = yP.buffer
        for (j in 0 until H) {
            if (yP.pixelStride == 1) { yb.position(j * yP.rowStride); yb.put(picture.y, j * W, W) }
            else for (i in 0 until W) yb.put(j * yP.rowStride + i * yP.pixelStride, picture.y[j * W + i])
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
            for (j in 0 until H / 2) {
                val o = j * cw
                for (i in 0 until cw) {
                    cRow[2 * i] = if (uFirst) picture.u[o + i] else picture.v[o + i]
                    if (2 * i + 1 < W) cRow[2 * i + 1] = if (uFirst) picture.v[o + i] else picture.u[o + i]
                }
                base.position(j * rs); base.put(cRow, 0, minOf(2 * cw, base.capacity() - j * rs))
            }
            // The very last sample is outside [base], but the other plane reaches it.
            val end = (H / 2 - 1) * rs + 2 * (cw - 1)
            if (uFirst) vb.put(end, picture.v.last()) else ub.put(end, picture.u.last())
        } else {
            for (j in 0 until H / 2) for (i in 0 until cw) {
                ub.put(j * uP.rowStride + i * ups, picture.u[j * cw + i])
                vb.put(j * vP.rowStride + i * vps, picture.v[j * cw + i])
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

    private companion object {
        const val AHEAD = 12 // photos; Transition.STRIPS needs 8 for one frame
        const val PARTS = 4  // threads blending a frame

        // RGB → BT.709 limited range
        fun luma(c: Int) = ((47 * ((c shr 16) and 0xFF) + 157 * ((c shr 8) and 0xFF) + 16 * (c and 0xFF) + 128) shr 8) + 16
        fun chromaU(c: Int) = ((-26 * ((c shr 16) and 0xFF) - 86 * ((c shr 8) and 0xFF) + 112 * (c and 0xFF) + 128) shr 8) + 128
        fun chromaV(c: Int) = ((112 * ((c shr 16) and 0xFF) - 102 * ((c shr 8) and 0xFF) - 10 * (c and 0xFF) + 128) shr 8) + 128
    }
}
