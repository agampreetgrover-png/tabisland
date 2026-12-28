package com.tabisland

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuietTest {
    // a Pixel 9a held upright: 1080 × 2424, the camera in the middle
    private val names = mapOf(1 to "game", 2 to "launcher", 3 to "chat", 4 to "com.android.intentresolver", 5 to "video")
    private fun full(id: Int, top: Int = 0) = AppWindow(id, 0, top, 1080)
    private fun under(vararg w: AppWindow) = appUnderIsland(w.toList(), 540, 303) { names[it] }

    @Test fun theAppFillingTheScreen() {
        assertEquals("game", under(full(1)))
        assertEquals("game", under(full(1, top = 152))) // letterboxed below the camera
        assertEquals("launcher", under(full(2), full(1))) // home, or recents, with the app still behind it
    }

    @Test fun splitScreenCountsTheUpperApp() {
        assertEquals("game", under(full(3, top = 1230), full(1)))
        assertEquals("chat", under(full(1, top = 1230), full(3)))
    }

    @Test fun smallWindowsOnTopDoNotCount() {
        assertEquals("game", under(AppWindow(5, 400, 60, 1060, pip = true), full(1))) // picture-in-picture, even up there
        assertEquals("game", under(AppWindow(3, 60, 800, 1020), full(1))) // a dialog
        assertEquals("game", under(AppWindow(3, 700, 100, 1080), full(1))) // a floating window beside the camera
    }

    @Test fun shareSheetBelongsToTheAppUnderIt() {
        assertEquals("game", under(full(4), full(1)))
        assertNull(under(full(4))) // the app behind isn't listed: keep what was known
    }

    @Test fun noAnswerRatherThanAWrongOne() {
        assertNull(under()) // the shade or the lock screen has it all
        assertNull(under(AppWindow(3, 60, 800, 1020))) // only a dialog is listed
        assertNull(under(full(99), full(1))) // whose window that is isn't known yet
    }

    @Test fun ownersAreAskedOnlyForTheWindowThatMatters() {
        val asked = ArrayList<Int>()
        appUnderIsland(listOf(AppWindow(3, 60, 800, 1020), full(1), full(2)), 540, 303) { asked += it; names[it] }
        assertEquals(listOf(1), asked)
    }

    @Test fun dndIsAnyFilterButAllOrUnknown() {
        assertFalse(isDnd(0)); assertFalse(isDnd(1)) // UNKNOWN, ALL
        for (f in 2..4) assertTrue(isDnd(f)) // PRIORITY, NONE, ALARMS
    }

    @Test fun dndMutesOnlyWhatCanWait() {
        for (k in listOf("peek", "charge", "limit", "clip", "cricket")) assertTrue(k, mutedByDnd(k))
        for (k in listOf("call", "notif", "timer", "otp", "battery", "transit", "nav", "media", "unlock", "silent")) assertFalse(k, mutedByDnd(k))
    }

    @Test fun chosenAppsFirstThenByName() {
        val apps = listOf(AppRow("z", "zoom"), AppRow("c", "Camera"), AppRow("e", "Écran"), AppRow("b", "Brawl Stars"))
        assertEquals(listOf("z", "b", "c", "e"), sortApps(apps, setOf("z")).map { it.pkg })
        assertEquals(listOf("b"), searchApps(apps, " stars BR ").map { it.pkg })
        assertEquals(listOf("e"), searchApps(apps, "ecr").map { it.pkg })
        assertEquals(4, searchApps(apps, "  ").size)
        assertEquals(0, searchApps(apps, "whatsapp").size)
    }
}
