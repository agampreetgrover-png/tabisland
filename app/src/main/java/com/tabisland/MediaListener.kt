package com.tabisland

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Parcelable
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.text.format.DateUtils
import android.util.Log

/** Feeds Island with music (media sessions), calls, timers and notification popups. Nothing leaves the device. */
class MediaListener : NotificationListenerService() {
    private var msm: MediaSessionManager? = null
    private var controller: MediaController? = null
    // kept from the callback: controller.metadata is an IPC that unparcels a new art bitmap on every playback tick
    private var meta: MediaMetadata? = null
    private val alerted = HashSet<String>()
    private val popped = HashMap<String, String>() // key -> title and text of its last flash
    private val recordedSince = HashMap<String, Long>() // key -> elapsedRealtime a recorder without a chronometer was first seen
    private val me by lazy { ComponentName(this, MediaListener::class.java) }

    private val journal by lazy { Journal(this, ::appLabel) }

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) { meta = metadata; safe { publish() } }
        override fun onPlaybackStateChanged(state: PlaybackState?) { safe { publish() } }
        // another player may still be going; the dead session can still be in the list
        override fun onSessionDestroyed() {
            val dead = controller?.sessionToken
            attach(best(safe { msm?.getActiveSessions(me) }?.filter { it.sessionToken != dead }))
        }
    }
    private val sessions = MediaSessionManager.OnActiveSessionsChangedListener { attach(best(it)) }

    override fun onListenerConnected() {
        Island.listening = true; Island.syncHeadsUp(this) // the island shows notifications instead of the system banner
        Island.cancel = { safe { cancelNotification(it) } } // throws SecurityException once access is revoked
        Island.askDnd = { on -> safe { requestInterruptionFilter(if (on) INTERRUPTION_FILTER_PRIORITY else INTERRUPTION_FILTER_ALL) } }
        val m = getSystemService(MediaSessionManager::class.java)
        msm = m
        m.addOnActiveSessionsChangedListener(sessions, me)
        attach(best(m.getActiveSessions(me)))
        // pick up a call/timer already running; existing keys count as alerted so ONLY_ALERT_ONCE updates stay quiet
        activeNotifications?.forEach { alerted.add(it.key); safe { classify(it, alert = false) } }
    }

    override fun onListenerDisconnected() {
        Island.listening = false; Island.syncHeadsUp(this) // island no longer gets notifications, give the system banners back
        Island.cancel = null
        Island.askDnd = null
        msm?.removeOnActiveSessionsChangedListener(sessions)
        attach(null)
        alerted.clear()
        popped.clear()
        notes.clear()
        art.clear()
        recordedSince.clear()
        Island.call = null
        Island.clearTimers()
        journal.stop()
        Island.clearOngoing("torch", PRIVACY) // no removal callbacks will arrive for the rest; these two aren't ours
    }

    override fun onDestroy() {
        // a crash or unbind can skip onListenerDisconnected: never leave the system banners off, or the session
        // listener and controller callback (which hold this service) registered; safe to run twice
        onListenerDisconnected()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap?) {
        val r = Ranking()
        // only popups that would make a sound: respects silent channels and Do Not Disturb; suspended apps stay quiet
        val loud = rankingMap?.getRanking(sbn.key, r) == true &&
            r.importance >= NotificationManager.IMPORTANCE_DEFAULT && r.matchesInterruptionFilter() && !r.isSuspended
        safe { classify(sbn, loud, loud && r.importance >= NotificationManager.IMPORTANCE_HIGH) }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        alerted.remove(sbn.key)
        popped.remove(sbn.key)
        notes.remove(sbn.key)
        recordedSince.remove(sbn.key)
        if (Island.otp?.note == sbn.key) Island.otp = null
        val hadSlot = Island.call?.key == sbn.key
        if (hadSlot) Island.call = null
        Island.setTimers(sbn.key, emptyList())
        journal.timers(sbn.key, emptyList()); journal.gone(sbn.key)
        Island.removeFlash(sbn.key)
        Island.removeOngoing(sbn.key)
        if (hadSlot) rescan(sbn.key)
    }

    // one call slot: another call may have been hidden behind the one that ended
    private fun rescan(gone: String) { safe { activeNotifications }?.forEach { if (it.key != gone && it.isOngoing) safe { classify(it, alert = false) } } }

    /** Another app's extras can hold a class we can't unparcel (BadParcelableException): skip it, never crash the listener. */
    private inline fun <T> safe(read: () -> T): T? =
        try { read() } catch (e: RuntimeException) { Log.w("TabIsland", "unreadable notification", e); null }

    /** 0–100 for a determinate progress bar (downloads, uploads, installs), else null. */
    private fun progressOf(n: Notification): Int? {
        val x = n.extras
        val max = x.getInt(Notification.EXTRA_PROGRESS_MAX)
        if (max <= 0 || x.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE)) return null
        return (x.getInt(Notification.EXTRA_PROGRESS) * 100L / max).toInt().coerceIn(0, 100)
    }

    /** [high]: a heads-up-level alert, which the system would pop even for an ongoing notification. */
    private fun classify(sbn: StatusBarNotification, alert: Boolean, high: Boolean = false) {
        val n = sbn.notification
        val x = n.extras
        val pkg = sbn.packageName
        if (pkg == packageName) return
        if (x.containsKey(Notification.EXTRA_MEDIA_SESSION)) { // music comes from the session
            @Suppress("DEPRECATION")
            val token = safe { x.getParcelable<Parcelable>(Notification.EXTRA_MEDIA_SESSION) as? MediaSession.Token }
            notes[sbn.key] = Note(token, x.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(), n.getLargeIcon(), n.actions?.toList().orEmpty())
            // sessions-changed doesn't fire when an already-active session starts playing; its notification update does
            msm?.let { attach(best(it.getActiveSessions(me))) }
            return
        }
        val title = x.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (x.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: x.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        val times = if (sbn.isOngoing) times(n) else emptyList()
        val chrono = times.firstOrNull()?.takeIf { it.base != null }
        // a paused MetricStyle timer or stopwatch keeps only the frozen time: a still pill instead of a running one
        val paused = times.firstOrNull()?.left
        val nav = sbn.isOngoing && n.category == Notification.CATEGORY_NAVIGATION
        val progress = if (sbn.isOngoing) progressOf(n) else null // a finished, dismissible "100%" isn't live
        // a delivery or ride shows its minutes, not its bar's percent: Android 16's Live Update chip text, else the
        // time in its words ("Arriving in 12 mins"); a download has neither and keeps the percent
        val critical = if (sbn.isOngoing) x.getCharSequence("android.shortCriticalText")?.toString()?.takeIf { it.isNotBlank() } else null
        val delivery = pkg in DELIVERY_APPS // these may post no bar, or an endless one: the ETA alone makes the pill
        val eta = critical?.let { chipText(it, trip = pkg in TRANSIT_APPS, order = delivery) }
            ?: if (progress != null || delivery && sbn.isOngoing) eta(*words(x, title, text), delivery = delivery) else null
        val isCall = n.category == Notification.CATEGORY_CALL && sbn.isOngoing
        // before all else but a call: a score or trip has its own switch, off it shows nothing
        val tracked = if (sbn.isOngoing && !isCall) tracked(sbn, x, title, text, critical, progress, chrono) else null
        val recording = sbn.isOngoing && isRecording(pkg, n.channelId, chrono != null, !n.actions.isNullOrEmpty())
        if (!recording) recordedSince.remove(sbn.key)
        // an order that switches to a countdown stays an order, and doesn't line up with the kitchen timers
        val counting = !recording && tracked == null && chrono != null && sbn.isOngoing && n.category != Notification.CATEGORY_CALL &&
            (delivery || Island.ongoing(sbn.key)?.pref == "progress")
        if (!recording && !counting && tracked == null && ( // e.g. a finished download
            chrono != null || paused != null || !nav && progress == null && eta == null)) Island.removeOngoing(sbn.key)
        // an update that no longer qualifies (e.g. stopwatch paused, call ended, timer turned progress) must not leave the old one showing
        val hadSlot = Island.call?.key == sbn.key
        if (hadSlot) Island.call = null
        val timers = if (isCall || recording || counting || tracked != null) emptyList() else timers(sbn, times, title.ifEmpty { text })
        Island.setTimers(sbn.key, timers)
        journal.timers(sbn.key, timers)
        val order = if (tracked != null) tracked.pref == "transit" && Recent.on("transit") else isOrder(delivery, live = eta != null || progress != null,
            said = (eta != null || progress != null) && eta(*words(x, title, text)) != null, counting = counting, was = journal.isOrder(sbn.key),
            other = nav || recording || timers.isNotEmpty())
        journal.gone(sbn.key, call = isCall, order = order)
        if (order && !isCall) journal.order(sbn.key, pkg)
        // alarms, reminders and full-screen alerts get a 60 s card: they're usually ongoing, which the message path
        // skips, and an alarm app's non-ongoing one mustn't vanish after 6 s while it rings
        val alarm = n.category != Notification.CATEGORY_CALL && (n.fullScreenIntent != null ||
            n.category == Notification.CATEGORY_ALARM || sbn.isOngoing && n.category == Notification.CATEGORY_REMINDER)
        // a running or paused timer or stopwatch is the timer pill, not a 60 s blank card; a full-screen alert with no
        // text still shows its app
        if (alert && alarm && (chrono == null && paused == null || n.fullScreenIntent != null) &&
            (title.isNotEmpty() || text.isNotEmpty() || n.fullScreenIntent != null) && alerted.add(sbn.key)) {
            journal.alarm(pkg)
            pop(sbn, title.ifEmpty { if (text.isEmpty()) appLabel(pkg) else "" }, text, 60_000)
        }
        when {
            isCall -> {
                @SuppressLint("InlinedApi") val type = x.getInt(Notification.EXTRA_CALL_TYPE) // only a name; Android 12 writes it too
                val ringing = chrono == null && isRinging(type, n.fullScreenIntent != null)
                val hangUp = callAction(x, Notification.EXTRA_HANG_UP_INTENT, "Hang up")
                // a call being screened doesn't ring, but can be answered
                val answer = callAction(x, Notification.EXTRA_ANSWER_INTENT, "Answer")
                journal.call(sbn.key, title, pkg, waiting = ringing || chrono == null && answer != null)
                val actions = if (!ringing) hangUp?.let { h -> // the dialer's own buttons (mute, speaker) stay; one hang up only
                    listOfNotNull(h, answer) + n.actions.orEmpty().filter { callRole(it.title?.toString().orEmpty(), it.semanticAction)?.first != CallRole.HANG_UP }
                } else listOfNotNull(
                    callAction(x, Notification.EXTRA_DECLINE_INTENT, "Decline") ?: hangUp,
                    answer).ifEmpty { null }
                // a dialing or held call must not push an incoming one out of the slot; a demo's (no pkg) gives way to any real call
                if (ringing || Island.call?.ringing != true || Island.call?.pkg == null) Island.call = Call(sbn.key, title, text,
                    largeIcon(n) ?: appIcon(pkg), actions ?: n.actions?.toList().orEmpty(), chrono?.base,
                    pkg, n.contentIntent ?: n.fullScreenIntent, ringing, screening = !ringing && chrono == null && answer != null)
            }
            tracked != null -> {
                Island.putOngoing(tracked)
                // a score that changes with every ball isn't an alert each time, nor a trip's bar; "your ride is here" is
                if (tracked.pref == "transit" && (progress == null && critical == null || isHere(title, text)))
                    message(sbn, title, text, alert, high && !alarm)
            }
            // before the timer, whose slot its chronometer would otherwise take: with "record" off it shows nothing.
            // The system's own has no app to open on a long press
            recording -> Island.putOngoing(Ongoing(sbn.key, "record", "", "", tinted(R.drawable.ic_live_record, RED), RED, null, 2,
                pkg.takeIf { it != SYSTEM_UI }, n.contentIntent, base = chrono?.base ?: recordedSince.getOrPut(sbn.key) {
                    SystemClock.elapsedRealtime() + sbn.postTime - System.currentTimeMillis() }, pulse = true, label = "Screen recording"))
            counting -> {
                Island.putOngoing(Ongoing(sbn.key, "progress", "", "", appIcon(pkg), BLUE, null, 1, pkg, n.contentIntent,
                    base = chrono?.base, countDown = chrono?.countDown ?: false, label = appLabel(pkg)))
                message(sbn, title, text, alert, high && !alarm)
            }
            timers.isNotEmpty() -> {} // set above
            // Google Maps: title is the distance to the next turn, large icon the turn arrow
            nav -> Island.putOngoing(Ongoing(sbn.key, "nav", title, "", largeIcon(n) ?: appIcon(pkg),
                WHITE, null, 3, pkg, n.contentIntent))
            progress != null || eta != null -> {
                Island.putOngoing(Ongoing(sbn.key, "progress", "", eta ?: "$progress%", appIcon(pkg), BLUE, progress, 1, pkg,
                    n.contentIntent, label = listOf(appLabel(pkg), eta?.let(::spokenTime) ?: "$progress%").filter { it.isNotEmpty() }.joinToString(", ")))
                // an ETA in plain words doesn't make its alert less of one: "your order is here" still pops
                if (progress == null && critical == null) message(sbn, title, text, alert, high && !alarm)
            }
            else -> message(sbn, title, text, alert, high && !alarm)
        }
        if (hadSlot && Island.call?.key != sbn.key) rescan(sbn.key)
    }

    /** A live score, or a ride or train on its way. Null for anything else these apps keep up, which goes the usual way. */
    private fun tracked(sbn: StatusBarNotification, x: Bundle, title: String, text: String, chip: String?, progress: Int?, chrono: Time?): Ongoing? {
        val pkg = sbn.packageName
        val transit = pkg in TRANSIT_APPS
        if (!transit && pkg !in CRICKET_APPS && pkg != GOOGLE) return null
        val words = words(x, title, text).toList()
        val r = (if (transit) transit(appLabel(pkg), chip, words, progress, chrono != null) else cricket(words + chip.orEmpty(), strict = pkg == GOOGLE)) ?: return null
        val open = sbn.notification.contentIntent
        val full = fullText(title, words)
        return if (transit) r.ongoing(sbn.key, "transit", title, full, appIcon(pkg), BLUE, progress, 2, pkg, open, chrono?.base, chrono?.countDown == true)
            else r.ongoing(sbn.key, "cricket", title, full, appIcon(pkg), WHITE, null, 1, pkg, open)
    }

    /** Pops [sbn] as a card if it is news. [urgent]: an ongoing one pops too. */
    private fun message(sbn: StatusBarNotification, title: String, text: String, alert: Boolean, urgent: Boolean) {
        val n = sbn.notification
        val summary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0
        // shortcut: a summary posted before its first child still pops too; apps post the child first
        val loudChild = summary && n.group != null && activeNotifications.orEmpty().any { c -> c.key != sbn.key &&
            c.packageName == sbn.packageName && c.user == sbn.user && c.notification.group == n.group &&
            c.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 &&
            !groupMuted(n.group, false, c.notification.groupAlertBehavior) }
        val muted = groupMuted(n.group, summary, n.groupAlertBehavior, loudChild)
        // seeds the active ones at connect, so their unchanged re-posts after a reconnect don't pop again
        if (!alert) popped.putIfAbsent(sbn.key, signature(n, title, text))
        // the system pop-ups are off: an ongoing heads-up alert (a ride arriving) must still pop; alarms did in classify()
        if (alert && (!sbn.isOngoing || urgent) && !muted && (title.isNotEmpty() || text.isNotEmpty())) {
            val first = alerted.add(sbn.key)
            // an unchanged re-post (e.g. a read receipt or re-sort) isn't news; the same words sent again are
            if (first || n.flags and Notification.FLAG_ONLY_ALERT_ONCE == 0 && popped[sbn.key] != signature(n, title, text)) {
                if (n.category != Notification.CATEGORY_MISSED_CALL) journal.message(sbn.packageName) // the call itself is in the log
                when {
                    offerCode(sbn, title, text) -> popped[sbn.key] = signature(n, title, text) // the code's pill takes the card's place
                    // the buttons lost their names with the text
                    text == hiddenText -> pop(sbn, title, "Android hides this from Tab Island. Tap to open it.", 4000, buttons = false)
                    else -> pop(sbn, title, text, if (n.actions.isNullOrEmpty()) 4000 else 6000)
                }
            }
        }
    }

    /** Offers the one-time code in [sbn], if it has one. Behind the keyguard it waits: the service shows it after the unlock. */
    private fun offerCode(sbn: StatusBarNotification, title: String, text: String): Boolean {
        if (Island.onChange == null || !Prefs.on(getSharedPreferences(Prefs.FILE, MODE_PRIVATE), "otp")) return false
        // a ride's PIN is on its trip's card: a pill for it alone would hide the trip, and this alert
        if (sbn.packageName in TRANSIT_APPS) return false
        val code = findOtp(title, text) ?: return false
        Island.otp = Otp(code, sbn.key, appLabel(sbn.packageName), appIcon(sbn.packageName), System.currentTimeMillis() + OTP_MS,
            sbn.packageName, sbn.notification.contentIntent)
        return true
    }

    /** Everything a notification says in text, the main lines first: where the ETA is differs from app to app. */
    private fun words(x: Bundle, title: String, text: String): Array<String> = (listOf(title, text) +
        listOf(Notification.EXTRA_TEXT, Notification.EXTRA_TITLE_BIG, Notification.EXTRA_SUB_TEXT, Notification.EXTRA_SUMMARY_TEXT)
            .map { x.getCharSequence(it)?.toString().orEmpty() } +
        x.getCharSequenceArray(Notification.EXTRA_TEXT_LINES).orEmpty().map { it?.toString().orEmpty() }).toTypedArray()

    /**
     * What makes a re-post a new message, so "ok" sent twice pops twice: MessagingStyle's message count and the last
     * message's time ("time" in each message bundle), else the notification's own time.
     */
    @Suppress("DEPRECATION")
    private fun signature(n: Notification, title: String, text: String): String {
        val msgs = safe { n.extras.getParcelableArray(Notification.EXTRA_MESSAGES) }
        // the last message someone else sent (the user's own have no sender): a reply or trimmed history appended to
        // the list re-posts it, but the card would only show the same old message again
        val last = msgs?.lastOrNull { (it as? Bundle)?.run { containsKey("sender") || containsKey("sender_person") } == true } as? Bundle
        val stamp = last?.getLong("time")?.toString() ?: "${n.`when`}"
        return "$title\n$text\n$stamp"
    }

    private fun appLabel(pkg: String): String =
        try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }
        catch (e: PackageManager.NameNotFoundException) { "" }

    private fun pop(sbn: StatusBarNotification, title: String, text: String, ms: Long, buttons: Boolean = true) {
        val n = sbn.notification
        popped[sbn.key] = signature(n, title, text)
        if (!Island.showing) return // the system banner shows it; posting would show it a second time later
        Island.post(Flash("notif", title, text, largeIcon(n) ?: appIcon(sbn.packageName),
            accent = n.color, pkg = sbn.packageName, open = n.contentIntent ?: n.fullScreenIntent, id = sbn.key,
            until = System.currentTimeMillis() + ms, actions = if (buttons) n.actions?.take(3).orEmpty() else emptyList(),
            autoCancel = n.flags and Notification.FLAG_AUTO_CANCEL != 0))
    }

    /** A CallStyle button from its PendingIntent extra; the dialer keeps these out of [Notification.actions]. */
    @Suppress("DEPRECATION")
    private fun callAction(x: Bundle, extra: String, title: String) =
        safe { x.getParcelable<Parcelable>(extra) as? PendingIntent }?.let { Notification.Action.Builder(null as Icon?, title, it).build() }

    /** One time a notification shows: running from or to [base] (elapsedRealtime), or frozen with [left] ms on it. */
    private class Time(val base: Long?, val left: Long?, val countDown: Boolean, val label: String)

    /**
     * The times in a chronometer or MetricStyle notification (Google Clock's timers and stopwatch on Android 16+: no
     * chronometer, no text). Notification.Metric isn't in SDK 36, so this reads its bundles, as Android 17 writes them.
     */
    // the typed getParcelableArrayList is API 33: on Android 12 it's a NoSuchMethodError, which safe() doesn't catch
    @Suppress("DEPRECATION")
    private fun times(n: Notification): List<Time> {
        val x = n.extras
        val now = SystemClock.elapsedRealtime()
        // when = 0 (unset) would put the base 56 years back: a pill of huge hours
        if (x.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) && n.`when` > 0)
            return listOf(Time(now + (n.`when` - System.currentTimeMillis()), null, x.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN), ""))
        val all = safe { x.getParcelableArrayList<Parcelable>("android.metrics")?.map { m ->
            val v = (m as? Bundle)?.getBundle("value") ?: return@map null
            val down = v.getBoolean("countDown"); val label = m.getString("label").orEmpty()
            when {
                v.containsKey("zeroElapsedRealtime") -> Time(v.getLong("zeroElapsedRealtime"), null, down, label)
                v.containsKey("zeroTime") -> Time(now + (v.getLong("zeroTime") - System.currentTimeMillis()), null, down, label) // wall clock
                v.containsKey("pausedDuration") -> Time(null, v.getLong("pausedDuration"), down, label)
                else -> null // a distance, a heart rate
            }
        } }.orEmpty()
        // more countdowns are more timers; a second time counting up is the same stopwatch's lap
        return all.firstOrNull()?.let { listOf(it) + all.drop(1).filterNotNull().filter { t -> t.countDown } }.orEmpty()
    }

    private fun timers(sbn: StatusBarNotification, times: List<Time>, title: String): List<Timer> {
        val n = sbn.notification
        // with several in one notification its button could be any one's
        val toggle = times.singleOrNull()?.let { t -> n.actions?.firstOrNull { isTimerToggle(it.title?.toString().orEmpty(), t.base != null, t.countDown) &&
            it.remoteInputs.isNullOrEmpty() && it.actionIntent?.isActivity == false && !it.isAuthenticationRequired } }?.actionIntent
        return times.mapIndexed { i, t -> Timer(if (i == 0) sbn.key else "${sbn.key}#$i",
            t.left?.let { "Paused " + DateUtils.formatElapsedTime(it / 1000) } ?: t.label.ifBlank { title },
            appIcon(sbn.packageName), t.base, t.countDown, sbn.packageName, n.contentIntent, t.left, toggle) }
    }

    /** The notification's own picture (contact photo, turn arrow); null when it can't be read or decodes to nothing. */
    private fun largeIcon(n: Notification): Drawable? =
        try { n.getLargeIcon()?.loadDrawable(this)?.takeIf { it.intrinsicWidth > 0 } } catch (e: Exception) { null }

    private fun appIcon(pkg: String): Drawable? =
        try { packageManager.getApplicationIcon(pkg) } catch (e: PackageManager.NameNotFoundException) { null }

    // ---- media ----

    /** What a player's notification adds to its session: a picture, and sometimes the like button. */
    private class Note(val token: MediaSession.Token?, val title: String, val icon: Icon?, val actions: List<Notification.Action>)
    private val notes = HashMap<String, Note>() // by notification key
    // late covers: a stopped listener must not overwrite what its successor publishes
    private val art = MediaArt(this) { if (controller != null) safe { publish() } }
    private var likeSrc: Any? = null // the button likeIcon was loaded for: publish() runs on every playback tick
    private var likeIcon: Drawable? = null

    private fun best(list: List<MediaController>?) =
        list?.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list?.firstOrNull()

    private fun attach(c: MediaController?) {
        if (c?.sessionToken != controller?.sessionToken) {
            controller?.unregisterCallback(callback)
            controller = c
            meta = c?.metadata
            c?.registerCallback(callback)
        }
        publish()
    }

    private fun publish() {
        val c = controller
        val m = meta
        Island.controller = c
        val s = c?.playbackState
        val playing = s?.state == PlaybackState.STATE_PLAYING
        // some players start before they say what plays, or never do: their notification's title stands in
        if (c == null || m == null && !playing) { Island.media = null; return }
        val note = notes.values.firstOrNull { it.token == c.sessionToken }
        fun text(vararg keys: String) = keys.firstNotNullOfOrNull { k -> m?.getString(k)?.takeIf { it.isNotBlank() } }.orEmpty()
        val title = text(MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE).ifEmpty { if (m == null) note?.title.orEmpty() else "" }
        val artist = text(MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_ALBUM_ARTIST, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
        val prev = Island.media?.takeIf { it.pkg == c.packageName } // another app's play time isn't this session's
        val now = System.currentTimeMillis()
        Island.media = Media(
            title = title,
            artist = artist,
            art = art.of(c.packageName, title, artist, m, note?.icon?.takeIf { sameSong(note.title, title) }),
            playing = playing,
            // paused sessions linger 5 min after playback stops; one found paused at startup stays hidden
            lastPlayed = if (playing || prev?.playing == true) now else prev?.lastPlayed ?: 0L,
            duration = m?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
            position = s?.position ?: 0L,
            // 0 means the player never stamped its position: extrapolating from boot would run the bar to the end
            positionAt = s?.lastPositionUpdateTime?.takeIf { it > 0 } ?: SystemClock.elapsedRealtime(),
            speed = s?.playbackSpeed ?: 1f,
            pkg = c.packageName,
            open = c.sessionActivity,
            like = like(c.packageName, s, note),
        )
    }

    /** The player's like button: Spotify and YouTube Music put it on the session, others only on the notification. */
    private fun like(pkg: String, s: PlaybackState?, note: Note?): Like? {
        s?.customActions?.firstOrNull { isLike(it.action, it.name?.toString()) }?.let {
            return Like(it.name?.toString().orEmpty().ifBlank { "Like" }, likeIcon(pkg to it.icon) { Icon.createWithResource(pkg, it.icon) }, it, null)
        }
        // a like that opens a screen or wants an unlock isn't a quick button
        val a = note?.actions?.firstOrNull { isLike(null, it.title?.toString()) && it.remoteInputs.isNullOrEmpty() &&
            it.actionIntent?.isActivity == false && !it.isAuthenticationRequired } ?: return null
        return Like(a.title.toString(), likeIcon(a) { a.getIcon() }, null, a.actionIntent)
    }

    private fun likeIcon(src: Any, icon: () -> Icon?): Drawable? {
        if (src != likeSrc) {
            likeSrc = src
            likeIcon = try { icon()?.loadDrawable(this)?.takeIf { it.intrinsicWidth > 0 } } catch (e: Exception) { null }
        }
        return likeIcon
    }
}

private const val SYSTEM_UI = "com.android.systemui"

/** Package names checked on Google Play: Swiggy, its Instamart app, Zomato, Blinkit (once Grofers), Zepto. */
internal val DELIVERY_APPS = setOf("in.swiggy.android", "in.swiggy.android.instamart", "com.application.zomato",
    "com.grofers.customerapp", "com.zeptoconsumerapp")

private fun rx(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)
private val DASH = rx(""" *(?:[-–]|\bto\b) *""")
private val DURATION = rx("""(?<![\d.,:])(\d{1,3}(?:\.\d)?(?: *(?:[-–]|to) *\d{1,3})?) *(minutes?|mins?|hours?|hrs?|h)\b(?:,? *(?:and *)?(\d{1,2}) *(?:minutes?|mins?|m)\b)?""")
private const val TIME = """(?:\d{1,2}:\d{2}(?: *(?:[ap]m\b|[ap]\.m\.))?|\d{1,2} *(?:[ap]m\b|[ap]\.m\.))"""
private val CLOCK = rx("""(?<![\d:.,])$TIME(?: *(?:[-–]|to) *$TIME)?(?![\d:])""")
// what the words before a time make of it, the nearest one deciding: "placed at 7:30, arriving by 8:05"
private val COMING = rx("""\b(?:arriv(?:e|es|ing|al)|reach(?:es|ing)?|eta|expected|deliver(?:y|ing|s)?|be delivered|be there|away|on (?:the|its|his|her) way|pick-? ?up|drop-? ?off|meet)\b""")
private val NOT_COMING = rx("""%|\b(?:placed|ordered|delivered|arrived|reached|picked|packed|prepared|accepted|confirmed|assigned|started|updated|since|delay(?:ed)?|late|offer|coupon|code|otp|discount|cashback|sale|deal|cancel\w*|refund\w*|pay(?:ment|ing)?|valid|expir\w*|wait\w*|tomorrow|yesterday)\b""")
private val NOT_A_WAIT = rx("""(?:₹|#|\brs\.?|\binr|\b(?:for|last|past|every)(?: the)?(?: next)?) *$""") // "₹120 min order", "for 30 mins"
private val GONE = rx("""^ *(?:ago|late|early|earlier|delay\w*|old|of|tomorrow|yesterday)\b""")
// the rider's time to the restaurant isn't the order's: "will reach the restaurant in 5 mins", "5 mins away from the store"
private const val SHOP = """(?:the |your )?(?:restaurant|store|outlet|shop|kitchen|warehouse)\b"""
private val TO_SHOP = rx("""\b(?:reach\w*|arriv\w*|heading|going|way|pick-? ?up|drive|driving)(?: (?:at|to|towards|from))? $SHOP""")
private val SHOP_AFTER = rx("""^ *(?:away )?(?:from|to(?: reach)?|at) $SHOP""")
private val SENTENCE_END = Regex("""[.!?;|•·] |\n""")
private val BYTES = rx("""\d *[kmgt]i?b\b""")

/**
 * The arrival time in a delivery or ride's words, short enough for the pill: "Arriving in 10-15 mins" → "10–15m",
 * "by 7:45 pm" → "7:45 pm". [delivery]: from a known delivery app; any other needs a word of arrival somewhere, as a
 * download's "3 mins left" must keep its percent.
 */
internal fun eta(vararg texts: String, delivery: Boolean = false): String? {
    // Android's own time formatting puts a narrow no-break space before "pm"
    val t = texts.filter { it.isNotBlank() }.distinct().joinToString("\n").replace(Regex("[\u00A0\u2009\u202F]"), " ")
    if (!delivery && (!COMING.containsMatchIn(t) || BYTES.containsMatchIn(t))) return null
    fun coming(m: MatchResult, clock: Boolean): Boolean {
        val before = t.substring(0, m.range.first)
        val after = t.substring(m.range.last + 1)
        if (NOT_A_WAIT.containsMatchIn(before) || GONE.containsMatchIn(after)) return false
        val sentence = before.substring(SENTENCE_END.findAll(before).lastOrNull()?.range?.last?.plus(1) ?: 0)
        if (TO_SHOP.containsMatchIn(sentence) || SHOP_AFTER.containsMatchIn(after)) return false
        if (after.trimStart().startsWith("away", ignoreCase = true)) return true
        // minutes on their own are a wait ("Order confirmed • 25 mins"); a clock time on its own may be when it was ordered
        val said = if (clock) before else sentence
        val yes = COMING.findAll(said).lastOrNull()?.range?.last ?: -1
        val no = NOT_COMING.findAll(said).lastOrNull()?.range?.last ?: -1
        return yes >= no && !(clock && yes < 0) // "will be delivered" ends both: coming
    }
    return DURATION.findAll(t).firstOrNull { coming(it, false) }?.let(::shortDuration)
        ?: CLOCK.findAll(t).firstOrNull { coming(it, true) }?.value?.replace(DASH, "–")
}

private fun shortDuration(m: MatchResult): String {
    val (n, unit, extra) = m.destructured
    val hours = unit.startsWith("h", ignoreCase = true)
    return n.replace(DASH, "–") + (if (hours) "h" else "m") + if (hours && extra.isNotEmpty()) " ${extra}m" else ""
}

/** An app's own chip text, "12 min" shortened to "12m" like the rest; anything else is kept as it is. */
internal fun shortTime(chip: String) = DURATION.matchEntire(chip.trim())?.let(::shortDuration) ?: chip

/** "1h 5m" for TalkBack, which would read it as letters or metres. */
internal fun spokenTime(short: String) =
    Regex("""(\d+)([hm])\b""").replace(short) { m ->
        val (n, unit) = m.destructured
        n + (if (unit == "h") " hour" else " minute") + if (n == "1") "" else "s"
    }

/**
 * A screen recorder at work, told by its channel or package, not its (translated) words. A third-party recorder also
 * keeps a notification up while idle: only a running chronometer means it records. Android's own is up only while it
 * records or saves the file, and only the first has a (stop) button.
 */
internal fun isRecording(pkg: String, channel: String?, chrono: Boolean, buttons: Boolean): Boolean {
    val recorder = SCREEN_RECORD.containsMatchIn(pkg) || channel != null && SCREEN_RECORD.containsMatchIn(channel)
    return recorder && (chrono || pkg == SYSTEM_UI && buttons)
}
private val SCREEN_RECORD = Regex("""screen[ ._-]?record""", RegexOption.IGNORE_CASE)

// shortcut: English titles only (ours from MediaListener, and most dialers'); a localized lone hang-up shows green
internal val HANG_UP = Regex("""\b(decline|reject|hang|end|cancel|dismiss)""", RegexOption.IGNORE_CASE)
internal enum class CallRole { MUTE, SPEAKER, HANG_UP, ANSWER }
private val ANSWER = rx("""\b(?:answer|accept)\b""")
// shortcut: English titles, as HANG_UP; a translated mute button is still known by its semantic action
private val UNMUTE = rx("""\bun-?mute|\bmuted\b|\b(?:turn|switch) (?:on (?:the |my )?mic|(?:the |my )?mic\w* on\b)""")
private val MUTE = rx("""\bmute\b|\b(?:turn|switch) (?:off (?:the |my )?mic|(?:the |my )?mic\w* off\b)|^mic(?:rophone)?$""")
private val SPEAKER_OFF = rx("""\bspeaker(?:phone)? off\b|\boff (?:the )?speaker""")

/**
 * What a button on an ongoing call's notification does, and whether it is on: a button that offers "Unmute" says the
 * call is muted now. False also when the button doesn't tell. Null for anything else.
 */
internal fun callRole(title: String, semantic: Int): Pair<CallRole, Boolean>? = when {
    semantic == Notification.Action.SEMANTIC_ACTION_UNMUTE || UNMUTE.containsMatchIn(title) -> CallRole.MUTE to true
    semantic == Notification.Action.SEMANTIC_ACTION_MUTE || MUTE.containsMatchIn(title) -> CallRole.MUTE to false
    SPEAKER_OFF.containsMatchIn(title) -> CallRole.SPEAKER to true
    title.contains("speaker", ignoreCase = true) -> CallRole.SPEAKER to false
    HANG_UP.containsMatchIn(title) -> CallRole.HANG_UP to false
    ANSWER.containsMatchIn(title) -> CallRole.ANSWER to false
    else -> null
}

// shortcut: English titles, as HANG_UP. "Stop" pauses a stopwatch but ends a timer
private val PAUSE = rx("""\bpause\b""")
private val RESUME = rx("""\b(?:resume|continue)\b|^start$""")
internal fun isTimerToggle(title: String, running: Boolean, countDown: Boolean) =
    if (running) PAUSE.containsMatchIn(title) || !countDown && title.trim().equals("stop", ignoreCase = true) else RESUME.containsMatchIn(title.trim())

/** Incoming and unanswered: CallStyle says so, or (no CallStyle) a full-screen intent, which is how calls ring; dialing has neither. */
@SuppressLint("InlinedApi") // plain numbers
internal fun isRinging(callType: Int, fullScreen: Boolean) =
    callType == Notification.CallStyle.CALL_TYPE_INCOMING || callType == Notification.CallStyle.CALL_TYPE_UNKNOWN && fullScreen

/**
 * Notification.suppressAlertingDueToGrouping (a grouped summary set to CHILDREN or a grouped child set to SUMMARY stays
 * quiet), plus a summary whose group already has a child that pops on its own: one message, one card.
 */
internal fun groupMuted(group: String?, summary: Boolean, behavior: Int, loudChild: Boolean = false) = group != null &&
    (behavior == (if (summary) Notification.GROUP_ALERT_CHILDREN else Notification.GROUP_ALERT_SUMMARY) || summary && loudChild)
