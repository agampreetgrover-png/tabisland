package com.tabisland

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TransitTest {
    private fun read(vararg t: String, chip: String? = null) = transit("Uber", chip, t.toList())

    @Test fun ride() {
        val r = read("Arriving in 4 mins", "White Swift, PB02AB1234. Your start PIN is 4821")!!
        assertEquals("PB02 AB 1234", r.title); assertEquals("4m", r.text); assertEquals("4m", r.short)
        assertEquals("Uber, 4 minutes, PB02 AB 1234", r.label)
        assertEquals("4m · PB02 AB 1234 · PIN 4821", r.facts)
    }

    @Test fun theLockScreenGetsMinutesOnly() {
        val r = read("Arriving in 4 mins", "PB02AB1234, OTP 4821")!!
        val o = r.ongoing("k", "transit", "Arriving in 4 mins", "PB02AB1234, OTP 4821", null, BLUE, null, 2, "com.ubercab", null)
        val l = o.guarded(true) as Ongoing
        assertEquals("", l.title); assertEquals("4m", l.text); assertEquals("Uber, 4 minutes", l.label); assertNull(l.card)
        assertEquals(idOf(o), idOf(l))
        assertSame(o, o.guarded(false))
        for (s in listOf(r.title, r.text, r.short!!, r.label)) assertFalse(s, "4821" in s) // nor the open pill, with the PIN
        val none = read("Your ride", "PB02AB1234, OTP 4821")!!
        assertEquals("", none.lockTitle + none.lockText); assertEquals("Uber", none.lockLabel)
    }

    @Test fun plates() {
        for (t in listOf("PB02AB1234", "PB 02 AB 1234", "PB-02-AB-1234", "(PB02 AB1234)")) assertEquals(t, "PB02 AB 1234", plate(t))
        assertEquals("DL1 CAB 1234", plate("DL 1C AB 1234"))
        assertEquals("KA5 M 1234", plate("KA5M1234"))
        assertEquals("22 BH 1234 AA", plate("22BH1234AA")); assertEquals("22 BH 1234 A", plate("22-BH-1234-A"))
        for (t in listOf("in 10 am 2026", "IN 10 AM 2026", "Order AB12CD3456", "PNR 2345678901", "PB02AB12345")) assertNull(t, plate(t))
    }

    @Test fun pins() {
        for (t in listOf("OTP 4821", "OTP: 4821", "Your start PIN is 4821", "4821 is your ride OTP", "PIN to start your ride is 4821", "Start code - 4821"))
            assertEquals(t, "4821", startPin(t))
        for (t in listOf("Pin code 411001", "PNR 2345678901", "PB02 AB 1234", "Fare 4821")) assertNull(t, startPin(t))
    }

    @Test fun trains() {
        val r = read("12014 Shatabdi", "Arriving Ludhiana in 12 min, platform 5. Running late by 8 min")!!
        assertEquals("PF 5", r.title); assertEquals("12m", r.text)
        assertEquals("12m · Platform 5 · 8m late", r.facts)
        assertEquals("8m late", read("Train 12014 is 8 mins late")!!.text)
        assertEquals("Gate 22B", read("Boarding at Gate 22B")!!.title)
        for (t in listOf("Platform fee 5 added", "Investigate 22", "Uber is running", "You're online")) assertNull(t, read(t))
    }

    @Test fun chipGivesOnlyATime() {
        assertEquals("4m", read("On the way", chip = "4 min")!!.text)
        assertEquals("4m", read("On the way", chip = "4m")!!.text)
        val r = read("PB02AB1234", chip = "PIN 4821")!!
        assertEquals("", r.text)
        assertEquals("40%", transit("Uber", null, listOf("On trip"), percent = 40)!!.text)
        assertTrue(transit("Uber", null, listOf("On trip"), timed = true) != null)
    }

    @Test fun rideIsHere() {
        for (t in listOf("Your ride is here", "Your driver has arrived", "Ravi is waiting for you", "Captain reached your pickup")) assertTrue(t, isHere(t, ""))
        for (t in listOf("Arriving in 4 mins", "Meet your driver here in 2 min")) assertFalse(t, isHere(t, ""))
    }

    @Test fun cardTextSaysEverythingOnce() {
        assertEquals("White Swift, PB02AB1234\nShare your trip",
            fullText("Arriving in 4 mins", listOf("Arriving in 4 mins", "White Swift, PB02AB1234\nShare your trip", "White Swift", "", "White Swift, PB02AB1234")))
    }

    @Test fun aDelayIsNotTheArrival() {
        for (t in listOf("Running late by 45 min", "Delay of 45 min", "Late by 45 mins, now at Ambala")) {
            val r = read(t)!!
            assertEquals(t, "45m late", r.text); assertNull(t, r.short); assertEquals(t, "", r.lockText)
        }
        val r = read("Running late by 8 min. Arriving in 12 min")!!
        assertEquals("12m", r.text); assertEquals("12m · 8m late", r.facts)
    }

    @Test fun delaysOfHours() {
        for (t in listOf("Train 12014 is 1 hr 20 min late", "Train delayed by 1 hr 20 min", "Late by 1h 20m", "1 hour and 20 minutes late")) assertEquals(t, "1h 20m late", read(t)!!.text)
        assertEquals("2h late", read("Running late by 2 hours")!!.text)
        assertEquals("Uber, 1 hour 20 minutes late", read("Train is 1 hr 20 min late")!!.label)
    }

    @Test fun aChipNeverShowsACode() {
        for (c in listOf("PIN 4821", "OTP: 4821", "Code 4821")) for (trip in listOf(true, false)) assertNull(c, chipText(c, trip, order = false))
        assertNull(chipText("4821", trip = true, order = false)); assertNull(chipText("4821", trip = false, order = true))
        assertNull(chipText("Meet Ravi", trip = true, order = false))
        assertEquals("4m", chipText("4 min", trip = true, order = false)); assertEquals("4m", chipText("4 m", trip = false, order = true).orEmpty().replace(" ", ""))
        assertEquals("200 m", chipText("200 m", trip = false, order = false)); assertEquals("45%", chipText("45%", trip = false, order = false))
        val r = read("Meet Ravi outside", chip = "PIN 4821")!! // it goes on the card, which the lock screen never gets
        assertEquals("PIN 4821", r.facts); assertEquals("", r.title + r.text + r.lockTitle + r.lockText)
    }
}
