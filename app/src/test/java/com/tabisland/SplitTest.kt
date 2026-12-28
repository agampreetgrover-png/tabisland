package com.tabisland

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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
        Island.call = null; Island.clearTimers(); Island.media = null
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
        assertEquals(listOf(c, t, nav, torch, m, low), activities(c, listOf(t), listOf(low, torch, nav), m, now, all))
        assertEquals(listOf(m), activities(c, listOf(t), listOf(nav), m, now) { it == "media" })
        assertEquals(listOf(t), activities(call(ringing = true), listOf(t), emptyList(), media(false, now - PAUSED_KEEP_MS), now, all))
    }

    private fun timer(key: String, base: Long?, down: Boolean = true, pkg: String = "clock", left: Long? = null) =
        Timer(key, key, null, base, down, pkg, null, left)

    @Test fun soonestTimerFirstThenStopwatchThenPaused() {
        val late = timer("late", 9_000); val soon = timer("soon", 5_000); val watch = timer("watch", 1_000, down = false)
        val paused = timer("paused", null, left = 252_000)
        assertEquals(listOf(soon, late, watch, paused), timerOrder(listOf(paused, watch, late, soon)))
        assertEquals(listOf(late), timerOrder(listOf(late, timer("summary", 9_010)))) // one timer in two notifications
        assertEquals(2, timerOrder(listOf(late, timer("other", 9_010, pkg = "oven"))).size)
    }

    @Test fun secondTimerWaitsBehindNavigationButNotMusic() {
        val a = timer("a", 5_000); val b = timer("b", 9_000); val nav = ongoing("nav", 3); val m = media()
        assertEquals(listOf(a, nav, b, m), activities(null, listOf(b, a), listOf(nav), m, now, all))
        Island.setTimers("n", listOf(b, a))
        assertEquals("timer:a" to "timer:b", shown())
        Island.setTimers("n", listOf(b)) // the first ended
        assertEquals("timer:b" to null, shown())
    }

    @Test fun aTimerPausedInTheBubbleStaysThere() {
        Island.setTimers("a", listOf(timer("a", 5_000))); Island.setTimers("b", listOf(timer("b", 7_000))); Island.setTimers("c", listOf(timer("c", 9_000)))
        shown(); Island.promote(timer("b", 7_000)); Island.promote(timer("a", 5_000))
        assertEquals("timer:a" to "timer:b", shown())
        Island.keepBeside(Island.second!!)
        Island.setTimers("b", listOf(timer("b", null, left = 2_000)))
        assertEquals("timer:a" to "timer:b", shown())
    }

    @Test fun bubbleSaysWhatFits() {
        fun order(text: String, short: String? = null) = Ongoing("o", "progress", "", text, null, BLUE, null, 1, null, null, short = short)
        assertEquals("12m", bubbleText(order("12m")))
        assertNull(bubbleText(order("45%"))); assertNull(bubbleText(order("Hotspot")))
        assertEquals("142/3", bubbleText(order("PBKS 142/3 · 15.2", short = "142/3")))
        assertEquals("4:12", bubbleText(timer("t", null, left = 252_000)))
        assertNull(bubbleText(timer("t", 5_000))) // running: it ticks by itself
        assertEquals("4:12", trimClock("04:12")); assertEquals("−0:07", trimClock("−00:07"))
        assertEquals("12:45", trimClock("12:45")); assertEquals("1:04:12", trimClock("1:04:12"))
        assertEquals(12f, fitText(2f, 30f, 12f, 10f)); assertEquals(11f, fitText(2f, 22f, 12f, 10f)); assertNull(fitText(4f, 30f, 12f, 10f))
        assertEquals(8f, chord(5f, 3f)); assertEquals(0f, chord(5f, 6f))
    }

    @Test fun bubbleTextFollowsThePillsHeight() {
        val time = 2.1f; val minutes = 2.05f; val long = 2.7f; val hours = 4.1f // widths of "4:12", "12m", "12:45", "1:04:12" at size 1, roughly
        assertEquals(12f, bubbleTextSize(time, 36f, ring = false)); assertTrue(bubbleTextSize(minutes, 36f, ring = true)!! > 11f)
        assertTrue(bubbleTextSize(long, 36f, ring = false)!! in 10f..11f); assertNull(bubbleTextSize(hours, 36f, ring = false))
        assertNull(bubbleTextSize(time, 26f, ring = false)); assertNull(bubbleTextSize(minutes, 26f, ring = true)) // slider at its lowest: the icon
        assertEquals(14f, bubbleTextSize(time, 52f, ring = true)); assertTrue(bubbleTextSize(hours, 52f, ring = false) != null)
        assertNull(bubbleTextSize(time, 0f, ring = true)) // not laid out yet
    }

    @Test fun onlyWhatSitsStillDims() {
        assertNull(still(media())); assertTrue(still(media(playing = false)) != null)
        assertNull(still(timer("t", 5_000))); assertTrue(still(timer("t", null, left = 1)) != null)
        assertNull(still(ongoing("torch", 2))); assertNull(still(call()))
    }

    @Test fun quickActionsAreOnlyForWhatHasOne() {
        assertEquals("Pause", quickLabel(media())); assertEquals("Play", quickLabel(media(playing = false)))
        assertEquals("Turn off", quickLabel(ongoing("torch", 2)))
        assertNull(quickLabel(timer())); assertNull(quickLabel(ongoing("nav", 3))); assertNull(quickLabel(call())); assertNull(quickLabel(null))
        assertTrue(isTimerToggle("Pause", running = true, countDown = true)); assertTrue(isTimerToggle("Resume", running = false, countDown = true))
        assertTrue(isTimerToggle("Stop", running = true, countDown = false)); assertFalse(isTimerToggle("Stop", running = true, countDown = true))
        assertFalse(isTimerToggle("+1 min", running = true, countDown = true)); assertFalse(isTimerToggle("Reset", running = false, countDown = false))
    }

    @Test fun secondBestGetsTheBubble() {
        Island.media = media()
        assertEquals("media" to null, shown())
        Island.setTimers("t", listOf(timer()))
        assertEquals("timer:t" to "media", shown())
    }

    @Test fun progressHasAPlaceBesideMusic() {
        Island.media = media(); Island.putOngoing(ongoing("d", 1))
        assertEquals("media" to "ongoing:d", shown())
    }

    @Test fun switchedOffIsOnePillAndForgetsTheChoice() {
        Island.media = media(); Island.setTimers("t", listOf(timer()))
        shown(); Island.cycle(1)
        assertEquals("media" to "timer:t", shown())
        assertEquals("timer:t" to null, shown(on = noSplit))
        Island.cycle(1)
        assertEquals("timer:t" to null, shown(on = noSplit))
        assertEquals("timer:t" to "media", shown())
    }

    @Test fun cyclingGoesRoundBothWays() {
        Island.call = call(); Island.setTimers("t", listOf(timer())); Island.media = media()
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
        Island.call = call(); Island.setTimers("t", listOf(timer())); Island.media = media()
        shown()
        Island.promote(Island.second!!)
        assertEquals("timer:t" to "call:c", shown())
        Island.promote(Island.second!!)
        assertEquals("call:c" to "timer:t", shown())
    }

    @Test fun choiceSurvivesUpdatesAndEndsWithItsItem() {
        Island.media = media(); Island.setTimers("t", listOf(timer()))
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
        Island.media = media(); Island.setTimers("t", listOf(timer()))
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
        Island.call = call(); Island.setTimers("t", listOf(timer()))
        assertEquals("call:c" to "timer:t", shown())
        Island.putOngoing(ongoing("nav", 3))
        assertEquals("call:c" to "ongoing:nav", shown())
        Island.removeOngoing("nav")
        assertEquals("call:c" to "timer:t", shown())
    }

    @Test fun somethingStartingInsideAKnownActivityIsSeen() {
        Island.putOngoing(ongoing("privacy", 0)); shown() // the hotspot
        Island.call = call(); shown(); Island.setTimers("t", listOf(timer()))
        assertEquals("call:c" to "timer:t", shown())
        Island.putOngoing(ongoing("privacy", 0)) // only an update
        assertEquals("call:c" to "timer:t", shown())
        Island.putOngoing(ongoing("privacy", 0), news = true) // the camera
        assertEquals("call:c" to "ongoing:privacy", shown())
    }

    @Test fun musicBackAfterAPauseIsSeenButNotEachNextSong() {
        Island.media = media(); shown()
        Island.call = call(); shown(); Island.setTimers("t", listOf(timer()))
        assertEquals("call:c" to "timer:t", shown())
        Island.media = media(playing = false); Island.media = media(lastPlayed = now + 300) // between two songs
        assertEquals("call:c" to "timer:t", shown())
        Island.media = media(playing = false); Island.media = media(lastPlayed = now + 60_000)
        assertEquals("call:c" to "media", shown())
    }

    @Test fun aNewActivityDoesNotTakeThePillFromTheChoice() {
        Island.setTimers("t", listOf(timer())); Island.media = media()
        shown(); Island.cycle(1); shown()
        Island.call = call()
        assertEquals("media" to "call:c", shown())
    }

    @Test fun pausedMusicLeavesTheBubbleAfterFiveMinutes() {
        val m = media(playing = false)
        Island.setTimers("t", listOf(timer())); Island.media = m
        assertEquals("timer:t" to "media", shown())
        assertEquals(now + PAUSED_KEEP_MS, expiry(Island.second))
        assertEquals("timer:t" to null, shown(now + PAUSED_KEEP_MS))
    }

    @Test fun aDemoPlaysInThePill() {
        Island.media = media(); Island.setTimers("t", listOf(timer()))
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

    @Test fun onePausedTimerInTwoNotificationsCountsOnce() {
        val child = timer("child", null, left = 252_000); val sum = timer("sum", null, left = 252_000)
        assertEquals(listOf(child), timerOrder(listOf(child, sum)))
        assertEquals(2, timerOrder(listOf(child, timer("b", null, left = 60_000))).size)
    }

    @Test fun timersKeepTheirKeysWhenAnotherEnds() {
        fun keys(old: List<Timer>, vararg new: Timer) = keepKeys("n", old, new.toList()).map { it.key }
        val old = listOf(timer("n", 5_000), timer("n#1", 60_000), timer("n#2", 90_000))
        assertEquals(listOf("n", "n#1", "n#2"), keys(emptyList(), *old.toTypedArray()))
        assertEquals(listOf("n#1", "n#2"), keys(old, timer("x", 60_000), timer("x", 90_000)))
        assertEquals(listOf("n#2", "n", "n#1"), keys(old, timer("x", 90_000), timer("x", 5_000), timer("x", 60_000))) // reordered
        assertEquals(listOf("n", "n#1", "n#2"), keys(old, timer("x", 5_000), timer("x", null, left = 40_000), timer("x", 90_000))) // one paused
        assertEquals(4, keys(old, timer("x", 5_000), timer("x", 60_000), timer("x", 90_000), timer("x", 200_000)).toSet().size)
    }

    @Test fun aSwipedToTimerStaysWhenAnotherEnds() {
        Island.setTimers("n", listOf(timer("n", 5_000), timer("n#1", 60_000), timer("n#2", 90_000)))
        shown(); Island.promote(timer("n#1", 60_000)); assertEquals("timer:n#1", shown().first)
        Island.setTimers("n", listOf(timer("n", 60_000), timer("n#1", 90_000)))
        assertEquals("timer:n#1" to "timer:n#2", shown())
    }

    @Test fun aTimerResumedInTheBubbleStaysThere() {
        Island.setTimers("a", listOf(timer("a", 9_000))); Island.setTimers("b", listOf(timer("b", null, left = 1_000)))
        assertEquals("timer:a" to "timer:b", shown())
        Island.keepBeside(Island.second!!); Island.setTimers("b", listOf(timer("b", 5_000)))
        assertEquals("timer:a" to "timer:b", shown())
    }
}
