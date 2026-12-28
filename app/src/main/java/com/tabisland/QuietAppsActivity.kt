package com.tabisland

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import kotlin.concurrent.thread

// the settings screen's colours
private const val INK = 0xFF000000.toInt()
private const val BASALT = 0xFF161618.toInt()
private const val PUMICE = 0xFF9E9EA6.toInt()
private const val BONE = 0xFFF4F4F1.toInt()
private const val TRACK = 0xFF6E6E76.toInt()
private const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
private const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT

/** Chooses the apps the island stays out of: every app with a launcher icon, the chosen ones first, with a search. */
class QuietAppsActivity : Activity() {
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private val prefs by lazy { getSharedPreferences(Prefs.FILE, MODE_PRIVATE) }
    private val chosen by lazy { HashSet(prefs.getStringSet(QUIET_APPS, null).orEmpty()) } // a copy: the prefs' own set mustn't change
    private var apps: List<AppRow>? = null // null while loading
    private var rows = emptyList<AppRow>()
    private val icons = HashMap<String, Drawable>()
    private lateinit var search: EditText
    private lateinit var list: ListView
    private lateinit var empty: TextView
    private val iconSize by lazy { dp(36) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        val title = text("Quiet apps", 30f, BONE, 600).apply { letterSpacing = -0.02f; setPadding(dp(16), 0, dp(16), 0); isAccessibilityHeading = true }
        val intro = text("The island hides in these apps, so a tap near the camera stays a tap in the app. Android shows calls and pop-ups instead.",
            15f, PUMICE).apply { setPadding(dp(16), dp(6), dp(16), 0) }
        search = EditText(this).apply {
            hint = "Search apps"
            textSize = 16f; setTextColor(BONE); setHintTextColor(PUMICE); typeface = weight(400)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            isSingleLine = true
            minHeight = dp(52)
            setPadding(dp(18), dp(8), dp(18), dp(8))
            background = GradientDrawable().apply { setColor(BASALT); cornerRadius = dp(26).toFloat() }
            setText(state?.getString("query").orEmpty())
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { filter(); list.setSelection(0) }
            })
        }
        empty = text("", 15f, PUMICE).apply {
            gravity = Gravity.CENTER; setPadding(dp(16), dp(32), dp(16), dp(32)); visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        list = ListView(this).apply {
            divider = null
            isVerticalScrollBarEnabled = false
            selector = GradientDrawable() // the rows have their own ripple
            clipToPadding = false
            adapter = this@QuietAppsActivity.adapter
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(INK)
            isFocusableInTouchMode = true // takes the first focus: the keyboard waits until the search is tapped
            addView(title); addView(intro)
            addView(search, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(18); bottomMargin = dp(12) })
            addView(empty, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(list, LinearLayout.LayoutParams(MATCH, 0, 1f))
            setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val ime = insets.getInsets(WindowInsets.Type.ime()).bottom
                setPadding(dp(16) + bars.left, bars.top + dp(if (ime > 0) 12 else 28), dp(16) + bars.right, ime)
                list.setPadding(0, 0, 0, dp(32) + if (ime > 0) 0 else bars.bottom)
                // with a keyboard up, a large font would leave the results no room
                for (v in listOf(title, intro)) v.visibility = if (ime > 0) View.GONE else View.VISIBLE
                insets
            }
        }
        setContentView(root)
        load()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("query", search.text.toString())
    }

    /** Names first, so the list is up at once; the icons, slower to load, follow one by one. */
    private fun load() {
        val pm = packageManager
        val first = HashSet(chosen)
        thread(name = "apps") {
            val found = try {
                @Suppress("DEPRECATION") // the flags object is API 33
                pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                    .map { it.activityInfo.applicationInfo }.distinctBy { it.packageName }.filter { it.packageName != packageName }
                    .map { AppRow(it.packageName, pm.getApplicationLabel(it).toString()) }
            } catch (e: RuntimeException) { emptyList() } // too many apps for one binder call
            val sorted = sortApps(found, first)
            runOnUiThread { if (!isDestroyed) { apps = sorted; filter() } }
            for (a in sorted) {
                if (isDestroyed) return@thread
                val icon = icon(pm, a.pkg) ?: continue
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    icons[a.pkg] = icon
                    for (i in 0 until list.childCount) (list.getChildAt(i) as? Switch)?.let { if (it.tag == a.pkg) face(it, a.pkg) }
                }
            }
        }
    }

    /** Drawn once at the size it shows at: a hundred adaptive icons would keep their full layers in memory. */
    private fun icon(pm: PackageManager, pkg: String): Drawable? = try {
        val b = Bitmap.createBitmap(iconSize, iconSize, Bitmap.Config.ARGB_8888)
        pm.getApplicationIcon(pkg).apply { setBounds(0, 0, iconSize, iconSize) }.draw(Canvas(b))
        BitmapDrawable(resources, b)
    } catch (e: Exception) { null } // uninstalled meanwhile, or a broken icon

    private fun filter() {
        val all = apps ?: return
        val query = search.text.toString()
        rows = searchApps(all, query)
        empty.text = if (all.isEmpty()) "Couldn't load your apps. Go back and try again." else "No app called “${query.trim()}”."
        empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private fun choose(pkg: String, on: Boolean) {
        if (on) chosen += pkg else chosen -= pkg
        prefs.edit().putStringSet(QUIET_APPS, HashSet(chosen)).apply() // a new set each time: prefs compare with the old one
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(i: Int) = rows[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, old: View?, parent: ViewGroup): View = (old as? Switch ?: row()).apply {
            val app = rows[i]
            setOnCheckedChangeListener(null) // it is still the last app's
            tag = app.pkg
            text = app.label
            isChecked = app.pkg in chosen
            jumpDrawablesToCurrentState() // a recycled row mustn't slide its switch
            face(this, app.pkg)
            background = slab(first = i == 0, last = i == rows.lastIndex)
            setOnCheckedChangeListener { _, on -> choose(app.pkg, on) }
        }
    }

    private fun face(row: Switch, pkg: String) {
        // an empty one of the same size, so names don't jump when icons arrive
        val d = icons[pkg] ?: GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFF2A2A2E.toInt()) }
        d.setBounds(0, 0, iconSize, iconSize)
        row.setCompoundDrawablesRelative(d, null, null, null)
    }

    /** One row of the rounded group: the list recycles its rows, so each brings its own part of the slab. */
    private fun slab(first: Boolean, last: Boolean): Drawable {
        val r = dp(24).toFloat()
        val a = if (first) r else 0f
        val b = if (last) r else 0f
        val shape = GradientDrawable().apply { setColor(BASALT); cornerRadii = floatArrayOf(a, a, a, a, b, b, b, b) }
        return RippleDrawable(ColorStateList.valueOf(0x24FFFFFF), shape, shape)
    }

    /** The settings screen's switch row, with the app's icon in front of its name. */
    private fun row() = Switch(this).apply {
        textSize = 16f; setTextColor(BONE); typeface = weight(400)
        minHeight = dp(64)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        compoundDrawablePadding = dp(14)
        layoutParams = ViewGroup.LayoutParams(MATCH, WRAP)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        trackDrawable = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setSize(dp(52), dp(32)); color = ColorStateList(states, intArrayOf(BONE, TRACK)) }
        thumbDrawable = InsetDrawable(GradientDrawable().apply { shape = GradientDrawable.OVAL; setSize(dp(24), dp(24)); setColor(INK) }, dp(4))
        thumbTintList = null; trackTintList = null
        switchMinWidth = dp(52)
    }

    private fun weight(w: Int) = Typeface.create(Typeface.DEFAULT, w, false)

    private fun text(s: String, size: Float, color: Int, w: Int = 400) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); typeface = weight(w); setLineSpacing(0f, 1.15f)
    }
}
