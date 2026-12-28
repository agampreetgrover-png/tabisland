package com.tabisland

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.abs

/** What the log can hold. [pref] is the switch of the feature it belongs to: off there, not logged either. */
enum class Kind(val label: String, val pref: String, val icon: Int, val color: Int) {
    // nothing tells a call the caller gave up on from one declined in the dialer: "missed" would be a guess
    UNANSWERED("Unanswered call", "call", R.drawable.ic_call_end, RED),
    DECLINED("Declined call", "call", R.drawable.ic_call_end, RED),
    ANSWERED("Answered call", "call", R.drawable.ic_call, GREEN),
    CALL_ENDED("Call ended", "call", R.drawable.ic_call, WHITE), // an outgoing one, or already under way when the island started
    CODE("Code copied", "otp", R.drawable.ic_check, GREEN),
    TIMER_DONE("Timer finished", "timer", R.drawable.ic_timer, ORANGE),
    TIMER_STOPPED("Timer dismissed", "timer", R.drawable.ic_timer, ORANGE),
    DELIVERY("Delivery or ride", "progress", R.drawable.ic_recent_delivery, BLUE),
    DELIVERY_ENDED("Delivery or ride ended", "progress", R.drawable.ic_recent_delivery, BLUE),
    ALARM("Alarm or reminder", "notif", R.drawable.ic_recent_alarm, ORANGE),
    MESSAGE("Notification", "notif", R.drawable.ic_bell, WHITE),
}

/**
 * One line of the log: a caller's or app's name and when, never what a message said. [id]: a later event with the same one
 * takes this one's place. [count] is how many notifications a [Kind.MESSAGE] line stands for.
 */
class Event(val kind: Kind, val title: String, val app: String, val at: Long, val id: String? = null, val count: Int = 1) {
    val text: String get() = listOf(if (count > 1) "$count notifications" else kind.label, app).filter { it.isNotEmpty() && it != title }.joinToString(" · ")
}

/** The last [size] events, newest first. */
class EventLog(private val size: Int = 20) {
    var events = emptyList<Event>()
        private set

    /** False when [e] only repeats what is there. */
    fun add(e: Event): Boolean {
        // a timer that runs out also rings like an alarm: one event, the timer
        fun rang(a: Event, b: Event) = a.kind == Kind.TIMER_DONE && b.kind == Kind.ALARM && a.title == b.title && abs(a.at - b.at) < 15_000
        if (events.any { rang(it, e) }) return false
        val old = events.firstOrNull { it.id != null && it.id == e.id }
        val new = if (old != null && e.kind == Kind.MESSAGE) Event(e.kind, e.title, e.app, e.at, e.id, old.count + e.count) else e
        events = (events.filter { it !== old && !rang(e, it) } + new).sortedByDescending { it.at }.take(size)
        return true
    }

    fun clear() { events = emptyList() }
}

/** "Just now", "5 min ago", "2 h ago", "3 days ago". */
fun ago(now: Long, at: Long): String {
    val min = (now - at) / 60_000
    return when {
        min < 1 -> "Just now" // also after the clock was set back
        min < 60 -> "$min min ago"
        min < 24 * 60 -> "${min / 60} h ago"
        min < 48 * 60 -> "1 day ago"
        else -> "${min / (24 * 60)} days ago"
    }
}

/** The log itself. In memory only: it ends with the app's process. Main thread, like [Island]. */
object Recent {
    private val log = EventLog()
    val events get() = log.events
    /** Set while the list is on screen. */
    var onChange: (() -> Unit)? = null
    /** The feature switches; set by the first [Journal]. */
    var on: (String) -> Boolean = { true }
    /** Told the key of a call whose Decline was tapped on the island; set by the [Journal]. */
    var onDecline: ((String) -> Unit)? = null

    /** [title] is an app's or caller's name, [app] the app behind a caller. Never message text, a code or the clipboard. */
    fun add(kind: Kind, title: String, app: String = "", at: Long = System.currentTimeMillis(), id: String? = null, pref: String = kind.pref) {
        if (title.isBlank() || !on(pref)) return
        if (log.add(Event(kind, title, app, at, id))) onChange?.invoke()
    }

    fun clear() { log.clear(); onChange?.invoke() }

    /** The button [title] on [call]'s card was tapped: a call that rings, or is still being screened, may be turned down with it. */
    fun sent(call: Call?, title: String?) {
        if (call != null && (call.ringing || call.screening) && title != null && HANG_UP.containsMatchIn(title)) onDecline?.invoke(call.key)
    }
}

/** How a call went. */
internal class CallEnd(val key: String, val name: String, val pkg: String, val at: Long, val rang: Boolean, val answered: Boolean, val declined: Boolean = false)

/**
 * Follows calls through their notifications. A dialer may answer by taking the ringing notification away and putting up
 * another, in either order, so a call is over only once [SETTLE_MS] have passed without a successor.
 */
internal class CallTracker {
    private class C(val key: String, val pkg: String, val since: Long) {
        var name = ""; var rang = false; var talkedAt: Long? = null; var gone: Long? = null; var declined = false
    }
    private val calls = ArrayList<C>()

    /** [waiting]: ringing, or being screened: not answered yet. */
    fun post(key: String, name: String, pkg: String, waiting: Boolean, now: Long) {
        // dialers use one key for all their calls: one that rings right after another ended may be the next
        fun over(c: C) = c.gone != null && waiting && (c.declined || c.talkedAt != null || name.isNotBlank() && c.name.isNotBlank() && c.name != name)
        val c = calls.lastOrNull { it.key == key }?.takeUnless(::over) ?: C(key, pkg, now).also { calls += it }
        c.gone = null
        if (name.isNotBlank()) c.name = name
        if (!waiting) c.talkedAt = c.talkedAt ?: now else if (c.talkedAt == null) c.rang = true
    }

    fun decline(key: String) { calls.lastOrNull { it.key == key && it.gone == null }?.declined = true }

    fun gone(key: String, now: Long) { calls.firstOrNull { it.key == key && it.gone == null }?.gone = now }

    /** The calls that are over for good, each once. */
    fun settle(now: Long): List<CallEnd> {
        val out = ArrayList<CallEnd>()
        for (c in calls.filter { it.gone.let { g -> g != null && now - g >= SETTLE_MS } }) {
            calls -= c
            // picked up after this one began to ring: the same call, in its next notification
            val next = if (c.rang && c.talkedAt == null) calls.firstOrNull { it.pkg == c.pkg && !it.rang && (it.talkedAt ?: 0) >= c.since } else null
            if (next != null) { next.rang = true; if (next.name.isEmpty()) next.name = c.name }
            else out += CallEnd(c.key, c.name, c.pkg, c.gone!!, c.rang, c.talkedAt != null, c.declined)
        }
        return out
    }

    fun nextSettle(now: Long): Long? = calls.mapNotNull { it.gone }.minOrNull()?.let { (it + SETTLE_MS - now).coerceAtLeast(0) }
    fun clear() = calls.clear()

    companion object { const val SETTLE_MS = 2000L }
}

/**
 * The countdowns in [before] that are gone from [after]. A pause, "+1 min" or a move to another notification changes a
 * timer without ending it: only an app with fewer timers than before has ended any, those that match none of its rest.
 */
internal fun endedTimers(before: List<Timer>, after: List<Timer>): List<Timer> {
    fun same(a: Timer, b: Timer) = if (a.base != null && b.base != null) abs(a.base - b.base) < 1500 else a.left != null && a.left == b.left
    return before.groupBy { it.pkg }.flatMap { (pkg, old) ->
        val now = after.filter { it.pkg == pkg }
        old.filter { t -> now.none { same(it, t) } }.sortedBy { it.base ?: Long.MAX_VALUE }.take((old.size - now.size).coerceAtLeast(0))
    }.filter { it.countDown } // one counting up is a stopwatch, a workout, a VPN: ending is no news
}

/**
 * Whether a live notification is an order or ride for the log: a delivery app's ([live]: with a time or progress), or one
 * whose words [said] when it comes. One that turned into a countdown stays what it was; [other]: navigation, a recording, a timer.
 */
internal fun isOrder(delivery: Boolean, live: Boolean, said: Boolean, counting: Boolean, was: Boolean, other: Boolean) =
    if (counting) delivery || was else !other && (delivery && live || said)

/** Turns what [MediaListener] sees into log lines: one per call, timer, order or alarm, however often they update. */
class Journal(ctx: Context, private val label: (String) -> String) {
    private val handler = Handler(Looper.getMainLooper())
    private val calls = CallTracker()
    private val timers = HashMap<String, List<Timer>>() // by notification
    private var settled = emptyList<Timer>() // the last look at them
    private var looking = false
    private val orders = HashMap<String, String>() // notification to app

    init {
        val prefs = ctx.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        Recent.onDecline = calls::decline
        Recent.on = { prefs.getBoolean(it, true) }
    }

    private val settleCalls = Runnable { callsOver() }
    private fun callsOver() {
        val now = System.currentTimeMillis()
        for (c in calls.settle(now)) {
            val kind = when {
                c.rang && c.answered -> Kind.ANSWERED
                c.rang -> if (c.declined) Kind.DECLINED else Kind.UNANSWERED
                else -> Kind.CALL_ENDED
            }
            val app = label(c.pkg)
            Recent.add(kind, c.name.ifBlank { app }, app, c.at)
        }
        waitForCalls(now)
    }

    private fun waitForCalls(now: Long) {
        handler.removeCallbacks(settleCalls)
        calls.nextSettle(now)?.let { handler.postDelayed(settleCalls, it) }
    }

    fun call(key: String, name: String, pkg: String, waiting: Boolean) = calls.post(key, name, pkg, waiting, System.currentTimeMillis())

    fun timers(note: String, list: List<Timer>) {
        if (list.isEmpty()) { if (timers.remove(note) == null) return } else timers[note] = list
        // an update takes one away before it puts the next up: look once things have settled
        if (!looking) { looking = true; handler.postDelayed(lookAtTimers, 2000) }
    }

    private val lookAtTimers = Runnable { compareTimers() }
    private fun compareTimers() {
        looking = false
        val all = timerOrder(timers.values.flatten())
        val now = SystemClock.elapsedRealtime()
        for (t in endedTimers(settled, all)) {
            val over = t.base?.let { now - it } ?: -1L // ms since it ran out
            // logged at the time it ran out, even when it was left ringing
            Recent.add(if (over >= 0) Kind.TIMER_DONE else Kind.TIMER_STOPPED, label(t.pkg.orEmpty()), at = System.currentTimeMillis() - over.coerceAtLeast(0))
        }
        settled = all
    }

    fun isOrder(key: String) = key in orders
    // a ride goes by its own switch
    private fun switchOf(pkg: String) = if (pkg in TRANSIT_APPS) "transit" else "progress"

    /** An order or ride with an arrival time. One line per app, which says when it began and then when it ended. */
    fun order(key: String, pkg: String) {
        val known = pkg in orders.values
        orders[key] = pkg
        if (!known) label(pkg).let { Recent.add(Kind.DELIVERY, it, id = "order:$pkg", pref = switchOf(pkg)) }
    }

    private fun orderOver(key: String) {
        val pkg = orders.remove(key) ?: return
        if (pkg !in orders.values) Recent.add(Kind.DELIVERY_ENDED, label(pkg), id = "order:$pkg", pref = switchOf(pkg))
    }

    fun alarm(pkg: String) = Recent.add(Kind.ALARM, label(pkg))
    /** One line per app, or a chat would push everything else out. */
    fun message(pkg: String) = Recent.add(Kind.MESSAGE, label(pkg), id = "msg:$pkg")

    /** Notification [key] is gone, or ([call], [order] false) no longer shows one. */
    fun gone(key: String, call: Boolean = false, order: Boolean = false) {
        if (!call) { val now = System.currentTimeMillis(); calls.gone(key, now); waitForCalls(now) }
        if (!order) orderOver(key)
    }

    /** The listener stopped: what still runs hasn't ended, it is only out of sight. */
    fun stop() {
        handler.removeCallbacksAndMessages(null)
        calls.clear(); timers.clear(); settled = emptyList(); looking = false; orders.clear()
    }
}
