package com.varun.obsidian.core.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadNotificationFormattingTest {
    @Test
    fun summaryReportsDownloadedAndFailedCounts() {
        val failed = listOf(
            DownloadNotificationFailure("Song A", "Stream was rejected (HTTP 403)"),
            DownloadNotificationFailure("Song B", "Network timed out"),
        )
        assertEquals("18 downloaded, 2 failed", formatDownloadSummary(18, failed, 0))
    }

    @Test
    fun summaryReportsCancelledSeparatelyFromFailed() {
        val failed = listOf(DownloadNotificationFailure("Song A", "No downloadable audio stream"))
        assertEquals("17 downloaded, 1 failed, 1 cancelled", formatDownloadSummary(17, failed, 1))
        assertEquals("4 downloaded, 2 cancelled", formatDownloadSummary(4, emptyList(), 2))
    }

    @Test
    fun failedSongDetailsIncludeNamesAndReasons() {
        val failed = listOf(
            DownloadNotificationFailure("First Song", "HTTP 403"),
            DownloadNotificationFailure("Second Song", "Not enough free storage"),
        )
        val details = formatDownloadFailureDetails(failed)
        assertTrue(details.contains("First Song — HTTP 403"))
        assertTrue(details.contains("Second Song — Not enough free storage"))
    }

    @Test
    fun failureDetailsCapLongListsWithRemainder() {
        val failed = (1..15).map { DownloadNotificationFailure("Song $it", "Failed") }
        val details = formatDownloadFailureDetails(failed, maxLines = 3)
        assertTrue(details.contains("Song 1 — Failed"))
        assertTrue(details.contains("…and 12 more"))
    }

    @Test
    fun downloadedSuccessTitleUsesDownloadedPrefixAndFallback() {
        assertEquals("Downloaded: O Mere Dil Ke Chain", formatDownloadedSuccessTitle("  O Mere Dil Ke Chain  "))
        assertEquals("Downloaded: Unknown song", formatDownloadedSuccessTitle("   "))
    }

    @Test
    fun batchDownloadedDetailsGroupTitlesQuietlyAndCapLongLists() {
        val two = formatBatchDownloadedDetails(listOf("First Song", "Second Song"), maxLines = 5)
        assertEquals("Downloaded: First Song\nDownloaded: Second Song", two)

        val many = formatBatchDownloadedDetails((1..5).map { "Song $it" }, maxLines = 2)
        assertTrue(many.startsWith("…and 3 more\n"))
        assertTrue(many.endsWith("Downloaded: Song 5"))
        assertEquals("1 song downloaded", formatBatchDownloadedSummary(1))
        assertEquals("5 songs downloaded", formatBatchDownloadedSummary(5))
    }

    @Test
    fun completedSongRemovesOnlyItsActiveNotificationEntry() {
        DownloadNotificationManager.clear()
        try {
            DownloadNotificationManager.prepareBatch(
                folderId = 7L,
                folderName = "Road Trip",
                tracks = listOf(
                    Triple("v1", "First Song", "Artist A"),
                    Triple("v2", "Second Song", "Artist B"),
                ),
            )
            DownloadNotificationManager.onCompleted("v1", "First Song")
            val remaining = DownloadNotificationManager.currentCancelTarget()
            assertEquals("v2", remaining?.videoId)
            assertEquals("Second Song", remaining?.title)
            DownloadNotificationManager.onFailed("v2", "Second Song", "Network error")
            assertNull(DownloadNotificationManager.currentCancelTarget())
        } finally {
            DownloadNotificationManager.clear()
        }
    }

    @Test
    fun cancellingNotificationTargetRemovesOnlyTrackedSongAndAdvances() {
        DownloadNotificationManager.clear()
        try {
            DownloadNotificationManager.prepareBatch(
                folderId = 7L,
                folderName = "Road Trip",
                tracks = listOf(
                    Triple("v1", "First Song", "Artist A"),
                    Triple("v2", "Second Song", "Artist B"),
                ),
            )
            val first = DownloadNotificationManager.currentCancelTarget()
            assertEquals("v1", first?.videoId)
            assertEquals("First Song", first?.title)
            assertEquals(7L, first?.folderId)
            assertEquals("Road Trip", first?.folderName)

            DownloadNotificationManager.onFolderChanged("v1", 9L, "Shared Mix")
            assertEquals(9L, DownloadNotificationManager.currentCancelTarget()?.folderId)

            DownloadNotificationManager.onCancelledIfTracked("v1", "First Song")
            val second = DownloadNotificationManager.currentCancelTarget()
            assertEquals("v2", second?.videoId)
            assertEquals("Second Song", second?.title)

            DownloadNotificationManager.onCancelledIfTracked("v2", "Second Song")
            assertNull(DownloadNotificationManager.currentCancelTarget())
            // Repeated or untracked cancellations must not resurrect the finished session.
            DownloadNotificationManager.onCancelledIfTracked("v2", "Second Song")
            assertNull(DownloadNotificationManager.currentCancelTarget())
        } finally {
            DownloadNotificationManager.clear()
        }
    }
}
