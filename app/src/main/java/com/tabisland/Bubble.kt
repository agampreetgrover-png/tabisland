package com.tabisland

import android.animation.TimeAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Chronometer
import android.widget.FrameLayout
import android.widget.ImageView
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

const val BUBBLE_GAP = 6 // dp of screen between the pill and the bubble

private const val PRESSED = 0.9f

/**
 * One side of the pill with a bubble beside it: [side] as it wants to be, narrowed as far as [min] so the bubble stays
 * on screen, or null when there is no room for both. [room] runs from the camera's centre to the right edge the island
 * may reach; [bubble] is the bubble's width with its gap.
 */
fun splitSide(side: Int, min: Int, room: Int, gapW: Int, bubble: Int): Int? {
    val cap = room - bubble - (gapW + 1) / 2
    return when { side <= cap -> side; cap >= min -> cap; else -> null }
}


/** The size, up to [max], at which a text [unit] wide at size 1 fits into [room]. Null when it would be smaller than [min]. */
fun fitText(unit: Float, room: Float, max: Float, min: Float): Float? =
    if (unit <= 0f) null else min(max, room / unit).takeIf { it >= min }

/** How wide a line may be at [half] its height above and below the middle of a circle. */
fun chord(radius: Float, half: Float) = if (half >= radius) 0f else 2f * sqrt(radius * radius - half * half)

/**
 * The text size for a bubble [d] across, all in dp (not sp: the circle doesn't grow with the font size). A [ring] leaves it
 * less room. Null when it wouldn't be legible: the icon shows instead.
 */
fun bubbleTextSize(unit: Float, d: Float, ring: Boolean): Float? {
    val max = (d / 3f).coerceIn(12f, 14f)
    // the air to the edge, or the ring's inset and stroke with a little air inside; digits reach 0.36 of their size up and down
    return fitText(unit, chord(d / 2f - (if (ring) 5f else 3f), 0.36f * max), max, 10f)
}

/** Android's running time without its leading zero: "04:12" is wider than it needs to be. */
fun trimClock(t: String) = t.replaceFirst(Regex("""^(\D?)0(?=\d:)"""), "$1")

/**
 * The second activity: a black circle as tall as the pill that splits off its right end and slides back into it. It
 * only draws; IslandView places it and the service catches its taps.
 */
@SuppressLint("ViewConstructor")
class Bubble(ctx: Context, private val ring: View, private val words: Chronometer, private val durationScale: () -> Float) : FrameLayout(ctx) {
    private val image = ImageView(ctx)
    private val body = FrameLayout(ctx).apply { addView(image); addView(ring); addView(words, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)) }
    private var id: String? = null
    private var src: Any? = null

    /** 0 bright, 1 dimmed. Over the content only: the circle stays as black as the camera. */
    var dim = 0f
        set(v) { field = v; invalidate() }
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var worded = false // it has something to say, room or not
    private var fitted = -1 // the length the text was last fitted for

    private val split = Spring(0f) // 0 inside the pill's end, 1 a gap away from it
    private val press = Spring(1f)
    private val pop = Spring(1f) // another activity's content arriving in a bubble that is already out
    private var edge = 0f
    private var corner = 0f
    private val clock = TimeAnimator().apply { setTimeListener { _, _, dt -> frame(dt) } }

    /** Showing, or on its way out of the pill. */
    val out get() = split.target == 1f
    private val radius get() = (layoutParams?.height ?: 0) / 2f

    init {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.BLACK) }
        translationZ = -1f // under the pill it comes out of, while the pill stays the island's first child
        visibility = INVISIBLE
        ring.visibility = GONE
        words.visibility = GONE
        words.setOnChronometerTickListener { face() }
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /**
     * Fills the circle: [art], else a copy of [icon], else a dot in [accent]. A [photo] fills it like a contact picture,
     * a glyph or app icon sits in the middle; with a [ring] around it, smaller. [text], or the time running from or to
     * [base], takes the icon's place where it fits.
     */
    fun show(id: String?, art: Bitmap?, icon: Drawable?, accent: Int, ring: Boolean, photo: Boolean,
             text: String? = null, base: Long? = null, countDown: Boolean = false) {
        val from: Any = art ?: icon ?: accent
        if (from != src) {
            src = from
            if (art != null) image.setImageBitmap(art)
            // its own copy: the same drawable may still sit in the pill, and one can't be in two views
            else image.setImageDrawable(icon?.let { it.constantState?.newDrawable(resources) ?: it }
                ?: GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent); setSize(dp(10), dp(10)) })
        }
        this.ring.visibility = if (ring) VISIBLE else GONE
        val d = layoutParams.height
        // the pill's height is the user's to change: the icon scales with it, or its corners would run into the ring
        val size = when { ring -> min(dp(22), d * 45 / 100); photo -> d - 2 * dp(5); else -> min(dp(22), d) }
        fit(image, max(size, 0))
        fit(this.ring, max(d - 2 * dp(2), 0))
        worded = text != null || base != null
        words.setTextColor(accent)
        words.stop()
        if (base != null) { words.isCountDown = countDown; words.base = base; words.start() } else words.text = text.orEmpty()
        fitted = -1
        face()
        image.scaleType = if (photo) ImageView.ScaleType.CENTER_CROP else if (from is Int) ImageView.ScaleType.CENTER else ImageView.ScaleType.FIT_CENTER
        image.background = if (photo) GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFF2C2C2E.toInt()) } else null
        image.clipToOutline = photo
        val changed = id != this.id
        this.id = id
        if (!changed || !out) return
        // another activity in a bubble that is already there: it pops in, so a swap is seen
        pop.value = 0f; pop.velocity = 0f
        run()
    }

    /** The text at the size that fits the circle, or the ring in it; the icon when none is legible. */
    private fun face() {
        val t = trimClock(words.text.toString())
        if (!worded) { words.visibility = GONE; image.visibility = VISIBLE; return }
        if (t != words.text.toString()) words.text = t // the chronometer writes its own on every tick
        if (t.length == fitted) return
        fitted = t.length
        val density = resources.displayMetrics.density
        val size = bubbleTextSize(words.paint.measureText(t) / words.textSize, 2f * radius / density, ring.visibility == VISIBLE)
        if (size != null) words.setTextSize(TypedValue.COMPLEX_UNIT_DIP, size)
        words.visibility = VISIBLE
        words.alpha = if (size != null) 1f else 0f // a hidden chronometer stops, and this one may fit again: 1:00:00 -> 59:59
        image.visibility = if (size != null) INVISIBLE else VISIBLE
    }

    override fun onDrawForeground(c: Canvas) {
        super.onDrawForeground(c)
        if (dim <= 0f) return
        dimPaint.color = dimColor(dim)
        c.drawCircle(width / 2f, height / 2f, width / 2f, dimPaint)
    }

    private fun fit(v: View, size: Int) {
        val p = v.layoutParams as LayoutParams
        if (p.width == size && p.gravity == Gravity.CENTER) return // most renders change nothing: no relayout
        v.layoutParams = p.apply { width = size; height = size; gravity = Gravity.CENTER }
    }

    /** Splits off the pill, or merges back into it. */
    fun split(on: Boolean) {
        if (on == out) return
        split.target = if (on) 1f else 0f
        if (on) press.target = 1f // the last press may have ended with its window, without an UP
        run()
    }

    fun press(down: Boolean) {
        press.target = if (down) PRESSED else 1f
        run()
    }

    /** Away at once: the island is hidden. */
    fun gone() {
        clock.cancel()
        split.target = 0f; split.snap()
        press.target = 1f; press.snap()
        pop.snap()
        place()
    }

    /** The pill's right [edge] and [corner] radius now: the bubble hangs on them. */
    fun hang(edge: Float, corner: Float) {
        if (edge == this.edge && corner == this.corner) return
        this.edge = edge; this.corner = corner
        place()
    }

    override fun onDetachedFromWindow() { gone(); super.onDetachedFromWindow() }

    private fun run() {
        if (!ValueAnimator.areAnimatorsEnabled()) { clock.cancel(); split.snap(); press.snap(); pop.snap(); place() }
        else if (!clock.isStarted) clock.start()
    }

    private fun frame(dtMs: Long) {
        if (dtMs == 0L) return // start() runs one frame at once, before the new target is in place
        val dt = min(dtMs, 48L) / 1000f / (durationScale().takeIf { it > 0f } ?: 1f)
        // a card closing into the pill comes first: split off it now and the bubble would stick out of its corner
        if (!out || corner <= radius * 1.2f) split.advance(dt, if (out) Motion.SPLIT else Motion.MERGE)
        press.advance(dt, Motion.PRESS)
        pop.advance(dt, Motion.CONTENT)
        if (split.settled(0.005f) && press.settled(0.005f) && pop.settled(0.005f)) { split.snap(); press.snap(); pop.snap(); clock.end() }
        place()
    }

    private fun place() {
        body.alpha = pop.value.coerceIn(0f, 1f)
        body.scaleX = 0.7f + 0.3f * pop.value; body.scaleY = body.scaleX
        val s = split.value
        val r = radius
        if (r <= 0f) return // no size yet: 0 / 0 below is a NaN scale, which throws
        visibility = if (s <= 0.01f && !out) INVISIBLE else VISIBLE
        // inside, it sits in the pill's rounded end: never outside a card's wider corner while that grows over it
        val inX = edge - corner
        val outX = edge + dp(BUBBLE_GAP) + r
        var x = inX + (outX - inX) * s
        val screen = (parent as? View)?.width ?: 0
        if (screen > 0) x = min(x, screen - r) // the pill's edge runs right as a card opens: don't ride it off the screen
        val outY = min(corner, r)
        translationX = x - r
        translationY = corner + (outY - corner) * s - r
        // no bigger than the pill it hangs on, which may itself be growing out of the camera or closing into it
        val k = min(1f, corner / r) * (0.7f + 0.3f * min(s, 1f)) * press.value
        scaleX = k; scaleY = k
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
}
