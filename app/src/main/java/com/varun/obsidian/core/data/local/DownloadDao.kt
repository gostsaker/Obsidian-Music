package com.varun.obsidian.core.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

data class DownloadFolderCounts(
    val total: Int,
    val completed: Int,
    val running: Int,
    val cancelled: Int = 0,
) {
    val state: String get() = when {
        total == 0 -> "IDLE"
        running > 0 -> "SYNCING"
        completed == total -> "COMPLETED"
        cancelled > 0 && completed + cancelled == total -> "CANCELLED"
        else -> "ERROR"
    }
}

@Dao
interface DownloadDao {
    @Query("""
        SELECT COUNT(*) AS total,
            COUNT(CASE WHEN o.status = 'CANCELLED' OR (o.status IS NULL AND d.status = 'CANCELLED') THEN 1 END) AS cancelled,
            COUNT(CASE WHEN o.status IS NULL AND d.status = 'COMPLETED' AND LENGTH(TRIM(d.localFilePath)) > 0 THEN 1 END) AS completed,
            COUNT(CASE WHEN o.status IS NULL AND d.status IN ('PENDING', 'DOWNLOADING') THEN 1 END) AS running
        FROM playlist_tracks t
        LEFT JOIN downloads d ON d.videoId = t.videoId
        LEFT JOIN download_folder_overrides o
            ON o.folderId = t.playlistId AND o.videoId = t.videoId
        WHERE t.playlistId = :folderId
    """)
    suspend fun folderCounts(folderId: Long): DownloadFolderCounts

    @Query("SELECT * FROM downloads WHERE videoId IN (:ids)")
    suspend fun getDownloads(ids: List<String>): List<DownloadEntity>

    @Query("""
        SELECT t.videoId FROM playlist_tracks t
        JOIN downloads d ON d.videoId = t.videoId
        LEFT JOIN download_folder_overrides o
            ON o.folderId = t.playlistId AND o.videoId = t.videoId
        WHERE t.playlistId = :folderId
          AND o.videoId IS NULL
          AND d.status IN ('PENDING', 'DOWNLOADING')
    """)
    suspend fun activeTrackIds(folderId: Long): List<String>

    @Query("SELECT videoId FROM download_folder_overrides WHERE folderId = :folderId AND status = 'CANCELLED'")
    suspend fun cancelledVideoIdsForFolder(folderId: Long): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM download_folder_overrides WHERE folderId = :folderId AND videoId = :videoId AND status = 'CANCELLED')")
    suspend fun isTrackCancelledInFolder(folderId: Long, videoId: String): Boolean

    @Query("""
        SELECT d.videoId, d.title, d.artist, d.thumbnailUrl,
               d.localArtworkPath, d.localFilePath,
               CASE WHEN o.status IS NOT NULL THEN o.status ELSE d.status END AS status,
               CASE WHEN o.status IS NOT NULL THEN 0.0 ELSE d.progress END AS progress,
               d.addedAt
        FROM playlist_tracks t
        INNER JOIN downloads d ON d.videoId = t.videoId
        LEFT JOIN download_folder_overrides o
            ON o.folderId = t.playlistId AND o.videoId = t.videoId
        WHERE t.playlistId = :folderId
        ORDER BY t.sourcePosition, t.timestamp, t.id
    """)
    fun getDownloadsForFolder(folderId: Long): Flow<List<DownloadEntity>>

    @Query("""
        SELECT t.videoId FROM playlist_tracks t
        JOIN downloads d ON d.videoId = t.videoId
        LEFT JOIN download_folder_overrides o
            ON o.folderId = t.playlistId AND o.videoId = t.videoId
        WHERE t.playlistId = :folderId
          AND o.videoId IS NULL
          AND d.status IN ('PENDING', 'DOWNLOADING')
    """)
    suspend fun activeVideoIdsForFolder(folderId: Long): List<String>

    @Query("SELECT videoId FROM downloads WHERE status IN ('PENDING', 'DOWNLOADING')")
    suspend fun activeVideoIds(): List<String>

    @Query("""
        SELECT p.id FROM playlists p
        INNER JOIN playlist_tracks t ON t.playlistId = p.id
        WHERE p.isDownloadFolder = 1 AND t.videoId = :videoId
    """)
    suspend fun downloadFolderIdsForVideo(videoId: String): List<Long>

    @Query("SELECT id FROM playlists WHERE isDownloadFolder = 1")
    suspend fun folderIds(): List<Long>

    @Query("SELECT * FROM downloads ORDER BY addedAt DESC")
    fun getAllDownloads(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads")
    suspend fun getAllDownloadsSync(): List<DownloadEntity>

    @Query("SELECT * FROM downloads WHERE videoId = :videoId")
    fun getDownload(videoId: String): Flow<DownloadEntity?>

    @Query("SELECT * FROM downloads WHERE videoId = :videoId LIMIT 1")
    suspend fun getDownloadSync(videoId: String): DownloadEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDownload(download: DownloadEntity)

    @Query("UPDATE downloads SET progress = :progress, status = :status WHERE videoId = :videoId")
    suspend fun updateProgress(videoId: String, progress: Float, status: String)

    @Query("UPDATE downloads SET localFilePath = :path, localArtworkPath = :artworkPath, status = 'COMPLETED', progress = 1.0 WHERE videoId = :videoId")
    suspend fun markCompleted(videoId: String, path: String, artworkPath: String?)

    @Query("UPDATE downloads SET localFilePath = :path, localArtworkPath = :artworkPath, title = :title, artist = :artist, thumbnailUrl = COALESCE(NULLIF(:thumbnailUrl, ''), thumbnailUrl), status = 'COMPLETED', progress = 1.0 WHERE videoId = :videoId")
    suspend fun markCompletedWithMetadata(
        videoId: String,
        path: String,
        artworkPath: String?,
        title: String,
        artist: String,
        thumbnailUrl: String,
    ): Int

    @Query("UPDATE downloads SET localArtworkPath = :artworkPath WHERE videoId = :videoId")
    suspend fun updateArtworkPath(videoId: String, artworkPath: String)

    @Query("UPDATE downloads SET status = 'FAILED', progress = 0 WHERE videoId = :videoId")
    suspend fun markFailed(videoId: String)

    @Query("UPDATE downloads SET status = 'CANCELLED', progress = 0 WHERE videoId = :videoId AND status != 'COMPLETED'")
    suspend fun markCancelled(videoId: String): Int

    @Query("UPDATE downloads SET status = 'FAILED', progress = 0 WHERE status IN ('PENDING', 'DOWNLOADING')")
    suspend fun resetInterruptedDownloads(): Int

    @Query("DELETE FROM downloads WHERE videoId = :videoId AND status = 'FAILED'")
    suspend fun deleteFailedDownload(videoId: String): Int

    @Query("""
        UPDATE playlists SET syncState = 'SYNCING',
            syncTotal = (SELECT COUNT(*) FROM playlist_tracks WHERE playlistId = :folderId),
            syncProgress = (SELECT COUNT(*) FROM playlist_tracks t JOIN downloads d ON d.videoId = t.videoId
                LEFT JOIN download_folder_overrides o ON o.folderId = t.playlistId AND o.videoId = t.videoId
                WHERE t.playlistId = :folderId AND o.videoId IS NULL
                  AND d.status = 'COMPLETED' AND LENGTH(TRIM(d.localFilePath)) > 0)
        WHERE id = :folderId AND isDownloadFolder = 1 AND syncState != 'SYNCING'
    """)
    suspend fun beginTransfer(folderId: Long)

    @Query("DELETE FROM downloads WHERE videoId = :videoId")
    suspend fun deleteDownload(videoId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFolderOverride(override: DownloadFolderOverrideEntity)

    @Query("DELETE FROM download_folder_overrides WHERE folderId = :folderId AND videoId = :videoId")
    suspend fun clearFolderOverride(folderId: Long, videoId: String): Int

    @Query("DELETE FROM download_folder_overrides WHERE folderId = :folderId")
    suspend fun clearFolderOverrides(folderId: Long): Int

    @Query("DELETE FROM download_folder_overrides WHERE videoId = :videoId")
    suspend fun clearOverridesForVideo(videoId: String): Int
}
