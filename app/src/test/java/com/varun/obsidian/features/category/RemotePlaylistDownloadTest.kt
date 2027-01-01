package com.varun.obsidian.features.category

import com.varun.obsidian.core.music.SearchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePlaylistDownloadTest {
    private val tracks = listOf(
        SearchResult(
            videoId = "video-1",
            title = "Song One",
            uploader = "Artist One",
            thumbnailUrl = "https://example.com/one.jpg",
            recordingLanguage = "en",
        ),
        SearchResult(
            videoId = "video-2",
            title = "Song Two",
            uploader = "",
            thumbnailUrl = "https://example.com/two.jpg",
        ),
    )

    private fun state(
        tracks: List<SearchResult> = this.tracks,
        isLoadingMore: Boolean = false,
        continuationIncomplete: Boolean = false,
    ) = FolderUiState.Success(
        title = "My Playlist",
        subtitle = "Owner",
        thumbnailUrl = "",
        tracks = tracks,
        isLoadingMore = isLoadingMore,
        continuationIncomplete = continuationIncomplete,
    )

    @Test
    fun blocksDownloadWhilePlaylistIsStillLoading() {
        assertNotNull(remotePlaylistDownloadBlockReason(null))
        assertNotNull(remotePlaylistDownloadBlockReason(state(isLoadingMore = true)))
        assertNotNull(remotePlaylistDownloadBlockReason(state(tracks = emptyList())))
    }

    @Test
    fun blocksDownloadWhenPlaylistContinuationIsIncomplete() {
        val reason = remotePlaylistDownloadBlockReason(state(continuationIncomplete = true))
        assertEquals("Playlist is incomplete. Retry loading before downloading.", reason)
    }

    @Test
    fun allowsDownloadOnlyWhenPlaylistIsCompleteAndHasTracks() {
        assertNull(remotePlaylistDownloadBlockReason(state()))
    }


    @Test
    fun albumDownloadUsesTheSameSharedLoadingGuardsWithAlbumWording() {
        val album = state().copy(title = "Shared Title")
        assertEquals(
            "Album is still loading. Try again when all tracks are loaded.",
            collectionDownloadBlockReason(album.copy(isLoadingMore = true), "Album"),
        )
        assertEquals(
            "Album is incomplete. Retry loading before downloading.",
            collectionDownloadBlockReason(album.copy(continuationIncomplete = true), "Album"),
        )
        assertNull(collectionDownloadBlockReason(album, "Album"))
        assertEquals(
            "No songs to download in 'Shared Title'.",
            collectionDownloadBlockReason(album.copy(tracks = emptyList()), "Album"),
        )
    }

    @Test
    fun mapsRemoteTracksForBatchDownload() {
        val mapped = tracks.map(::remotePlaylistTrackEntity)
        assertEquals(2, mapped.size)
        assertEquals("video-1", mapped[0].videoId)
        assertEquals("Song One", mapped[0].title)
        assertEquals("Artist One", mapped[0].artist)
        assertEquals("https://example.com/one.jpg", mapped[0].thumbnailUrl)
        assertEquals("en", mapped[0].recordingLanguage)
        assertEquals("Unknown", mapped[1].artist)
        assertTrue(mapped.all { it.playlistId == 0L })
    }
}
