package com.tabisland

import android.media.MediaRecorder.AudioSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSignalsTest {
    private val settle = PrivacyUse.SETTLE_MS
    private val none = emptyList<Signal>()
    private fun PrivacyUse.at(now: Long, locked: Boolean = false, micExpected: Boolean = false) = visible(now, locked, micExpected)

    @Test fun shortUseStaysHidden() {
        val u = PrivacyUse().apply { camera(true, 1000) }
        assertEquals(none, u.at(1000))
        assertEquals(settle, u.nextCheck(1000))
        assertEquals(listOf(Signal.CAMERA), u.at(1000 + settle))
        assertNull(u.nextCheck(1000 + settle))
        u.camera(true, 5000) // a second camera opening doesn't start the wait again
        assertEquals(listOf(Signal.CAMERA), u.at(5000))
        u.camera(false, 6000)
        assertEquals(none, u.at(6000)) // gone at once
    }

    @Test fun faceUnlockNeverShows() {
        val u = PrivacyUse().apply { camera(true, 0) }
        assertEquals(none, u.at(8000, locked = true)) // eight seconds of trying, still locked
        assertEquals(none, u.at(8100)) // unlocked, the camera not closed yet
        assertEquals(settle, u.nextCheck(8100))
        u.camera(false, 8300)
        assertEquals(none, u.at(8100 + settle))
    }

    @Test fun useThatOutlastsTheUnlockShows() {
        val u = PrivacyUse().apply { mic(true, 0) }
        u.at(5000, locked = true)
        u.at(6000)
        assertEquals(listOf(Signal.MIC), u.at(6000 + settle))
    }

    @Test fun micIsExpectedInACallOrRecording() {
        val u = PrivacyUse().apply { mic(true, 0); camera(true, 0) }
        assertEquals(listOf(Signal.CAMERA), u.at(9000, micExpected = true))
        assertEquals(listOf(Signal.CAMERA), u.at(9000)) // just over: the app may still be letting go of it
        assertEquals(listOf(Signal.CAMERA, Signal.MIC), u.at(9000 + settle))
    }

    @Test fun hotspotShowsAtOnceAndWhileLocked() {
        val u = PrivacyUse().apply { hotspot = true; mic(true, 0) }
        assertEquals(listOf(Signal.HOTSPOT), u.at(0, locked = true))
        assertEquals(listOf(Signal.MIC, Signal.HOTSPOT), u.at(100).let { u.at(100 + settle) })
    }

    @Test fun onlyRealListeningCounts() {
        assertTrue(micInUse(AudioSource.MIC, silenced = false))
        assertTrue(micInUse(AudioSource.CAMCORDER, silenced = false))
        assertTrue(micInUse(AudioSource.VOICE_COMMUNICATION, silenced = false))
        assertFalse(micInUse(AudioSource.MIC, silenced = true))
        assertFalse(micInUse(AudioSource.VOICE_RECOGNITION, silenced = false)) // assistant, dictation
        assertFalse(micInUse(AudioSource.REMOTE_SUBMIX, silenced = false)) // the phone's own sound
        assertFalse(micInUse(1999, silenced = false)) // HOTWORD
    }

    @Test fun recordingBeatsMusicAndPrivacyComesLast() {
        val rec = Ongoing("r", "record", "", "", null, RED, null, 2, null, null, base = 0L, pulse = true)
        val privacy = Ongoing(PRIVACY, "privacy", "", "Mic", null, GREEN, null, 0, null, null)
        val order = Ongoing("o", "progress", "", "12m", null, BLUE, null, 1, null, null)
        val music = Media("Song", "Artist", null, true, 0, 0, 0, 0, 1f, null, null)
        assertEquals(rec, pick(null, null, emptyList(), listOf(privacy, order, rec), music, 0) { true })
        assertEquals(music, pick(null, null, emptyList(), listOf(privacy, order), music, 0) { true })
        assertEquals(order, pick(null, null, emptyList(), listOf(privacy, order), null, 0) { true })
        assertEquals(privacy, pick(null, null, emptyList(), listOf(privacy), null, 0) { true })
        assertNull(pick(null, null, emptyList(), listOf(rec), null, 0) { it != "record" }) // off: nothing, not a timer
    }

    @Test fun onlyWifiTetheringIsAHotspot() {
        assertTrue(isHotspot(listOf("wlan1")))
        assertTrue(isHotspot(listOf("rndis0", "ap_br_wlan2")))
        assertFalse(isHotspot(listOf("rndis0")))
        assertFalse(isHotspot(listOf("bt-pan")))
        assertFalse(isHotspot(emptyList()))
        assertFalse(isHotspot(null))
    }

    @Test fun micLeftOverFromACallIsNotShown() {
        val p = PrivacyUse()
        p.mic(true, 0)
        assertEquals(emptyList<Signal>(), p.visible(300_000, locked = false, micExpected = true)) // a five minute call
        assertEquals(emptyList<Signal>(), p.visible(300_100, locked = false, micExpected = false)) // its notification goes first
        assertEquals(1400L, p.nextCheck(300_200))
        assertEquals(listOf(Signal.MIC), p.visible(301_700, locked = false, micExpected = false)) // still listening: that is news
    }
}
