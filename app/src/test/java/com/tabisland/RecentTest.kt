package com.tabisland

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentTest {
    private fun log(vararg e: Event) = EventLog().apply { e.forEach { add(it) } }
    private fun kinds(l: EventLog) = l.events.map { it.kind }

    @Test fun keepsTheLastTwentyNewestFirst() {
        val l = EventLog()
        for (i in 1..25) l.add(Event(Kind.ANSWERED, "$i", "", i * 1000L))
        assertEquals(20, l.events.size)
        assertEquals("25", l.events.first().title); assertEquals("6", l.events.last().title)
        l.clear(); assertTrue(l.events.isEmpty())
    }

    @Test fun oneLinePerAppForNotifications() {
        val l = log(Event(Kind.MESSAGE, "WhatsApp", "", 1000, "msg:wa"), Event(Kind.ANSWERED, "Mom", "Phone", 2000), Event(Kind.MESSAGE, "WhatsApp", "", 3000, "msg:wa"))
        assertEquals(listOf(Kind.MESSAGE, Kind.ANSWERED), kinds(l))
        assertEquals("2 notifications", l.events[0].text); assertEquals("Answered call · Phone", l.events[1].text)
        l.add(Event(Kind.MESSAGE, "Mail", "", 4000, "msg:mail"))
        assertEquals("Notification", l.events[0].text)
    }

    @Test fun anOrderIsOneLineFromStartToEnd() {
        val l = log(Event(Kind.DELIVERY, "Swiggy", "", 1000, "order:s"), Event(Kind.DELIVERY_ENDED, "Swiggy", "", 9000, "order:s"))
        assertEquals(listOf(Kind.DELIVERY_ENDED), kinds(l)); assertEquals(9000, l.events[0].at)
    }

    @Test fun aRingingTimerIsNotAlsoAnAlarm() {
        val timer = Event(Kind.TIMER_DONE, "Clock", "", 60_000); val alarm = Event(Kind.ALARM, "Clock", "", 61_000)
        assertEquals(listOf(Kind.TIMER_DONE), kinds(log(timer, alarm)))
        assertEquals(listOf(Kind.TIMER_DONE), kinds(log(alarm, timer)))
        assertFalse(log(timer).add(alarm))
        assertEquals(2, log(timer, Event(Kind.ALARM, "Clock", "", 600_000)).events.size)
    }

    @Test fun relativeTimes() {
        val now = 10_000_000_000L; val min = 60_000L
        assertEquals("Just now", ago(now, now - 59_000)); assertEquals("Just now", ago(now, now + 5 * min))
        assertEquals("1 min ago", ago(now, now - min)); assertEquals("59 min ago", ago(now, now - 59 * min))
        assertEquals("1 h ago", ago(now, now - 60 * min)); assertEquals("23 h ago", ago(now, now - 1439 * min))
        assertEquals("1 day ago", ago(now, now - 1440 * min)); assertEquals("2 days ago", ago(now, now - 2880 * min))
    }

    private fun CallTracker.ends(now: Long) = settle(now).map { Triple(it.name, it.rang, it.answered) }

    @Test fun oneNotificationThroughTheWholeCall() {
        val t = CallTracker()
        t.post("a", "Mom", "dialer", waiting = true, now = 0); t.post("a", "Mom", "dialer", true, 1000)
        t.post("a", "Mom", "dialer", false, 5000); t.gone("a", 60_000)
        assertEquals(emptyList<Any>(), t.ends(61_000)); assertEquals(1000L, t.nextSettle(61_000))
        assertEquals(listOf(Triple("Mom", true, true)), t.ends(62_000))
        assertEquals(emptyList<Any>(), t.ends(99_000)); assertEquals(null, t.nextSettle(99_000))
    }

    @Test fun unansweredAndOutgoing() {
        val t = CallTracker()
        t.post("a", "Mom", "dialer", true, 0); t.gone("a", 9000)
        t.post("b", "Dad", "whatsapp", false, 0); t.gone("b", 9000)
        assertEquals(listOf(Triple("Mom", true, false), Triple("Dad", false, true)), t.ends(11_000))
    }

    @Test fun answeredInASecondNotificationIsOneCall() {
        for (goneFirst in listOf(true, false)) {
            val t = CallTracker()
            t.post("ring", "Mom", "dialer", true, 0)
            if (goneFirst) { t.gone("ring", 5000); t.post("talk", "", "dialer", false, 5500) }
            else { t.post("talk", "", "dialer", false, 5000); t.gone("ring", 5500) }
            assertEquals(emptyList<Any>(), t.ends(8000))
            t.gone("talk", 60_000)
            assertEquals(listOf(Triple("Mom", true, true)), t.ends(62_000))
        }
    }

    @Test fun aSecondCallTurnedDownDuringOneIsUnanswered() {
        val t = CallTracker()
        t.post("talk", "Mom", "dialer", false, 0)
        t.post("ring", "Rahul", "dialer", true, 10_000); t.post("talk", "Mom", "dialer", false, 11_000); t.gone("ring", 12_000)
        assertEquals(listOf(Triple("Rahul", true, false)), t.ends(14_000))
        t.gone("talk", 20_000)
        assertEquals(listOf(Triple("Mom", false, true)), t.ends(22_000))
    }

    @Test fun anUpdateThatRepostsACallDoesNotEndIt() {
        val t = CallTracker()
        t.post("a", "Mom", "dialer", false, 0); t.gone("a", 1000); t.post("a", "Mom", "dialer", false, 1100)
        assertEquals(null, t.nextSettle(1200)); assertEquals(emptyList<Any>(), t.ends(9000))
    }

    private fun timer(base: Long?, left: Long? = null, down: Boolean = true, pkg: String = "clock") = Timer("k$base$left", "", null, base, down, pkg, null, left)

    @Test fun onlyAnAppWithFewerTimersEndedOne() {
        val a = timer(10_000); val b = timer(90_000)
        assertEquals(emptyList<Timer>(), endedTimers(listOf(a, b), listOf(timer(10_020), b))) // re-posted
        assertEquals(emptyList<Timer>(), endedTimers(listOf(a, b), listOf(timer(null, left = 4000), b))) // paused
        assertEquals(emptyList<Timer>(), endedTimers(listOf(a), listOf(timer(70_000)))) // +1 min
        assertEquals(listOf(a), endedTimers(listOf(a, b), listOf(b)))
        assertEquals(listOf(a, b), endedTimers(listOf(b, a), emptyList()))
        assertEquals(listOf(b), endedTimers(listOf(a, b), listOf(a, timer(5_000, pkg = "oven"))))
        assertEquals(emptyList<Timer>(), endedTimers(listOf(timer(1, down = false)), emptyList())) // a stopwatch
    }

    private fun CallTracker.log(now: Long) = settle(now).map { Triple(it.name, it.declined, it.answered) }

    @Test fun theNextCallWithTheSameKeyIsNew() {
        // declined, and Dad rings within the two seconds Mom's call takes to settle
        val t = CallTracker()
        t.post("k", "Mom", "d", true, 0); t.decline("k"); t.gone("k", 1000); t.post("k", "Dad", "d", true, 1500)
        assertEquals(listOf(Triple("Mom", true, false)), t.log(3000))
        t.gone("k", 9000); assertEquals(listOf(Triple("Dad", false, false)), t.log(11_000))
        // the same caller, again, after a declined and after an answered call
        t.post("k", "Mom", "d", true, 20_000); t.decline("k"); t.gone("k", 21_000); t.post("k", "Mom", "d", true, 21_500); t.post("k", "Mom", "d", false, 22_000)
        t.gone("k", 30_000); t.post("k", "Mom", "d", true, 30_500); t.gone("k", 31_000)
        assertEquals(listOf(Triple("Mom", true, false), Triple("Mom", false, true), Triple("Mom", false, false)), t.log(40_000))
        // a ringing notification only taken away and put back
        t.post("k", "Mom", "d", true, 50_000); t.gone("k", 50_100); t.post("k", "Mom", "d", true, 50_200); t.gone("k", 60_000)
        assertEquals(1, t.log(70_000).size)
    }

    @Test fun aScreenedCallCanBeDeclinedToo() {
        fun call(ringing: Boolean, screening: Boolean) = Call("k", "Mom", "", null, emptyList(), null, "d", null, ringing, screening = screening)
        val before = Recent.onDecline; val told = ArrayList<String>()
        try {
            Recent.onDecline = { told += it }
            Recent.sent(call(true, false), "Decline"); Recent.sent(call(false, true), "Hang up")
            assertEquals(listOf("k", "k"), told)
            Recent.sent(call(false, false), "Hang up") // under way: that ends it
            Recent.sent(call(true, false), "Answer"); Recent.sent(call(true, false), null); Recent.sent(null, "Decline")
            assertEquals(2, told.size)
        } finally { Recent.onDecline = before }
    }

    @Test fun whatCountsAsAnOrder() {
        fun order(delivery: Boolean = false, live: Boolean = true, said: Boolean = false, counting: Boolean = false, was: Boolean = false, other: Boolean = false) =
            isOrder(delivery, live, said, counting, was, other)
        assertTrue(order(delivery = true)); assertFalse(order(delivery = true, live = false))
        assertTrue(order(said = true)) // any app that says when it arrives
        assertFalse(order()) // a download, "45%"
        assertFalse(order(said = true, other = true)) // Maps, "arriving 14:35"
        assertTrue(order(counting = true, was = true)); assertFalse(order(counting = true)); assertTrue(order(delivery = true, counting = true))
    }

    @Test fun ridesFollowTheirOwnSwitch() {
        val before = Recent.on
        try {
            Recent.clear(); Recent.on = { it == "transit" }
            Recent.add(Kind.DELIVERY, "Swiggy"); Recent.add(Kind.DELIVERY, "Uber", pref = "transit")
            assertEquals(listOf("Uber"), Recent.events.map { it.title })
        } finally { Recent.on = before; Recent.clear() }
    }
}
