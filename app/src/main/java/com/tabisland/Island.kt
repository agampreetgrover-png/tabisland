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

/** [base] is the chronometer base (elapsedRealtime); null means show [label] instead. */
class Timer(
    val key: String,
    val label: String,
    val icon: Drawable?,
    val base: Long?,
    val countDown: Boolean,
    override val pkg: String?,
    override val open: PendingIntent?,
) : Live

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
    var timer: Timer? = null
        set(v) { field = v; changed() }
    var media: Media? = null
        set(v) {
            // music back after a pause is news again; the moment between two songs isn't a pause
            val old = field
            if (v?.playing == true && old?.playing == false && v.lastPlayed - old.lastPlayed >= STEP_MS) fresh = idOf(v)
            field = v; changed()
        }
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
        // kept up to date behind a flash or ringing call too: they only interrupt, the choice is still there afterwards
        val known = acts.map(::idOf)
        acts = activities(call, timer, ongoing.values, media, now, on)
        val ids = acts.map(::idOf)
        if (chosen !in ids || !on("split")) chosen = null
        // one that just started must be seen, even when two others outrank it
        (ids.firstOrNull { it !in known } ?: fresh?.takeIf { it in ids })?.let { beside = it }
        fresh = null
        val (main, side) = arrange(acts, chosen, beside)
        val over = takeover(call, flash, now, on)
        second = if (over == null && on("split")) side else null
        return over ?: main
    }
}

/** What stays the same about an activity while its updates replace the object. Null for a flash, which is never kept. */
fun idOf(l: Live): String? = when (l) {
    is Call -> "call:" + l.key
    is Timer -> "timer:" + l.key
    is Ongoing -> "ongoing:" + l.key
    is Media -> "media"
    is Flash -> null
}

/** What has the island to itself, with no bubble: a ringing call, else a flash. */
private fun takeover(call: Call?, flash: Flash?, now: Long, on: (String) -> Boolean): Live? =
    call?.takeIf { on("call") && it.ringing } ?: flash?.takeIf { it.until > now && on(it.key) }

/** Everything that lasts, best first: call in progress > timer > navigation/flashlight > music > progress. */
fun activities(call: Call?, timer: Timer?, ongoing: Collection<Ongoing>, media: Media?, now: Long, on: (String) -> Boolean): List<Live> {
    val (high, low) = ongoing.filter { on(it.pref) }.sortedByDescending { it.rank }.partition { it.rank >= 2 }
    return listOfNotNull(call?.takeIf { on("call") && !it.ringing }, timer?.takeIf { on("timer") }) + high +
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
fun pick(call: Call?, flash: Flash?, timer: Timer?, ongoing: Collection<Ongoing>, media: Media?, now: Long, on: (String) -> Boolean): Live? =
    // a call in progress is only a pill: messages must still pop over it, the system banners are off while the island runs
    takeover(call, flash, now, on) ?: activities(call, timer, ongoing, media, now, on).firstOrNull()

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
    is Media -> if (live.playing) null else live.lastPlayed + PAUSED_KEEP_MS
    else -> null
}
