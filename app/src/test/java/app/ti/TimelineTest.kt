package app.ti

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TimelineTest {
    private val day = 86_400_000L

    /** Daily photos with one 12-day gap and two shots 20 hours apart, like a real archive. */
    private val shots = run {
        var t = 1_795_000_000_000L
        List(22) { i -> t.also { t += when (i) { 2 -> 12 * day; 3 -> day * 20 / 24; else -> day } } }
    }

    private fun everyStyle() = sequence {
        for (r in VideoStyle.RATES) for (t in Transition.entries) for (p in Pace.entries) for (e in Ending.entries)
            yield(VideoStyle(r, t, pace = p, ending = e))
    }

    private fun Timeline.all() = (0 until frames).map { frame(it) }

    @Test fun classicStyleKeepsTheOldTiming() {
        val t = Timeline(VideoStyle(), shots)
        assertEquals(3.75, t.duration, 1e-9) // 22 photos, 3 frames each, plus one second
        assertEquals(90, t.frames)
        val second = (3..5).map { t.frame(it).bands.single().layers.last().weight }
        assertEquals(0.46f, second[0], 0.01f); assertEquals(0.81f, second[1], 0.01f); assertEquals(1f, second[2], 0f)
    }

    @Test fun everyPhotoIsShownInEveryStyle() {
        for (s in everyStyle()) {
            val seen = Timeline(s, shots).all().flatMapTo(HashSet()) { it.photos }
            assertEquals("$s", shots.indices.toSet(), seen)
        }
    }

    @Test fun framesAreAlwaysCompletelyCovered() {
        for (s in everyStyle()) Timeline(s, shots).all().forEachIndexed { k, f ->
            assertEquals("$s frame $k", 0f, f.bands.first().from, 0f)
            assertEquals("$s frame $k", 1f, f.bands.last().to, 0f)
            f.bands.zipWithNext { a, b -> assertEquals("$s frame $k", a.to, b.from, 0f) }
            for (b in f.bands) {
                assertEquals("$s frame $k", 1f, b.layers.map { it.weight }.sum(), 1e-4f)
                assertTrue("$s frame $k", b.layers.all { it.photo in shots.indices })
                assertEquals("$s frame $k", b.layers.map { it.photo }.sorted(), b.layers.map { it.photo })
            }
        }
    }

    @Test fun videoStartsAndSettlesOnSharpPhotos() {
        for (s in everyStyle()) {
            val t = Timeline(s, shots)
            assertEquals("$s", setOf(0), t.frame(0).photos)
            val end = t.frame(t.frames - 1)
            when (s.ending) {
                Ending.PAUSE -> assertEquals("$s", setOf(21), end.photos)
                Ending.SPLIT -> { assertEquals("$s", setOf(0, 21), end.photos); assertEquals(0.5f, end.divider!!, 1e-3f) }
                Ending.BOOMERANG -> assertTrue("$s ${end.photos}", end.photos.all { it <= 3 })
            }
        }
    }

    @Test fun captionsFollowThePhotosForward() {
        for (s in everyStyle()) if (s.ending == Ending.PAUSE) {
            val order = Timeline(s, shots).all().map { it.labels.single().photo }
            assertEquals("$s", order.sorted(), order)
            assertEquals("$s", 21, order.last())
        }
        assertTrue(Timeline(VideoStyle(caption = Caption.NONE, ending = Ending.SPLIT), shots).all().all { it.labels.isEmpty() })
    }

    @Test fun calendarPaceHoldsThePhotoBeforeAGap() {
        val order = Timeline(VideoStyle(8, Transition.CUT, pace = Pace.CALENDAR), shots).all().map { it.photos.single() }
        val held = order.groupingBy { it }.eachCount()
        assertEquals(36, held[2]) // 12 days at 8 days per second
        assertEquals(3, held[1])
    }

    @Test fun easeIsSlowerAtTheEdges() {
        val order = Timeline(VideoStyle(4, Transition.CUT, pace = Pace.EASE), shots).all().map { it.photos.single() }
        val held = order.groupingBy { it }.eachCount()
        assertTrue("$held", held[0]!! > 2 * held[11]!!)
        assertEquals(Timeline(VideoStyle(4), shots).duration, Timeline(VideoStyle(4, pace = Pace.EASE), shots).duration, 1e-9)
    }

    @Test fun worksWithOneAndTwoPhotos() {
        for (n in 1..2) for (s in everyStyle()) {
            val t = Timeline(s, shots.take(n))
            val seen = t.all().flatMapTo(HashSet()) { it.photos }
            assertEquals("$s", (0 until n).toSet(), seen)
        }
    }

    @Test fun yearEstimateMatchesARealYear() {
        val year = List(365) { shots[0] + it * day }
        for (s in everyStyle()) if (s.pace != Pace.EASE || s.rate < 12) // very fast EASE is stretched to one frame per photo
            assertTrue("$s", abs(Timeline(s, year).duration - Timeline.estimate(s, 365)) < 0.01)
    }

    @Test fun styleSurvivesSavingAndBadData() {
        for (s in everyStyle()) assertEquals(s, VideoStyle.decode(s.encode()))
        assertEquals(VideoStyle(), VideoStyle.decode(null))
        assertEquals(VideoStyle(), VideoStyle.decode("5,SHORT,RAW,EVEN,PAUSE,DATE,FULL"))
        assertEquals(VideoStyle(), VideoStyle.decode("8,WARP"))
        assertNull(Timeline(VideoStyle(), shots).frame(10).divider)
    }
}
