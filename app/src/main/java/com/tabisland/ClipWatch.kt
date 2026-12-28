package com.tabisland

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.SystemClock
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast

private const val PANEL = "com.android.systemui:id/clipboard_ui"
private const val LOOKS = 3 // the panel's window comes up before its views do

/**
 * Notices that something was copied. Android tells no app in the background, let alone what: this only sees the system's
 * own copy panel (Android 13+) come up in the list of windows, and never looks at what it shows.
 */
class ClipWatch(private val handler: Handler, private val windows: () -> List<AccessibilityWindowInfo>, private val copied: () -> Unit) {
    private val looks = HashMap<Int, Int>() // by window id: how often each was looked at and wasn't the panel
    private var panel = -1
    private var ownUntil = 0L
    private val again = Runnable { check() }

    /** The next copy is this app's own: a code, which needs no chip. */
    fun own() { ownUntil = SystemClock.uptimeMillis() + 2000 }

    fun stop() { handler.removeCallbacks(again); looks.clear(); panel = -1 }

    // shortcut: a second copy while the panel is still up isn't seen; the panel stays one window
    fun check() {
        handler.removeCallbacks(again)
        val system = windows().filter { it.type == AccessibilityWindowInfo.TYPE_SYSTEM }
        val ids = system.map { it.id }
        looks.keys.retainAll(ids.toSet())
        if (panel in ids) return
        panel = -1
        var more = false
        for (w in system) {
            val n = looks[w.id] ?: 0
            if (n >= LOOKS) continue // the status bar and the like: asking a window is a call to its process
            if (w.root?.findAccessibilityNodeInfosByViewId(PANEL).isNullOrEmpty()) { looks[w.id] = n + 1; more = more || n + 1 < LOOKS; continue }
            panel = w.id
            if (SystemClock.uptimeMillis() > ownUntil) copied()
            return
        }
        if (more) handler.postDelayed(again, 150)
    }
}

/**
 * Shares or clears what was copied, after a tap on the chip. Only a focused app may read the clipboard, so this takes
 * the focus for a moment, invisibly; until that tap nothing does.
 */
class ClipActivity : Activity() {
    companion object {
        fun share(ctx: Context) = ctx.startActivity(Intent(ctx, ClipActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private var done = false

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || done) return
        done = true
        val text = try { getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text } catch (e: RuntimeException) { null }
        if (text.isNullOrBlank()) Toast.makeText(this, "Only copied text and links can be shared", Toast.LENGTH_SHORT).show()
        else startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text.toString()), null))
        finish()
    }

    // the screen went off before it had the focus: don't sit there and read later
    override fun onStop() { super.onStop(); if (!isFinishing) finish() }
}
