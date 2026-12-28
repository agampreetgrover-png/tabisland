package com.tabisland

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.hardware.camera2.CameraManager
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.media.AudioManager
import android.media.session.MediaController
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.WindowMetrics
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityNodeProvider
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.SeekBar
import android.widget.TextView
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import android.view.WindowManager.LayoutParams as WLP

private const val TAG = "TabIsland"
private val SEEK_ACTIONS = setOf(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
    android.R.id.accessibilityActionSetProgress)
private const val BASE_FLAGS =WLP.FLAG_NOT_FOCUSABLE or WLP.FLAG_LAYOUT_IN_SCREEN or WLP.FLAG_LAYOUT_NO_LIMITS

/** The front camera hole in screen pixels. Shared with the settings preview so both line up the same way. */
fun cameraHole(m: WindowMetrics, density: Float): Rect {
    val sw = m.bounds.width()
    val cutout = m.windowInsets.displayCutout
    // the cutout path is the real hole (Pixel 9a: 83 px circle); boundingRectTop runs from the screen edge down and is too tall
    val hole = cutout?.cutoutPath?.let { p ->
        val f = RectF()
        @Suppress("DEPRECATION") p.computeBounds(f, true)
        Rect().also { f.roundOut(it) }
    }
    fun dp(v: Int) = (v * density).roundToInt()
    // shortcut: guessed hole when no cutout is reported (e.g. landscape, where the pill is hidden anyway)
    return hole?.takeUnless { it.isEmpty }
        ?: cutout?.boundingRectTop?.takeUnless { it.isEmpty }
        ?: Rect(sw / 2 - dp(12), dp(10), sw / 2 + dp(12), dp(34))
}

/**
 * Accessibility service only because TYPE_ACCESSIBILITY_OVERLAY is the one window type that draws above the
 * status bar without root. It reads no screen content. Owns the island window, system-event popups and gestures.
 */
class IslandService : AccessibilityService(), IslandView.Host, SharedPreferences.OnSharedPreferenceChangeListener {
    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private lateinit var island: IslandView
    private val handler = Handler(Looper.getMainLooper())
    private val renderLater = Runnable { render() }
    private var added = false
    private var shown: Live? = null
    // every way the card closes cancels the 8 s auto-collapse, or an old one would cut a later card (a peek) short. Only a
    // card that was open: each render sets these to false for whatever isn't up, and that mustn't keep the other one open
    private var expanded = false
        set(v) { if (field && !v) handler.removeCallbacks(collapse); field = v }
    private var minimised: String? = null // key of the ringing call the user swiped up to the pill
    private var toolsOpen = false // the idle island's strip
        set(v) { if (field && !v) handler.removeCallbacks(collapse); field = v }
    private val collapse: Runnable = Runnable { if ((expanded || toolsOpen) && !island.held) { expanded = false; toolsOpen = false; render() } }
    private var barsVisible = true
    private val front = FrontApp()
    private var quietApps = emptySet<String>()
    private var inQuietApp = false
    private var dnd = false
    private var lockedShown = false // the keyguard state the last render used
    private var battery = -1
    private var lowArmed = true
    private var dpi = 0
    private var fontScale = 0f

    private var cameraX = 0

    /**
     * Two windows. The drawing window is full-width at x=0, never touchable, and only ever changes height: resizing a
     * centred window shows a frame of the old drawing at the new left edge, which made the pill slide sideways; with
     * the top and left fixed a resize can only clip the bottom. It is just as tall as the pill (1px when hidden), so
     * it doesn't sit over apps or video. The touch window is invisible, sized to the pill, and forwards its touches.
     */
    private val lp = overlayParams(WLP.FLAG_NOT_TOUCHABLE).apply { title = "TabIsland" }
    private val touchLp = overlayParams(WLP.FLAG_NOT_TOUCHABLE).apply { title = "TabIsland touch" }
    private lateinit var touchView: View

    /**
     * The bubble's taps get a window of their own, so the gap and the empty screen left of the pill stay free. Unlike
     * the drawing window it is touchable, so TalkBack finds it by itself: a real button with a label.
     */
    private val bubbleLp = overlayParams(WLP.FLAG_NOT_TOUCHABLE).apply { title = "TabIsland bubble" }
    private lateinit var bubbleView: View
    private var second: Live? = null // what the bubble shows, or would with more room

    private fun overlayParams(extra: Int) = WLP(1, 1, WLP.TYPE_ACCESSIBILITY_OVERLAY, BASE_FLAGS or extra, PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.LEFT // absolute screen x, also in right-to-left locales
        layoutInDisplayCutoutMode = WLP.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onServiceConnected() {
        wm = getSystemService(WindowManager::class.java)
        dpi = resources.configuration.densityDpi
        fontScale = resources.configuration.fontScale
        prefs = getSharedPreferences(Prefs.FILE, MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(this)
        island = IslandView(this, this)
        touchView = object : View(this) {
            override fun getAccessibilityNodeProvider() = a11y
            // explore-by-touch arrives as hover: announce the island control under the finger
            override fun dispatchHoverEvent(e: MotionEvent): Boolean {
                val at = if (e.actionMasked == MotionEvent.ACTION_HOVER_EXIT) -1
                    else a11yViews().lastOrNull { screenRect(it).contains(e.rawX.toInt(), e.rawY.toInt()) }?.let(::a11yId) ?: -1
                // enter before exit, as the framework orders them
                if (at != hovered) { val old = hovered; hovered = at; a11yEvent(at, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER); a11yEvent(old, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT) }
                return at >= 0 || super.dispatchHoverEvent(e)
            }
        }.apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setOnTouchListener { _, e ->
                // a touch anywhere else closes the music card, as tapping outside a sheet would
                if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    if (expanded || toolsOpen) { stopPeek(); expanded = false; toolsOpen = false; render() }
                    return@setOnTouchListener true
                }
                val ev = MotionEvent.obtain(e)
                ev.offsetLocation((touchLp.x - lp.x).toFloat(), (touchLp.y - lp.y).toFloat())
                island.dispatchTouchEvent(ev)
                ev.recycle()
                true
            }
        }
        bubbleView = object : View(this) {
            override fun setPressed(pressed: Boolean) {
                super.setPressed(pressed)
                if (pressed) pressedId = second?.let(::idOf)
                island.pressBubble(pressed)
            }
            override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(info)
                island.bubbleLabel()?.let { info.contentDescription = it }
                quickLabel(second)?.let { info.addAction(AccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, it)) }
            }
            override fun getAccessibilityClassName(): CharSequence = android.widget.Button::class.java.name
        }.apply {
            setOnClickListener { tapBubble() }
            setOnLongClickListener { holdBubble() }
            isHapticFeedbackEnabled = false // the island gives its own, if haptics are on
        }
        place()
        wm.addView(island, lp)
        wm.addView(touchView, touchLp)
        wm.addView(bubbleView, bubbleLp) // last, on top: the pill's window may still reach here while it shrinks
        added = true
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
        }
        // all actions here are protected system broadcasts, so no other app can send them
        @SuppressLint("InlinedApi") val exported = RECEIVER_EXPORTED // a plain number, which Android 12 ignores
        registerReceiver(events, filter, exported)
        getSystemService(CameraManager::class.java).registerTorchCallback(torch, handler)
        readDnd(); readQuietApps()
        // session callbacks arrive in bursts of 6–12; coalesce them into one render per frame
        Island.onChange = { handler.removeCallbacks(renderLater); handler.post(renderLater) }
        Island.held = { island.held }
        signals.start()
        render()
    }

    override fun onDestroy() {
        Island.onChange = null
        Island.held = null
        clips.stop()
        Island.otp = null; Island.clip = null
        Island.clearFlashes("notif") // a later restart mustn't show these as new
        Island.showing = false; Island.syncHeadsUp(this) // island gone: give the system banners back
        Island.hold = false // the settings preview reads it: a last render in landscape mustn't park its message demos
        Island.removeOngoing("torch") // torch callbacks stop with us; MediaListener keeps this key, a restart re-adds it if still on
        handler.removeCallbacksAndMessages(null)
        if (added) {
            unregisterReceiver(events)
            getSystemService(CameraManager::class.java).unregisterTorchCallback(torch)
            signals.stop()
            prefs.unregisterOnSharedPreferenceChangeListener(this)
            wm.removeView(island)
            wm.removeView(touchView)
            wm.removeView(bubbleView)
            added = false
        }
        super.onDestroy()
    }

    /**
     * Fullscreen detection. Our overlay sits above the status bar so it never receives status-bar insets; instead,
     * the status bar is a full-width TYPE_SYSTEM window at the top, and it leaves the window list when an app hides it
     * (measured on the Pixel 9a: Rect(0, 0 - 1080, 152) present normally, absent in fullscreen).
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!added) return
        // lockdown locks the keyguard with the screen on and no broadcast: the keyguard window coming up is our cue
        if (keyguardLocked() != lockedShown) render()
        event?.let(front::event)
        val list = windows
        if (list.isEmpty()) return // no window info: never guess fullscreen
        if (Prefs.on(prefs, "clip")) clips.check() else clips.stop()
        val sw = wm.currentWindowMetrics.bounds.width()
        val r = Rect()
        val visible = list.any { it.type == AccessibilityWindowInfo.TYPE_SYSTEM && run { it.getBoundsInScreen(r); r.top == 0 && r.width() >= sw } }
        val listed = front.listed
        val quiet = quietNow(list)
        if (visible != barsVisible || quiet != inQuietApp || quiet && listed != front.listed) {
            barsVisible = visible; inQuietApp = quiet
            Log.d(TAG, "status bar visible=$visible quiet app=$quiet")
            render()
        }
    }

    /** Is the island over an app the user wants it out of? Free while none is chosen: this runs on every window change. */
    private fun quietNow(list: List<AccessibilityWindowInfo>): Boolean {
        if (quietApps.isEmpty()) return false
        front.look(list, cameraX, wm.currentWindowMetrics.bounds.height() / 8)
        return front.pkg in quietApps
    }

    private fun readQuietApps() {
        quietApps = HashSet(prefs.getStringSet(QUIET_APPS, null).orEmpty())
        inQuietApp = quietNow(windows)
    }

    private fun readDnd() { dnd = isDnd(getSystemService(NotificationManager::class.java).currentInterruptionFilter) }

    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!added) return
        // IslandView bakes pixel and text sizes in at construction: rebuild it
        if (newConfig.densityDpi != dpi || newConfig.fontScale != fontScale) {
            dpi = newConfig.densityDpi
            fontScale = newConfig.fontScale
            island.show(null, false, false, true) // stops the old view's spring clock so it can't resize our windows
            wm.removeView(island)
            island = IslandView(this, this)
            wm.addView(island, lp)
        }
        place(); render()
    }

    override fun onSharedPreferenceChanged(p: SharedPreferences?, key: String?) {
        if (key == null || key == QUIET_APPS) readQuietApps()
        place(); render()
    }

    /** Lines the island up with the camera hole, plus the user's calibration offsets. */
    private fun place() {
        val m = wm.currentWindowMetrics
        val sw = m.bounds.width()
        val cut = cameraHole(m, resources.displayMetrics.density)
        Log.d(TAG, "camera hole=$cut")
        val pad = dp(5)
        val pillH = cut.height() + 2 * pad + dp(prefs.getInt("h", 0))
        val gapW = cut.width() + 2 * pad
        // cards are centred on the camera: a corner one would leave them a sliver (or a negative width), so the
        // island moves in from it as far as needed to keep cards at least 280dp wide
        val maxDx = ((sw - dp(16 + 280)) / 2).coerceAtLeast(0)
        val dx = (cut.centerX() + dp(prefs.getInt("x", 0)) - sw / 2).coerceIn(-maxDx, maxDx)
        cameraX = sw / 2 + dx
        lp.x = 0
        lp.y = cut.centerY() - pillH / 2 + dp(prefs.getInt("y", 0))
        lp.width = sw
        touchLp.y = lp.y
        bubbleLp.y = lp.y
        island.haptics = prefs.getBoolean("haptics", true)
        // cards run edge to edge with an 8dp gutter: with their 40dp radius they follow the screen's own rounded corners
        island.geometry(pillH, gapW, max(pillH, gapW) + dp(prefs.getInt("w", 0).coerceAtLeast(0)), sw - dp(16) - 2 * abs(dx), dx)
        if (added) {
            wm.updateViewLayout(island, lp)
            wm.updateViewLayout(touchView, touchLp)
            wm.updateViewLayout(bubbleView, bubbleLp)
        }
    }

    private fun render() {
        // the finger owns the island: a card must not change or expire under it; released() re-renders
        if (!added || island.held) return
        handler.removeCallbacks(renderLater)
        val now = System.currentTimeMillis()
        val locked = keyguardLocked()
        lockedShown = locked
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        // not on the lock screen: the app is behind it, and messages wait there anyway. Unless it was opened over it (a camera)
        val hidden = landscape || inQuietApp && (!locked || front.listed) || (!barsVisible && prefs.getBoolean("fullscreen", true))
        val quiet = dnd && prefs.getBoolean("dnd", true)
        val on = { k: String -> k == Island.demo || Prefs.on(prefs, k) && !(quiet && mutedByDnd(k)) }
        // message text over the keyguard would bypass the system's "hide sensitive content" setting; locked or
        // hidden, messages wait unseen instead of running out
        // private things are for the phone's owner: no message or code behind the keyguard, and of a trip only its minutes.
        // From screen-off on, as the keyguard may come up a moment later and they would be there when the screen wakes
        val shy = locked || !getSystemService(PowerManager::class.java).isInteractive
        Island.hold = locked || hidden // only then do messages wait: with no keyguard they would all play at the next wake
        signals.refresh(locked)
        val top = Island.top(now) { on(it) && !(shy && it in SECRET) }?.guarded(shy)
        val demoTools = Island.demo == "tools"
        val live = top.takeUnless { l ->
            // the flashlight switched on from the strip stays in it; its pill comes once the strip closes
            toolsOpen && l is Ongoing && l.key == "torch" && Island.second == null || demoTools && l !is Flash && !(l is Call && l.ringing)
        }
        val idleOn = prefs.getBoolean("idle", true) || Island.calibrating
        // without the quick tools touches go through it, to the app or the notification shade
        val idleTouch = live == null && idleOn && !locked && !hidden && on("tools")
        if (!idleTouch) toolsOpen = false // anything new takes the island back
        val prev = shown
        if (live == null || prev == null || live::class != prev::class) expanded = false
        // an open call card closes with its call, when another takes its place, and on the lock screen
        if (live is Call && (locked || live.ringing || live.key != (prev as? Call)?.key)) expanded = false
        if (live is Ongoing && (live.card == null || idOf(live) != prev?.let(::idOf))) expanded = false
        if (Island.call?.let { it.ringing && it.key == minimised } != true) minimised = null
        maybePeek(live, now, hidden || locked || quiet && mutedByDnd("peek"))
        shown = live
        // the bubble's paused music runs out on its own too
        listOf(live, Island.second, Island.otp, Island.clip).forEach { l -> expiry(l)?.let { handler.postDelayed(renderLater, it - now + 16) } }
        // hidden (landscape, fullscreen), locked (messages wait above), notifications off, or calls off (Android picks a
        // call's pop-up when it is posted, before the island could hand it back): the system's own pop-ups must show
        // the real switches, not demo mode: a demo must not take real notifications away from the system banner
        Island.showing = !hidden && !locked && prefs.getBoolean("notif", true) && prefs.getBoolean("call", true)
        Island.syncHeadsUp(this)
        val big = if (live is Call && live.ringing) live.key != minimised else if (live == null) toolsOpen || demoTools else expanded
        // TalkBack: on a new card the focused control is gone, and the pill says something else
        val card = Triple(live?.javaClass, when (live) {
            is Flash -> live.key + live.id
            is Otp -> live.note + live.code
            is Clip -> live.until
            else -> live?.let(::idOf)
        }, big)
        if (card != a11yCard) {
            a11yCard = card
            if (a11yFocus >= 0) a11yEvent(a11yFocus, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED) // old views still up
            a11yFocus = -1; hovered = -1
        }
        Log.d(TAG, "render ${live?.javaClass?.simpleName ?: "idle"} expanded=$big hidden=$hidden")
        second = Island.second.takeUnless { big || hidden }?.guarded(shy)
        bubbleView.isLongClickable = quickLabel(second) != null // else holding it is just a slow tap
        val limitUp = live is Flash && live.key == "limit"
        // before show(): the pill growing for it has no haptic of its own then
        if (charging.seen(limitUp, !hidden && !(live is Call && live.ringing), on("limit"))) island.buzz(HapticFeedbackConstants.CONFIRM)
        island.idleTouch = idleTouch
        if (big && live == null) island.tools = if (demoTools) ToolsState.DEMO else tools.state(Prefs.on(prefs, "recorder"))
        island.show(live, big, idleOn, hidden, second)
        touchView.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) // the mirrored controls below changed
        // the outgoing card is still shown through its 120 ms fade, so that list had it too: again once it's gone
        handler.removeCallbacks(a11yRefresh); handler.postDelayed(a11yRefresh, 150)
    }

    private val a11yRefresh = Runnable { if (added) touchView.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) }

    // ---- TalkBack: the drawing window is never touchable, so accessibility doesn't list it; the touch window (touchable
    // while something shows, sized to the pill) mirrors the pill and its controls as virtual views instead ----

    private var a11yFocus = -1
    private var hovered = -1
    private var a11yCard: Any? = null // which card the focus belongs to

    /** What TalkBack stops on: the pill (the island's one child) and every clickable or labelled view in it, in order. */
    private fun a11yViews(): List<View> {
        val out = ArrayList<View>()
        fun walk(v: View) {
            if (!v.isShown) return
            // a card's texts too; the pill's own few are all in its description
            if (v.isClickable || !v.contentDescription.isNullOrEmpty() || !island.isCompact && v is TextView && v.text.isNotBlank()) out += v
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        island.getChildAt(0)?.let(::walk)
        return out
    }

    // a view keeps its id while others come and go (a like button, the time left): the focus must not slide to another button
    private val a11yIds = WeakHashMap<View, Int>()
    private var nextA11yId = 0
    private fun a11yId(v: View) = a11yIds.getOrPut(v) { nextA11yId++ }
    private fun a11yView(id: Int) = a11yViews().firstOrNull { a11yId(it) == id }

    private fun screenRect(v: View): Rect {
        val at = IntArray(2).also(v::getLocationOnScreen)
        return Rect(at[0], at[1], at[0] + v.width, at[1] + v.height)
    }

    private fun a11yEvent(id: Int, type: Int) {
        val v = a11yView(id) ?: return
        if (!getSystemService(AccessibilityManager::class.java).isEnabled) return // sending would throw
        touchView.parent?.requestSendAccessibilityEvent(touchView, AccessibilityEvent(type).apply {
            setSource(touchView, id)
            packageName = this@IslandService.packageName
            className = v.accessibilityClassName
            contentDescription = v.contentDescription
            if (v is TextView) text.add(v.text)
        })
    }

    private val a11y = object : AccessibilityNodeProvider() {
        override fun createAccessibilityNodeInfo(id: Int): AccessibilityNodeInfo? {
            val views = a11yViews()
            if (id == AccessibilityNodeProvider.HOST_VIEW_ID) return AccessibilityNodeInfo(touchView).apply {
                touchView.onInitializeAccessibilityNodeInfo(this)
                views.forEach { addChild(touchView, a11yId(it)) }
            }
            val v = views.firstOrNull { a11yId(it) == id } ?: return null
            return AccessibilityNodeInfo(touchView, id).apply {
                setParent(touchView)
                packageName = this@IslandService.packageName
                className = v.accessibilityClassName
                contentDescription = v.contentDescription
                if (v is TextView) text = v.text
                isEnabled = v.isEnabled
                isVisibleToUser = true
                setBoundsInScreen(screenRect(v))
                if (v.isClickable) {
                    isClickable = true
                    val copies = v === island.getChildAt(0) && shown is Otp
                    addAction(if (copies) AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "Copy") else AccessibilityAction.ACTION_CLICK)
                }
                if (v is SeekBar) { // the song position: its range and steps, as the real SeekBar offers them
                    val own = v.createAccessibilityNodeInfo()
                    rangeInfo = own.rangeInfo
                    own.actionList.filter { it.id in SEEK_ACTIONS }.forEach(::addAction)
                }
                if (v === island.getChildAt(0)) { // the pill: its long-press and swipe-up gestures, when they do something
                    val l = shown
                    if (l?.pkg != null) { isLongClickable = true; addAction(AccessibilityAction.ACTION_LONG_CLICK) }
                    if (island.idleTouch && !toolsOpen) {
                        isLongClickable = true
                        addAction(AccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, "Recent activity"))
                        if (Prefs.on(prefs, "tools")) addAction(AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "Open quick tools"))
                    }
                    if (expanded || toolsOpen || l is Flash || l is Otp || l is Clip || l is Call && l.ringing && l.key != minimised) addAction(AccessibilityAction.ACTION_DISMISS)
                    if (second != null) addAction(AccessibilityAction(R.id.a11y_cycle, "Show the next activity")) // its sideways swipe
                }
                isAccessibilityFocused = id == a11yFocus
                addAction(if (id == a11yFocus) AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS else AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS)
            }
        }

        override fun performAction(id: Int, action: Int, args: Bundle?): Boolean {
            if (id == AccessibilityNodeProvider.HOST_VIEW_ID) return touchView.performAccessibilityAction(action, args)
            val v = a11yView(id) ?: return false
            when (action) {
                AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> if (a11yFocus != id) {
                    a11yEvent(a11yFocus, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                    a11yFocus = id
                    a11yEvent(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
                }
                AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> if (a11yFocus == id) {
                    a11yFocus = -1
                    a11yEvent(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                }
                AccessibilityNodeInfo.ACTION_CLICK ->
                    if (v === island.getChildAt(0) && island.idleTouch && !toolsOpen) openTools() else return v.performClick() // the pill's click is tap()
                AccessibilityNodeInfo.ACTION_LONG_CLICK -> if (v === island.getChildAt(0)) longPress() else return false
                AccessibilityNodeInfo.ACTION_DISMISS -> if (v === island.getChildAt(0)) swipeUp() else return false
                R.id.a11y_cycle -> {
                    if (v !== island.getChildAt(0) || second == null) return false
                    val focused = a11yFocus == id
                    Island.cycle(1); render()
                    // still the pill: focus it again (a new card drops the focus), which also reads out what it shows now
                    if (focused) { a11yFocus = id; a11yEvent(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED) }
                }
                in SEEK_ACTIONS -> return v is SeekBar && v.performAccessibilityAction(action, args) // its listener seeks
                else -> return false
            }
            return true
        }
    }

    // ---- IslandView.Host ----

    override fun touch(w: Int, h: Int, on: Boolean) {
        val flags = BASE_FLAGS or WLP.FLAG_WATCH_OUTSIDE_TOUCH or (if (on) 0 else WLP.FLAG_NOT_TOUCHABLE)
        val ww = max(w, 1)
        val hh = max(h, 1)
        val x = cameraX - ww / 2
        if (touchLp.width == ww && touchLp.height == hh && touchLp.flags == flags && touchLp.x == x) return
        touchLp.width = ww; touchLp.height = hh; touchLp.flags = flags; touchLp.x = x
        if (added) wm.updateViewLayout(touchView, touchLp)
    }

    override fun bubble(left: Int, size: Int, label: String?) {
        val s = if (label != null) max(size, 1) else 1
        val flags = BASE_FLAGS or (if (label != null) 0 else WLP.FLAG_NOT_TOUCHABLE)
        val x = cameraX + left
        if (bubbleView.contentDescription != label) bubbleView.contentDescription = label
        if (bubbleLp.width == s && bubbleLp.height == s && bubbleLp.flags == flags && bubbleLp.x == x) return
        bubbleLp.width = s; bubbleLp.height = s; bubbleLp.flags = flags; bubbleLp.x = x
        if (added) wm.updateViewLayout(bubbleView, bubbleLp)
    }

    override fun cycle(step: Int) = Island.cycle(step) // released() renders it

    /** Swaps the bubble's item into the pill, opened if it has a card. Never acts on it: a flashlight stays on. */
    private fun tapBubble() {
        val l = second ?: return // gone, or behind something else, since the finger went down
        if (island.held) return // another finger owns the pill
        stopPeek()
        Island.promote(l)
        shown = l // as if it had been in the pill all along: render() closes the card of anything new
        expanded = hasCard(l)
        if (!expanded) island.buzz(HapticFeedbackConstants.CLOCK_TICK) // a swap; a card opening has its own
        render()
        // as after a touch on the pill; with TalkBack a card stays until it is closed
        handler.removeCallbacks(collapse)
        if (expanded && !getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled) handler.postDelayed(collapse, 8000)
    }

    private var pressedId: String? = null // what was in the bubble when the finger went down on it

    /** The bubble's quick action: pause or resume, or turn the flashlight off. Nothing opens and nothing swaps. */
    private fun holdBubble(): Boolean {
        val l = second ?: return false
        if (quickLabel(l) == null) return false
        // something else slid in under the finger: do nothing to it
        if (island.held || bubbleView.isPressed && idOf(l) != pressedId) return true
        Island.keepBeside(l)
        island.buzz(HapticFeedbackConstants.CONTEXT_CLICK)
        when (l) {
            is Media -> media { if (l.playing) it.pause() else it.play() }
            is Timer -> open(l.toggle) // behind the keyguard it unlocks first, as a tap does
            is Ongoing -> torchOff(quiet = true)
            else -> {}
        }
        return true
    }

    /** Which items a tap on the bubble opens, rather than only bringing them to the pill. */
    private fun hasCard(l: Live) = l is Media || l is Call || l is Ongoing && l.card != null

    override fun canvas(h: Int) {
        val hh = max(h, 1)
        if (lp.height == hh) return
        lp.height = hh
        if (added) wm.updateViewLayout(island, lp)
    }

    // ---- song announcement: a new song, in any player, opens the music card for 3 s, then it shrinks back ----

    private val news = SongNews()
    private var peeking = false
    // held: the finger took over from the announcement, released() ends it
    private val endPeek = Runnable {
        if (peeking && !island.held) { peeking = false; expanded = false; render() }
    }

    /** [quiet]: hidden or behind the keyguard, where an announcement would only be noise. */
    private fun maybePeek(live: Live?, now: Long, quiet: Boolean) {
        val m = Island.media
        val started = news.next(m?.pkg, m?.title.orEmpty(), m?.artist.orEmpty(), m?.playing == true, now)
        if (started && !quiet && live is Media && !expanded && prefs.getBoolean("peek", true)) {
            peeking = true
            expanded = true
            handler.removeCallbacks(endPeek)
            handler.postDelayed(endPeek, 3000)
        }
    }

    /** Any touch on the island takes over from the automatic announcement. */
    private fun stopPeek() {
        peeking = false
        handler.removeCallbacks(endPeek)
    }

    /** End of a drag: always re-render, since renders were held while the finger owned the island. */
    override fun expand(open: Boolean) {
        stopPeek()
        if (shown is Media) expanded = open
        render()
    }

    override fun tap() {
        stopPeek()
        when (val l = shown) {
            is Media -> if (!expanded) { expanded = true; render() } else open(l.open)
            is Otp -> {
                if (l.real) { clips.own(); copyCode(this, l.code); Recent.add(Kind.CODE, l.app) } // the app, never the code
                island.buzz(HapticFeedbackConstants.CONFIRM)
                if (Island.otp === l) Island.otp = null // not a newer one that came in under the finger
            }
            is Clip -> clip(share = true)
            is Flash -> {
                if (l.autoCancel) l.id?.let { Island.cancel?.invoke(it) }
                open(l.open); Island.dismissFlash(l)
            }
            // the call screen shows over the keyguard, ringing or answered (as the lock screen's own call chip opens
            // it): no PIN prompt; it can't reveal anything else, an activity that isn't show-when-locked opens behind
            is Call -> when {
                l.ringing && l.key == minimised -> { minimised = null; render() }
                // in progress: the pill opens its card first, and the card opens the call screen
                !l.ringing && !expanded && !keyguardLocked() -> { expanded = true; render() }
                else -> {
                    if (l.open?.isActivity == true) send(l.open) else open(l.open)
                    if (expanded) { expanded = false; render() }
                }
            }
            is Ongoing -> if (l.key == "torch") torchOff()
                else if (l.card != null && !expanded && !keyguardLocked()) { expanded = true; render() } else open(l.open)
            null -> {}
            else -> open(l.open)
        }
    }

    override fun longPress() {
        stopPeek()
        if (shown == null) return openRecent() // the idle island
        val pkg = shown?.pkg ?: return
        val launch = packageManager.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return
        if (keyguardLocked()) UnlockActivity.start(this, null, launch) else startActivity(launch)
        if (expanded) { expanded = false; render() }
    }

    private fun openRecent() {
        if (expanded || toolsOpen) return
        val i = Intent(this, RecentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (keyguardLocked()) UnlockActivity.start(this, null, i) else startActivity(i) // names: never over the keyguard
    }

    override fun swipeUp() {
        stopPeek()
        val l = shown
        when {
            expanded || toolsOpen -> { expanded = false; toolsOpen = false; render() }
            l is Call && l.ringing && l.key != minimised -> { minimised = l.key; render() }
            l is Flash -> Island.dismissFlash(l)
            l is Otp -> if (Island.otp === l) Island.otp = null
            l is Clip -> Island.clip = null
        }
    }

    override fun action(f: Flash, a: Notification.Action) {
        stopPeek()
        if (a.remoteInputs.isNullOrEmpty()) send(a.actionIntent)
        else ReplyActivity.start(this, a, f.title)
        Island.dismissFlash(f) // an expired card may already have given way to the next one: leave that one up
    }

    // ---- copied text ----

    private val clips = ClipWatch(handler, { windows }) {
        // with TalkBack it takes longer to get to its buttons
        val ms = if (getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled) 15_000 else 5000
        if (!keyguardLocked()) Island.clip = Clip(System.currentTimeMillis() + ms)
    }

    override fun clip(share: Boolean) {
        val real = Island.clip?.real
        Island.clip = null
        if (real != true) return
        if (share) ClipActivity.share(this)
        else getSystemService(ClipboardManager::class.java).clearPrimaryClip() // needs no focus, unlike reading it
        if (!share) island.buzz(HapticFeedbackConstants.CONFIRM)
    }

    /** End of every touch on the pill: renders were held while the finger was down. */
    override fun released() {
        stopPeek()
        // posted: a button's click is queued behind this UP, and a render now could rebuild the button and cancel it
        handler.post {
            render()
            Island.preview?.invoke() // it waited too
            handler.removeCallbacks(collapse)
            // with TalkBack a card or the strip stays until it is closed
            if ((expanded || toolsOpen) && !getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled) handler.postDelayed(collapse, 8000)
        }
    }

    // ---- the idle island's strip ----

    private val tools by lazy { Tools(this, handler, ::launch) }

    override fun openTools() {
        if (!island.idleTouch || shown != null || !Prefs.on(prefs, "tools")) return
        toolsOpen = true
        render() // held back while the finger is down: released() renders it then
    }

    override fun tool(t: Tool) {
        if (Island.demo == "tools") return // the demo's buttons are only a picture
        island.buzz(HapticFeedbackConstants.CLOCK_TICK)
        when (t) {
            Tool.TORCH -> if (Island.ongoing("torch") != null) torchOff(quiet = true) else tools.torchOn()
            Tool.RINGER -> tools.ringer()
            // no app may switch it since Android 13: its page does
            Tool.BLUETOOTH -> launch(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            Tool.DND -> tools.dnd()
            Tool.RECORDER -> tools.record()
        }
        render() // each change also calls back once it is done
    }

    /** Opens a page from the strip, which closes for it; behind the keyguard it unlocks first. */
    private fun launch(i: Intent) {
        toolsOpen = false
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { if (keyguardLocked()) UnlockActivity.start(this, null, i) else startActivity(i) }
        catch (e: ActivityNotFoundException) { Log.w(TAG, "no page for ${i.action}", e) }
        render()
    }

    override fun media(action: (MediaController.TransportControls) -> Unit) {
        Island.controller?.transportControls?.let(action)
    }

    /**
     * The system's audio output panel for the playing app. MediaRouter2.showSystemOutputSwitcher() is only for an app's
     * own playback, so this is SystemUI's broadcast behind it: its receiver is exported and takes any package (AOSP 12
     * to 17). Where it's missing, the volume panel, which links to the outputs.
     */
    override fun output() {
        stopPeek()
        val c = Island.controller ?: return
        val panel = Intent("com.android.systemui.action.LAUNCH_MEDIA_OUTPUT_DIALOG").setPackage("com.android.systemui")
            .putExtra("package_name", c.packageName)
            .putExtra("user_handle", Process.myUserHandle())
            .putExtra("key_media_session_token", c.sessionToken) // which of the app's sessions; read since Android 15
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        // open(): behind the keyguard it unlocks first, like everything that opens a window
        open(if (packageManager.queryBroadcastReceivers(panel, 0).isNotEmpty()) PendingIntent.getBroadcast(this, 0, panel, flags)
            else PendingIntent.getActivity(this, 0, Intent(Settings.Panel.ACTION_VOLUME), flags))
    }

    override fun send(pi: PendingIntent?) {
        pi ?: return
        Recent.sent(Island.call, Island.call?.actions?.firstOrNull { it.actionIntent == pi }?.title?.toString())
        val opts = ActivityOptions.makeBasic()
        if (Build.VERSION.SDK_INT >= 36) {
            opts.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS)
        } else if (Build.VERSION.SDK_INT >= 34) {
            @Suppress("DEPRECATION")
            opts.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
        }
        try {
            pi.send(this, 0, null, null, null, null, opts.toBundle())
        } catch (e: PendingIntent.CanceledException) {
            Log.w(TAG, "pending intent no longer valid", e)
        }
    }

    private fun open(pi: PendingIntent?) {
        // locked: unlock first (a PIN, or just dismissing a swipe keyguard); an activity would open unseen behind the
        // keyguard, and a broadcast/service would act without unlocking at all
        when {
            pi == null -> {}
            keyguardLocked() -> UnlockActivity.start(this, pi, null)
            pi.isActivity || !getSystemService(KeyguardManager::class.java).isDeviceLocked -> send(pi)
        }
        if (expanded) { expanded = false; render() }
    }

    // any keyguard, secure or not: requestDismissKeyguard (UnlockActivity) dismisses a swipe one without a prompt
    private fun keyguardLocked() = getSystemService(KeyguardManager::class.java).isKeyguardLocked

    // ---- flashlight live activity: shown while the torch is on; tapping it turns the torch off ----

    private var torchId: String? = null
    private val torch = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (enabled) {
                torchId = cameraId
                Island.putOngoing(Ongoing("torch", "torch", "Flashlight", "", tinted(R.drawable.ic_flashlight, YELLOW),
                    YELLOW, null, 2, null, null))
            } else if (cameraId == torchId) {
                Island.removeOngoing("torch")
            }
        }

        // a camera app opening turns the torch off but reports "unavailable", not "changed"
        override fun onTorchModeUnavailable(cameraId: String) {
            if (cameraId == torchId) Island.removeOngoing("torch")
        }
    }

    private fun torchOff(quiet: Boolean = false) {
        val id = torchId ?: return
        try {
            getSystemService(CameraManager::class.java).setTorchMode(id, false)
            if (!quiet) island.buzz(HapticFeedbackConstants.CONFIRM)
        } catch (e: Exception) { // CameraAccessException / IllegalArgumentException: camera busy or gone
            Log.w(TAG, "could not turn the torch off", e)
        }
    }

    // ---- hotspot, microphone and camera ----

    private val signals by lazy { LiveSignals(this, handler) { Island.onChange?.invoke() } }

    // ---- system popups ----

    private val charging by lazy { Charging(this, handler) }

    private val events = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_POWER_CONNECTED -> charging.plugged()
                Intent.ACTION_BATTERY_CHANGED -> {
                    val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                    val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                    // re-armed only well clear of 20 %, so a level flapping between 20 and 21 alerts once
                    if (plugged || level >= 25) lowArmed = true
                    // any drop to or within 20 % (unplugged at 20 and falling to 19 too); battery is -1 until the first
                    // reading, so starting up already low doesn't alert
                    else if (lowArmed && level in 0..20 && level < battery) {
                        lowArmed = false
                        flash("battery", R.drawable.ic_battery_alert, "Low Battery", "$level%", RED, level)
                    }
                    battery = level
                    charging.reading(level, plugged, prefs.getInt("limit", 0))
                }
                AudioManager.RINGER_MODE_CHANGED_ACTION -> if (toolsOpen) render() else if (!isInitialStickyBroadcast) { // the strip shows it itself
                    when (i.getIntExtra(AudioManager.EXTRA_RINGER_MODE, -1)) {
                        AudioManager.RINGER_MODE_SILENT -> flash("silent", R.drawable.ic_bell_off, "Silent", "On", RED)
                        AudioManager.RINGER_MODE_VIBRATE -> flash("silent", R.drawable.ic_vibrate, "Vibrate", "On", ORANGE)
                        AudioManager.RINGER_MODE_NORMAL -> flash("silent", R.drawable.ic_bell, "Ring", "On", WHITE)
                    }
                }
                // closed lock grows out of the camera, springs open at ~0.45 s, then the pill shrinks back (~1.8 s in all);
                // ahead of the messages that waited behind the keyguard, or it would play long after the unlock
                Intent.ACTION_USER_PRESENT -> Island.post(Flash("unlock", "", "", icon = UnlockDrawable(WHITE),
                    until = System.currentTimeMillis() + 1800), first = true)
                // message cards still up or queued at screen-off would otherwise reappear over the lock screen on wake
                Intent.ACTION_SCREEN_OFF -> {
                    Island.clearFlashes("notif")
                    // a code that comes in later, behind the keyguard, still waits for the unlock
                    Island.otp = null; Island.clip = null
                    expanded = false; toolsOpen = false; stopPeek(); render()
                }
                // nothing else re-renders on lock: hand pop-ups back to the system while the keyguard is up
                Intent.ACTION_SCREEN_ON -> render()
                NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED -> { readDnd(); render() }
            }
        }
    }

    private fun flash(key: String, icon: Int, title: String, text: String, accent: Int, level: Int? = null, ms: Long = 3000) {
        Island.post(Flash(key, title, text, icon = tinted(icon, accent), accent = accent, level = level,
            until = System.currentTimeMillis() + ms))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
}
