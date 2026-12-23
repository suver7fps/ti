package app.ti

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** One photo in a blend. Weights of a band add up to 1, oldest photo first. */
data class Layer(val photo: Int, val weight: Float)

/** Vertical part of the frame (0..1 of its width) and the photos blended there. */
data class Band(val from: Float, val to: Float, val layers: List<Layer>)

/** Caption of a photo in the bottom-left or bottom-right corner. */
data class Label(val photo: Int, val right: Boolean, val alpha: Float)

/**
 * What one video frame consists of, without any pixels.
 * The live preview draws it on a Canvas and [VideoRenderer] blends YUV planes from it, so both show the same thing.
 */
data class FrameSpec(val bands: List<Band>, val labels: List<Label>, val divider: Float? = null) {
    val photos: Set<Int> get() = bands.flatMapTo(LinkedHashSet()) { b -> b.layers.map { it.photo } }
}

/** Decides what is on screen at every moment of the video. No Android classes here: covered by unit tests. */
class Timeline(private val style: VideoStyle, shotAt: List<Long>) {
    private val count = shotAt.size
    private val last = count - 1
    private val start = DoubleArray(count)  // when each photo comes in, seconds
    private val length = DoubleArray(count) // how long until the next one
    private val body: Double                // every photo has had its time
    private val main: Double                // same, plus the strips that are still catching up

    val duration: Double
    val frames: Int

    /** Where to jump so the user sees the ending they have just picked. */
    val endingPreview: Double get() = max(0.0, main - 0.8)

    init {
        require(count > 0) { "no photos" }
        val weight = DoubleArray(count) { i ->
            when (style.pace) {
                Pace.EVEN -> 1.0
                Pace.CALENDAR -> if (i < last) max(0.5, (shotAt[i + 1] - shotAt[i]) / DAY_MS) else 1.0
                Pace.EASE -> if (last == 0) 1.0 else { val x = 2.0 * i / last - 1; 0.5 + 1.5 * x * x }
            }
        }
        val norm = if (style.pace == Pace.EASE) count / weight.sum() else 1.0 // same total as Pace.EVEN
        var t = 0.0
        for (i in 0 until count) {
            start[i] = t
            length[i] = max(1.0 / FPS, weight[i] * norm / style.rate) // every photo gets at least one frame
            t += length[i]
        }
        body = t
        main = body + catchUp(style)
        duration = main + endingLength(style, main)
        frames = ceil(duration * FPS - EPS).toInt()
    }

    /** Frame number at [t] seconds. */
    fun indexAt(t: Double) = floor(t * FPS + EPS).toInt().coerceIn(0, frames - 1)

    fun frame(index: Int): FrameSpec {
        val t = index.toDouble() / FPS
        val past = t - main
        if (past <= 0) return moment(t)
        return when (style.ending) {
            Ending.PAUSE -> moment(t)
            Ending.BOOMERANG -> moment(if (past < REWIND_DELAY) main else max(0.0, main - (past - REWIND_DELAY) * REWIND_SPEED))
            Ending.SPLIT -> {
                val open = smooth((past - 0.3) / 0.8).toFloat()
                val now = moment(t)
                if (open <= 0f) return now
                val x = open / 2
                val then = Band(0f, x, listOf(Layer(0, 1f)))
                FrameSpec(
                    listOf(then) + now.bands.filter { it.to > x }.map { it.copy(from = max(it.from, x)) },
                    if (style.caption == Caption.NONE) emptyList()
                    else listOf(Label(0, false, open), Label(last, true, open)),
                    divider = x,
                )
            }
        }
    }

    /** The video without its ending. */
    private fun moment(t: Double): FrameSpec {
        val found = start.binarySearch(t + EPS)
        val i = (if (found >= 0) found else -found - 2).coerceIn(0, last) // the last photo that has come in
        val phase = if (t < body) ((t - start[i]) / length[i]).coerceIn(0.0, 1.0) else 1.0
        val p = i + phase + max(0.0, t - body) * style.rate // continuous position; runs past the end for the strips
        val nearest = min(p, last.toDouble()).roundToInt()
        return when (style.transition) {
            Transition.CUT -> whole(listOf(Layer(i, 1f)), i)
            Transition.SHORT -> {
                // Fixed steps per frame rather than time, so the fade looks the same at every speed.
                val step = floor((t - start[i]) * FPS + EPS).toInt()
                val steps = min(4, floor(length[i] * FPS * 2 / 3 + EPS).toInt())
                val a = if (i == 0 || step >= steps) 1.0 else 1 - (1 - (step + 1.0) / (steps + 1)).pow(1.5)
                whole(blend(i - 1 to 1 - a, i to a), i)
            }
            Transition.FLOW -> whole(flow(p), nearest)
            Transition.TRAIL -> whole(trail(p, t), nearest)
            Transition.STRIPS -> FrameSpec(
                List(STRIPS) { s -> Band(s / STRIPS.toFloat(), (s + 1) / STRIPS.toFloat(), flow(p - (STRIPS - 1 - s))) },
                label(nearest),
            )
        }
    }

    private fun whole(layers: List<Layer>, captionOf: Int) = FrameSpec(listOf(Band(0f, 1f, layers)), label(captionOf))

    private fun label(photo: Int) = if (style.caption == Caption.NONE) emptyList() else listOf(Label(photo, false, 1f))

    private fun flow(position: Double): List<Layer> {
        val p = position.coerceIn(0.0, last.toDouble())
        val i = p.toInt()
        return blend(i to 1 - (p - i), i + 1 to p - i)
    }

    /** Weighted average around the position. Starts sharp and comes back into focus on the last photo. */
    private fun trail(position: Double, t: Double): List<Layer> {
        val p = min(position, last.toDouble())
        val settle = ((t - start[last]) / 0.8).coerceIn(0.0, 1.0)
        val radius = 1 + (TRAIL_RADIUS - 1) * min(1.0, p / TRAIL_RADIUS) * (1 - settle)
        val near = max(0, ceil(p - radius).toInt())..min(last, floor(p + radius).toInt())
        return blend(*near.map { it to 1 - abs(p - it) / radius }.toTypedArray())
    }

    /** Drops photos too faint to see and makes the rest add up to 1. */
    private fun blend(vararg parts: Pair<Int, Double>): List<Layer> {
        val visible = parts.filter { it.second >= 0.004 }
        val sum = visible.sumOf { it.second }
        return visible.map { Layer(it.first, (it.second / sum).toFloat()) }
    }

    companion object {
        const val FPS = 24
        private const val DAY_MS = 86_400_000.0
        private const val EPS = 1e-6
        private const val STRIPS = 7
        private const val TRAIL_RADIUS = 3.0
        private const val REWIND_DELAY = 0.4
        private const val REWIND_SPEED = 2.0

        private fun smooth(x: Double) = x.coerceIn(0.0, 1.0).let { it * it * (3 - 2 * it) }
        private fun catchUp(s: VideoStyle) = if (s.transition == Transition.STRIPS) (STRIPS - 1.0) / s.rate else 0.0
        private fun endingLength(s: VideoStyle, main: Double) = when (s.ending) {
            Ending.PAUSE -> 1.0
            Ending.SPLIT -> 2.8
            Ending.BOOMERANG -> REWIND_DELAY + main / REWIND_SPEED
        }

        /** Length of the video for [days] daily photos in this style, seconds. */
        fun estimate(s: VideoStyle, days: Int): Double {
            val main = days.toDouble() / s.rate + catchUp(s)
            return main + endingLength(s, main)
        }
    }
}
