package com.tabisland

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.provider.Settings
import kotlin.math.abs
import kotlin.math.max

const val WHITE = 0xFFFFFFFF.toInt()
const val GREEN = 0xFF30D158.toInt()
const val ORANGE = 0xFFFF9F0A.toInt()
const val RED = 0xFFFF453A.toInt()
const val BLUE = 0xFF2997FF.toInt() // design.md primary-on-dark: the one accent on dark surfaces
const val YELLOW = 0xFFFFD60A.toInt()
const val PAUSED_KEEP_MS = 5 * 60_000L

/** Something the pill can show. [pkg]/[open] drive long-press and tap. */
sealed interface Live {
    val pkg: String?
    val open: PendingIntent?
}

/**
 * Short popup: notifications and system events. [key] is its settings switch, [id] the notification key, [level] a 0–100 ring.
 * [actions] are the notification's buttons; [autoCancel] means tapping it should cancel the notification.
 */
data class Flash(
    val key: String,
    val title: String,
    val text: String,
    val icon: Drawable? = null,
    val accent: Int = WHITE,
    val level: Int? = null,
    override val pkg: String? = null,
    override val open: PendingIntent? = null,
    val id: String? = null,
    val until: Long,
    val actions: List<Notification.Action> = emptyList(),
    val autoCancel: Boolean = false,
    val label: String = "", // what TalkBack says, when the pill's words are too short for it
) : Live

/** [since] is the chronometer base (elapsedRealtime) once answered; null while ringing or dialing. [ringing]: incoming, unanswered. */
class Call(
    val key: String,
    val name: String,
    val text: String,
    val icon: Drawable?,
    val actions: List<Notification.Action>,
    val since: Long?,
    override val pkg: String?,
    override val open: PendingIntent?,
    val ringing: Boolean = since == null,
    val screening: Boolean = false, // the phone is asking who it is: not ringing, but it can still be answered
) : Live

/**
 * [base] is the chronometer base (elapsedRealtime); null means paused: show [label] instead, [left] is the frozen time in
 * ms. [toggle] is the notification's own pause or resume button.
 */
class Timer(
    val key: String,
    val label: String,
    val icon: Drawable?,
    val base: Long?,
    val countDown: Boolean,
    override val pkg: String?,
    override val open: PendingIntent?,
    val left: Long? = null,
    val toggle: PendingIntent? = null,
) : Live {
    fun keyed(k: String) = if (k == key) this else Timer(k, label, icon, base, countDown, pkg, open, left, toggle)
}

/**
 * The timers now in one notification, each with the key it had: the first ending mustn't hand its key, and with it the
 * user's choice, to the second. A changed one (paused, "+1 min") is told by its place, while none came or went.
 */
fun keepKeys(note: String, old: List<Timer>, new: List<Timer>): List<Timer> {
    val rest = old.toMutableList()
    val keys = arrayOfNulls<String>(new.size)
    fun take(i: Int, t: Timer?) { if (t != null) { rest -= t; keys[i] = t.key } }
    new.forEachIndexed { i, t -> take(i, rest.firstOrNull { it.countDown == t.countDown && sameTime(it, t, 1500) }) }
    if (new.size == old.size) for (i in new.indices) if (keys[i] == null) take(i, rest.first())
    val used = (old.map { it.key } + keys.filterNotNull()).toMutableSet()
    return new.mapIndexed { i, t ->
        t.keyed(keys[i] ?: (sequenceOf(t.key) + generateSequence(1) { it + 1 }.map { "$note#$it" }).first { used.add(it) })
    }
}

/** Both running to or from the same moment, or both paused with the same time left. */
private fun sameTime(a: Timer, b: Timer, within: Long) =
    if (a.base != null && b.base != null) abs(a.base - b.base) < within else a.base == null && b.base == null && a.left != null && a.left == b.left

/**
 * A live activity that lasts while something is on: navigation, flashlight, a download. [pref] is its settings switch.
 * [rank] ≥ 2 shows above music (navigation, recording, flashlight); below 2 only when nothing else is going on
 * (progress, then hotspot/mic/camera). [base] is a chronometer base (elapsedRealtime) shown counting up (or down: [countDown]) instead
 * of [text]; [pulse] breathes the icon; [label] is what TalkBack says when the pill itself is only a glyph or "12m".
 */
class Ongoing(
    val key: String,
    val pref: String,
    val title: String,
    val text: String,
    val icon: Drawable?,
    val accent: Int,
    val level: Int?,
    val rank: Int,
    override val pkg: String?,
    override val open: PendingIntent?,
    val base: Long? = null,
    val pulse: Boolean = false,
    val countDown: Boolean = false,
    val label: String = "",
    val still: Boolean = false, // nothing about it moves or needs watching: it may dim
    val short: String? = null, // for the bubble, when [text] is too long for it
    val card: Detail? = null, // a tap opens it
) : Live

class Media(
    val title: String,
    val artist: String,
    val art: Bitmap?,
    val playing: Boolean,
    val lastPlayed: Long,
    val duration: Long,
    val position: Long,
    val positionAt: Long,
    val speed: Float,
    override val pkg: String?,
    override val open: PendingIntent?,
    val like: Like? = null,
) : Live {
    fun positionNow(elapsed: Long) = if (playing) position + ((elapsed - positionAt) * speed).toLong() else position
}

/** The player's own like button: a session action ([custom]), or its notification's ([intent]). No [icon]: draw a heart. */
class Like(val title: String, val icon: Drawable?, val custom: PlaybackState.CustomAction?, val intent: PendingIntent?)

/** Shared state written by MediaListener / IslandService / MainActivity (one process, main thread). */
object Island {
    var call: Call? = null
        set(v) { field = v; changed() }
    private val timers = LinkedHashMap<String, List<Timer>>() // by the notification they are in: one can hold several
    /** Replaces the timers of notification [note]; none removes them. */
    fun setTimers(note: String, list: List<Timer>) {
        if (list.isEmpty()) { if (timers.remove(note) == null) return } else timers[note] = keepKeys(note, timers[note].orEmpty(), list)
        changed()
    }
    fun clearTimers() { if (timers.isNotEmpty()) { timers.clear(); changed() } }
    var media: Media? = null
        set(v) {
            // music back after a pause is news again; the moment between two songs isn't a pause
            val old = field
            if (v?.playing == true && old?.playing == false && v.lastPlayed - old.lastPlayed >= STEP_MS) fresh = idOf(v)
            field = v; changed()
        }
    /** A code to copy, up for a minute at most; then it is forgotten, seen or not. */
    var otp: Otp? = null
        set(v) { field = v; changed() }
    var clip: Clip? = null
        set(v) { field = v; changed() }
    var flash: Flash? = null
        private set(v) { field = v; changed() }
    private val queue = ArrayDeque<Pair<Flash, Long>>() // waiting flashes, each with how long it shows
    private var flashMs = 0L // how long the current flash shows: a ringing call puts it back in the queue with it
    private val ongoing = LinkedHashMap<String, Ongoing>()
    var controller: MediaController? = null
    /** Set while the island service runs; MainActivity reads it as "the island is running". */
    var onChange: (() -> Unit)? = null
        set(v) { field = v; preview?.invoke() } // the settings screen's status follows the island starting or stopping
    /** Set while the settings screen's preview is on screen; it redraws alongside the real island. */
    var preview: (() -> Unit)? = null
    private var looking = false // inside top(), whose caller draws the result itself
    // with a preview up there are two callers, and either may have moved the queue on: tell both
    private fun changed() { if (!looking || preview != null) onChange?.invoke(); preview?.invoke() }
    /** Set while the island service runs: a finger is on the real island, so nothing may move on under it. */
    var held: (() -> Boolean)? = null
    /** Asks for Do Not Disturb on or off, as the notification listener; set while MediaListener is connected. */
    var askDnd: ((Boolean) -> Unit)? = null
    /** Cancels a notification by key; set while MediaListener is connected. */
    var cancel: ((String) -> Unit)? = null
    /** The feature switch the running demo shows ("call", "notif", …): the service forces only it on. Null for none, or the always-on system demos. */
    var demo: String? = null
        set(v) { field = v; if (v != null) { chosen = null; beside = null }; changed() } // a demo plays in the pill, whatever was swiped to before
    /** A calibration slider is being touched: the service shows the idle pill even with "idle" off. */
    var calibrating = false
        set(v) { field = v; changed() }

    /** System pop-ups go off only while the island both gets notifications ([listening]) and can show them ([showing]). */
    var listening = false
    var showing = false
    private var headsUpOff: Boolean? = null
    fun syncHeadsUp(ctx: Context) {
        val off = listening && showing
        if (off == headsUpOff) return
        // not granted: skip a settings IPC that would fail again on every render
        if (ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) return
        // needs `adb shell pm grant com.tabisland android.permission.WRITE_SECURE_SETTINGS`; without it both still show
        try { Settings.Global.putInt(ctx.contentResolver, "heads_up_notifications_enabled", if (off) 0 else 1); headsUpOff = off }
        catch (e: SecurityException) {}
    }

    /** [news]: something started inside an activity that is already there, e.g. the camera while the hotspot is on. */
    fun putOngoing(o: Ongoing, news: Boolean = false) { ongoing[o.key] = o; if (news) fresh = idOf(o); changed() }
    fun ongoing(key: String): Ongoing? = ongoing[key]
    fun removeOngoing(key: String) { if (ongoing.remove(key) != null) changed() }
    fun clearOngoing(vararg keep: String) { if (ongoing.keys.retainAll { it in keep }) changed() }
    fun hasOngoing(pref: String) = ongoing.values.any { it.pref == pref }

    /**
     * Shows [f] now, or queues it behind a live flash. An update of the same flash (key and id) replaces it instead.
     * [first] puts it ahead of the waiting ones.
     */
    fun post(f: Flash, first: Boolean = false) {
        val now = System.currentTimeMillis()
        val cur = flash
        // volume steps or a chat's next message must not line up behind their own stale copy
        queue.removeAll { it.first.key == f.key && it.first.id == f.id }
        val live = cur != null && cur.until > now
        if (cur != null && cur.key == f.key && cur.id == f.id || !live && queue.isEmpty()) { flashMs = f.until - now; flash = f; return }
        if (first) queue.addFirst(f to f.until - now)
        else { queue.addLast(f to f.until - now); if (queue.size > 5) queue.removeFirst() }
        // the live flash may be one whose switch is off: render anyway, so top() can move past it
        if (!live) next(now) else changed()
    }

    /** One with [key] is up or waiting its turn. */
    fun hasFlash(key: String) = flash?.key == key || queue.any { it.first.key == key }

    fun dismissFlash() = next(System.currentTimeMillis())
    /** Dismisses [f] only while it (or an update of it) is still up: a tap on a stale card mustn't take the next one. */
    fun dismissFlash(f: Flash) {
        if (flash?.let { it === f || it.id != null && it.key == f.key && it.id == f.id } == true) dismissFlash()
    }
    fun removeFlash(id: String) = drop { it.id == id }
    fun clearFlashes(key: String) = drop { it.key == key }

    private fun drop(match: (Flash) -> Boolean) {
        queue.removeAll { match(it.first) }
        if (flash?.let(match) == true) dismissFlash()
    }

    // a queued flash gets its full time from when it actually shows
    private fun next(now: Long, n: Pair<Flash, Long>? = queue.firstOrNull()) {
        if (n != null) queue.remove(n)
        flashMs = n?.second ?: 0L
        flash = n?.let { (f, ms) -> f.copy(until = now + ms) }
    }

    // ---- dual bubble: who has the pill and who the bubble beside it. Items are kept by [idOf]: each update brings a new object ----

    private var acts = emptyList<Live>() // what the last top() had to arrange, best first
    private var chosen: String? = null // the item the user brought to the pill; it stays there until it ends
    private var beside: String? = null // the item that gets the bubble: the newest one, or the one just swapped out of the pill
    private var fresh: String? = null // an item already known that is worth seeing like a new one
    /** What goes in the bubble beside the item the last [top] returned. Null for none. */
    var second: Live? = null
        private set

    /** Brings the next ([step] > 0: the one in the bubble) or the previous activity to the pill. */
    fun cycle(step: Int) {
        chosen = cycled(acts, chosen, beside, step) ?: return
        beside = null
        changed()
    }

    /** Brings [l], tapped in the bubble, to the pill; the pill's item takes the bubble. */
    fun promote(l: Live) {
        beside = arrange(acts, chosen, beside).first?.let(::idOf)
        chosen = idOf(l)
        changed()
    }

    /** Keeps [l] in the bubble while a quick action changes it: a paused timer would otherwise lose its place to the next. */
    fun keepBeside(l: Live) {
        // resumed, it may be the soonest to end: that mustn't move it into the pill
        if (l is Timer) chosen = arrange(acts, chosen, beside).first?.let(::idOf)
        beside = idOf(l)
    }

    /** Set by the service on each render: keyguard up or the island hidden. Kept here so the settings preview agrees. */
    var hold = false

    /** [hold]: messages wait, unseen and not used up (keyguard up, or the island hidden); system events still show. */
    fun top(now: Long, hold: Boolean = this.hold, on: (String) -> Boolean): Live? {
        looking = true
        try { return look(now, hold, on) } finally { looking = false }
    }

    private fun look(now: Long, hold: Boolean, on: (String) -> Boolean): Live? {
        if (call?.let { it.ringing && on("call") } == true) {
            // the ringing call covers every flash: park a message, unseen, at the head of the queue with its full
            // time instead of letting it run out under the call; system events (unlock, charging) are stale by then,
            // queued ones too, so what plays after the call never depends on what else was waiting
            flash?.let { f -> if (f.key == "notif" && f.until > now) queue.addFirst(f to flashMs); flash = null }
            queue.removeAll { it.first.key != "notif" }
        } else {
            // same for a message behind the keyguard or while hidden: not switched off, so it mustn't be used up
            if (hold) flash?.let { f -> if (f.key == "notif") { if (f.until > now) queue.addFirst(f to flashMs); flash = null } }
            // a flash whose switch is off is never seen: it mustn't hold back the ones queued behind it
            while (flash.let { it == null || it.until <= now || !on(it.key) }) {
                next(now, queue.firstOrNull { !hold || it.first.key != "notif" } ?: break)
            }
        }
        if (otp?.let { it.until <= now } == true) otp = null
        if (clip?.let { it.until <= now } == true) clip = null
        // kept up to date behind a flash or ringing call too: they only interrupt, the choice is still there afterwards
        val known = acts.map(::idOf)
        acts = activities(call, timers.values.flatten(), ongoing.values, media, now, on)
        val ids = acts.map(::idOf)
        if (chosen !in ids || !on("split")) chosen = null
        // one that just started must be seen, even when two others outrank it
        (ids.firstOrNull { it !in known } ?: fresh?.takeIf { it in ids })?.let { beside = it }
        fresh = null
        val (main, side) = arrange(acts, chosen, beside)
        val over = takeover(call, flash, now, on) ?: otp?.takeIf { on("otp") } ?: clip?.takeIf { on("clip") }
        second = if (over == null && on("split")) side else null
        return over ?: main
    }
}

/** What stays the same about an activity while its updates replace the object. Null for a flash, a code or the copy chip, which are never kept. */
fun idOf(l: Live): String? = when (l) {
    is Call -> "call:" + l.key
    is Timer -> "timer:" + l.key
    is Ongoing -> "ongoing:" + l.key
    is Media -> "media"
    is Flash, is Otp, is Clip -> null
}

/** What has the island to itself, with no bubble: a ringing call, else a flash. */
private fun takeover(call: Call?, flash: Flash?, now: Long, on: (String) -> Boolean): Live? =
    call?.takeIf { on("call") && it.ringing } ?: flash?.takeIf { it.until > now && on(it.key) }

/**
 * The soonest to end first, then stopwatches, then paused ones. An app may show one timer in two notifications (its group
 * summary): the same time running the same way, or paused with the same left, counts once.
 */
fun timerOrder(timers: Collection<Timer>): List<Timer> {
    val own = ArrayList<Timer>()
    for (t in timers) if (own.none { it.pkg == t.pkg && it.countDown == t.countDown && sameTime(it, t, 500) }) own += t
    val (running, paused) = own.partition { it.base != null }
    val (down, up) = running.partition { it.countDown }
    return down.sortedBy { it.base } + up + paused
}

/**
 * Everything that lasts, best first: call in progress > the first timer > navigation/flashlight > other timers > music >
 * progress.
 */
fun activities(call: Call?, timers: Collection<Timer>, ongoing: Collection<Ongoing>, media: Media?, now: Long, on: (String) -> Boolean): List<Live> {
    val (high, low) = ongoing.filter { on(it.pref) }.sortedByDescending { it.rank }.partition { it.rank >= 2 }
    val clocks = if (on("timer")) timerOrder(timers) else emptyList()
    return listOfNotNull(call?.takeIf { on("call") && !it.ringing }) + clocks.take(1) + high + clocks.drop(1) +
        listOfNotNull(media?.takeIf { on("media") && (it.playing || now - it.lastPlayed < PAUSED_KEEP_MS) }) + low
}

/**
 * The pill's and the bubble's item out of [acts]: the [chosen] one or else the best, and [beside] or else the next one
 * round after it, so swiping on brings the bubble's item to the pill.
 */
fun arrange(acts: List<Live>, chosen: String?, beside: String?): Pair<Live?, Live?> {
    val i = acts.indexOfFirst { idOf(it) == chosen }.coerceAtLeast(0)
    val rest = acts.drop(i + 1) + acts.take(i)
    return acts.getOrNull(i) to (rest.firstOrNull { idOf(it) == beside } ?: rest.firstOrNull())
}

/** The [chosen] after a swipe: forward ([step] > 0) to the bubble's item, or back to the one before. Null with nothing to cycle. */
fun cycled(acts: List<Live>, chosen: String?, beside: String?, step: Int): String? {
    val (main, side) = arrange(acts, chosen, beside)
    if (main == null || side == null) return null
    return idOf(if (step > 0) side else acts[(acts.indexOf(main) - 1 + acts.size) % acts.size])
}

/**
 * Priority: ringing call > flash > call in progress > timer > navigation/flashlight > music > progress > idle (null).
 * [on] answers the per-feature switches.
 */
fun pick(call: Call?, flash: Flash?, timers: Collection<Timer>, ongoing: Collection<Ongoing>, media: Media?, now: Long, on: (String) -> Boolean): Live? =
    // a call in progress is only a pill: messages must still pop over it, the system banners are off while the island runs
    takeover(call, flash, now, on) ?: activities(call, timers, ongoing, media, now, on).firstOrNull()

/** What a bubble with [l] in it says instead of showing its icon: "12m", or a paused timer's time. Null: the icon says more. */
fun bubbleText(l: Live): String? = when (l) {
    is Timer -> if (l.base == null) l.left?.let(::clockText) else null
    // a percent is the ring's to show; words without a number ("Hotspot") are the icon's
    is Ongoing -> l.short ?: l.text.takeIf { t -> t.any(Char::isDigit) && '%' !in t }
    else -> null
}

/** Non-null while [l] just sits there, and what it shows then: an island left alone dims it. */
fun still(l: Live?): String? = when (l) {
    is Media -> if (l.playing) null else "${l.title}\n${l.artist}"
    is Timer -> if (l.base == null) l.label else null
    is Ongoing -> if (l.still) l.text else null
    else -> null
}

/** What a long press on the bubble does to [l], for TalkBack. Null: nothing, it is only a tap. */
fun quickLabel(l: Live?): String? = when (l) {
    is Media -> if (l.playing) "Pause" else "Play"
    is Timer -> if (l.toggle == null) null else if (l.base == null) "Resume timer" else "Pause timer"
    is Ongoing -> if (l.key == "torch") "Turn off" else null
    else -> null
}

/** "4:12", "1:04:12". */
fun clockText(ms: Long): String {
    val s = max(ms, 0L) / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/**
 * Colourful average of ARGB pixels (e.g. an app icon): each pixel weighs alpha × chroma, so white, grey, black and
 * transparent pixels don't wash the colour out. Null when nothing in it is colourful.
 */
fun dominant(px: IntArray): Int? {
    var r = 0f; var g = 0f; var b = 0f; var total = 0f
    for (p in px) {
        val pr = p shr 16 and 0xFF; val pg = p shr 8 and 0xFF; val pb = p and 0xFF
        val w = (p ushr 24) / 255f * (maxOf(pr, pg, pb) - minOf(pr, pg, pb)) / 255f
        r += pr * w; g += pg * w; b += pb * w; total += w
    }
    if (total <= 0f || total < px.size * 0.05f) return null // <= 0: an empty array would divide 0 by 0 into black
    return (0xFF shl 24) or ((r / total).toInt() shl 16) or ((g / total).toInt() shl 8) or (b / total).toInt()
}

/** When [live] stops qualifying on its own, so the service knows when to re-check. */
fun expiry(live: Live?): Long? = when (live) {
    is Flash -> live.until
    is Otp -> live.until
    is Clip -> live.until
    is Media -> if (live.playing) null else live.lastPlayed + PAUSED_KEEP_MS
    else -> null
}
