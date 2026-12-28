package com.tabisland

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryTest {
    @Test fun currentInAnyUnitAndSign() {
        assertEquals(415_625L, microAmps(415_625, 4_895_000)) // this Pixel, charging
        assertEquals(3_000_000L, microAmps(-3_000_000, 4_895_000)) // negative while charging
        assertEquals(3_000_000L, microAmps(3_000, 4_895)) // a phone that reports mA and mAh
        assertEquals(5_000L, microAmps(5_000, 4_895_000)) // a trickle in µA isn't 5 A
        assertNull(microAmps(3_000, 0)); assertNull(microAmps(0, 4_895_000)); assertNull(microAmps(Int.MIN_VALUE, Int.MIN_VALUE))
    }

    @Test fun fastOnlyFromRealPower() {
        assertEquals(12f, watts(4_000, 3_000_000)!!, 0.01f)
        assertNull(watts(0, 3_000_000)); assertNull(watts(4, 3_000_000)); assertNull(watts(4_000, null))
        assertFalse(isFast(watts(4_470, 415_625), watts(5_000, 3_000_000))) // a 15 W USB port, nearly full
        assertTrue(isFast(watts(4_100, 4_500_000), null))
        assertTrue(isFast(watts(4_470, 415_625), watts(9_000, 2_500_000))) // a 22 W charger, nearly full
        assertFalse(isFast(7.5f, 10f)); assertFalse(isFast(null, null)) // wireless; unknown
    }

    @Test fun timeToFullOnlyWhenKnown() {
        assertEquals("42m", timeToFull(42 * 60_000L)); assertEquals("1m", timeToFull(5_000))
        assertEquals("1h 5m", timeToFull(65 * 60_000L)); assertEquals("2h", timeToFull(120 * 60_000L))
        assertNull(timeToFull(-1)); assertNull(timeToFull(0)); assertNull(timeToFull(30 * 3_600_000L))
    }

    /** The levels at which it alerts; −1 stands for unplugged. */
    private fun alerts(limit: Int, vararg levels: Int): List<Int> {
        val c = ChargeLimit()
        return levels.filter { if (it < 0) c.crossed(50, false, limit) else c.crossed(it, true, limit) }
    }

    @Test fun limitAlertsOncePerCharge() {
        assertEquals(listOf(80), alerts(80, 78, 79, 80, 80, 79, 80, 81, 90))
        assertEquals(listOf(81), alerts(80, 79, 81)) // a reading skipped while asleep
        assertEquals(listOf(80), alerts(80, 79, 80, 80, 80)) // a Pixel that stops itself at 80
        assertEquals(listOf(80, 80), alerts(80, 79, 80, -1, 79, 80))
    }

    @Test fun limitStaysQuiet() {
        assertEquals(emptyList<Int>(), alerts(80, 80, 85, 100)) // plugged in at or above it
        assertEquals(emptyList<Int>(), alerts(0, 79, 80, 100)) // off
        assertEquals(emptyList<Int>(), alerts(85, 78, 80, 80)) // held at 80 by the phone
        assertEquals(emptyList<Int>(), alerts(80, 79, -1, 80)) // unplugged in between
    }

    @Test fun anotherLimitIsDueAgain() {
        val c = ChargeLimit()
        assertEquals(listOf(80 to 80, 85 to 85), listOf(79 to 80, 80 to 80, 82 to 80, 84 to 85, 85 to 85, 86 to 85, 86 to 80).filter { (level, limit) -> c.crossed(level, true, limit) })
    }
}
