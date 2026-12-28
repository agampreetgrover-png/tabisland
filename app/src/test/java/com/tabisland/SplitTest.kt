package com.tabisland

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

class SplitTest {
    private val now = 1_000_000L
    private val all: (String) -> Boolean = { true }
    private val noSplit: (String) -> Boolean = { it != "split" }
    private fun call(ringing: Boolean = false) = Call("c", "Mom", "", null, emptyList(), if (ringing) null else 0L, "dialer", null, ringing)
    private fun timer() = Timer("t", "Timer", null, 0L, true, "clock", null)
    private fun ongoing(key: String, rank: Int) = Ongoing(key, "nav", key, "", null, WHITE, null, rank, null, null)
    private fun media(playing: Boolean = true, lastPlayed: Long = now) =
        Media("Song", "Artist", null, playing, lastPlayed, 0, 0, 0, 1f, "spotify", null)

    // Island is a singleton: start and end with nothing on, and nothing remembered
    @Before @After fun reset() {
        Island.onChange = null; Island.hold = false; Island.demo = null
        Island.call = null; Island.timer = null; Island.media = null
        Island.clearOngoing("")
        repeat(10) { Island.dismissFlash() }
        Island.top(now, on = all)
    }

    /** The pill's and the bubble's item, by id. */
    private fun shown(at: Long = now, on: (String) -> Boolean = all) =
        Island.top(at, on = on)?.let { idOf(it) ?: "flash" } to Island.second?.let(::idOf)

    @Test fun activitiesInPriorityOrder() {
        val c = call(); val t = timer(); val m = media()
        val low = ongoing("low", 1); val torch = ongoing("torch", 2); val nav = ongoing("nav", 3)
        assertEquals(listOf(c, t, nav, torch, m, low), activities(c, t, listOf(low, torch, nav), m, now, all))
        assertEquals(listOf(m), activities(c, t, listOf(nav), m, now) { it == "media" })
        assertEquals(listOf(t), activities(call(ringing = true), t, emptyList(), media(false, now - PAUSED_KEEP_MS), now, all))
    }

    @Test fun secondBestGetsTheBubble() {
        Island.media = media()
        assertEquals("media" to null, shown())
        Island.timer = timer()
        assertEquals("timer:t" to "media", shown())
    }

    @Test fun progressHasAPlaceBesideMusic() {
        Island.media = media(); Island.putOngoing(ongoing("d", 1))
        assertEquals("media" to "ongoing:d", shown())
    }

    @Test fun switchedOffIsOnePillAndForgetsTheChoice() {
        Island.media = media(); Island.timer = timer()
        shown(); Island.cycle(1)
        assertEquals("media" to "timer:t", shown())
        assertEquals("timer:t" to null, shown(on = noSplit))
        Island.cycle(1)
        assertEquals("timer:t" to null, shown(on = noSplit))
        assertEquals("timer:t" to "media", shown())
    }

    @Test fun cyclingGoesRoundBothWays() {
        Island.call = call(); Island.timer = timer(); Island.media = media()
        assertEquals("call:c" to "timer:t", shown())
        Island.cycle(1); assertEquals("timer:t" to "media", shown())
        Island.cycle(1); assertEquals("media" to "call:c", shown())
        Island.cycle(1); assertEquals("call:c" to "timer:t", shown())
        Island.cycle(-1); assertEquals("media" to "call:c", shown())
    }

    @Test fun cyclingOneItemOrNoneDoesNothing() {
        assertNull(cycled(emptyList(), null, null, 1))
        assertNull(cycled(listOf(timer()), null, null, -1))
        Island.cycle(1)
        assertEquals(null to null, shown())
    }

    @Test fun swipingOnBringsWhatTheBubbleShows() {
        val acts = listOf(call(), timer(), media())
        assertEquals("media", cycled(acts, null, "media", 1))
        assertEquals("timer:t", cycled(acts, null, null, 1))
    }

    @Test fun tappingTheBubbleSwapsTheTwo() {
        Island.call = call(); Island.timer = timer(); Island.media = media()
        shown()
        Island.promote(Island.second!!)
        assertEquals("timer:t" to "call:c", shown())
        Island.promote(Island.second!!)
        assertEquals("call:c" to "timer:t", shown())
    }

    @Test fun choiceSurvivesUpdatesAndEndsWithItsItem() {
        Island.media = media(); Island.timer = timer()
        shown(); Island.cycle(1); shown()
        val next = media()
        Island.media = next // every playback update is a new object
        assertSame(next, Island.top(now, on = all))
        Island.media = null
        assertEquals("timer:t" to null, shown())
        Island.media = media() // back later: a new activity, not the old choice
        assertEquals("timer:t" to "media", shown())
    }

    @Test fun choiceReturnsAfterInterruptions() {
        Island.media = media(); Island.timer = timer()
        shown(); Island.cycle(1)
        val t = System.currentTimeMillis()
        Island.media = media(lastPlayed = t)
        Island.post(Flash("charge", "Charging", "80%", until = t + 60_000))
        assertEquals("flash" to null, shown(t)) // alone: nothing in the bubble
        Island.dismissFlash()
        assertEquals("media" to "timer:t", shown(t))
        Island.call = call(ringing = true)
        assertEquals("call:c" to null, shown(t))
        Island.call = null
        assertEquals("media" to "timer:t", shown(t))
    }

    @Test fun aNewActivityIsSeenEvenWhenOutranked() {
        Island.call = call(); Island.timer = timer()
        assertEquals("call:c" to "timer:t", shown())
        Island.putOngoing(ongoing("nav", 3))
        assertEquals("call:c" to "ongoing:nav", shown())
        Island.removeOngoing("nav")
        assertEquals("call:c" to "timer:t", shown())
    }

    @Test fun somethingStartingInsideAKnownActivityIsSeen() {
        Island.putOngoing(ongoing("privacy", 0)); shown() // the hotspot
        Island.call = call(); shown(); Island.timer = timer()
        assertEquals("call:c" to "timer:t", shown())
        Island.putOngoing(ongoing("privacy", 0)) // only an update
        assertEquals("call:c" to "timer:t", shown())
        Island.putOngoing(ongoing("privacy", 0), news = true) // the camera
        assertEquals("call:c" to "ongoing:privacy", shown())
    }

    @Test fun musicBackAfterAPauseIsSeenButNotEachNextSong() {
        Island.media = media(); shown()
        Island.call = call(); shown(); Island.timer = timer()
        assertEquals("call:c" to "timer:t", shown())
        Island.media = media(playing = false); Island.media = media(lastPlayed = now + 300) // between two songs
        assertEquals("call:c" to "timer:t", shown())
        Island.media = media(playing = false); Island.media = media(lastPlayed = now + 60_000)
        assertEquals("call:c" to "media", shown())
    }

    @Test fun aNewActivityDoesNotTakeThePillFromTheChoice() {
        Island.timer = timer(); Island.media = media()
        shown(); Island.cycle(1); shown()
        Island.call = call()
        assertEquals("media" to "call:c", shown())
    }

    @Test fun pausedMusicLeavesTheBubbleAfterFiveMinutes() {
        val m = media(playing = false)
        Island.timer = timer(); Island.media = m
        assertEquals("timer:t" to "media", shown())
        assertEquals(now + PAUSED_KEEP_MS, expiry(Island.second))
        assertEquals("timer:t" to null, shown(now + PAUSED_KEEP_MS))
    }

    @Test fun aDemoPlaysInThePill() {
        Island.media = media(); Island.timer = timer()
        shown(); Island.cycle(1); shown()
        Island.demo = "timer"
        assertEquals("timer:t" to "media", shown())
    }

    // Pixel 9a: 1080 px wide, density 2.625: 42 px gutters, a 109 px tall pill, 16 px gap, 1038 px cards
    @Test fun pillLeavesRoomForTheBubble() {
        val bubble = 16 + 109
        assertEquals(150, splitSide(150, 147, 519, 109, bubble)) // fits as it is
        assertEquals(339, splitSide(464, 147, 519, 109, bubble)) // a full-width one is capped
        assertEquals(519, 109 / 2 + 1 + 339 + bubble) // and the bubble then ends on the cards' own edge
    }

    @Test fun noBubbleWithoutRoom() {
        assertNull(splitSide(200, 147, 300, 109, 125)) // cap 120, below the narrowest useful side
        assertEquals(100, splitSide(100, 147, 300, 109, 125)) // but a pill already narrower than that is fine
        assertNull(splitSide(200, 200, 370, 109, 125)) // a running time can't be cut
        assertNull(splitSide(54, 147, -50, 109, 125))
    }
}
