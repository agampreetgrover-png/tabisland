package com.tabisland

import android.app.NotificationManager
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import java.text.Normalizer

// ---- Do Not Disturb ----

/** What Do Not Disturb silences. Calls, alarms, timers and what the user is on their way with still show. */
private val DND_MUTED = setOf("peek", "charge", "limit", "clip", "cricket")

fun mutedByDnd(key: String) = key in DND_MUTED

/** Any interruption filter but "all". Unknown is no reason to stay quiet. */
fun isDnd(filter: Int) = filter == NotificationManager.INTERRUPTION_FILTER_PRIORITY ||
    filter == NotificationManager.INTERRUPTION_FILTER_ALARMS || filter == NotificationManager.INTERRUPTION_FILTER_NONE

// ---- quiet apps: the island hides in them as it does in fullscreen, and the system's own pop-ups take over ----

/** Preference key: the packages the user chose. */
const val QUIET_APPS = "quiet_apps"

/** Opened by an app for a moment, on top of it: that app is still the one in use. */
private val HELPERS = setOf("android", "com.android.systemui", "com.android.intentresolver",
    "com.android.permissioncontroller", "com.google.android.permissioncontroller")

/** An app's window as the accessibility service sees it, in screen pixels. */
class AppWindow(val id: Int, val left: Int, val top: Int, val right: Int, val pip: Boolean = false)

/**
 * The app the island is over: the topmost of [windows] (listed top first) that spans the camera at [cx] and starts at the
 * top of the screen, i.e. no lower than [maxTop]. So in split screen it's the upper app, and a dialog or a floating or
 * picture-in-picture window doesn't count. Null when that can't be told, e.g. while the notification shade or a dialog
 * has the screen to itself (Android then doesn't list what's behind): whatever was there before is still there.
 */
fun appUnderIsland(windows: List<AppWindow>, cx: Int, maxTop: Int, pkg: (Int) -> String?): String? {
    for (w in windows) {
        if (w.pip || w.top > maxTop || cx < w.left || cx >= w.right) continue
        val p = pkg(w.id) ?: return null // the one below it would be the wrong answer
        if (p !in HELPERS) return p
    }
    return null
}

/** Keeps track of the app in use. It never looks at what is in a window, only whose it is. */
class FrontApp {
    var pkg: String? = null
        private set
    /** [pkg] was on screen at the last look, not only the last one known: behind the keyguard an app isn't listed. */
    var listed = false
        private set
    // a window's info doesn't say whose it is. Its events do, for free; asking for its root is a call into that app,
    // which waits while the app is busy, so it is only for a window that was there before the first event
    private val owners = HashMap<Int, String>()

    fun event(e: AccessibilityEvent) {
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && e.windowId >= 0) e.packageName?.let { owners[e.windowId] = it.toString() }
    }

    fun look(windows: List<AccessibilityWindowInfo>, cx: Int, maxTop: Int) {
        val r = Rect()
        // the keyboard, system bars and our own overlays are other types
        val apps = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .map { it.getBoundsInScreen(r); AppWindow(it.id, r.left, r.top, r.right, it.isInPictureInPictureMode) }
        val found = appUnderIsland(apps, cx, maxTop) { id ->
            owners[id] ?: windows.first { it.id == id }.root?.packageName?.toString()?.also { owners[id] = it }
        }
        listed = found != null
        if (found != null) pkg = found
        if (owners.size > 64) owners.keys.retainAll(windows.mapTo(HashSet()) { it.id })
    }
}

// ---- the picker's list ----

class AppRow(val pkg: String, val label: String)

private val ACCENTS = Regex("\\p{Mn}+")
private fun plain(s: String) = ACCENTS.replace(Normalizer.normalize(s, Normalizer.Form.NFD), "").lowercase()

/** [chosen] apps first, each part by name. */
fun sortApps(apps: List<AppRow>, chosen: Set<String>) = apps.sortedWith(compareBy({ it.pkg !in chosen }, { plain(it.label) }, { it.pkg }))

/** The apps whose name has every word of [query] in it, in any case and with or without accents. */
fun searchApps(apps: List<AppRow>, query: String): List<AppRow> {
    val words = plain(query).split(' ').filter { it.isNotEmpty() }
    return if (words.isEmpty()) apps else apps.filter { a -> plain(a.label).let { l -> words.all { it in l } } }
}
