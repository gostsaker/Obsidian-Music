package com.varun.obsidian.core.data.repository

import com.varun.obsidian.core.data.local.DownloadState
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadCancellationLogicTest {

    @Test
    fun singleQueuedOrActiveCancelStopsTransferOnlyWhenNoOtherFolderWaits() {
        assertEquals(
            TrackCancelDecision.STOP_SHARED_TRANSFER,
            decideTrackCancel(
                currentStatus = DownloadState.DOWNLOADING.name,
                folderId = 1L,
                folderIsWaiting = true,
            )
        )
        assertEquals(
            TrackCancelDecision.STOP_SHARED_TRANSFER,
            decideTrackCancel(
                currentStatus = DownloadState.PENDING.name,
                folderId = 1L,
                folderIsWaiting = true,
                otherWaitingFolderIds = setOf(1L),
            )
        )
        assertEquals(
            TrackCancelDecision.DETACH_FROM_FOLDER,
            decideTrackCancel(
                currentStatus = DownloadState.DOWNLOADING.name,
                folderId = 1L,
                folderIsWaiting = true,
                otherWaitingFolderIds = setOf(1L, 2L),
            )
        )
    }

    @Test
    fun singleCancelBeforeRowInsertStillStopsLastWaiter() {
        assertEquals(
            TrackCancelDecision.STOP_SHARED_TRANSFER,
            decideTrackCancel(
                currentStatus = null,
                folderId = 1L,
                folderIsWaiting = true,
                isGloballyActive = true,
            )
        )
    }

    @Test
    fun folderThatIsNotWaitingNeverStopsAnotherFoldersSharedTransfer() {
        assertEquals(
            TrackCancelDecision.DETACH_FROM_FOLDER,
            decideTrackCancel(
                currentStatus = DownloadState.DOWNLOADING.name,
                folderId = 2L,
                folderIsWaiting = false,
                isGloballyActive = true,
                otherWaitingFolderIds = setOf(1L),
            )
        )
        // Even if the caller's waiter view is incomplete, a non-waiting folder only gets an override.
        assertEquals(
            TrackCancelDecision.DETACH_FROM_FOLDER,
            decideTrackCancel(
                currentStatus = DownloadState.DOWNLOADING.name,
                folderId = 2L,
                folderIsWaiting = false,
                isGloballyActive = true,
            )
        )
        assertEquals(
            TrackCancelDecision.NONE,
            decideTrackCancel(
                currentStatus = null,
                folderId = 2L,
                folderIsWaiting = false,
                isGloballyActive = false,
            )
        )
        assertEquals(
            TrackCancelDecision.NONE,
            decideTrackCancel(
                currentStatus = DownloadState.FAILED.name,
                folderId = 2L,
                folderIsWaiting = false,
                isGloballyActive = false,
            )
        )
    }

    @Test
    fun completedDownloadIsNeverCancelledOrUnlinked() {
        assertEquals(
            TrackCancelDecision.NONE,
            decideTrackCancel(
                currentStatus = DownloadState.COMPLETED.name,
                folderId = 1L,
                folderIsWaiting = true,
                isGloballyActive = true,
                otherWaitingFolderIds = setOf(2L),
            )
        )
    }

    @Test
    fun genericCancelStopsActiveSharedTransferAndIgnoresInactiveTracks() {
        assertEquals(
            TrackCancelDecision.STOP_SHARED_TRANSFER,
            decideTrackCancel(
                currentStatus = DownloadState.DOWNLOADING.name,
                folderId = 0L,
                folderIsWaiting = false,
                isGloballyActive = true,
                otherWaitingFolderIds = setOf(1L, 2L),
            )
        )
        assertEquals(
            TrackCancelDecision.NONE,
            decideTrackCancel(
                currentStatus = DownloadState.CANCELLED.name,
                folderId = 0L,
                folderIsWaiting = false,
                isGloballyActive = false,
            )
        )
    }

    @Test
    fun selectedCancelTargetsOnlyRequestedActiveTracksNotAlreadyCancelled() {
        val targets = resolveFolderCancelTargets(
            activeWaiterVideoIds = setOf("a", "b"),
            activeGlobalVideoIdsInFolder = setOf("b", "c", "d"),
            cancelledVideoIdsInFolder = setOf("c"),
            requestedVideoIds = listOf("a", "c", "d", "z"),
        )
        assertEquals(setOf("a", "d"), targets)
    }

    @Test
    fun playlistCancelTargetsIncludeQueuedAndSharedActiveTracksExceptAlreadyCancelled() {
        val targets = resolveFolderCancelTargets(
            activeWaiterVideoIds = setOf("queued", "shared"),
            activeGlobalVideoIdsInFolder = setOf("shared", "otherActive", "alreadyCancelled"),
            cancelledVideoIdsInFolder = setOf("alreadyCancelled"),
            requestedVideoIds = null,
        )
        assertEquals(setOf("queued", "shared", "otherActive"), targets)
    }

    @Test
    fun cancelAllTargetsUnionManagerAndDatabaseWithoutDuplicates() {
        val targets = resolveCancelAllVideoIds(
            managerActiveVideoIds = setOf("queuedBeforeDb", "running"),
            dbActiveVideoIds = setOf("running", "waitingForSemaphore"),
        )
        assertEquals(setOf("queuedBeforeDb", "running", "waitingForSemaphore"), targets)
    }
}
