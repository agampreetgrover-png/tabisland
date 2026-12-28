package com.tabisland

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaArtTest {
    private val yt = "com.google.android.apps.youtube.music"
    private val vlc = "org.videolan.vlc"

    /** A service that has been running for a while with nothing playing. */
    private fun news() = SongNews().apply { next(null, "", "", false, 0) }

    @Test fun anyPlayersNewSongIsAnnouncedOnce() {
        val n = news()
        assertTrue(n.next(yt, "One", "A", true, 1_000))
        assertFalse(n.next(yt, "One", "A", true, 2_000)) // playback ticks
        assertTrue(n.next(yt, "Two", "A", true, 200_000)) // the next track
        assertFalse(n.next(yt, "Two", "A", true, 201_000))
        assertTrue(n.next(yt, "Two", "B", true, 400_000)) // another artist's song of the same name
    }

    @Test fun whatPlaysAtServiceStartIsNotAnnounced() {
        val n = SongNews()
        assertFalse(n.next(yt, "", "", true, 0)) // still blank: the look with a title is the first
        assertFalse(n.next(yt, "One", "A", true, 100))
        assertTrue(n.next(yt, "Two", "A", true, 100_000))
    }

    @Test fun metadataInStepsIsOneSong() {
        val n = news()
        assertFalse(n.next(yt, "", "", true, 1_000))
        assertTrue(n.next(yt, "One", "", true, 1_100))
        assertFalse(n.next(yt, "One", "A", true, 1_900)) // the artist arrives
        assertFalse(n.next(yt, "One", "", true, 60_000))
        // a browser shows its page name first
        assertTrue(n.next("chrome", "YouTube", "youtube.com", true, 61_000))
        assertFalse(n.next("chrome", "Song", "youtube.com", true, 61_800))
    }

    @Test fun scrollingTitleIsAnnouncedOnce() {
        val n = news()
        assertTrue(n.next("radio", "Song a", "", true, 1_000))
        for (i in 1..30) assertFalse(n.next("radio", "Song a".drop(i % 5) + i, "", true, 1_000L + i * 1_000))
    }

    @Test fun resumingIsNotNewsUntilAfterABreak() {
        val n = news()
        assertTrue(n.next(yt, "One", "A", true, 1_000))
        assertFalse(n.next(yt, "One", "A", false, 300_000)) // paused after five minutes with no look in between
        assertFalse(n.next(yt, "One", "A", true, 320_000))
        assertFalse(n.next(yt, "One", "A", false, 330_000))
        assertTrue(n.next(yt, "One", "A", true, 390_000))
    }

    @Test fun switchingBetweenAppsKeepsEachOnesSong() {
        val n = news()
        assertTrue(n.next(yt, "One", "A", true, 1_000))
        assertTrue(n.next(vlc, "Film", "", true, 100_000)) // another app starting is news
        assertFalse(n.next(yt, "One", "A", true, 110_000)) // back to the same song
        assertFalse(n.next(vlc, "Film", "", true, 120_000))
        assertTrue(n.next(yt, "Two", "A", true, 130_000))
    }

    @Test fun aLateArtistIsStillTheSameTrack() {
        assertTrue(sameTrack("One", "", "One", "A"))
        assertTrue(sameTrack("One", "A", "One", ""))
        assertFalse(sameTrack("One", "A", "One", "B"))
        assertFalse(sameTrack("One", "A", "One More Time", "A"))
    }

    @Test fun onlyLocalArtLinks() {
        for (u in listOf("content://media/external/audio/albumart/3", "android.resource://org.videolan.vlc/1234", "file:///sdcard/a.jpg", "CONTENT://a/b"))
            assertTrue(u, isLocalArt(u))
        for (u in listOf(null, "", "https://i.scdn.co/image/x", "HTTP://a/b.jpg", "spotify:image:x", "/sdcard/a.jpg", "content", "data:image/png;base64,x"))
            assertFalse("$u", isLocalArt(u))
    }

    @Test fun notificationPictureOnlyForItsOwnSong() {
        assertTrue(sameSong("One", "One"))
        assertTrue(sameSong("A - One", "one"))
        assertTrue(sameSong("", "One")) // the notification has no title of its own
        assertFalse(sameSong("One", "Two"))
        assertFalse(sameSong("One", ""))
    }

    @Test fun likeButtons() {
        for ((id, title) in listOf("ADD_TO_COLLECTION" to "Add to Liked Songs", "com.x.action.LIKE" to "Mag ich", "" to "Like", null to "Favourite",
            "toggleFavorite" to "", null to "Thumbs up", "thumb_up" to null, null to "Love", "heart" to "Heart", null to "Save to library",
            null to "Add to favorites", null to "Like this song",
            // once liked, players rename the button: it stays, to take the like back
            null to "Unlike", "toggle_like" to "Unlike", null to "Unfavorite", null to "Remove from Liked Songs", "REMOVE_FROM_COLLECTION" to "")) assertTrue("$id/$title", isLike(id, title))
    }

    @Test fun notLikeButtons() {
        for ((id, title) in listOf("DISLIKE" to "Dislike", null to "Thumbs down", null to "Remove from playlist",
            null to "Remove from queue", null to "Remove download", null to "Remove dislike", null to "Undo like", null to "Play liked songs", null to "More like this", null to "Add to playlist",
            "com.lovemusic.NEXT" to "Next", null to "Likely next", null to "Shuffle", null to null)) assertFalse("$id/$title", isLike(id, title))
    }

    @Test fun drawnCoverColorIsStableAndVaried() {
        assertEquals(coverColor("vlc\nOne\nA"), coverColor("vlc\n" + "One" + "\nA"))
        assertEquals(0xFF, coverColor("One") ushr 24) // opaque
        assertEquals(8, (1..200).map { coverColor("song $it") }.toSet().size) // every colour gets used
    }
}
