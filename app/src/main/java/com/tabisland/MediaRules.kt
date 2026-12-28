package com.tabisland

/**
 * Decides when a song is worth announcing. Fed every render with what the player says; true means "new, show it".
 * It remembers the last song of each app, so going back and forth between two players isn't news every time.
 */
internal class SongNews {
    private class Heard(var title: String, var artist: String, var since: Long, var until: Long)
    private val heard = HashMap<String, Heard>()
    private var playing: String? = null // the app that was playing at the last look
    private var starting = true

    fun next(pkg: String?, title: String, artist: String, isPlaying: Boolean, now: Long): Boolean {
        // no title yet: the player is still filling in its metadata, the look that has one decides
        if (isPlaying && title.isBlank()) return false
        playing?.let { heard[it]?.until = now }
        playing = if (isPlaying) pkg else null
        val first = starting
        starting = false
        if (!isPlaying || pkg == null) return false
        val h = heard[pkg] ?: run {
            heard[pkg] = Heard(title, artist, now, now)
            return !first // first look after the service starts: don't announce what was already playing
        }
        val back = now - h.until >= BREAK_MS // music again after a real break; a short pause isn't one
        h.until = now
        // the artist often arrives a moment after the title: still the same song
        if (sameTrack(h.title, h.artist, title, artist)) {
            if (artist.isNotBlank()) h.artist = artist
            return back
        }
        // a title replaced at once is one change in several steps (a browser's page name, then the song), or a
        // scrolling title: the card from the first is still up and just updates
        val steps = now - h.since < STEP_MS
        h.title = title; h.artist = artist; h.since = now
        return back || !steps
    }

    private companion object {
        const val BREAK_MS = 60_000L
    }
}

/** A title replaced sooner than this is one change in several steps, or a scrolling title. */
internal const val STEP_MS = 2_000L

/** Still the same song: the artist often arrives a moment after the title. */
internal fun sameTrack(title: String, artist: String, newTitle: String, newArtist: String) =
    title == newTitle && (artist == newArtist || artist.isBlank() || newArtist.isBlank())

private val LOCAL = setOf("content", "android.resource", "file")

/** An art link that can be opened without the internet (http and https never can: there is no permission for it). */
internal fun isLocalArt(uri: String?) = uri != null && ':' in uri && uri.substringBefore(':').lowercase() in LOCAL

/** Whether a media notification titled [note] is about the song [title]; it may lag a song behind, picture included. */
internal fun sameSong(note: String, title: String) = note.isBlank() ||
    title.isNotBlank() && (note.contains(title, ignoreCase = true) || title.contains(note, ignoreCase = true))

// shortcut: English words only; players' action ids are in English even when the title is localized. Taking a like back
// counts too: players rename the button once a song is liked, and it must stay to undo it
private val LIKE = Regex("""\b((un ?)?(like|favou?rite|fav|heart|love)|thumbs? ?up)\b|\b(add|save|remove|delete)\b.*\b(liked|loved|favou?rites|library|collection)\b""")
private val NOT_LIKE = Regex("""\b(dislike|undo|down|play|shuffle|radio|more|similar|show|open|view)\b""")

/** Whether a player's button means "like this song" or takes that back, by its action id and its title. */
internal fun isLike(id: String?, title: String?): Boolean {
    // the id's last part only: "com.lovemusic.NEXT" is no like
    val names = listOf(id.orEmpty().substringAfterLast('.'), title.orEmpty()).map {
        it.replace(Regex("(?<=[a-z])(?=[A-Z])"), " ").lowercase().replace(Regex("[^a-z]+"), " ")
    }
    return names.any(LIKE::containsMatchIn) && names.none(NOT_LIKE::containsMatchIn)
}

// mid-tone and saturated: visible on black, and the accent taken from the drawn cover keeps its hue
private val COVERS = intArrayOf(0xFFE5484D.toInt(), 0xFFE8743B.toInt(), 0xFFD9A514.toInt(), 0xFF3FA65C.toInt(),
    0xFF1FA3A3.toInt(), 0xFF3B82E8.toInt(), 0xFF7C5CE0.toInt(), 0xFFD1509B.toInt())

/** The drawn cover's colour: always the same for the same [song]. */
internal fun coverColor(song: String): Int {
    val h = song.hashCode()
    return COVERS[Math.floorMod(h xor (h ushr 16), COVERS.size)]
}
