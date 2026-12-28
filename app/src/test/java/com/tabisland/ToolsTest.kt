package com.tabisland

import android.media.AudioManager.RINGER_MODE_NORMAL
import android.media.AudioManager.RINGER_MODE_SILENT
import android.media.AudioManager.RINGER_MODE_VIBRATE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolsTest {
    @Test fun ringerGoesRound() {
        assertEquals(RINGER_MODE_VIBRATE, nextRinger(RINGER_MODE_NORMAL, canSilence = true, canVibrate = true))
        assertEquals(RINGER_MODE_SILENT, nextRinger(RINGER_MODE_VIBRATE, canSilence = true, canVibrate = true))
        assertEquals(RINGER_MODE_NORMAL, nextRinger(RINGER_MODE_SILENT, canSilence = true, canVibrate = true))
        assertEquals(RINGER_MODE_SILENT, nextRinger(RINGER_MODE_NORMAL, canSilence = true, canVibrate = false))
    }

    @Test fun withoutAccessItNeverEntersSilent() {
        var mode: Int? = RINGER_MODE_NORMAL
        repeat(6) { mode = nextRinger(mode!!, canSilence = false, canVibrate = true); assertTrue(mode != RINGER_MODE_SILENT && mode != null) }
        assertEquals(RINGER_MODE_NORMAL, nextRinger(RINGER_MODE_NORMAL, canSilence = false, canVibrate = false))
        assertNull(nextRinger(RINGER_MODE_SILENT, canSilence = false, canVibrate = true)) // set elsewhere: only access gets out
    }

    @Test fun anyFilterButAllIsDnd() {
        assertFalse(isDnd(0)); assertFalse(isDnd(1))
        for (f in 2..4) assertTrue(isDnd(f))
    }

    @Test fun labelsSayTheState() {
        val s = ToolsState(torch = true, ringer = RINGER_MODE_VIBRATE, bluetooth = false, dnd = true, recorder = true)
        assertEquals("Flashlight, on", toolLabel(Tool.TORCH, s))
        assertEquals("Ringer, vibrate", toolLabel(Tool.RINGER, s))
        assertEquals("Do Not Disturb, on", toolLabel(Tool.DND, s))
        assertEquals("Bluetooth settings, Bluetooth is off", toolLabel(Tool.BLUETOOTH, s))
    }

    @Test fun doNotDisturbDoesNotHideTheRinger() {
        assertEquals(RINGER_MODE_NORMAL, ringerShown(RINGER_MODE_SILENT, RINGER_MODE_NORMAL, dnd = true, ours = false))
        assertEquals(RINGER_MODE_SILENT, ringerShown(RINGER_MODE_SILENT, RINGER_MODE_VIBRATE, dnd = true, ours = true))
        assertEquals(RINGER_MODE_VIBRATE, ringerShown(RINGER_MODE_VIBRATE, RINGER_MODE_VIBRATE, dnd = false, ours = false))
    }
}
