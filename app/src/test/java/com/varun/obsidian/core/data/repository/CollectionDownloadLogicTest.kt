package com.varun.obsidian.core.data.repository

import com.varun.obsidian.core.data.local.DownloadEntity
import com.varun.obsidian.core.data.local.DownloadState
import com.varun.obsidian.core.data.local.PlaylistEntity
import com.varun.obsidian.core.data.local.PlaylistTrackEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionDownloadLogicTest {
    private fun track(id: String) = PlaylistTrackEntity(
        playlistId = 0L,
        videoId = id,
        title = "Song $id",
        artist = "Artist",
        thumbnailUrl = "",
    )

    private fun folder(
        id: Long,
        name: String,
        sourceId: String? = null,
        syncState: String = "IDLE",
    ) = PlaylistEntity(
        id = id,
        name = name,
        isDownloadFolder = true,
        sourceId = sourceId,
        syncState = syncState,
    )

    @Test
    fun sameTitleCollectionsWithDifferentSourceIdsDoNotReuseEachOthersFolder() {
        val existing = listOf(folder(1L, "Greatest Hits", sourceId = "album:A"))
        assertNull(findCollectionDownloadFolder(existing, "album:B", "Greatest Hits"))
        assertEquals("Greatest Hits (2)", nextAvailableDownloadFolderName("Greatest Hits", existing.map { it.name }))
    }

    @Test
    fun folderSourceIdentitySurvivesRename() {
        val renamed = listOf(folder(1L, "Road Trip Renamed", sourceId = "album:A"))
        val found = findCollectionDownloadFolder(renamed, "album:A", "Greatest Hits")
        assertSame(renamed[0], found)
    }

    @Test
    fun legacyFolderWithoutSourceIdIsStillReusedByTitle() {
        val legacy = listOf(folder(1L, "Greatest Hits", sourceId = null))
        val found = findCollectionDownloadFolder(legacy, "album:A", "Greatest Hits")
        assertSame(legacy[0], found)
    }

    @Test
    fun folderNamesAvoidCaseInsensitiveAndSanitizedCollisions() {
        val existing = listOf("AC/DC", "Greatest Hits", "greatest hits (2)")
        assertEquals("AC_DC", sanitizeDownloadFolderName("AC/DC"))
        assertEquals("AC_DC (2)", nextAvailableDownloadFolderName("AC_DC", existing))
        assertEquals("Greatest Hits (3)", nextAvailableDownloadFolderName("Greatest Hits", existing))
    }

    @Test
    fun collectionStatusShowsProgressThenDownloadedCheckmark() {
        val tracks = listOf(track("a"), track("a"), track("b"))
        val completed = DownloadEntity("a", "A", "X", "", status = DownloadState.COMPLETED.name)
        val downloading = DownloadEntity(
            videoId = "b", title = "B", artist = "X", thumbnailUrl = "",
            status = DownloadState.DOWNLOADING.name, progress = 0.5f,
        )
        val downloadingStatus = computeCollectionDownloadStatus(
            tracks,
            listOf(completed, downloading),
            folder(1L, "Mix", sourceId = "album:A", syncState = "SYNCING"),
        )
        assertEquals(CollectionDownloadPhase.DOWNLOADING, downloadingStatus.phase)
        assertEquals(2, downloadingStatus.totalTracks)
        assertEquals(1, downloadingStatus.completedTracks)
        assertEquals(0.75f, downloadingStatus.progress, 0.001f)

        val doneStatus = computeCollectionDownloadStatus(
            tracks,
            listOf(completed, downloading.copy(status = DownloadState.COMPLETED.name, progress = 1f)),
            folder(1L, "Mix", sourceId = "album:A"),
        )
        assertEquals(CollectionDownloadPhase.DOWNLOADED, doneStatus.phase)
        assertTrue(doneStatus.isDownloaded)
        assertEquals(1f, doneStatus.progress, 0.001f)
    }

    @Test
    fun collectionStatusIsIdleWhenNothingIsActiveOrComplete() {
        val status = computeCollectionDownloadStatus(
            tracks = listOf(track("a"), track("b")),
            downloads = listOf(
                DownloadEntity("a", "A", "X", "", status = DownloadState.CANCELLED.name),
            ),
            folder = null,
        )
        assertEquals(CollectionDownloadPhase.IDLE, status.phase)
        assertFalse(status.isDownloading)
        assertFalse(status.isDownloaded)
    }

    @Test
    fun folderSyncStateShowsProgressEvenBeforeDownloadRowsEmit() {
        val status = computeCollectionDownloadStatus(
            tracks = listOf(track("a")),
            downloads = emptyList(),
            folder = folder(1L, "Mix", sourceId = "album:A", syncState = "SYNCING"),
        )
        assertEquals(CollectionDownloadPhase.DOWNLOADING, status.phase)
        assertEquals(0f, status.progress, 0.001f)
    }

    @Test
    fun folderDerivedStatusShowsLiveProgressThenDownloadedCheckmark() {
        val syncing = folder(7L, "Mix", sourceId = "album:A", syncState = "SYNCING").copy(
            syncProgress = 1,
            syncTotal = 4,
            trackCount = 4,
        )
        val progress = computeCollectionDownloadStatusFromFolder(
            folder = syncing,
            activeProgress = 1f,
            expectedTrackCount = 4,
        )
        assertEquals(CollectionDownloadPhase.DOWNLOADING, progress.phase)
        assertEquals(1, progress.completedTracks)
        assertEquals(4, progress.totalTracks)
        assertEquals(0.5f, progress.progress, 0.001f)
        assertEquals(7L, progress.folderId)

        val done = syncing.copy(syncState = "COMPLETED", syncProgress = 4)
        val downloaded = computeCollectionDownloadStatusFromFolder(done, expectedTrackCount = 4)
        assertTrue(downloaded.isDownloaded)
        assertEquals(1f, downloaded.progress, 0.001f)
    }

    @Test
    fun folderDerivedStatusIsIdleForMissingCancelledOrPartiallyCompletedFolders() {
        val none = computeCollectionDownloadStatusFromFolder(null, expectedTrackCount = 3)
        assertEquals(CollectionDownloadPhase.IDLE, none.phase)
        assertEquals(3, none.totalTracks)

        val cancelled = folder(8L, "Mix", syncState = "CANCELLED").copy(syncProgress = 1, syncTotal = 3)
        assertEquals(
            CollectionDownloadPhase.IDLE,
            computeCollectionDownloadStatusFromFolder(cancelled).phase,
        )

        val staleComplete = folder(9L, "Mix", syncState = "COMPLETED").copy(syncProgress = 2, syncTotal = 3)
        assertEquals(
            CollectionDownloadPhase.IDLE,
            computeCollectionDownloadStatusFromFolder(staleComplete, expectedTrackCount = 4).phase,
        )
    }

    @Test
    fun playlistSourceIdentityIsStableForLikedRemoteLocalAndFolderRows() {
        assertEquals(
            "liked_songs",
            downloadSourceIdForPlaylist(PlaylistEntity(id = 1, name = "Liked Songs", isLikedSongs = true)),
        )
        assertEquals(
            "playlist:PL123",
            downloadSourceIdForPlaylist(
                PlaylistEntity(id = 2, name = "YT", spotifyPlaylistId = "yt:PL123"),
            ),
        )
        assertEquals(
            "local_playlist:3",
            downloadSourceIdForPlaylist(PlaylistEntity(id = 3, name = "Local")),
        )
        assertEquals(
            "album:MPRE123",
            downloadSourceIdForPlaylist(
                PlaylistEntity(id = 4, name = "Folder", isDownloadFolder = true, sourceId = "album:MPRE123"),
            ),
        )
    }
}
