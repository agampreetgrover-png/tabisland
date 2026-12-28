package com.tabisland

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Handler
import android.os.PowerManager
import android.os.Vibrator
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout

/** The buttons of the idle island's strip, in order. */
enum class Tool { TORCH, RINGER, BLUETOOTH, DND, RECORDER }

/** What the strip's buttons show. [ringer] is an AudioManager.RINGER_MODE_*. */
data class ToolsState(val torch: Boolean, val ringer: Int, val bluetooth: Boolean, val dnd: Boolean, val recorder: Boolean) {
    companion object { val DEMO = ToolsState(torch = true, ringer = AudioManager.RINGER_MODE_NORMAL, bluetooth = true, dnd = false, recorder = true) }
}

/**
 * Ring → vibrate → silent → ring. Entering and leaving silent needs Do Not Disturb access ([canSilence]): without it silent
 * is skipped, so the strip never leads into a mode it can't leave. Null: silent was set elsewhere, and only access gets out.
 */
fun nextRinger(mode: Int, canSilence: Boolean, canVibrate: Boolean): Int? = when (mode) {
    AudioManager.RINGER_MODE_SILENT -> if (canSilence) AudioManager.RINGER_MODE_NORMAL else null
    AudioManager.RINGER_MODE_NORMAL -> when {
        canVibrate -> AudioManager.RINGER_MODE_VIBRATE
        canSilence -> AudioManager.RINGER_MODE_SILENT
        else -> AudioManager.RINGER_MODE_NORMAL
    }
    else -> if (canSilence) AudioManager.RINGER_MODE_SILENT else AudioManager.RINGER_MODE_NORMAL
}

/**
 * The ringer to show. While Do Not Disturb is on Android tells apps "silent" whatever the phone is set to ([real]), except
 * that [ours], a silent set from the strip, is one: Android turns Do Not Disturb on with it.
 */
fun ringerShown(told: Int, real: Int, dnd: Boolean, ours: Boolean) = if (dnd && !ours) real else told

/** What TalkBack says for a button: what it is and how it is now. */
fun toolLabel(t: Tool, s: ToolsState): String {
    fun state(on: Boolean) = if (on) "on" else "off"
    return when (t) {
        Tool.TORCH -> "Flashlight, ${state(s.torch)}"
        Tool.RINGER -> "Ringer, " + when (s.ringer) {
            AudioManager.RINGER_MODE_SILENT -> "silent"; AudioManager.RINGER_MODE_VIBRATE -> "vibrate"; else -> "ring"
        }
        Tool.BLUETOOTH -> "Bluetooth settings, Bluetooth is ${state(s.bluetooth)}" // it opens a page, it doesn't switch
        Tool.DND -> "Do Not Disturb, ${state(s.dnd)}"
        Tool.RECORDER -> "Open Recorder"
    }
}

/** Reads and changes what the strip's buttons stand for. The flashlight's state and off switch are the service's. */
internal class Tools(private val ctx: Context, private val handler: Handler, private val open: (Intent) -> Unit) {
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val notes = ctx.getSystemService(NotificationManager::class.java)
    private val recorder get() = ctx.packageManager.getLaunchIntentForPackage(RECORDER_APP)
    private var silenced = false // silent was set here
        get() = field && audio.ringerMode == AudioManager.RINGER_MODE_SILENT
    private var asked = false // the last Do Not Disturb state asked for

    fun state(recorderOn: Boolean) = ToolsState(
        torch = Island.ongoing("torch") != null,
        ringer = ringerShown(audio.ringerMode, Settings.Global.getInt(ctx.contentResolver, Settings.Global.MODE_RINGER, audio.ringerMode),
            isDnd(notes.currentInterruptionFilter), silenced),
        bluetooth = Settings.Global.getInt(ctx.contentResolver, Settings.Global.BLUETOOTH_ON, 0) != 0,
        dnd = isDnd(notes.currentInterruptionFilter),
        recorder = recorderOn && recorder != null)

    fun torchOn() {
        val cameras = ctx.getSystemService(CameraManager::class.java)
        try {
            cameras.cameraIdList.firstOrNull { cameras.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
                ?.let { cameras.setTorchMode(it, true) }
        } catch (e: Exception) { // CameraAccessException / IllegalArgumentException: camera busy or gone
            Log.w("TabIsland", "could not turn the torch on", e)
        }
    }

    fun ringer() {
        // any change would end a Do Not Disturb that isn't ours: the phone's own page can do it without
        if (isDnd(notes.currentInterruptionFilter) && !silenced) return open(Intent(Settings.ACTION_SOUND_SETTINGS))
        val next = nextRinger(audio.ringerMode, notes.isNotificationPolicyAccessGranted, ctx.getSystemService(Vibrator::class.java).hasVibrator())
        try { if (next != null) { audio.ringerMode = next; silenced = next == AudioManager.RINGER_MODE_SILENT; return } } catch (e: SecurityException) { Log.w("TabIsland", "ringer", e) }
        open(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
    }

    /**
     * Asks as the notification listener, which needs no further access. Since Android 15 that switches only a mode of our
     * own: one the user started elsewhere stays on, and then the system's page is where to end it.
     */
    fun dnd() {
        asked = !isDnd(notes.currentInterruptionFilter)
        val ask = Island.askDnd ?: return open(Intent(ZEN_SETTINGS))
        ask(asked)
        handler.removeCallbacks(check)
        handler.postDelayed(check, 700)
    }

    private val check = Runnable {
        // locked or put away since the tap: a settings page, or a PIN prompt for it, would come out of nowhere
        val away = ctx.getSystemService(KeyguardManager::class.java).isKeyguardLocked || !ctx.getSystemService(PowerManager::class.java).isInteractive
        if (!away && isDnd(notes.currentInterruptionFilter) != asked) open(Intent(ZEN_SETTINGS))
    }

    fun record() { recorder?.let(open) }

    companion object {
        private const val RECORDER_APP = "com.google.android.apps.recorder"
        private const val ZEN_SETTINGS = "android.settings.ZEN_MODE_SETTINGS"
    }
}

/** The strip: round buttons in a row, white with a black glyph while on, as on the call card. */
internal class ToolsCard(ctx: Context, make: (Tool) -> ImageView) : LinearLayout(ctx) {
    private val buttons = Tool.entries.associateWith(make)
    private val density = resources.displayMetrics.density
    private fun dp(v: Int) = (v * density + 0.5f).toInt()

    init {
        gravity = Gravity.CENTER_HORIZONTAL
        // each in a frame of its own: the card fades its rows in, the button dims itself under the finger
        for (b in buttons.values) addView(FrameLayout(ctx).apply {
            b.background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
            addView(b, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }, LayoutParams(dp(SIZE), dp(SIZE)).apply { marginStart = dp(GAP / 2); marginEnd = dp(GAP / 2) })
    }

    fun bind(s: ToolsState) {
        for ((t, b) in buttons) {
            val on = when (t) {
                Tool.TORCH -> s.torch
                Tool.RINGER -> s.ringer != AudioManager.RINGER_MODE_NORMAL
                Tool.BLUETOOTH -> s.bluetooth
                Tool.DND -> s.dnd
                Tool.RECORDER -> false
            }
            b.setImageResource(when (t) {
                Tool.TORCH -> R.drawable.ic_flashlight
                Tool.RINGER -> when (s.ringer) {
                    AudioManager.RINGER_MODE_SILENT -> R.drawable.ic_bell_off
                    AudioManager.RINGER_MODE_VIBRATE -> R.drawable.ic_vibrate
                    else -> R.drawable.ic_bell
                }
                Tool.BLUETOOTH -> R.drawable.ic_tool_bluetooth
                Tool.DND -> R.drawable.ic_tool_dnd
                Tool.RECORDER -> R.drawable.ic_tool_recorder
            })
            b.imageTintList = ColorStateList.valueOf(if (on) Color.BLACK else WHITE)
            (b.background as GradientDrawable).setColor(if (on) WHITE else 0x26FFFFFF)
            b.contentDescription = toolLabel(t, s)
        }
        (buttons.getValue(Tool.RECORDER).parent as View).visibility = if (s.recorder) VISIBLE else GONE
    }

    /** Only as wide as its buttons: a strip, not a full card. */
    fun naturalWidth() = paddingLeft + paddingRight + (0 until childCount).count { getChildAt(it).visibility == VISIBLE } * dp(SIZE + GAP)

    companion object {
        const val SIZE = 48
        private const val GAP = 12
    }
}
