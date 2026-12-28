package com.tabisland

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder.AudioSource
import android.os.Handler
import android.os.SystemClock
import android.provider.Settings

/** LiveSignals' key in Island's ongoing list: MediaListener keeps it when it clears its own. */
const val PRIVACY = "privacy"

// hidden constants (TetheringManager): the broadcast is sticky, protected and needs no permission, whereas
// WIFI_AP_STATE_CHANGED isn't sticky and needs ACCESS_WIFI_STATE since Android 12L
private const val TETHER_STATE_CHANGED = "android.net.conn.TETHER_STATE_CHANGED"
private const val EXTRA_ACTIVE_TETHER = "tetherArray"

/**
 * The hotspot / microphone / camera pill. Presence only: the camera is never opened and no audio is read, so no
 * permission is needed. Android tells an ordinary app that something is in use, not which app uses it.
 */
class LiveSignals(private val ctx: Context, private val handler: Handler, private val changed: () -> Unit) {
    private val cameras = HashSet<String>()
    private val use = PrivacyUse()
    private var shown = emptyList<Signal>()
    private val recheck = Runnable { changed() }

    private val camera = object : CameraManager.AvailabilityCallback() {
        // called for every camera on registering, so one already in use is picked up
        override fun onCameraUnavailable(cameraId: String) { cameras += cameraId; cameraChanged() }
        override fun onCameraAvailable(cameraId: String) { cameras -= cameraId; cameraChanged() }
    }
    private fun cameraChanged() { use.camera(cameras.isNotEmpty(), SystemClock.elapsedRealtime()); changed() }

    private val mic = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
            use.mic(configs.any { micInUse(it.clientAudioSource, it.isClientSilenced) }, SystemClock.elapsedRealtime())
            changed()
        }
    }

    private val tether = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { use.hotspot = isHotspot(i.getStringArrayListExtra(EXTRA_ACTIVE_TETHER)); changed() }
    }

    fun start() {
        ctx.getSystemService(CameraManager::class.java).registerAvailabilityCallback(camera, handler)
        val audio = ctx.getSystemService(AudioManager::class.java)
        audio.registerAudioRecordingCallback(mic, handler)
        mic.onRecordingConfigChanged(audio.activeRecordingConfigurations)
        @SuppressLint("InlinedApi") val exported = Context.RECEIVER_EXPORTED // a plain number, which Android 12 ignores
        ctx.registerReceiver(tether, IntentFilter(TETHER_STATE_CHANGED), exported)
    }

    fun stop() {
        ctx.getSystemService(CameraManager::class.java).unregisterAvailabilityCallback(camera)
        ctx.getSystemService(AudioManager::class.java).unregisterAudioRecordingCallback(mic)
        ctx.unregisterReceiver(tether)
        handler.removeCallbacks(recheck)
        cameras.clear(); shown = emptyList() // a restart must show again what is still in use
        Island.removeOngoing(PRIVACY)
    }

    /** Called on every render, as what may show also depends on the lock, a call and a recording. Cheap when nothing changed. */
    fun refresh(locked: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val on = use.visible(now, locked, micExpected = Island.call != null || Island.hasOngoing("record"))
        handler.removeCallbacks(recheck)
        use.nextCheck(now)?.let { handler.postDelayed(recheck, it) }
        if (on == shown) return
        val news = on.any { it !in shown }
        shown = on
        val first = on.firstOrNull() ?: return Island.removeOngoing(PRIVACY)
        val words = on.joinToString(" · ") { it.word }
        // which app it is only the system knows: a tap opens its privacy dashboard, or the hotspot's own page
        val page = if (first == Signal.HOTSPOT) "android.settings.TETHER_SETTINGS" else Settings.ACTION_PRIVACY_SETTINGS
        val open = PendingIntent.getActivity(ctx, 0, Intent(page).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        Island.putOngoing(Ongoing(PRIVACY, "privacy", "", words, ctx.tinted(first.icon, GREEN), GREEN, null, 0, null, open,
            label = "In use: " + on.joinToString(", ") { it.spoken }, still = on == listOf(Signal.HOTSPOT)), news)
    }
}

/** Most sensitive first: the first one's icon is the pill's. */
internal enum class Signal(val word: String, val spoken: String, val icon: Int) {
    CAMERA("Camera", "camera", R.drawable.ic_live_camera),
    MIC("Mic", "microphone", R.drawable.ic_live_mic),
    HOTSPOT("Hotspot", "Wi-Fi hotspot", R.drawable.ic_live_hotspot),
}

/** When the camera and mic went into use, and which of it is worth showing. Times are elapsedRealtime. */
internal class PrivacyUse {
    private var cameraAt: Long? = null
    private var micAt: Long? = null
    private var wasLocked = false
    private var wasExpected = false
    var hotspot = false

    fun camera(on: Boolean, now: Long) { cameraAt = if (on) cameraAt ?: now else null }
    fun mic(on: Boolean, now: Long) { micAt = if (on) micAt ?: now else null }

    fun visible(now: Long, locked: Boolean, micExpected: Boolean): List<Signal> {
        // face unlock holds the front camera until just after the keyguard goes: start counting afresh from there
        if (wasLocked && !locked) { cameraAt = cameraAt?.let { now }; micAt = micAt?.let { now } }
        wasLocked = locked
        // a call's or recording's notification may go a moment before the app lets go of the mic
        if (wasExpected && !micExpected) micAt = micAt?.let { now }
        wasExpected = micExpected
        fun on(since: Long?) = !locked && since != null && now - since >= SETTLE_MS
        return listOfNotNull(
            Signal.CAMERA.takeIf { on(cameraAt) },
            Signal.MIC.takeIf { on(micAt) && !micExpected },
            Signal.HOTSPOT.takeIf { hotspot },
        )
    }

    /** Milliseconds until a use too short to show yet will have lasted long enough. */
    fun nextCheck(now: Long): Long? =
        listOfNotNull(cameraAt, micAt).map { SETTLE_MS - (now - it) }.filter { it > 0 }.minOrNull()

    companion object { const val SETTLE_MS = 1500L }
}

/**
 * Something is really listening through the microphone: not the always-on hotword or dictation, not a capture of what
 * the phone itself plays (REMOTE_SUBMIX), and not a client Android has muted.
 */
internal fun micInUse(source: Int, silenced: Boolean) = !silenced && source !in NOT_MIC
private val NOT_MIC = setOf(AudioSource.VOICE_RECOGNITION, AudioSource.REMOTE_SUBMIX,
    1997, 1998, 1999, 2000) // hidden: ECHO_REFERENCE, RADIO_TUNER, HOTWORD, ULTRASOUND

/** A Wi-Fi interface is being shared; USB (rndis0) and Bluetooth (bt-pan) tethering aren't a hotspot. */
internal fun isHotspot(ifaces: List<String>?) = ifaces.orEmpty().any { WIFI_AP.matches(it) }
private val WIFI_AP = Regex("""(ap_br_)?(wlan|softap)\d+""") // AOSP's config_tether_wifi_regexs
