package com.tabisland

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.PowerManager
import kotlin.math.abs

private const val FAST_WATTS = 15f // into the battery: a plain 5 V / 3 A charger stays below it
private const val FAST_CHARGER_WATTS = 20f // what the charger offers, Android's own mark for "charging rapidly"

/**
 * The battery current in µA whatever the phone reports: signs differ, and some give mA. The charge [counter] is in the same
 * unit (µAh or mAh), which settles a small number. Null when there is no telling.
 */
fun microAmps(now: Int, counter: Int): Long? {
    if (now == 0 || now == Int.MIN_VALUE) return null
    val a = abs(now.toLong())
    return when {
        a >= 10_000 -> a // as mA that would be 10 A
        counter in 1 until 100_000 -> a * 1000
        counter >= 100_000 -> a
        else -> null
    }
}

/** Power in watts from [milliVolts] and [microAmps]; null when either is missing or can't be right. */
fun watts(milliVolts: Int, microAmps: Long?): Float? =
    if (microAmps == null || milliVolts !in 2_500..25_000) null else (milliVolts / 1e3 * microAmps / 1e6).toFloat()

/** [measured] is what the battery takes now, [offered] what the charger can give: near full even a fast one only trickles. */
fun isFast(measured: Float?, offered: Float?) = (measured ?: 0f) >= FAST_WATTS || (offered ?: 0f) >= FAST_CHARGER_WATTS

/** "42m", "1h 5m"; null for an unknown time (Android says −1) or one too long to be true. */
fun timeToFull(ms: Long): String? {
    if (ms <= 0 || ms >= 24 * 3_600_000L) return null
    val m = ((ms + 59_999) / 60_000).toInt()
    return if (m < 60) "${m}m" else "${m / 60}h" + if (m % 60 > 0) " ${m % 60}m" else ""
}

/** When the "unplug now" alert is due: once per charge, as the level reaches the limit while plugged in. */
class ChargeLimit {
    private var last: Int? = null
    private var alerted = 0 // the limit it alerted for: another one chosen meanwhile is due again

    /** Plugged in at or above [limit] already, it stays quiet: that was a choice. 0 is off. */
    fun crossed(level: Int, plugged: Boolean, limit: Int): Boolean {
        if (!plugged) { last = null; alerted = 0; return false }
        if (level !in 0..100) return false
        val from = last
        last = level
        if (alerted == limit || limit <= 0 || from == null || from >= limit || level < limit) return false
        alerted = limit
        return true
    }
}

/** The charging pill and the charge limit alert. */
internal class Charging(private val ctx: Context, private val handler: Handler) {
    private val battery = ctx.getSystemService(BatteryManager::class.java)
    private val limit = ChargeLimit()
    private var level = -1
    private var tries = 0
    private var said = ""
    private val poll = Runnable { update() }
    /** The limit alert hasn't been seen yet: the screen was off, or a fullscreen app hid the island. */
    var due = false
        private set

    /** Shows the level at once; the time and the power follow, as the phone takes a few seconds to know them. */
    fun plugged() {
        // read now: the sticky BATTERY_CHANGED may not have arrived yet ("Charging -1%")
        val now = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 } ?: return
        said = ""
        post(now, null, fast = false, ms = 5000)
        tries = 0
        handler.removeCallbacks(poll); handler.postDelayed(poll, 1500)
    }

    private fun update() {
        if (!Island.hasFlash("charge")) return // seen or swiped away: it mustn't come back
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        if (i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) == 0) return
        val charging = i.getIntExtra(BatteryManager.EXTRA_STATUS, 0) == BatteryManager.BATTERY_STATUS_CHARGING
        val now = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 } ?: return
        val time = if (charging && now < 100) timeToFull(try { battery.computeChargeTimeRemaining() } catch (e: RuntimeException) { -1L }) else null
        val measured = watts(i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0), microAmps(
            battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW), battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)))
        // undocumented extras (µA, µV) that Android's own lock screen reads; a phone without them has only the measurement
        val offered = watts(i.getIntExtra("max_charging_voltage", 0) / 1000, i.getIntExtra("max_charging_current", 0).toLong())
        val fast = charging && isFast(measured, offered)
        if (time != null || fast) post(now, time, fast, ms = 3500)
        if (++tries < 4) handler.postDelayed(poll, 1000)
    }

    private fun post(level: Int, time: String?, fast: Boolean, ms: Long) {
        val title = if (fast) "Fast charging" else "Charging"
        val text = time?.let { "$it to full" } ?: "$level%"
        if (title + text == said) return // nothing new: don't keep the pill up for it
        said = title + text
        Island.post(Flash("charge", title, text, icon = ctx.tinted(R.drawable.ic_bolt, GREEN), accent = GREEN, level = level,
            until = System.currentTimeMillis() + ms,
            label = listOfNotNull(title, "$level%", time?.let { spokenTime(it) + " to full" }).joinToString(", ")))
    }

    /** Every battery reading. */
    fun reading(level: Int, plugged: Boolean, limitAt: Int) {
        this.level = level
        if (!plugged) { due = false; handler.removeCallbacks(poll); Island.clearFlashes("charge"); Island.clearFlashes("limit") }
        if (limit.crossed(level, plugged, limitAt)) { due = true; alert() }
    }

    /** From each render: [shown] is the alert on the island, [visible] that someone could see it: not while a call rings, which drops it again. True when it is due its buzz. */
    fun seen(shown: Boolean, visible: Boolean, on: Boolean): Boolean {
        if (!due || !visible || !on || !ctx.getSystemService(PowerManager::class.java).isInteractive) return false
        if (shown) { due = false; return true }
        if (!Island.hasFlash("limit")) alert() // it ran out unseen
        return false
    }

    private fun alert() = Island.post(Flash("limit", "$level% charged", "Unplug", icon = ctx.tinted(R.drawable.ic_bolt, GREEN), accent = GREEN,
        level = level, until = System.currentTimeMillis() + 5000, label = "Battery at $level%, you can unplug now"))
}
