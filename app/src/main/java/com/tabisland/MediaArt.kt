package com.tabisland

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread
import kotlin.math.max

private val BITMAPS = listOf(MediaMetadata.METADATA_KEY_ALBUM_ART, MediaMetadata.METADATA_KEY_ART, MediaMetadata.METADATA_KEY_DISPLAY_ICON)
private val URIS = listOf(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, MediaMetadata.METADATA_KEY_ART_URI, MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)
private const val SETTLE_MS = 700L
private const val SIDE = 512 // the card shows art at 52dp, and blurred behind it

/**
 * The playing song's cover, always from this phone: the player's bitmap, a local link, its notification's picture, or
 * a drawn record. One song's cover is one Bitmap instance (the island compares by identity). Main thread only;
 * [ready] runs when a better answer for the current song may exist.
 */
class MediaArt(private val ctx: Context, private val ready: () -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private var pkg: String? = null
    private var title = ""
    private var artist = ""
    private var turn = 0 // counts songs: a load started for an earlier one is dropped
    private var since = 0L
    private var art: Bitmap? = null
    private var direct = false // art is the player's own bitmap: nothing beats that
    private var viaLinks: List<String>? = null // the links art came from: a notification's picture doesn't beat them
    private var before: Bitmap? = null // the last song's cover, shown until this one's is known
    private var drawn: Bitmap? = null
    private var tried: Any? = null // what the last load was given: the same again would only give the same
    private var loading = false

    /** Null only for the first moment of a player's first song: its art is often on the way, and a drawn cover would flash before it. */
    fun of(pkg: String, title: String, artist: String, m: MediaMetadata?, icon: Icon?): Bitmap? {
        val now = SystemClock.uptimeMillis()
        if (pkg != this.pkg || !sameTrack(this.title, this.artist, title, artist)) {
            val player = pkg == this.pkg
            before = if (player) art ?: drawn ?: before else null
            // a title that scrolls, or arrives in steps, keeps its drawn cover instead of changing colour each time
            if (!player || now - since >= STEP_MS) drawn = null
            this.pkg = pkg; this.title = title; this.artist = artist
            turn++; since = now
            art = null; direct = false; viaLinks = null; tried = null; loading = false
            handler.removeCallbacksAndMessages(null)
            handler.postDelayed({ ready() }, SETTLE_MS)
        } else if (artist.isNotBlank()) this.artist = artist
        val own = BITMAPS.firstNotNullOfOrNull { m?.getBitmap(it) }
        if (own != null) { art = own; direct = true }
        // also with a cover already there: the first picture a notification brings is often a placeholder, or the last song's
        else if (!direct) load(URIS.mapNotNull { k -> m?.getString(k)?.takeIf(::isLocalArt) }, icon)
        return art ?: if (now - since < SETTLE_MS) before else drawn ?: record(coverColor("$pkg\n$title\n$artist")).also { drawn = it }
    }

    /** The listener stopped: nothing is pending, and a load still under way is for no song any more. */
    fun clear() {
        handler.removeCallbacksAndMessages(null)
        turn++
        pkg = null; art = null; direct = false; viaLinks = null; before = null; drawn = null; tried = null; loading = false
    }

    /** What tells an icon from the next: every notification update brings a new object, and Icon has no equals(). */
    private fun sameIcon(i: Icon): Any = when (i.type) {
        Icon.TYPE_RESOURCE -> i.resPackage to i.resId
        Icon.TYPE_URI, Icon.TYPE_URI_ADAPTIVE_BITMAP -> i.uri
        else -> i // a bitmap: only its pixels would tell, load() compares those
    }

    private fun load(links: List<String>, icon: Icon?) {
        val want = links to icon?.let(::sameIcon)
        if (loading || want == tried || links.isEmpty() && icon == null || art != null && viaLinks == links) return
        tried = want
        loading = true
        val turn = turn
        val old = art ?: before
        // a thread each, not a shared one: a player whose provider hangs mustn't block the next song's cover
        thread(name = "art") {
            val linked = links.firstNotNullOfOrNull { read { decode(it) } }
            val b = linked ?: icon?.let { read { decode(it) } }
            // the same picture again keeps its Bitmap: the island compares by identity, and would work out its colour anew
            val same = b != null && old != null && try { b.sameAs(old) } catch (e: RuntimeException) { false }
            handler.post {
                if (turn == this.turn) { // else a newer song took over while this one loaded
                    loading = false
                    if (b != null && !direct) { art = if (same) old else b; viaLinks = if (linked != null) links else null }
                    ready() // also after a miss: a newer notification picture may be waiting its turn
                }
            }
        }
    }

    /** Another app's provider can refuse, vanish or throw anything; no cover is the worst that may come of it. */
    private inline fun read(decode: () -> Bitmap?): Bitmap? =
        try { decode() }
        catch (e: Exception) { Log.d("TabIsland", "art not readable: ${e.javaClass.simpleName}"); null }
        catch (e: OutOfMemoryError) { null }

    private fun decode(uri: String): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, Uri.parse(uri))) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE // the accent colour reads its pixels
            d.setTargetSampleSize(max(1, max(info.size.width, info.size.height) / SIDE))
        }

    private fun decode(icon: Icon): Bitmap? {
        val d = icon.loadDrawable(ctx)?.takeIf { it.intrinsicWidth > 0 && it.intrinsicHeight > 0 } ?: return null
        (d as? BitmapDrawable)?.bitmap?.let { return it }
        return Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).also { d.setBounds(0, 0, 256, 256); d.draw(Canvas(it)) }
    }

    /** A record on a coloured sleeve; few, bold shapes, as the pill shows it at 22dp. */
    private fun record(color: Int): Bitmap {
        val s = 256f
        val mid = s / 2
        val b = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        fun disc(r: Float, fill: Int) { p.color = fill; c.drawCircle(mid, mid, s * r, p) }
        c.drawColor(color)
        disc(0.41f, 0xFF161618.toInt())
        p.color = 0x24FFFFFF // the light a turning record catches, on two opposite sides
        for (from in listOf(-65f, 115f)) c.drawArc(s * 0.09f, s * 0.09f, s * 0.91f, s * 0.91f, from, 40f, true, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = s * 0.008f
        p.color = 0x2EFFFFFF
        for (r in listOf(0.34f, 0.27f)) c.drawCircle(mid, mid, s * r, p)
        p.style = Paint.Style.FILL
        disc(0.17f, color)
        disc(0.035f, 0xFF161618.toInt())
        return b
    }
}
