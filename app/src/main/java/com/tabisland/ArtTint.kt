package com.tabisland

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import androidx.palette.graphics.Palette
import java.util.WeakHashMap
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/** The colour of a piece of album art, worked out off the main thread and remembered for as long as the bitmap lives. */
object ArtTint {
    private val known = WeakHashMap<Bitmap, Int>() // Bitmap has identity equality; main thread only
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "art-tint").apply { isDaemon = true } }

    fun known(b: Bitmap): Int? = known[b]

    /** Calls [done] on the main thread, with null when the art has no colour to give (unreadable or recycled). */
    fun load(b: Bitmap, done: (Int?) -> Unit) = worker.execute {
        val c = try {
            // a HARDWARE bitmap (common from MediaMetadata) can't be read directly
            val soft = if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) else b
            val p = Palette.from(soft).generate()
            if (soft !== b) soft.recycle()
            pickTint(p.vibrantSwatch?.rgb, p.lightVibrantSwatch?.rgb, p.dominantSwatch?.rgb)
        } catch (e: RuntimeException) { null // recycled meanwhile, or the copy failed (returns null)
        } catch (e: OutOfMemoryError) { null } // no colour beats a crashed service
        main.post { if (c != null) known[b] = c; done(c) }
    }
}

/** Vibrant first, as it is what the eye takes from a cover; a dominant colour is often just its background. */
fun pickTint(vibrant: Int?, lightVibrant: Int?, dominant: Int?): Int? = (vibrant ?: lightVibrant ?: dominant)?.let(::readable)

/** [c] with its hue kept, bright enough to read on the black island: at least 4.5:1. */
fun readable(c: Int): Int {
    var r = (c shr 16 and 0xFF).toFloat(); var g = (c shr 8 and 0xFF).toFloat(); var b = (c and 0xFF).toFloat()
    val top = max(r, max(g, b))
    if (top < 1f) return WHITE // black has no hue to keep
    val k = max(1f, 0.9f * 255f / top)
    r *= k; g *= k; b *= k
    // blue is dark even at full brightness: towards white until it reads
    while (luminance(r, g, b) < 0.175f) { r += (255f - r) * 0.1f; g += (255f - g) * 0.1f; b += (255f - b) * 0.1f }
    return (0xFF shl 24) or (r.roundToInt() shl 16) or (g.roundToInt() shl 8) or b.roundToInt()
}

/** WCAG relative luminance of 0..255 channels. */
fun luminance(r: Float, g: Float, b: Float): Float {
    fun lin(v: Float) = (v / 255f).let { if (it <= 0.04045f) it / 12.92f else ((it + 0.055f) / 1.055f).pow(2.4f) }
    return 0.2126f * lin(r) + 0.7152f * lin(g) + 0.0722f * lin(b)
}
