package com.varun.obsidian.core.notifications

import org.junit.Assert.assertEquals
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
}
