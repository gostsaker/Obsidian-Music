package com.varun.obsidian.core.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

enum class DownloadState {
    PENDING, DOWNLOADING, COMPLETED, FAILED, CANCELLED
}

/**
 * Folder-scoped override for a shared [DownloadEntity].
 *
 * Downloads are stored once per `videoId`, but the same song can belong to several
 * download folders. A user cancelling a song in one folder must not stop another
 * folder that is still waiting for the same song, so cancellation is recorded here
 * per folder instead of always mutating the shared download row.
 */
@Entity(
    tableName = "download_folder_overrides",
    primaryKeys = ["folderId", "videoId"]
)
data class DownloadFolderOverrideEntity(
    val folderId: Long,
    val videoId: String,
    val status: String = DownloadState.CANCELLED.name,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "downloads")
data class DownloadEntity(
    @PrimaryKey val videoId: String,
    val title: String,
    val artist: String,
    val thumbnailUrl: String,
    val localArtworkPath: String? = null,
    val localFilePath: String? = null,
    val progress: Float = 0f,
    val status: String = DownloadState.PENDING.name,
    val addedAt: Long = System.currentTimeMillis()
)
