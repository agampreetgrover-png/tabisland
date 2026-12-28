package com.tabisland

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.max

// MainActivity's palette
private const val INK = 0xFF000000.toInt()
private const val BASALT = 0xFF161618.toInt()
private const val SEAM = 0xFF2A2A2E.toInt()
private const val PUMICE = 0xFF9E9EA6.toInt()
private const val BONE = 0xFFF4F4F1.toInt()
private const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
private const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT

/** What the island noticed lately ([Recent]). Opened from the settings, or by a long press on the idle island. */
class RecentActivity : Activity() {
    private val density by lazy { resources.displayMetrics.density }
    private fun dp(v: Int) = (v * density).toInt()
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var list: LinearLayout
    private lateinit var empty: TextView
    private lateinit var clear: View
    // "5 min ago" moves on while the screen is open
    private val refresh = object : Runnable { override fun run() { fill(); handler.removeCallbacks(this); handler.postDelayed(this, 30_000) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        // callers' names stay out of the recent apps picture; before Android 13 only a secure window does that
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false) else window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(BASALT); cornerRadius = dp(24).toFloat() }
            clipToOutline = true
            if (Build.VERSION.SDK_INT >= 35) contentSensitivity = View.CONTENT_SENSITIVITY_SENSITIVE // nor while sharing the screen
        }
        empty = text("Nothing yet. Calls, timers, alarms, deliveries and notifications will show up here.", 15f, PUMICE).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(56), dp(24), dp(56))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            background = GradientDrawable().apply { setColor(BASALT); cornerRadius = dp(24).toFloat() }
        }
        clear = text("Clear Log", 15f, BONE, 500).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            val shape = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(BASALT) }
            background = RippleDrawable(ColorStateList.valueOf(0x24FFFFFF), shape, shape)
            isClickable = true
            setOnClickListener { Recent.clear(); announceEmpty() }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info); info.className = Button::class.java.name
                }
            }
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text("Recent activity", 30f, BONE, 600).apply { letterSpacing = -0.02f; setPadding(dp(16), 0, dp(16), 0); isAccessibilityHeading = true })
            addView(text("The last 20 things the island noticed: who or which app, and when. Never what a message said. " +
                "It is kept only while Tab Island runs, so a restart clears it.", 13f, PUMICE).apply { setPadding(dp(16), dp(8), dp(16), dp(20)) })
            addView(list, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(empty, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(clear, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(16); gravity = Gravity.CENTER_HORIZONTAL })
        }
        setContentView(ScrollView(this).apply {
            id = R.id.scroll
            setBackgroundColor(INK)
            isVerticalScrollBarEnabled = false
            addView(col)
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(0, bars.top, 0, 0)
                col.setPadding(dp(16) + bars.left, dp(28), dp(16) + bars.right, bars.bottom + dp(32))
                insets
            }
        })
    }

    override fun onResume() { super.onResume(); Recent.onChange = { fill() }; refresh.run() }
    override fun onPause() { Recent.onChange = null; handler.removeCallbacks(refresh); super.onPause() }

    // the button that was focused is gone: TalkBack finds its own way on, and says what replaced the list (a live region, set anew)
    private fun announceEmpty() { empty.text = empty.text }

    private fun fill() {
        val now = System.currentTimeMillis()
        val events = Recent.events
        list.visibility = if (events.isEmpty()) View.GONE else View.VISIBLE
        clear.visibility = list.visibility
        empty.visibility = if (events.isEmpty()) View.VISIBLE else View.GONE
        // rows are kept and refilled: TalkBack's focus and a scroll survive an update
        while (list.childCount > events.size) list.removeViewAt(list.childCount - 1)
        while (list.childCount < events.size) list.addView(Row())
        events.forEachIndexed { i, e -> (list.getChildAt(i) as Row).bind(e, now, first = i == 0) }
    }

    /** [icon | name / what happened | when] */
    private inner class Row : LinearLayout(this) {
        private val seam = View(context).apply { setBackgroundColor(SEAM) }
        private val icon = ImageView(context)
        private val title = text("", 16f, BONE, 500)
        private val sub = text("", 13f, PUMICE)

        init {
            orientation = VERTICAL
            addView(seam, LayoutParams(MATCH, max(1, dp(1) / 2)).apply { marginStart = dp(58) })
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(64)
                setPadding(dp(16), dp(12), dp(16), dp(12))
                addView(icon, LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(18) })
                addView(LinearLayout(context).apply { orientation = VERTICAL; addView(title); addView(sub) }, LayoutParams(0, WRAP, 1f))
            })
            isScreenReaderFocusable = true // read as one line
        }

        fun bind(e: Event, now: Long, first: Boolean) {
            seam.visibility = if (first) View.GONE else View.VISIBLE
            icon.setImageResource(e.kind.icon)
            icon.imageTintList = ColorStateList.valueOf(e.kind.color)
            title.text = e.title
            // in the same line as the kind, not a column of its own: a large font wraps instead of squeezing the name
            sub.text = "${e.text} · ${ago(now, e.at)}"
            contentDescription = "${e.title}, ${e.text.replace(" · ", ", ")}, ${ago(now, e.at)}"
        }
    }

    private fun text(s: String, size: Float, color: Int, w: Int = 400) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); typeface = Typeface.create(Typeface.DEFAULT, w, false)
        setLineSpacing(0f, 1.15f)
    }
}
