package com.tabisland

import android.animation.TimeAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.session.MediaController
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.Chronometer
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Space
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

// secondary copy: translucent white, so on a tinted card it takes the card's hue instead of sitting on it as grey
private const val MUTED = 0xB3FFFFFF.toInt()
private const val TRACK = 0x33FFFFFF
private const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
private const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
private const val DIM_AFTER = 12_000L
/** Black over content that has been still for a while; [amount] 0..1. */
internal fun dimColor(amount: Float) = Color.argb((amount.coerceIn(0f, 1f) * 115).toInt(), 0, 0, 0)
private const val EDGE_ALPHA = 90 // of 255: the music hairline is a hint of the cover's colour, not a frame

// Pixel's system face; Typeface.create falls back to Roboto where it doesn't exist.
private val BASE: Typeface = Typeface.create("google-sans", Typeface.NORMAL)
private fun font(weight: Int) = Typeface.create(BASE, weight, false)

fun Context.tinted(res: Int, color: Int): Drawable = getDrawable(res)!!.mutate().apply { setTint(color) }

/**
 * The island. Size is driven by two springs (bouncy when growing out of the camera, critically damped when
 * shrinking back), content materializes with scale + blur, and the window is sized by the service via [Host.window].
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class IslandView(ctx: Context, private val host: Host) : FrameLayout(ctx) {

    interface Host {
        /** Where taps should be caught: a [w]×[h] pill centred on the camera, or nothing when [on] is false. */
        fun touch(w: Int, h: Int, on: Boolean)
        /** How tall the drawing window must be. Only the height changes, so nothing ever shifts sideways. */
        fun canvas(h: Int)
        /** A drag on the music island was released past the halfway point: open or close the card. */
        fun expand(open: Boolean)
        fun tap()
        fun longPress()
        fun swipeUp()
        fun media(action: (MediaController.TransportControls) -> Unit)
        /** The music card's speaker button: choose where the sound plays. */
        fun output() {}
        fun send(pi: PendingIntent?)
        /** A button on message card [f] was tapped. */
        fun action(f: Flash, a: Notification.Action)
        /** The copy chip's buttons: share what was copied, or clear it. */
        fun clip(share: Boolean) {}
        /** The finger lifted off the pill, after any tap/longPress/swipeUp it made: renders were held until now. */
        fun released()
        /**
         * Where the bubble catches taps: a [size]×[size] square whose left edge is [left] px right of the camera's centre.
         * [label] is what TalkBack says for it; null when there is no bubble.
         */
        fun bubble(left: Int, size: Int, label: String?) {}
        /** A sideways swipe on the pill: show the next (1) or the previous (-1) activity in it. */
        fun cycle(step: Int) {}
        /** A swipe down or a double tap on the idle pill. */
        fun openTools() {}
        /** A button of the idle strip was tapped. */
        fun tool(t: Tool) {}
    }

    /** The idle pill may be touched, to open the strip. Set before show(). */
    var idleTouch = false
    /** What the strip shows; it is open when show() gets nothing live and "expanded". */
    var tools = ToolsState.DEMO

    var haptics = true
    /** No card is open: all there is to read is in the pill's own description. */
    val isCompact get() = content == null || content === compact
    /** A finger is down on the pill (or a button in it): the service holds renders so nothing changes under it. */
    var held = false
        private set
    private var pillH = dp(34)
    private var gapW = dp(34)
    private var idleW = dp(34)
    private var maxW = dp(360)
    private var room = 0 // from the camera's centre to the right edge the cards keep to: pill and bubble share it

    private val bg = GradientDrawable().apply { setColor(Color.BLACK) }
    // no drop shadow: its margin would make a touchable dead zone around cards where taps can't reach the app below
    private val pill: FrameLayout = object : FrameLayout(ctx) {
        override fun dispatchTouchEvent(e: MotionEvent): Boolean {
            // the rest of a touch letGo() already ended: its late UP must not release a second time
            if (!held && e.actionMasked != MotionEvent.ACTION_DOWN) return false
            track(e)
            val end = e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL
            if (end) held = false // the gesture's own tap or drag release must render normally
            return super.dispatchTouchEvent(e).also {
                if (end) {
                    velocity?.recycle(); velocity = null; downEvent?.recycle(); downEvent = null
                    host.released()
                }
            }
        }
        // steal vertical drags from the card's buttons/seek bar so the whole card can be dragged closed, and an
        // upward flick that starts on a message or call card's buttons so it can still be swiped away
        override fun onInterceptTouchEvent(e: MotionEvent) = e.actionMasked == MotionEvent.ACTION_MOVE && (beginDrag(e) || stealFlick(e))
        // drawn, not a stroke on the background: that would build a colour list on every frame of the fade
        override fun onDrawForeground(c: Canvas) {
            super.onDrawForeground(c)
            val a = edge.s.value.coerceIn(0f, 1f)
            if (a > 0f) {
                edgePaint.color = accent
                edgePaint.alpha = (a * EDGE_ALPHA).toInt()
                val i = edgePaint.strokeWidth / 2
                c.drawRoundRect(i, i, width - i, height - i, bg.cornerRadius - i, bg.cornerRadius - i, edgePaint)
            }
            // over the content, not an alpha on the island: the pill stays as black as the camera in it
            if (dim.s.value > 0f) c.drawColor(dimColor(dim.s.value))
        }
    }.apply { background = bg; clipToOutline = true }

    // ---- compact: [icon text] [camera gap] [text ring | waveform | chronometer] ----
    private val leftIcon = roundImage(dp(8))
    private val leftText = label(14f, 400)
    private val rightText = label(14f, 600).apply { fontFeatureSettings = "tnum"; gravity = Gravity.END }
    private val ring = Ring(ctx)
    private val wave = Waveform(ctx)
    private val chrono = Chronometer(ctx).apply { textSize = 14f; typeface = font(600); fontFeatureSettings = "tnum"; maxLines = 1 }
    private var chronoLen = 0
    private val clipButtons = LinearLayout(ctx).apply {
        addView(iconButton(R.drawable.ic_clip_share, "Share what you copied", 8) { host.clip(share = true) }, LinearLayout.LayoutParams(dp(40), MATCH))
        addView(iconButton(R.drawable.ic_clip_clear, "Clear the clipboard", 8) { host.clip(share = false) }, LinearLayout.LayoutParams(dp(40), MATCH))
    }
    private var last: (() -> Unit)? = null // the last show(), re-run when the chronometer outgrows its measured width
    private var quiet = false // that re-run: the pill grows by a digit, which is no event to buzz for
    private val gap = Space(ctx)
    private val compactLeft = LinearLayout(ctx).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(leftIcon, lp(22, 22).apply { marginEnd = dp(8) })
        addView(leftText, LinearLayout.LayoutParams(0, WRAP, 1f)) // takes what's left after the icon and ellipsizes
    }
    private val compactRight = LinearLayout(ctx).apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
        // the text takes what's left and ellipsizes, so a long one can't push the ring out of the pill
        addView(rightText, LinearLayout.LayoutParams(0, WRAP, 1f))
        addView(ring, lp(18, 18).apply { marginStart = dp(8) })
        addView(wave, lp(20, 14))
        addView(chrono)
        addView(clipButtons, LinearLayout.LayoutParams(WRAP, MATCH))
    }
    private val compact = LinearLayout(ctx).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(compactLeft, LinearLayout.LayoutParams(0, MATCH, 1f))
        addView(gap, LinearLayout.LayoutParams(gapW, 0))
        addView(compactRight, LinearLayout.LayoutParams(0, MATCH, 1f))
    }

    // ---- expanded media card: [art title/artist waveform], [time ━━━ time], [app like ⏮ ⏯ ⏭ output] ----
    private var media: Media? = null
    private var unlockSrc: Drawable? = null // the Flash's padlock, and this view's own copy of it
    private var unlockOwn: UnlockDrawable? = null
    private var seeking = false
    private var seekTo: Long? = null
    private var seekAt = 0L
    private var seekSong: Pair<String?, String>? = null // the song seekTo was for: the next one mustn't jump to it
    private var seekAccent = 0
    private val glow = glowView()
    private val scrim = scrimView()
    private val art = roundImage(dp(12))
    private val title = label(17f, 600)
    private val artist = label(15f, 400).apply { setTextColor(MUTED) }
    private val appBadge = roundImage(dp(12)) // circle, like Pixel's launcher icons
    private val cardWave = Waveform(ctx) // same corner as the pill's waveform, so the drag between them stays put
    private val seek = SeekBar(ctx).apply {
        thumb = null
        splitTrack = false
        setPadding(0, 0, 0, 0)
        contentDescription = "Seek"
    }
    private val elapsed = label(12f, 400).apply { setTextColor(MUTED); fontFeatureSettings = "tnum" }
    private val remaining = label(12f, 400).apply { setTextColor(MUTED); fontFeatureSettings = "tnum" }
    private val play = iconButton(R.drawable.ic_play, "Play", 9) {
        val playing = media?.playing == true
        host.media { if (playing) it.pause() else it.play() }
    }
    private val controls = LinearLayout(ctx).apply {
        addView(iconButton(R.drawable.ic_prev, "Previous", 10) { host.media { it.skipToPrevious() } }, lp(64, 48))
        addView(play, lp(64, 48))
        addView(iconButton(R.drawable.ic_next, "Next", 10) { host.media { it.skipToNext() } }, lp(64, 48))
    }
    private val like = iconButton(R.drawable.ic_media_like, "Like", 13) {
        media?.like?.let { l -> if (l.custom != null) host.media { it.sendCustomAction(l.custom, l.custom.extras) } else host.send(l.intent) }
    }
    private val mediaBody = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(art, lp(52, 52))
            addView(column(title, artist), LinearLayout.LayoutParams(0, WRAP, 1f))
            // level with the title, top right, where the pill's waveform was
            addView(cardWave, lp(20, 14).apply { gravity = Gravity.TOP; topMargin = dp(10) })
        })
        addView(LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(elapsed)
            // a "scrolling container" to AbsSeekBar: it waits for horizontal slop instead of claiming the touch on
            // down, so a vertical drag that starts on the bar can still close the card
            addView(object : FrameLayout(ctx) { override fun shouldDelayChildPressedState() = true }.apply {
                addView(seek, LayoutParams(MATCH, MATCH))
            }, LinearLayout.LayoutParams(0, dp(22), 1f).apply { marginStart = dp(10); marginEnd = dp(10) })
            addView(remaining)
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
        // the controls stay centred whatever is beside them. The like button comes and goes, so it is the last child:
        // TalkBack's focus is a position in the card, and mustn't slide to another button
        addView(FrameLayout(ctx).apply {
            addView(appBadge, LayoutParams(dp(24), dp(24), Gravity.START or Gravity.CENTER_VERTICAL))
            addView(controls, LayoutParams(WRAP, WRAP, Gravity.CENTER))
            // a 48dp target with its glyph flush to the card's margin, as the app badge is on the other side
            addView(iconButton(R.drawable.ic_media_output, "Audio output", 13) { host.output() }.apply { setPaddingRelative(dp(26), dp(13), 0, dp(13)) },
                LayoutParams(dp(48), dp(48), Gravity.END))
            addView(like, LayoutParams(dp(48), dp(48), Gravity.START))
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })
    }
    private val mediaCard = FrameLayout(ctx).apply {
        addView(glow, LayoutParams(MATCH, MATCH))
        addView(scrim, LayoutParams(MATCH, MATCH))
        addView(mediaBody, LayoutParams(MATCH, MATCH))
    }

    // ---- incoming call card ----
    private val callIcon = roundImage(dp(24))
    private val callCaption = label(14f, 400).apply { setTextColor(MUTED) } // iOS: a quiet line above the name
    private val callName = label(21f, 600)
    private val callButtons = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
    private var callSig: List<Pair<String, PendingIntent?>>? = null
    private val callGlow = glowView() // the caller's photo, blurred, like album art behind the music card
    private val ripple = Ripple(ctx).apply { inner = dp(24).toFloat() }
    private val callRow = LinearLayout(ctx).apply {
        gravity = Gravity.CENTER_VERTICAL
        clipToPadding = false // the ripple spills into the padding
        // rings ripple out of the photo while it rings; negative margins keep the photo where it was
        addView(FrameLayout(ctx).apply {
            addView(ripple, LayoutParams(MATCH, MATCH))
            addView(callIcon, LayoutParams(dp(48), dp(48), Gravity.CENTER))
        // negative margins on all sides: the rings overflow without making the row (and fit()) taller
        }, lp(72, 72).apply { marginStart = -dp(12); marginEnd = -dp(12); topMargin = -dp(10); bottomMargin = -dp(10) })
        addView(column(callCaption, callName), LinearLayout.LayoutParams(0, WRAP, 1f))
        addView(callButtons)
    }
    private val callCard = FrameLayout(ctx).apply {
        if (Build.VERSION.SDK_INT >= 35) contentSensitivity = View.CONTENT_SENSITIVITY_SENSITIVE // caller name and photo
        addView(callGlow, LayoutParams(MATCH, MATCH))
        addView(scrimView(), LayoutParams(MATCH, MATCH))
        addView(callRow, LayoutParams(MATCH, MATCH))
    }

    // ---- call in progress: [photo | name / timer waveform | mute speaker hang up] ----
    private val inCallIcon = roundImage(dp(24))
    private val inCallName = label(17f, 600)
    private val inCallState = label(15f, 400).apply { setTextColor(MUTED) } // "Calling…", until the timer runs
    private val inCallTime = Chronometer(ctx).apply { textSize = 15f; typeface = font(600); fontFeatureSettings = "tnum"; setTextColor(GREEN); maxLines = 1 }
    private val inCallWave = Waveform(ctx).apply { color = GREEN } // decoration, like the music one: call audio can't be read
    private val inCallButtons = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
    private var inCallSig: List<Any?>? = null
    private val inCallCard = LinearLayout(ctx).apply {
        gravity = Gravity.CENTER_VERTICAL
        if (Build.VERSION.SDK_INT >= 35) contentSensitivity = View.CONTENT_SENSITIVITY_SENSITIVE // caller name and photo
        addView(inCallIcon, lp(48, 48))
        addView(column(inCallName, LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(inCallState)
            addView(inCallTime)
            addView(inCallWave, lp(20, 14).apply { marginStart = dp(8) })
        }), LinearLayout.LayoutParams(0, WRAP, 1f))
        addView(inCallButtons)
    }

    // ---- notification card, below the camera: [photo | sender ··· app / message], then the actions ----
    private val notifIcon = roundImage(dp(24)) // circle: contact photos and Pixel's round app icons
    private val notifApp = label(13f, 400).apply { setTextColor(MUTED); maxWidth = dp(120) } // a long app name mustn't squeeze out the sender
    private val notifTitle = label(17f, 600).apply { maxLines = 2 } // a long name wraps instead of being cut
    private val notifText = label(15f, 400).apply { maxLines = 2; setPadding(0, dp(2), 0, 0) }
    private var notifTint = 0
    private var notifFor: Flash? = null
    private val notifActions = LinearLayout(ctx).apply { visibility = GONE }
    private val notifCard = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        // hidden from screen sharing while showing, like the system's own notifications
        if (Build.VERSION.SDK_INT >= 35) contentSensitivity = View.CONTENT_SENSITIVITY_SENSITIVE
        addView(LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(notifIcon, lp(48, 48))
            addView(column(
                LinearLayout(ctx).apply {
                    addView(notifTitle, LinearLayout.LayoutParams(0, WRAP, 1f))
                    addView(notifApp, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(8) })
                },
                notifText,
            ), LinearLayout.LayoutParams(0, WRAP, 1f))
        })
        addView(notifActions, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
    }

    // ---- live score or trip: all its notification says, [icon | title ··· app / text], then the facts read out of it ----
    private val detailIcon = roundImage(dp(24))
    private val detailApp = label(13f, 400).apply { setTextColor(MUTED); maxWidth = dp(120) }
    private val detailTitle = label(17f, 600).apply { maxLines = 2 }
    private val detailText = label(15f, 400).apply { maxLines = 6; setPadding(0, dp(2), 0, 0) }
    private val detailFacts = label(15f, 600).apply { maxLines = 2; fontFeatureSettings = "tnum" }
    private val detailCard = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        if (Build.VERSION.SDK_INT >= 35) contentSensitivity = View.CONTENT_SENSITIVITY_SENSITIVE // a ride's plate and PIN
        addView(LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(detailIcon, lp(48, 48))
            addView(column(
                LinearLayout(ctx).apply {
                    addView(detailTitle, LinearLayout.LayoutParams(0, WRAP, 1f))
                    addView(detailApp, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(8) })
                },
                detailText,
            ), LinearLayout.LayoutParams(0, WRAP, 1f))
        })
        addView(detailFacts, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
    }

    // ---- the idle island's strip: [flashlight ringer bluetooth dnd recorder] ----
    private val toolsCard = ToolsCard(ctx) { t -> iconButton(R.drawable.ic_flashlight, "", 12) { host.tool(t) } }

    // ---- the second activity, in its own circle right of the pill ----
    private val bubbleRing = Ring(ctx, thin = true)
    private val bubbleWords = Chronometer(ctx).apply { typeface = font(600); fontFeatureSettings = "tnum"; letterSpacing = -0.02f; maxLines = 1; includeFontPadding = false }
    private val bubble = Bubble(ctx, bubbleRing, bubbleWords) { durationScale }
    private var second: Live? = null // the item waiting behind the pill's, bubble or not: there is something to swipe to

    // ---- motion state ----
    private var content: View? = null
    private var shown: Live? = null // what the island shows; the service's longPress() opens its pkg
    private val pw = Spring(0f)
    private val ph = Spring(0f)
    private var bouncy = true
    private var sizing = false // pw/ph are under way (or about to be, at startAt)
    private var startAt = 0L // uptime before which the size holds still, so content can clear first
    private var touch = false
    private var cameraDx = 0 // camera centre relative to the screen centre
    private val active = ArrayList<Mover>() // the springs under way besides the size; all share the clock
    private val layers = HashMap<View, Layer>()
    private val blurs = arrayOfNulls<RenderEffect>(17) // one per pixel of radius, so a frame makes no new ones
    private val press: Mover = Mover(0f) { pose() } // 1 = pushed in
    private val lean: Mover = Mover(0f) { pose() } // pulled sideways, −1..1 of the give
    private val stretch: Mover = Mover(0f) { pose() } // pulled down or pushed up, −1..1 of Motion.STRETCH
    private val edge: Mover = Mover(0f) { pill.invalidate() } // the hairline in the cover's colour, music only
    private val dim: Mover = Mover(0f) { pill.invalidate() }
    private val bubbleDim: Mover = Mover(0f) { bubble.dim = it }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1).toFloat() }
    private var wasCard = false // the last render showed a card: opening and closing one have their own haptics
    private var ticked = false // the drag being released already ticked at the threshold
    private var buzzedAt = 0L
    private val clock = TimeAnimator().apply { setTimeListener { _, _, dt -> frame(dt) } }
    private var canvasH = 0

    private val ticker = object : Runnable {
        override fun run() {
            val m = media ?: return
            if (content !== mediaCard || !isAttachedToWindow) return
            showPosition(m)
            postDelayed(this, 500)
        }
    }

    private fun showPosition(m: Media) {
        val now = SystemClock.elapsedRealtime()
        var pos = m.positionNow(now)
        seekTo?.let { t ->
            val goal = t + if (m.playing) ((now - seekAt) * m.speed).toLong() else 0L
            // until the player reports the jump, its stale position would snap the bar back
            if ((m.pkg to m.title) == seekSong && abs(pos - goal) > 1500 && now - seekAt < 2000) pos = goal else seekTo = null
        }
        if (seeking) pos = seek.progress.toLong()
        pos = if (m.duration > 0) pos.coerceIn(0L, m.duration) else max(pos, 0L) // a live stream still counts up
        seek.progress = pos.toInt()
        elapsed.text = clockText(pos)
        remaining.text = if (m.duration > 0) "-" + clockText(m.duration - pos) else ""
    }

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean { host.tap(); return true }
        override fun onLongPress(e: MotionEvent) {
            // a long press opens the item's app, or on the idle pill the log: no buzz for one with nothing to open
            // (charging, battery, unlock)
            if (haptics && (idle || shown?.pkg != null)) pill.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            host.longPress()
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (vy < -dp(400)) host.swipeUp()
            return true
        }
    }).apply { setOnDoubleTapListener(null) } // otherwise a quick second tap is eaten as a double tap

    // only while the pill is idle, where a single tap does nothing: see the touch listener
    private val doubleTap = object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean { host.openTools(); return true }
    }
    private val idle get() = shown == null && idleTouch && content == null

    init {
        addView(pill, LayoutParams(0, 0, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        addView(bubble, LayoutParams(0, 0, Gravity.TOP or Gravity.LEFT))
        // it hangs on the pill's live right edge, so it follows every spring frame and drag
        pill.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> hangBubble() }
        for (v in listOf(compact, mediaCard, callCard, inCallCard, notifCard, detailCard, toolsCard)) {
            v.visibility = GONE
            pill.addView(v, LayoutParams(0, 0, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        }
        pill.setOnTouchListener { _, e ->
            // feedback on touch-down, released on up/cancel
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> press.to(1f, Motion.PRESS)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { press.to(0f, Motion.PRESS); releasePull() }
            }
            if (e.actionMasked == MotionEvent.ACTION_DOWN) { swiping = false; gestures.setOnDoubleTapListener(if (idle) doubleTap else null) }
            if (e.actionMasked == MotionEvent.ACTION_UP && idle && ry(e) - downY > max(dp(16), abs(rx(e) - downX).toInt())) host.openTools()
            if (drag == null && e.actionMasked == MotionEvent.ACTION_MOVE) {
                if (!swiping && !beginDrag(e)) beginSwipe(e)
                if (drag == null) pull(rx(e) - downX, if (swiping) 0f else ry(e) - downY)
            }
            when {
                drag != null -> { hideBubble(); dragTo(e); true }
                swiping -> { swipeTo(e); true }
                else -> gestures.onTouchEvent(e)
            }
        }
        pill.setOnClickListener { host.tap() } // TalkBack activation; touches go through the gesture detector
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {
                if (!user) return
                elapsed.text = clockText(p.toLong())
                if (!seeking) onStopTrackingTouch(s) // TalkBack's scroll / set-progress: a step with no drag, seek now
            }
            override fun onStartTrackingTouch(s: SeekBar) { seeking = true }
            override fun onStopTrackingTouch(s: SeekBar) {
                seeking = false
                val to = s.progress.toLong()
                seekTo = to; seekAt = SystemClock.elapsedRealtime(); seekSong = media?.let { it.pkg to it.title }
                host.media { it.seekTo(to) }
            }
        })
        chrono.setOnChronometerTickListener {
            // 59:59 -> 1:00:00, or a countdown going negative: the pill must grow to fit. Posted: a show() from inside
            // the tick would restart the chronometer while its own tick is still queuing the next, doubling the ticks.
            if (!held && it.visibility == VISIBLE && it.text.length != chronoLen) {
                chronoLen = it.text.length
                post { quiet = true; try { last?.invoke() } finally { quiet = false } }
            }
        }
    }

    // the screen going off or the window going away sends no UP/CANCEL: end the touch here, or renders stay held forever
    override fun onScreenStateChanged(state: Int) { super.onScreenStateChanged(state); if (state == SCREEN_STATE_OFF) letGo() }
    override fun onWindowVisibilityChanged(v: Int) { super.onWindowVisibilityChanged(v); if (v != VISIBLE) letGo() }
    override fun onDetachedFromWindow() { letGo(); removeCallbacks(doze); super.onDetachedFromWindow() }

    /** Cancels a touch still in progress through the normal path: drag snap-back, seek end, press release, released(). */
    private fun letGo() {
        if (!held) return
        val now = SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, downX, downY, 0)
        pill.dispatchTouchEvent(cancel)
        cancel.recycle()
    }

    /** Sizes measured from the camera cutout by the service. */
    fun geometry(pillH: Int, gapW: Int, idleW: Int, maxW: Int, dx: Int) {
        // a camera near the screen corner leaves little or no room (even ≤ 0): never narrower than the idle pill
        this.pillH = pillH; this.gapW = gapW; this.idleW = idleW; this.maxW = max(maxW, idleW)
        room = maxW / 2 + abs(dx) - dx // the cards' width is symmetric about the camera: add back what that costs on this side
        bubble.layoutParams = bubble.layoutParams.apply { width = pillH; height = pillH }
        cameraDx = dx; pose()
        gap.layoutParams = gap.layoutParams.apply { width = gapW }
        val inset = max((pillH - dp(22)) / 2, dp(6)) // keeps the icon concentric with the pill's round end
        compact.setPadding(inset, 0, inset, 0)
        // concentric with the pill's round end: its radius minus the inset
        (leftIcon.background as GradientDrawable).cornerRadius = max(pillH / 2f - inset, dp(6).toFloat())
        // the art row rides up beside the camera: the art is clear of it, and the title (centred on the art) starts
        // just below the hole; pillH has 5dp of air under the hole
        mediaBody.setPadding(dp(16), max(dp(16), pillH - dp(10)), dp(16), dp(10))
        // call and message rows are text from the top line down, which would run under the camera, so they start
        // below it (taking 4 of those 5dp)
        val below = max(dp(20), pillH - dp(4))
        callRow.setPadding(dp(16), below, dp(16), dp(14))
        notifCard.setPadding(dp(16), below, dp(16), dp(18))
        detailCard.setPadding(dp(16), below, dp(16), dp(18))
        toolsCard.setPadding(dp(14), below + dp(4), dp(14), dp(14))
    }

    /** [second] is the item for the bubble: it shows only beside the compact pill, where there is room for it. */
    fun show(live: Live?, expanded: Boolean, idleOn: Boolean, hidden: Boolean, second: Live? = null) {
        last = { show(live, expanded, idleOn, hidden, second) }
        if (hidden) {
            hideBubble(); bubble.gone(); this.second = null
            rested = null; removeCallbacks(doze)
            // a drag cut short by hiding would otherwise make every later show() return early
            drag = null
            stopMotion()
            velocity?.recycle(); velocity = null
            pill.visibility = GONE
            content = null
            pw.value = 0f; pw.target = 0f; pw.velocity = 0f
            ph.value = 0f; ph.target = 0f; ph.velocity = 0f
            size(0, 0)
            host.touch(0, 0, false)
            canvas(0)
            return
        }
        if (drag != null) return // the finger owns the island; the release re-renders
        pill.visibility = VISIBLE
        val was = shown
        shown = live
        media = live as? Media
        val (v, natural, th) = bind(live, expanded, idleOn)
        this.second = second.takeIf { v === compact }
        val side = this.second?.let {
            val s = (natural - gapW) / 2
            // text ellipsizes in a narrower pill; a running time can't
            splitSide(s, if (chrono.visibility == VISIBLE) s else dp(56), room, gapW, dp(BUBBLE_GAP) + pillH)
        }
        val tw = if (side != null) gapW + 2 * side else natural
        val turned = this.second != null && content === compact && live != null && was != null && idOf(live) != idOf(was)
        if (v != null) sizeContent(v, tw, th)
        val fadingOut = v == null && content != null
        swap(v)
        if (turned) layer(compact).renew() // another activity took over the pill
        val s = this.second
        if (s != null && side != null) {
            bindBubble(s)
            hangBubble()
            bubble.split(true)
            host.bubble(tw / 2 + dp(BUBBLE_GAP), pillH, describeBubble(s))
        } else hideBubble()
        rest(live.takeIf { v === compact }, s.takeIf { side != null }, v)
        pill.contentDescription = if (live == null && idleTouch) "Tab Island" else describe(live)
        touch = live != null || idleTouch
        retarget(tw, th, delayStart = fadingOut)
        // these stop re-drawing themselves while hidden; shown again, they need a first frame to start
        wave.invalidate(); cardWave.invalidate(); ripple.invalidate()
        if (v === mediaCard) { removeCallbacks(ticker); post(ticker) }
    }

    // ---- left alone, what only sits there dims; a touch or any change brightens it at once ----

    private var rested: List<Any?>? = null // what the island showed when the wait began
    private var pillStill = false
    private var bubbleStill = false
    private val doze: Runnable = Runnable { if (held) wake() else { if (pillStill) dim.to(1f, Motion.DIM); if (bubbleStill) bubbleDim.to(1f, Motion.DIM) } }

    private fun rest(main: Live?, side: Live?, content: View?) {
        val now = listOf(content, main?.let(::idOf), still(main), side?.let(::idOf), still(side))
        if (now == rested) return // most renders change nothing to see
        rested = now
        pillStill = still(main) != null; bubbleStill = still(side) != null
        wake()
    }

    private fun wake() {
        dim.set(0f); bubbleDim.set(0f)
        removeCallbacks(doze)
        if (pillStill || bubbleStill) postDelayed(doze, DIM_AFTER)
    }

    private fun bind(l: Live?, expanded: Boolean, idleOn: Boolean): Triple<View?, Int, Int> = when {
        l == null && expanded -> { toolsCard.bind(tools); Triple(toolsCard, min(maxW, toolsCard.naturalWidth()), fit(toolsCard, dp(ToolsCard.SIZE))) }
        l == null -> if (idleOn) Triple(null, idleW, pillH) else Triple(null, 0, 0)
        l is Media && expanded -> { bindMedia(l); Triple(mediaCard, maxW, fit(mediaBody, dp(148))) }
        l is Call && l.ringing && expanded -> { bindCall(l); Triple(callCard, maxW, fit(callRow, dp(52))) }
        l is Call && !l.ringing && expanded -> { bindInCall(l); Triple(inCallCard, maxW, fit(inCallCard, dp(48))) }
        l is Ongoing && l.card != null && expanded -> { bindDetail(l, l.card); Triple(detailCard, maxW, fit(detailCard, dp(68))) }
        l is Flash && l.key == "notif" -> { bindNotif(l); Triple(notifCard, maxW, fit(notifCard, dp(68))) }
        else -> Triple(compact, gapW + 2 * bindCompact(l), pillH)
    }

    /** The design height below the camera band, or taller when a large font size needs it. */
    private fun fit(body: View, h: Int): Int {
        body.measure(MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        return max(body.paddingTop + h, body.measuredHeight)
    }

    /** Fills the compact row and returns one side's width (both sides equal, so the camera stays centred). */
    private fun bindCompact(l: Live): Int {
        var icon: Drawable? = null
        var left = ""
        var right = ""
        var accent = WHITE
        var level: Int? = null
        breathe(l is Ongoing && l.pulse)
        wave.visibility = GONE
        chrono.stop(); chrono.visibility = GONE
        when (l) {
            is Media -> {
                icon = l.art?.let { b -> artIcon?.takeIf { it.bitmap === b } ?: BitmapDrawable(resources, b).also { artIcon = it } }
                wave.visibility = VISIBLE; wave.playing = l.playing; wave.color = tint(l.art)
            }
            is Timer -> { icon = l.icon; if (l.base != null) tick(l.base, l.countDown, ORANGE) else { right = l.label; accent = ORANGE } }
            is Call -> {
                icon = l.icon
                when {
                    l.ringing -> { right = "Incoming"; accent = GREEN }
                    l.since == null -> { right = if (l.screening) "Screening" else "Calling"; accent = GREEN }
                    else -> tick(l.since, false, GREEN)
                }
            }
            is Otp -> { icon = l.icon; left = l.code; right = "Copy"; accent = BLUE }
            is Clip -> { icon = clipIcon; left = "Copied" }
            is Flash -> { icon = l.icon; left = l.title; right = l.text; accent = l.accent; level = l.level }
            is Ongoing -> {
                icon = l.icon; left = l.title; accent = l.accent; level = l.level
                if (l.base != null) tick(l.base, l.countDown, l.accent) else right = l.text
            }
        }
        // the settings preview shows the same Flash: a drawable redraws, and buzzes, for only one view, so each gets its own
        if (icon is UnlockDrawable) { if (icon !== unlockSrc) { unlockSrc = icon; unlockOwn = UnlockDrawable(WHITE) }; icon = unlockOwn }
        clipButtons.visibility = if (l is Clip) VISIBLE else GONE
        // a code is hidden from screen sharing, as the cards are
        if (Build.VERSION.SDK_INT >= 35) compact.contentSensitivity = if (l is Otp) View.CONTENT_SENSITIVITY_SENSITIVE else View.CONTENT_SENSITIVITY_AUTO
        val ringWasShown = ring.visibility == VISIBLE
        // the unlock padlock is the whole show, so it gets a bigger slot and a tick as it opens
        val iconSize = if (icon is UnlockDrawable) 28 else 22
        if (leftIcon.layoutParams.width != dp(iconSize)) leftIcon.layoutParams = lp(iconSize, iconSize).apply { marginEnd = dp(8) }
        if (icon is UnlockDrawable) icon.onOpen = { if (haptics) pill.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
        leftIcon.setImageDrawable(icon)
        leftIcon.visibility = if (icon != null) VISIBLE else GONE
        // the dark placeholder tile is for album art only; glyphs and app icons sit directly on the black
        (leftIcon.background as GradientDrawable).setColor(if (l is Media) 0xFF2C2C2E.toInt() else Color.TRANSPARENT)
        leftText.text = left
        // a plate is known by its last digits: a pill narrowed by the bubble mustn't cut those
        leftText.ellipsize = if (l is Ongoing && l.pref == "transit") TextUtils.TruncateAt.MIDDLE else TextUtils.TruncateAt.END
        leftText.visibility = if (left.isEmpty()) GONE else VISIBLE
        rightText.text = right
        rightText.setTextColor(accent)
        rightText.visibility = if (right.isEmpty()) GONE else VISIBLE
        ring.visibility = if (level != null) VISIBLE else GONE
        if (level != null) ring.set(level, accent, fromEmpty = !ringWasShown)
        val lw = (if (icon != null) dp(iconSize + 8) else 0) + leftText.paint.measureText(left).toInt()
        val rw = when {
            wave.visibility == VISIBLE -> dp(20)
            clipButtons.visibility == VISIBLE -> dp(80)
            chrono.visibility == VISIBLE -> { chronoLen = chrono.text.length; chrono.paint.measureText(chrono.text.toString()).toInt() + dp(4) }
            else -> rightText.paint.measureText(right).toInt() + (if (level != null) dp(26) else 0)
        }
        return (max(lw, rw) + compact.paddingLeft + dp(4)).coerceIn(pillH / 2, max(pillH / 2, (maxW - gapW) / 2))
    }

    private fun tick(base: Long, countDown: Boolean, color: Int) {
        // setBase() writes the text at once (before start(), which waits until shown), so bindCompact() can measure
        // it; direction first, so that text already counts the right way
        chrono.isCountDown = countDown
        chrono.base = base
        chrono.setTextColor(color)
        chrono.visibility = VISIBLE
        chrono.start()
    }

    private var breathing = false
    private val breath = object : Runnable {
        override fun run() {
            // pill hidden or showing something else: stop; the next show() starts it again
            if (!breathing || !leftIcon.isShown || !ValueAnimator.areAnimatorsEnabled()) { leftIcon.alpha = 1f; return }
            leftIcon.alpha = 0.65f + 0.35f * cos(SystemClock.uptimeMillis() % 1600 / 1600f * 2 * PI).toFloat()
            leftIcon.postOnAnimationDelayed(this, 32) // 30 fps is plenty for a slow fade that may run for an hour
        }
    }

    /** The recording dot's slow pulse. Posted: on the first show() the pill isn't visible yet. */
    private fun breathe(on: Boolean) {
        breathing = on
        leftIcon.removeCallbacks(breath)
        if (on) leftIcon.post(breath) else leftIcon.alpha = 1f
    }

    private fun bindMedia(m: Media) {
        val accent = tint(m.art)
        art.setImageBitmap(m.art)
        glow.setImageBitmap(m.art)
        title.text = m.title
        artist.text = m.artist
        appBadge.setImageDrawable(m.pkg?.let { app(it).first })
        like.visibility = if (m.like != null) VISIBLE else GONE
        m.like?.let { l ->
            // the app's own icon shows whether the song is liked already
            if (l.icon != null) like.setImageDrawable(l.icon) else like.setImageResource(R.drawable.ic_media_like)
            like.contentDescription = l.title
        }
        // app badge and like need 72dp beside the controls: a narrow card gives them smaller slots, a very narrow one no badge
        val row = maxW - dp(32)
        val slot = ((row - 2 * dp(72)) / 3).coerceIn(dp(48), dp(64))
        for (i in 0 until controls.childCount) controls.getChildAt(i).run { if (layoutParams.width != slot) layoutParams = layoutParams.apply { width = slot } }
        val tight = m.like != null && (row - 3 * slot) / 2 < dp(72)
        appBadge.visibility = if (tight) GONE else VISIBLE
        (like.layoutParams as LayoutParams).let { p -> (if (tight) 0 else dp(24)).let { if (p.marginStart != it) { p.marginStart = it; like.layoutParams = p } } }
        cardWave.playing = m.playing
        cardWave.color = accent
        play.setImageResource(if (m.playing) R.drawable.ic_pause else R.drawable.ic_play)
        play.contentDescription = if (m.playing) "Pause" else "Play"
        if (accent != seekAccent) { seekAccent = accent; seek.progressDrawable = track(accent) }
        seek.max = m.duration.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        seek.visibility = if (m.duration > 0) VISIBLE else INVISIBLE // live streams have no duration
        showPosition(m) // a drag reveals the card before the ticker runs
    }

    private fun bindCall(c: Call) {
        if (callIcon.drawable !== c.icon) {
            callIcon.setImageDrawable(c.icon)
            callGlow.setImageDrawable(c.icon?.constantState?.newDrawable(resources)) // own copy: a drawable can't sit in two views
        }
        callCaption.text = c.text.ifEmpty { "Incoming call" }
        callName.text = c.name
        // same buttons already on screen: rebuilding would cancel a press in progress
        val sig = c.actions.map { it.title.toString() to it.actionIntent }
        if (sig == callSig && content === callCard) return
        callSig = sig
        callButtons.removeAllViews()
        val pair = c.actions.size == 2 // CallStyle: decline first, answer last
        // green is the last button not labelled decline/hang up (an app's own [Answer, Decline] order too); unmatched
        // (e.g. localized) titles fall back to CallStyle's order, answer last
        val last = c.actions.indexOfLast { !HANG_UP.containsMatchIn(it.title ?: "") }.takeIf { it >= 0 } ?: c.actions.lastIndex
        c.actions.forEachIndexed { i, a ->
            val answer = !HANG_UP.containsMatchIn(a.title ?: "") && (c.actions.size == 1 || i == last)
            val color = if (answer) GREEN else RED
            val b: View = if (pair) {
                // iconButton gives the same press-in feedback as the media controls
                iconButton(if (answer) R.drawable.ic_call else R.drawable.ic_call_end, a.title?.toString() ?: if (answer) "Answer" else "Decline", 13) { host.send(a.actionIntent) }.apply {
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
                    if (answer) rock(this)
                }
            } else {
                label(14f, 600).apply {
                    text = a.title
                    gravity = Gravity.CENTER
                    setPadding(dp(16), 0, dp(16), 0)
                    background = GradientDrawable().apply { cornerRadius = dp(22).toFloat(); setColor(color) }
                    setOnClickListener { host.send(a.actionIntent) }
                }
            }
            // 44dp: design.md's minimum touch target
            callButtons.addView(b, if (pair) lp(44, 44).apply { marginStart = dp(12) }
                else LinearLayout.LayoutParams(WRAP, dp(44)).apply { marginStart = dp(8) })
        }
        // many text buttons would squeeze the name to nothing: cap the row (keeping 96dp for the name) and let them share it
        val cap = max(maxW - dp(32 + 48 + 16 + 96), 0) // negative widths are MATCH_PARENT/WRAP_CONTENT to a LayoutParams
        callButtons.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
        val squeeze = !pair && callButtons.measuredWidth > cap
        callButtons.layoutParams = LinearLayout.LayoutParams(if (squeeze) cap else WRAP, WRAP)
        if (squeeze) for (i in 0 until callButtons.childCount) callButtons.getChildAt(i).apply {
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f }
        }
    }

    private fun bindInCall(c: Call) {
        val below = max(dp(20), pillH - dp(4)) // as callRow in geometry(): text starts under the camera
        inCallCard.setPadding(dp(16), below, dp(16), dp(14))
        inCallIcon.setImageDrawable(c.icon)
        inCallName.text = c.name
        inCallState.text = c.text.ifEmpty { if (c.screening) "Screening…" else "Calling…" }
        inCallState.visibility = if (c.since == null) VISIBLE else GONE
        for (v in listOf(inCallTime, inCallWave)) v.visibility = if (c.since != null) VISIBLE else GONE
        if (c.since != null) { inCallTime.base = c.since; inCallTime.start() } else inCallTime.stop()
        inCallWave.playing = c.since != null
        inCallWave.post { inCallWave.invalidate() } // it stops redrawing itself while hidden
        // only what the call's own notification offers: another app can't mute or reroute the dialer's call
        val roles = c.actions.mapNotNull { a -> callRole(a.title?.toString().orEmpty(), a.semanticAction)?.let { a to it } }
        val shown = CallRole.entries.mapNotNull { r -> roles.firstOrNull { it.second.first == r } } // mute, speaker, hang up
        // same buttons already on screen: rebuilding would cancel a press in progress
        val sig = shown.map { (a, role) -> Triple(a.title.toString(), a.actionIntent, role) }
        if (sig == inCallSig && content === inCallCard) return
        inCallSig = sig
        inCallButtons.removeAllViews()
        for ((a, r) in shown) {
            val (role, on) = r
            val icon = when (role) {
                CallRole.MUTE -> R.drawable.ic_live_mic_off
                CallRole.SPEAKER -> R.drawable.ic_live_speaker
                CallRole.HANG_UP -> R.drawable.ic_call_end
                CallRole.ANSWER -> R.drawable.ic_call
            }
            // TalkBack reads the app's own title, which says what a press does: "Unmute"
            val name = a.title?.toString()?.takeIf { it.isNotBlank() } ?: when (role) {
                CallRole.MUTE -> if (on) "Unmute" else "Mute"; CallRole.SPEAKER -> "Speaker"; CallRole.HANG_UP -> "Hang up"; CallRole.ANSWER -> "Answer"
            }
            inCallButtons.addView(iconButton(icon, name, 12) { host.send(a.actionIntent) }.apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(when { role == CallRole.HANG_UP -> RED; role == CallRole.ANSWER -> GREEN; on -> WHITE; else -> 0x26FFFFFF })
                }
                if (on) imageTintList = ColorStateList.valueOf(Color.BLACK) // on: white with a black glyph, as on a call screen
            }, lp(44, 44).apply { marginStart = dp(8) })
        }
    }

    /** The answer glyph rocks like a ringing handset: a short burst every 1.8 s, in step with the ripple. */
    private fun rock(v: View) {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        v.post(object : Runnable {
            override fun run() {
                if (!v.isAttachedToWindow || !v.isShown) { v.rotation = 0f; return } // card gone: stop
                val t = SystemClock.uptimeMillis() % 1800 / 500f
                v.rotation = if (t < 1f) 14f * sin(t * 6 * PI).toFloat() * (1f - t) else 0f
                v.postOnAnimation(this)
            }
        })
    }

    private fun bindDetail(l: Ongoing, d: Detail) {
        fun TextView.put(t: String) { text = t; visibility = if (t.isEmpty()) GONE else VISIBLE }
        detailIcon.setImageDrawable(l.icon)
        detailIcon.visibility = if (l.icon != null) VISIBLE else GONE
        detailApp.put(l.pkg?.let { app(it).second }.orEmpty())
        detailTitle.put(d.title)
        detailText.put(d.text)
        detailFacts.put(d.facts)
        detailFacts.setTextColor(l.accent)
    }

    private fun bindNotif(f: Flash) {
        notifIcon.setImageDrawable(f.icon)
        notifIcon.visibility = if (f.icon != null) VISIBLE else GONE
        notifApp.text = f.pkg?.let { app(it).second } ?: ""
        notifApp.visibility = if (notifApp.text.isEmpty()) GONE else VISIBLE // its margin would still narrow the title
        notifTitle.text = f.title
        notifText.text = f.text
        if (f === notifFor) return // the same popup re-rendered: buttons and colour are already in place
        notifFor = f
        notifActions.removeAllViews()
        f.actions.take(3).forEachIndexed { i, a ->
            // some apps give a button only an icon: show that, and still give TalkBack (or a missing icon) a name
            val blank = a.title.isNullOrBlank()
            val name = if (!blank) a.title else if (a.remoteInputs.isNullOrEmpty()) "Action ${i + 1}" else "Reply"
            val icon = if (blank) try { a.getIcon()?.loadDrawable(context) } catch (e: Exception) { null } else null
            val chip = if (icon != null) ImageView(context).apply {
                setImageDrawable(icon)
                imageTintList = ColorStateList.valueOf(WHITE)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(0, dp(9), 0, dp(9))
                contentDescription = name
            } else label(13f, 600).apply {
                text = name
                gravity = Gravity.CENTER
                setPadding(dp(10), 0, dp(10), 0)
            }
            // 36dp: compact chips, asked for smaller than design.md's 44dp touch target
            chip.minimumHeight = dp(36)
            chip.background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(0x26FFFFFF) }
            chip.setOnClickListener { host.action(f, a) }
            notifActions.addView(chip, LinearLayout.LayoutParams(0, if (icon != null) dp(36) else WRAP, 1f)
                .apply { if (i > 0) marginStart = dp(6) })
        }
        notifActions.visibility = if (f.actions.isEmpty()) GONE else VISIBLE
        // the app's brand colour (Notification.color), else the icon's, else design.md's on-dark blue
        val tint = dominant(intArrayOf(f.accent)) ?: iconColor(f.icon) ?: BLUE
        if (tint == notifTint) return
        notifTint = tint
        val hsv = FloatArray(3).also { Color.colorToHSV(tint, it) }
        hsv[1] = hsv[1].coerceIn(0.45f, 0.85f)
        fun shade(v: Float) = Color.HSVToColor(floatArrayOf(hsv[0], hsv[1], v))
        // black under the camera band, deepening into the app's colour (the reference's weather card); the bottom
        // stays dark enough (value ≤ 0.48) for white text on yellow or green brands
        notifCard.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.BLACK, shade(0.22f), shade(0.48f)))
    }

    /** [dominant] colour of a drawable, drawn small on its own copy (bounds belong to the view showing it). */
    private fun iconColor(d: Drawable?): Int? {
        val copy = d?.constantState?.newDrawable(resources) ?: return null
        val b = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        // a HARDWARE bitmap (avatars from Coil/Glide) can't be drawn in software: no colour beats a crashed service
        return try {
            copy.setBounds(0, 0, 16, 16)
            copy.draw(Canvas(b))
            dominant(IntArray(256).also { b.getPixels(it, 0, 16, 0, 0, 16, 16) })
        } catch (e: RuntimeException) { null } finally { b.recycle() }
    }

    private val artTile = ColorDrawable(0xFF2C2C2E.toInt())

    private fun bindBubble(l: Live) {
        val app = l.pkg?.let { app(it).first }
        val level = (l as? Ongoing)?.level
        val accent = when (l) { is Ongoing -> l.accent; is Timer -> ORANGE; else -> WHITE }
        if (level != null) bubbleRing.set(level, accent, fromEmpty = bubbleRing.visibility != VISIBLE || !bubble.out)
        val icon = when (l) {
            is Media -> artTile // only for a new song's first moment: a drawn cover follows if it has none
            is Timer -> l.icon
            is Call -> l.icon
            is Ongoing -> l.icon
            is Flash, is Otp, is Clip -> null // never in the bubble
        }
        bubble.show(idOf(l), (l as? Media)?.art, icon ?: app, accent, ring = level != null, photo = l is Media || l is Call,
            // a recording keeps its red dot: that says more than how long
            text = bubbleText(l), base = when (l) { is Timer -> l.base; is Ongoing -> l.base.takeIf { !l.pulse }; else -> null },
            countDown = l is Timer && l.countDown || l is Ongoing && l.countDown)
    }

    /** Slides the bubble back into the pill, and stops it catching taps at once. */
    private fun hideBubble() {
        if (!bubble.out) return
        bubble.split(false)
        host.bubble(0, 0, null)
    }

    /** On the pill's right edge as drawn: pressed, leaning or stretched, the gap beside it stays the same. */
    private fun hangBubble() =
        bubble.hang(pill.left + pill.translationX + pill.pivotX + (pill.width - pill.pivotX) * pill.scaleX, bg.cornerRadius)

    /** The service passes on presses: it catches the bubble's taps, this view only draws. */
    fun pressBubble(down: Boolean) { if (down) wake(); bubble.press(down) }

    /** The bubble's label with the time it shows right now, for when TalkBack asks. */
    fun bubbleLabel(): String? {
        val l = second ?: return null
        val now = SystemClock.elapsedRealtime()
        fun time(base: Long?, down: Boolean) = base?.let { clockText(if (down) it - now else now - it) }
        val t = when (l) { is Timer -> time(l.base, l.countDown); is Ongoing -> time(l.base, l.countDown); is Call -> time(l.since, false); else -> null }
        return listOfNotNull(describeBubble(l), t).joinToString(", ")
    }

    // without the running time, which the window's label can't follow: bubbleLabel() adds it
    private fun describeBubble(l: Live) = (if (l is Timer) l.label else describe(l)).orEmpty().ifBlank { if (l is Timer) "Timer" else "Live activity" }

    private fun describe(l: Live?): String? = when (l) {
        is Media -> "${l.title}, ${l.artist}"
        is Call -> "Call, ${l.name}"
        is Timer -> listOf(l.label, if (l.base != null) chrono.text.toString() else "").filter { it.isNotEmpty() }.joinToString(", ")
        is Otp -> "Code from ${l.app}, ${spokenCode(l.code)}. Copy"
        is Clip -> "Copied. Share or clear it"
        is Flash -> l.label.ifEmpty { listOf(l.title, l.text).filter { it.isNotEmpty() }.joinToString(", ") }
        is Ongoing -> l.label.ifEmpty { listOf(l.title, l.text).filter { it.isNotEmpty() }.joinToString(", ") }
        null -> null
    }

    // ---- content: comes out of the camera (scale + blur + fade in) and goes back into it, on springs ----

    /** Where a [Mover]'s value goes. Not a Kotlin lambda type, which would box the float on every frame. */
    private fun interface Put { fun at(v: Float) }

    /** One value on a spring, stepped by the island's clock while it moves. A new target keeps its speed. */
    private inner class Mover(start: Float, private val put: Put) {
        val s = Spring(start)
        private var spec = Motion.CONTENT
        private var wait = 0f
        private var moving = false

        fun to(target: Float, spec: Spec, wait: Float = 0f) {
            if (s.target == target && (moving || s.value == target)) return
            s.target = target; this.spec = spec; this.wait = wait
            if (!ValueAnimator.areAnimatorsEnabled()) { set(target); return }
            if (!moving) { moving = true; active += this }
            if (!clock.isStarted) clock.start()
        }

        /** Puts it there at once: the finger drives it, or it starts over. */
        fun set(v: Float) { s.target = v; s.snap(); wait = 0f; put.at(v) }

        /** Ends the movement at its target; the caller empties [active]. */
        fun finish() { moving = false; set(s.target) }

        /** False once it has arrived. */
        fun step(dt: Float): Boolean {
            wait -= dt
            if (wait > 0f) return true
            s.advance(min(dt, -wait), spec)
            wait = 0f
            moving = !s.settled(0.01f)
            if (!moving) s.snap()
            put.at(s.value)
            return moving
        }
    }

    /**
     * One kind of content on its way out of the camera or back into it. Fade and depth (scale + blur) are separate, as
     * a drag fades content without shrinking it. In the pill the two halves slide outward from the hole; in a card the
     * rows arrive one after another, rising slightly, instead of all at once.
     */
    private inner class Layer(private val view: View) {
        private var leaving = false
        val fade: Mover = Mover(0f) { view.alpha = it.coerceIn(0f, 1f); if (leaving) dropIfFaded() }
        private val depth = Mover(0f) {
            view.scaleX = 0.92f + 0.08f * it; view.scaleY = view.scaleX
            blur(view, ((1f - it) * 16f).roundToInt())
        }
        private val halves = view === compact
        private val parts: List<Mover> = if (halves) listOf(half(compactLeft, dp(14)), half(compactRight, -dp(14))) else {
            val rows = when (view) { mediaCard -> mediaBody; callCard -> callRow; else -> view as ViewGroup }
            List(rows.childCount) { row(rows.getChildAt(it)) }
        }

        private fun half(v: View, from: Int) = Mover(0f) { v.translationX = (1f - it) * from }
        private fun row(v: View) = Mover(0f) { v.alpha = it.coerceIn(0f, 1f); v.translationY = (1f - it) * dp(8) }
        // 3 % is too faint to see, and the last of a spring's tail is the slowest
        private fun dropIfFaded() { if (fade.s.value <= 0.03f) view.visibility = GONE }

        /** Also catches content on its way out, or half-revealed by a drag: it carries on from where it is. */
        fun enter() {
            if (view.visibility != VISIBLE) { fade.set(0f); depth.set(0f); for (p in parts) p.set(0f) }
            leaving = false
            view.visibility = VISIBLE
            fade.to(1f, Motion.CONTENT)
            depth.to(1f, Motion.CONTENT)
            parts.forEachIndexed { i, p -> p.to(1f, Motion.CONTENT, if (halves) 0f else 0.03f + i * 0.04f) }
        }

        /** The same view with something else in it: that comes out of the camera, as new content does. */
        fun renew() { fade.set(0f); depth.set(0f); for (p in parts) p.set(0f); enter() }

        fun leave() {
            leaving = true
            fade.to(0f, Motion.CONTENT_OUT)
            depth.to(0f, Motion.CONTENT_OUT)
            if (halves) for (p in parts) p.to(0f, Motion.CONTENT_OUT)
            dropIfFaded() // one the drag had not revealed yet has no fade left to end
        }

        /** The finger drives [fade] from here; the rest is, or gets, in place. */
        fun drag(from: Float) {
            if (view.visibility != VISIBLE) { depth.set(1f); for (p in parts) p.set(1f) }
            leaving = false
            view.visibility = VISIBLE
            depth.to(1f, Motion.CONTENT)
            for (p in parts) p.to(1f, Motion.CONTENT)
            fade.set(from)
        }

        fun hide() { leaving = false; fade.set(0f); depth.set(1f); for (p in parts) p.set(1f); view.visibility = GONE }
    }

    private fun layer(v: View) = layers.getOrPut(v) { Layer(v) }

    private fun swap(v: View?) {
        if (v === content) return
        content?.let { layer(it).leave() }
        content = v
        if (v != null) layer(v).enter() // with the pill, not after it: an empty black pill reads as lag
    }

    private fun blur(v: View, radius: Int) {
        val r = radius.coerceIn(0, blurs.lastIndex)
        v.setRenderEffect(if (r == 0) null else blurs[r]
            ?: RenderEffect.createBlurEffect(r.toFloat(), r.toFloat(), Shader.TileMode.DECAL).also { blurs[r] = it })
    }

    private fun sizeContent(v: View, w: Int, h: Int) {
        v.layoutParams = (v.layoutParams as LayoutParams).apply { width = w; height = h }
        v.pivotX = w / 2f
        v.pivotY = 0f
    }

    // ---- sideways swipe on the pill: the next activity takes it ----

    private var swiping = false

    /** Starts a swipe once the finger has moved past the slop, clearly more sideways than up or down. */
    private fun beginSwipe(e: MotionEvent) {
        val dx = abs(rx(e) - downX)
        if (second == null || content !== compact || dx < slop || dx < 1.5f * abs(ry(e) - downY)) return
        swiping = true
        val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
        gestures.onTouchEvent(cancel) // no tap, long press or swipe up any more
        cancel.recycle()
    }

    /** The pill itself already leans after the finger (pull); the release decides. */
    private fun swipeTo(e: MotionEvent) {
        if (e.actionMasked != MotionEvent.ACTION_UP) return
        val dx = rx(e) - downX
        velocity?.computeCurrentVelocity(1000)
        val to = dx + (velocity?.getXVelocity(pointer) ?: 0f) * 0.15f // where the flick is heading: turned back, it's a no
        if (abs(to) <= dp(24) || to * dx <= 0) return
        buzz(HapticFeedbackConstants.CLOCK_TICK)
        host.cycle(if (dx < 0) 1 else -1)
    }

    // ---- drag: music pill ⇄ card follows the finger 1:1, then hands the finger's velocity to the springs ----

    /** [fromW]..[toH] are the settled sizes (the drag's scale); [w0]/[h0] where the springs were when it began. */
    private class Drag(val fromW: Int, val fromH: Int, val toW: Int, val toH: Int, val from: View, val to: View, val w0: Float, val h0: Float) {
        var past = false // the finger is over the open/close threshold
    }

    private var drag: Drag? = null
    private var downX = 0f
    private var downY = 0f
    private var velocity: VelocityTracker? = null
    private var downEvent: MotionEvent? = null // in the pill's coordinates, for stealFlick()
    private val slop by lazy { ViewConfiguration.get(context).scaledTouchSlop }
    private val maxFling by lazy { ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat() }

    private var pointer = 0 // the finger the drag follows
    private fun rx(e: MotionEvent) = e.findPointerIndex(pointer).let { if (it < 0) e.rawX else e.getRawX(it) }
    private fun ry(e: MotionEvent) = e.findPointerIndex(pointer).let { if (it < 0) e.rawY else e.getRawY(it) }

    private fun track(e: MotionEvent) {
        if (e.actionMasked == MotionEvent.ACTION_POINTER_UP && e.getPointerId(e.actionIndex) == pointer) {
            // the followed finger lifted with another still down: carry on from that one, shifting the origin by the
            // gap between them, so the card doesn't jump
            val up = e.actionIndex
            val next = if (up == 0) 1 else 0
            downX += e.getRawX(next) - e.getRawX(up); downY += e.getRawY(next) - e.getRawY(up)
            pointer = e.getPointerId(next)
        }
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            held = true
            wake()
            pointer = e.getPointerId(0)
            downX = e.rawX; downY = e.rawY
            downEvent?.recycle()
            downEvent = MotionEvent.obtain(e)
            velocity?.recycle()
            velocity = VelocityTracker.obtain()
        }
        // screen coordinates: the pill resizes under the finger, so view-relative positions would drift
        val raw = MotionEvent.obtain(e).apply { setLocation(e.rawX, e.rawY) }
        velocity?.addMovement(raw)
        raw.recycle()
    }

    /**
     * An upward move past the slop that began on a message or call card's button: take the touch from the button and
     * replay its down to the gesture detector, which never saw it, so the fling that follows reaches swipeUp().
     */
    private fun stealFlick(e: MotionEvent): Boolean {
        if (content !== notifCard && content !== callCard && content !== inCallCard && content !== toolsCard && shown !is Clip) return false
        val dy = ry(e) - downY
        // twice the slop: a thumb rolling off Answer/Reply keeps its tap, and the move below clears even the detector's
        // widened slop for ambiguous gestures
        if (dy >= -2 * slop || abs(dy) < abs(rx(e) - downX)) return false
        // the real down, then this move: true timestamps give the fling its real speed (a re-timed down at the old
        // position faked a jump), and this move, past slop, cancels an overdue long press before the looper runs it
        downEvent?.let { gestures.onTouchEvent(it) }
        gestures.onTouchEvent(e)
        return true
    }

    /** Starts a drag once the finger has clearly moved vertically: down on the music pill, or up on the music card. */
    private fun beginDrag(e: MotionEvent): Boolean {
        if (drag != null) return true
        val dy = ry(e) - downY
        if (abs(dy) < slop || abs(dy) < abs(rx(e) - downX)) return false
        val m = media ?: return false
        val open = content === mediaCard
        if (open == (dy > 0)) return false
        bindMedia(m)
        val pillW = gapW + 2 * bindCompact(m)
        val cardH = fit(mediaBody, dp(148))
        sizeContent(compact, pillW, pillH)
        sizeContent(mediaCard, maxW, cardH)
        // from wherever the springs are: a drag that catches the island mid-animation mustn't jump
        val d = if (open) Drag(maxW, cardH, pillW, pillH, mediaCard, compact, pw.value, ph.value)
            else Drag(pillW, pillH, maxW, cardH, compact, mediaCard, pw.value, ph.value)
        layer(d.from).drag(d.from.alpha) // either may be mid-materialize; the finger drives the fade from here
        layer(d.to).drag(0f)
        sizing = false; startAt = 0; ticked = false
        press.to(0f, Motion.PRESS); lean.to(0f, Motion.PULL)
        canvas(max(cardH, ph.value.roundToInt()) + dp(48)) // room for the stretch and a fling past the card
        val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
        gestures.onTouchEvent(cancel) // no long-press once dragging
        cancel.recycle()
        drag = d
        return true
    }

    private fun dragTo(e: MotionEvent) {
        val d = drag ?: return
        val range = (d.toH - d.fromH).toFloat()
        val p = (ry(e) - downY) / range
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> follow(d, p)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> release(d, p, e.actionMasked == MotionEvent.ACTION_UP)
        }
    }

    private fun follow(d: Drag, p: Float) {
        // the size stops at either end (a pill any smaller would uncover the camera); past it only the stretch gives
        val q = p.coerceIn(0f, 1f)
        pw.value = d.w0 + (d.toW - d.w0) * q
        ph.value = d.h0 + (d.toH - d.h0) * q
        pw.velocity = 0f; ph.velocity = 0f
        if (ValueAnimator.areAnimatorsEnabled()) stretch.set(Motion.dragStretch(p) * if (d.to === mediaCard) 1f else -1f)
        size(pw.value.roundToInt(), ph.value.roundToInt())
        layer(d.from).fade.set((1f - q * 2f).coerceIn(0f, 1f))
        layer(d.to).fade.set(((q - 0.3f) / 0.7f).coerceIn(0f, 1f))
        val past = Motion.pastHalf(p, d.past)
        if (past != d.past) { d.past = past; ticked = true; buzz(HapticFeedbackConstants.CLOCK_TICK) }
    }

    private fun release(d: Drag, p: Float, up: Boolean) {
        drag = null
        val vt = velocity
        vt?.computeCurrentVelocity(1000)
        val vy = (vt?.getYVelocity(pointer) ?: 0f).coerceIn(-maxFling, maxFling)
        val range = (d.toH - d.fromH).toFloat()
        // hand the finger's speed to the springs so there's no seam between dragging and animating; capped, as a brisk
        // flick's full speed would throw the card past the screen edges or squeeze the pill
        val sv = vy.coerceIn(-dp(1000).toFloat(), dp(1000).toFloat())
        ph.velocity = sv
        pw.velocity = sv * (d.toW - d.fromW) / range
        val projected = p + vy * 0.2f / range // where a flick is heading ~200 ms on
        if (up && Motion.pastHalf(projected, d.past)) {
            host.expand(d.to === mediaCard) // re-renders synchronously; swap() continues the half-revealed content
            if (content === d.to) return
        }
        // snap back; the render picks up anything that changed mid-drag (a call, a popup, fullscreen)
        layer(d.to).leave()
        if (content === d.from) layer(d.from).enter()
        host.expand(d.from === mediaCard)
    }

    // ---- give: a pill or card with nowhere to go still yields a little under the finger, then springs back ----

    private fun pull(dx: Float, dy: Float) {
        pullX(dx)
        if (!ValueAnimator.areAnimatorsEnabled()) return
        stretch.set(give(dy))
        // the drawing window is only as tall as the island: make room for the stretch before drawing it
        if (stretch.s.value > 0f) canvas(max(canvasH, ceil(ph.value * (1f + Motion.STRETCH)).toInt()))
    }

    /** Leans the island towards a finger [dx] px to the side of where it went down, for a horizontal swipe too. */
    fun pullX(dx: Float) { if (ValueAnimator.areAnimatorsEnabled()) lean.set(give(dx)) }

    /** Lets a pulled island spring back. Every touch that ends on the pill does this already. */
    fun releasePull() { lean.to(0f, Motion.PULL); stretch.to(0f, Motion.PULL) }

    private fun give(d: Float) = if (abs(d) <= slop) 0f else Motion.band(d - sign(d) * slop, dp(60).toFloat())

    /**
     * Press, lean and stretch, all about the camera. A stretch keeps the island's top edge where it is and moves the
     * bottom; a lean keeps the far end where it is and moves the near one: the camera hole stays covered.
     */
    private fun pose() {
        val w = max(pw.value, 1f)
        val cy = min(ph.value, pillH.toFloat()) / 2f
        val down = 1f + Motion.STRETCH * stretch.s.value
        val reach = lean.s.value * min(w * 0.05f, dp(6).toFloat()) // px; cards have an 8dp gutter to stay inside
        val side = 1f + abs(reach) / w
        val pushed = 1f - 0.03f * press.s.value
        pill.pivotX = w / 2f
        pill.pivotY = cy
        pill.scaleX = pushed * side * Motion.across(down)
        pill.scaleY = pushed * down * Motion.across(side)
        pill.translationX = cameraDx + reach / 2f
        pill.translationY = cy * (down - 1f)
        hangBubble()
    }

    // ---- haptics ----

    /** One haptic on the island, if they are on. */
    fun buzz(effect: Int) {
        if (!haptics) return
        buzzedAt = SystemClock.uptimeMillis()
        pill.performHapticFeedback(effect)
    }

    /** The haptic for what this render visibly changes: at most one, and none for one that only refreshes. */
    private fun feel(card: Boolean, grew: Boolean) {
        val effect = Motion.haptic(wasCard, card, grew && !quiet)
        val already = ticked
        wasCard = card; ticked = false
        when (effect) {
            null -> {}
            // a drag that closed the card ticked as it crossed; one closed by the screen going off has nobody to tell
            HapticFeedbackConstants.CLOCK_TICK ->
                if (!already && context.getSystemService(PowerManager::class.java).isInteractive) buzz(effect)
            // what comes up behind an item the user just closed (the flashlight) isn't a second event
            HapticFeedbackConstants.CONTEXT_CLICK -> if (SystemClock.uptimeMillis() - buzzedAt > 300) buzz(effect)
            else -> buzz(effect)
        }
    }

    // ---- size: two springs, velocity kept across interruptions ----

    private fun retarget(tw: Int, th: Int, delayStart: Boolean) {
        val growing = tw.toLong() * th > (pw.value * ph.value).toLong()
        feel(card = content != null && content !== compact, grew = growing && tw.toFloat() != pw.target)
        showEdge()
        // most renders (media position updates, bursts of session callbacks) change nothing: no relayout, no clock
        if (!sizing && pw.value == tw.toFloat() && ph.value == th.toFloat() && pw.target == pw.value && ph.target == ph.value) {
            pw.velocity = 0f; ph.velocity = 0f // a drag released at its start leaves the finger's speed: the next change mustn't jolt
            host.touch(tw, th, touch)
            room(th)
            return
        }
        // a re-render mid-overshoot is past its size, not shrinking: it keeps its bounce
        if (!sizing || pw.target != tw.toFloat() || ph.target != th.toFloat()) bouncy = growing
        pw.target = tw.toFloat()
        ph.target = th.toFloat()
        // a flick up must not throw the pill past its size, off the camera
        if (!bouncy) { pw.calm(Motion.COLLAPSE_W); ph.calm(Motion.COLLAPSE_H) }
        // the drawing window never resizes sideways (resizing a centred window shifts old frames); the touch window
        // changes once per retarget, and shrinking it waits for settle() so a tap on the still-large pill lands
        if (growing) host.touch(tw, th, touch) else host.touch(max(tw, pw.value.roundToInt()), max(th, ph.value.roundToInt()), touch)
        canvas(max(canvasH, max(ph.value.roundToInt(), th) + dp(16))) // start, end and overshoot; trimmed in settle()
        if (!ValueAnimator.areAnimatorsEnabled()) { startAt = 0; sizing = false; pw.snap(); ph.snap(); settle(); return }
        // let content fade before shrinking into the camera; a follow-up render inside the 70 ms keeps the same deadline
        val now = SystemClock.uptimeMillis()
        if (delayStart && startAt <= now) startAt = now + 70
        sizing = true
        if (!clock.isStarted) clock.start()
    }

    // ValueAnimator.getDurationScale() is API 33: on Android 12 it threw NoSuchMethodError on the first spring frame
    private val durationScale: Float get() = if (Build.VERSION.SDK_INT >= 33) ValueAnimator.getDurationScale()
        else Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)

    private fun frame(dtMs: Long) {
        if (dtMs == 0L) return // start() runs one frame at once, in the middle of whatever is setting up the movement
        // follow the system "Animator duration scale" so springs slow down with everything else (and in slow-mo testing)
        val scale = durationScale.takeIf { it > 0f } ?: 1f
        val dt = min(dtMs, 48L) / 1000f / scale
        var i = active.size
        while (--i >= 0) if (!active[i].step(dt)) active.removeAt(i)
        if (sizing && SystemClock.uptimeMillis() >= startAt) resize(dt)
        if (!sizing && active.isEmpty()) {
            clock.end()
            if (drag == null) room(ph.value.roundToInt())
        }
    }

    private fun resize(dt: Float) {
        pw.advance(dt, if (bouncy) Motion.EXPAND_W else Motion.COLLAPSE_W)
        ph.advance(dt, if (bouncy) Motion.EXPAND_H else Motion.COLLAPSE_H)
        // a flick released at the end of its drag still overshoots: stop at the screen edges instead of past them
        val wMax = max(width - 2f * abs(cameraDx), maxW.toFloat()) // the screen's width, about the camera
        if (pw.value > wMax) { pw.value = wMax; pw.velocity = 0f }
        if (pw.settled(0.5f) && ph.settled(0.5f)) {
            pw.snap(); ph.snap()
            sizing = false
            settle()
        } else {
            // a hard fling can overshoot past the headroom: grow the window (rarely) rather than clip the card
            if (ph.value > canvasH) canvas(ph.value.roundToInt() + dp(48))
            size(pw.value.roundToInt(), ph.value.roundToInt())
        }
    }

    /** Hidden: everything stops, in the state a fresh start expects. */
    private fun stopMotion() {
        clock.cancel()
        sizing = false; startAt = 0
        for (m in active) m.finish()
        active.clear()
        for (l in layers.values) l.hide()
        press.set(0f); lean.set(0f); stretch.set(0f); edge.set(0f); dim.set(0f); bubbleDim.set(0f)
        wasCard = false; ticked = false
    }

    private fun settle() {
        val w = pw.target.roundToInt()
        val h = ph.target.roundToInt()
        size(w, h)
        host.touch(w, h, touch)
        room(h)
    }

    /** The drawing window at rest: as tall as the island, plus whatever a pull still stretches it by. */
    private fun room(h: Int) = canvas(h + ceil(h * Motion.STRETCH * max(stretch.s.value, 0f)).toInt())

    private fun canvas(h: Int) { canvasH = h; host.canvas(h) }

    private fun size(w: Int, h: Int) {
        val cw = max(w, 0)
        val ch = max(h, 0)
        pill.layoutParams = (pill.layoutParams as LayoutParams).apply { width = cw; height = ch }
        // a true pill when compact, and the radius keeps growing with the height up to 40dp: cards stay soft, never boxy
        bg.cornerRadius = min(ch / 2f, max(dp(40), pillH / 2).toFloat())
        pill.invalidateOutline()
        pose()
    }

    // ---- helpers ----

    private val clipIcon by lazy { context.tinted(R.drawable.ic_clip_copy, WHITE) }
    private var artIcon: BitmapDrawable? = null
    private var artFor: Bitmap? = null // the cover [accent] is for, or is being worked out for
    private var accent = WHITE
    private var tinted = false // accent comes from a cover: white is no colour to draw an edge in

    /**
     * The cover's colour, for the waveform, the seek bar and the hairline. A new cover keeps the last one's until its own
     * is ready a moment later; a result for a cover no longer shown is dropped.
     */
    private fun tint(b: Bitmap?): Int {
        if (b === artFor) return accent
        artFor = b
        val known = b?.let(ArtTint::known)
        if (b == null || known != null) { accent = known ?: WHITE; tinted = known != null }
        else ArtTint.load(b) { if (b === artFor) recolor(it) }
        return accent
    }

    private fun recolor(c: Int?) {
        accent = c ?: WHITE; tinted = c != null
        wave.color = accent
        cardWave.color = accent
        if (accent != seekAccent) { seekAccent = accent; seek.progressDrawable = track(accent) }
        pill.invalidate()
        showEdge()
    }

    private fun showEdge() = if (media != null && tinted) edge.to(1f, Motion.CONTENT) else edge.to(0f, Motion.CONTENT_OUT)

    /** 4dp bar centred in the SeekBar's 22dp touch target (ProgressBar stretches the drawable to the view height). */
    private fun track(fill: Int): Drawable {
        val r = dp(2).toFloat()
        val back = GradientDrawable().apply { cornerRadius = r; setColor(TRACK) }
        val front = ClipDrawable(GradientDrawable().apply { cornerRadius = r; setColor(fill) }, Gravity.START, ClipDrawable.HORIZONTAL)
        return LayerDrawable(arrayOf(back, front)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
            for (i in 0..1) {
                setLayerHeight(i, dp(4))
                setLayerGravity(i, Gravity.FILL_HORIZONTAL or Gravity.CENTER_VERTICAL)
            }
        }
    }

    private fun glowView() = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        alpha = 0.6f
        setRenderEffect(RenderEffect.createBlurEffect(dp(48).toFloat(), dp(48).toFloat(), Shader.TileMode.CLAMP))
    }

    private fun scrimView() = View(context).apply {
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x33000000, 0xAA000000.toInt(), 0xE6000000.toInt()))
    }

    // shortcut: an app updated while the island runs keeps its old icon/name until the map fills and clears
    private val apps = HashMap<String, Pair<Drawable?, String?>>()

    /** Icon and label of a package, looked up once: renders come in bursts. */
    private fun app(pkg: String): Pair<Drawable?, String?> {
        if (apps.size > 32) apps.clear()
        return apps.getOrPut(pkg) {
            val pm = context.packageManager
            try { pm.getApplicationInfo(pkg, 0).let { pm.getApplicationIcon(it) to pm.getApplicationLabel(it).toString() } }
            catch (e: Exception) { null to null }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
    private fun lp(w: Int, h: Int) = LinearLayout.LayoutParams(dp(w), dp(h))

    private fun label(size: Float, weight: Int) = TextView(context).apply {
        textSize = size
        typeface = font(weight)
        // design.md tracking is size-specific: airy tagline, tight 14–17sp, neutral fine print
        letterSpacing = when { size >= 20f -> 0.011f; size >= 17f -> -0.022f; size >= 14f -> -0.016f; else -> 0f }
        setTextColor(WHITE)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun column(vararg views: View) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), 0, dp(4), 0)
        views.forEach { addView(it) }
    }

    private fun roundImage(radius: Int) = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = GradientDrawable().apply { cornerRadius = radius.toFloat(); setColor(0xFF2C2C2E.toInt()) }
        clipToOutline = true
    }

    private fun iconButton(icon: Int, desc: String, pad: Int, onClick: () -> Unit) = ImageView(context).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(WHITE)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
        contentDescription = desc
        isClickable = true
        val push = Mover(0f) { scaleX = 1f - 0.1f * it; scaleY = scaleX; alpha = 1f - 0.3f * it }
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> push.to(1f, Motion.PRESS)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> push.to(0f, Motion.PRESS)
            }
            false
        }
        setOnClickListener { onClick() }
    }
}

/** Four bars that bounce while music plays; flat when paused. Only animates while on screen. */
private class Waveform(ctx: Context) : View(ctx) {
    var playing = false
        set(v) { field = v; invalidate() }
    var color = WHITE
        set(v) { field = v; invalidate() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }

    override fun onDraw(c: Canvas) {
        val n = 4
        val bar = width / (2f * n - 1)
        paint.strokeWidth = bar
        paint.color = color
        val moving = ValueAnimator.areAnimatorsEnabled() // reduced motion: static bars, still taller than paused
        val t = if (moving) SystemClock.uptimeMillis() / 1000f else 0f
        val room = height - bar
        for (i in 0 until n) {
            val amp = if (playing) 0.25f + 0.75f * abs(sin(t * (4f + i * 1.3f) + i * 1.7f)) else 0.15f
            val x = bar / 2 + i * 2 * bar
            val half = room * amp / 2
            c.drawLine(x, height / 2f - half, x, height / 2f + half, paint)
        }
        if (moving && playing && isShown) postInvalidateOnAnimation()
    }
}

/** Green rings that ripple out from the caller's photo while it rings. Only animates while on screen. */
private class Ripple(ctx: Context) : View(ctx) {
    var inner = 0f // photo radius: rings start at its edge
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = GREEN }

    override fun onDraw(c: Canvas) {
        if (!ValueAnimator.areAnimatorsEnabled()) return // reduced motion: no rings
        val cx = width / 2f
        val cy = height / 2f
        val t = SystemClock.uptimeMillis() % 1800 / 1800f
        for (k in 0..1) {
            val p = (t + k * 0.5f) % 1f
            val e = 1f - (1f - p) * (1f - p) // ease out: fast from the photo, slowing as it fades
            paint.strokeWidth = resources.displayMetrics.density * 2f * (1f - p)
            paint.alpha = ((1f - p) * 150).toInt()
            c.drawCircle(cx, cy, inner + (min(cx, cy) - inner) * e, paint)
        }
        if (isShown) postInvalidateOnAnimation()
    }
}

/** Ring gauge: fills from empty when it first appears, then glides between levels (e.g. download progress). */
private class Ring(ctx: Context, private val thin: Boolean = false) : View(ctx) {
    private var level = -1
    private var color = GREEN
    private var shown = 0f
    private var anim: ValueAnimator? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val box = RectF()

    fun set(level: Int, color: Int, fromEmpty: Boolean) {
        if (level == this.level && color == this.color && !fromEmpty) return
        this.level = level
        this.color = color
        anim?.cancel()
        if (fromEmpty) shown = 0f
        anim = ValueAnimator.ofFloat(shown, level / 100f).apply {
            duration = 700
            // the pause lets a new ring register before it fills; a glide between levels (download ticks every
            // ~250 ms) starts at once, or it would sit idle and be cancelled by the next tick
            startDelay = if (fromEmpty) 150 else 0
            interpolator = DecelerateInterpolator(2f)
            addUpdateListener { shown = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDraw(c: Canvas) {
        val s = min(width, height).toFloat()
        val stroke = if (thin) 2f * resources.displayMetrics.density else s * 0.16f
        paint.strokeWidth = stroke
        val ox = (width - s) / 2
        val oy = (height - s) / 2
        box.set(ox + stroke / 2, oy + stroke / 2, ox + s - stroke / 2, oy + s - stroke / 2)
        paint.color = color
        paint.alpha = 70
        c.drawArc(box, 0f, 360f, false, paint)
        paint.alpha = 255
        c.drawArc(box, -90f, 360f * shown, false, paint)
    }
}
