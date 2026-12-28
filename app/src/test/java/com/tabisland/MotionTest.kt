package com.tabisland

import android.view.HapticFeedbackConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max

class MotionTest {
    private class Run(val peak: Float, val low: Float, val crossings: Int, val settledAt: Float)

    /** Springs [from] → [to] at 60 fps, reporting progress as 0..1 of the way. */
    private fun run(spec: Spec, from: Float = 0f, to: Float = 100f, v: Float = 0f, calm: Boolean = false): Run {
        val s = Spring(from).apply { target = to; velocity = v }
        if (calm) s.calm(spec)
        var peak = 0f; var low = 0f; var crossings = 0; var settledAt = Float.MAX_VALUE; var t = 0f; var over = false
        while (t < 3f) {
            s.advance(1 / 60f, spec); t += 1 / 60f
            val p = (s.value - from) / (to - from)
            peak = max(peak, p); low = minOf(low, p)
            if (p > 1.0005f != over && abs(p - 1f) > 0.0005f) { over = !over; crossings++ }
            if (settledAt == Float.MAX_VALUE && s.settled(0.5f)) settledAt = t
        }
        return Run(peak, low, crossings, settledAt)
    }

    @Test fun expandOvershootsOnceAndSlightly() {
        for (spec in listOf(Motion.EXPAND_W, Motion.EXPAND_H, Motion.SPLIT)) {
            val r = run(spec)
            assertTrue("peak=${r.peak}", r.peak in 1.005f..1.04f)
            assertTrue("crossings=${r.crossings}", r.crossings <= 2) // over and back, no second wobble
            assertTrue("settledAt=${r.settledAt}", r.settledAt < 0.8f)
        }
    }

    @Test fun collapseNeverOvershoots() {
        for (spec in listOf(Motion.COLLAPSE_W, Motion.COLLAPSE_H, Motion.MERGE, Motion.CONTENT, Motion.CONTENT_OUT)) {
            val r = run(spec, from = 200f, to = 42f)
            assertTrue("peak=${r.peak}", r.peak <= 1.0005f)
            assertTrue("settledAt=${r.settledAt}", r.settledAt < 0.7f)
        }
    }

    // the finger's speed is handed over when a drag ends: right at the pill's size, a flick used to push past it
    @Test fun collapseAbsorbsAFlick() {
        for (spec in listOf(Motion.COLLAPSE_W, Motion.COLLAPSE_H)) for (from in listOf(200f, 60f, 43f, 42f)) {
            val s = Spring(from).apply { target = 42f; velocity = -2600f; calm(spec) }
            repeat(120) { s.advance(1 / 60f, spec); assertTrue("from=$from at ${s.value}", s.value >= 41.99f) }
        }
        val away = Spring(60f).apply { target = 42f; velocity = 500f; calm(Motion.COLLAPSE_H) }
        assertEquals(500f, away.velocity) // moving the other way carries on: it can't overshoot
    }

    // the service refreshes TalkBack's list 150 ms after a card changes: the old one must have gone (3 %) by then
    @Test fun contentClearsInTime() {
        val s = Spring(1f).apply { target = 0f }
        repeat(8) { s.advance(1 / 60f, Motion.CONTENT_OUT) }
        assertTrue("left=${s.value}", s.value <= 0.03f)
    }

    @Test fun reversingMidFadeStillArrives() {
        val s = Spring(1f).apply { target = 0f }
        repeat(3) { s.advance(1 / 60f, Motion.CONTENT_OUT) }
        val v = s.velocity
        s.target = 1f
        assertTrue(v < 0f && s.velocity == v)
        repeat(60) { s.advance(1 / 60f, Motion.CONTENT) }
        assertTrue(s.settled(0.01f))
    }

    @Test fun slowMotionStepsAreStable() {
        val s = Spring(0f).apply { target = 1f }
        repeat(40) { s.advance(0.048f, Motion.CONTENT_OUT) } // the longest frame the island accepts
        assertTrue(s.settled(0.01f))
    }

    @Test fun rubberBandResistsAndNeverRunsOut() {
        assertEquals(0f, Motion.band(0f, 60f))
        assertEquals(0.5f, Motion.band(60f, 60f))
        assertEquals(-Motion.band(30f, 60f), Motion.band(-30f, 60f))
        assertTrue(Motion.band(20f, 60f) - Motion.band(10f, 60f) > Motion.band(120f, 60f) - Motion.band(110f, 60f))
        assertTrue(Motion.band(10_000f, 60f) < 1f)
    }

    @Test fun dragStretchGrowsWithoutAJumpAndStaysSmall() {
        assertEquals(0f, Motion.dragStretch(0f))
        assertTrue(Motion.dragStretch(-0.2f) < 0f) // pushed back past the start: it squashes
        var last = Motion.dragStretch(-3f)
        var p = -3f
        while (p < 4f) {
            p += 0.01f
            val s = Motion.dragStretch(p)
            assertTrue("p=$p", s > last && s - last < 0.06f && abs(s) < 1f)
            last = s
        }
    }

    @Test fun stretchNarrowsLessThanItStretches() {
        val most = 1f + Motion.STRETCH
        assertTrue(Motion.across(most) < 1f && Motion.across(most) > 1f - Motion.STRETCH)
        assertTrue(Motion.across(1f - Motion.STRETCH) > 1f)
        assertEquals(1f, most * Motion.across(most) * Motion.across(most), 0.0001f) // volume
    }

    @Test fun thresholdTicksOncePerCrossing() {
        var past = false; var ticks = 0
        for (p in listOf(0.3f, 0.49f, 0.51f, 0.49f, 0.51f, 0.47f, 0.7f, 0.44f, 0.46f, 0.48f, 0.3f)) {
            val now = Motion.pastHalf(p, past)
            if (now != past) ticks++
            past = now
        }
        assertEquals(2, ticks)
        assertFalse(past)
    }

    @Test fun oneHapticPerVisibleChange() {
        assertEquals(HapticFeedbackConstants.CONFIRM, Motion.haptic(wasCard = false, card = true, grew = true))
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, Motion.haptic(wasCard = true, card = false, grew = false))
        assertEquals(HapticFeedbackConstants.CONTEXT_CLICK, Motion.haptic(wasCard = false, card = false, grew = true))
        assertNull(Motion.haptic(wasCard = true, card = true, grew = false))
        assertNull(Motion.haptic(wasCard = false, card = false, grew = false))
    }

    // ---- the cover's colour ----

    private fun lum(c: Int) = luminance((c shr 16 and 0xFF).toFloat(), (c shr 8 and 0xFF).toFloat(), (c and 0xFF).toFloat())

    @Test fun vibrantBeatsLightVibrantBeatsDominant() {
        val red = 0xFFFF4030.toInt(); val pink = 0xFFFFC0D0.toInt(); val grey = 0xFFF0F0F0.toInt()
        assertEquals(red, pickTint(red, pink, grey))
        assertEquals(pink, pickTint(null, pink, grey))
        assertEquals(grey, pickTint(null, null, grey))
        assertNull(pickTint(null, null, null))
    }

    @Test fun everyTintReadsOnBlack() {
        for (c in listOf(0xFF0000FF, 0xFF000040, 0xFF200000, 0xFF101010, 0xFF000000, 0xFF3010A0, 0xFFFFFFFF).map { it.toInt() }) {
            val out = readable(c)
            assertTrue(Integer.toHexString(out), (lum(out) + 0.05f) / 0.05f >= 4.4f)
            assertEquals(0xFF, out ushr 24)
        }
        val blue = readable(0xFF0000FF.toInt()) // still clearly blue
        assertTrue((blue and 0xFF) > (blue shr 16 and 0xFF) + 60)
    }
}
