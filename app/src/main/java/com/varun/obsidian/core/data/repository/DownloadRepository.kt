package com.varun.obsidian.core.data.repository

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.varun.obsidian.core.artwork.ArtworkKey
import com.varun.obsidian.core.data.local.DownloadDao
import com.varun.obsidian.core.data.local.DownloadEntity
import com.varun.obsidian.core.data.local.DownloadFolderOverrideEntity
import com.varun.obsidian.core.data.local.DownloadState
import com.varun.obsidian.core.data.local.PlaylistDao
import com.varun.obsidian.core.data.local.PlaylistEntity
import com.varun.obsidian.core.data.local.PlaylistTrackEntity
import com.varun.obsidian.core.data.local.UserPreferencesManager
import com.varun.obsidian.core.download.DownloadManager
import com.varun.obsidian.core.notifications.DownloadNotificationManager
import com.varun.obsidian.core.utils.ObsidianLog
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

@Singleton
class DownloadRepository @Inject constructor(
    private val downloadDao: DownloadDao,
    private val playlistDao: PlaylistDao,
    @ApplicationContext private val context: Context,
    private val userPreferencesManager: UserPreferencesManager,
    private val downloadManagerProvider: Provider<DownloadManager>
) {
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloadsById = ConcurrentHashMap<String, DownloadEntity>()
    private val artworkByUrlOrKey = ConcurrentHashMap<String, String>()
    private val artworkByTitleArtist = ConcurrentHashMap<String, String>()
    private val artworkByLocalPath = ConcurrentHashMap<String, String>()
    private val folderSyncMutex = Mutex()
    private val cancellationMutex = Mutex()
    @Volatile
    private var cacheHydrated = false

    init {
        instance = this
        userPreferencesManager.watchConnection(context)
        repoScope.launch {
            hydrateCacheFromDb()
        }
    }

    companion object {
        private val ACTIVE_DOWNLOAD_STATUSES = setOf(
            DownloadState.PENDING.name,
            DownloadState.DOWNLOADING.name,
        )

        @Volatile
        var instance: DownloadRepository? = null
            private set

        private fun normalizeArtworkPart(value: String?): String =
            value.orEmpty().trim().replace(Regex("\\s+"), " ").lowercase()

        internal fun normalizeArtworkLookupKey(title: String, artist: String): String {
            val cleanTitle = normalizeArtworkPart(title)
            if (cleanTitle.isEmpty()) return ""
            val cleanArtist = normalizeArtworkPart(artist)
                .takeUnless { it == "<unknown>" || it == "unknown artist" || it == "unknown" }
                .orEmpty()
            return if (cleanArtist.isEmpty()) cleanTitle else "$cleanTitle|$cleanArtist"
        }

        internal fun titleOnlyArtworkLookupKey(title: String): String {
            val cleanTitle = normalizeArtworkPart(title)
            return if (cleanTitle.isEmpty()) "" else "title:$cleanTitle"
        }

        fun resolveLocalArtworkFallback(url: String?): String? {
            if (url.isNullOrBlank()) return null
            if (!url.startsWith("http", ignoreCase = true)) return null
            return instance?.getLocalArtworkUriForUrl(url)
        }
    }

    private suspend fun hydrateCacheFromDb() {
        runCatching {
            val all = downloadDao.getAllDownloadsSync()
            downloadsById.clear()
            artworkByUrlOrKey.clear()
            artworkByTitleArtist.clear()
            artworkByLocalPath.clear()
            all.forEach(::indexEntity)
            cacheHydrated = true
        }
    }

    private suspend fun ensureCacheHydrated() {
        if (!cacheHydrated) {
            hydrateCacheFromDb()
        }
    }

    private fun indexEntity(entity: DownloadEntity) {
        downloadsById[entity.videoId] = entity
        val art = entity.localArtworkPath?.takeIf { it.isNotBlank() } ?: return
        if (entity.thumbnailUrl.isNotBlank()) {
            artworkByUrlOrKey[entity.thumbnailUrl] = art
            ArtworkKey.parse(entity.thumbnailUrl)?.value?.let { key ->
                artworkByUrlOrKey[key] = art
            }
        }
        val path = entity.localFilePath?.takeIf { it.isNotBlank() }
        if (path != null) {
            artworkByLocalPath[path] = art
            artworkByLocalPath[path.removePrefix("file://")] = art
        }
        val exactKey = normalizeArtworkLookupKey(entity.title, entity.artist)
        if (exactKey.isNotEmpty()) {
            artworkByTitleArtist[exactKey] = art
        }
        val titleKey = titleOnlyArtworkLookupKey(entity.title)
        if (titleKey.isNotEmpty()) {
            artworkByTitleArtist.putIfAbsent(titleKey, art)
        }
    }

    private fun unindexEntity(videoId: String) {
        val removed = downloadsById.remove(videoId) ?: return
        val art = removed.localArtworkPath?.takeIf { it.isNotBlank() } ?: return
        if (removed.thumbnailUrl.isNotBlank()) {
            artworkByUrlOrKey.remove(removed.thumbnailUrl, art)
            ArtworkKey.parse(removed.thumbnailUrl)?.value?.let { key ->
                artworkByUrlOrKey.remove(key, art)
            }
        }
        removed.localFilePath?.takeIf { it.isNotBlank() }?.let { path ->
            artworkByLocalPath.remove(path, art)
            artworkByLocalPath.remove(path.removePrefix("file://"), art)
        }
        val exactKey = normalizeArtworkLookupKey(removed.title, removed.artist)
        if (exactKey.isNotEmpty()) {
            artworkByTitleArtist.remove(exactKey, art)
        }
        val titleKey = titleOnlyArtworkLookupKey(removed.title)
        if (titleKey.isNotEmpty()) {
            artworkByTitleArtist.remove(titleKey, art)
        }
    }

    /** Validates that [path] points to an existing, non-empty file or content URI, returning a playable URI string. */
    fun resolveValidLocalUri(path: String?): String? {
        if (path.isNullOrBlank()) return null
        return try {
            if (path.startsWith("content://")) {
                val uri = Uri.parse(path)
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { fd ->
                    if (fd.length > 0 || (fd.length < 0 && fd.createInputStream().use { it.read() >= 0 })) path else null
                }
            } else {
                val file = if (path.startsWith("file:")) File(Uri.parse(path).path ?: return null) else File(path)
                if (file.isFile && file.canRead() && file.length() > 0) Uri.fromFile(file).toString() else null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun getCompletedLocalAudioUri(videoId: String): String? {
        val entity = downloadsById[videoId] ?: return null
        if (entity.status != DownloadState.COMPLETED.name) return null
        return resolveValidLocalUri(entity.localFilePath)
    }

    fun getCompletedLocalArtworkUri(videoId: String): String? {
        val entity = downloadsById[videoId] ?: return null
        if (entity.status != DownloadState.COMPLETED.name) return null
        return resolveValidLocalUri(entity.localArtworkPath)
    }

    fun getLocalArtworkUriForUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val direct = artworkByUrlOrKey[url]
            ?: ArtworkKey.parse(url)?.value?.let { artworkByUrlOrKey[it] }
        return resolveValidLocalUri(direct)
    }

    fun resolveLocalArtworkByMetadata(
        title: String?,
        artist: String?,
        localPath: String? = null
    ): String? {
        if (!localPath.isNullOrBlank()) {
            val pathHit = artworkByLocalPath[localPath]
                ?: artworkByLocalPath[localPath.removePrefix("file://")]
            resolveValidLocalUri(pathHit)?.let { return it }
        }
        val cleanTitle = title.orEmpty().trim()
        if (cleanTitle.isEmpty()) return null
        val exactKey = normalizeArtworkLookupKey(cleanTitle, artist.orEmpty())
        if (exactKey.isNotEmpty()) {
            resolveValidLocalUri(artworkByTitleArtist[exactKey])?.let { return it }
        }
        val titleKey = titleOnlyArtworkLookupKey(cleanTitle)
        if (titleKey.isNotEmpty()) {
            resolveValidLocalUri(artworkByTitleArtist[titleKey])?.let { return it }
        }
        return null
    }

    suspend fun resolveLocalArtworkByMetadataSuspend(
        title: String?,
        artist: String?,
        localPath: String? = null
    ): String? {
        ensureCacheHydrated()
        return resolveLocalArtworkByMetadata(title, artist, localPath)
    }

    fun isNetworkConnected(): Boolean = userPreferencesManager.networkConnectedFlow.value

    internal fun currentDefaultNetworkConnected(): Boolean? = userPreferencesManager.currentDefaultNetworkConnected()

    fun observeNetworkConnected(): Flow<Boolean> = userPreferencesManager.networkConnectedFlow

    fun resolvePreferredArtworkUri(
        mediaId: String?,
        title: String?,
        artist: String?,
        rawArtUri: String?,
        mediaUri: String? = null
    ): String? {
        val localSaved = mediaId?.takeIf { it.isNotBlank() }?.let { getCompletedLocalArtworkUri(it) }
            ?: resolveLocalArtworkByMetadata(title, artist, mediaUri)
        if (!rawArtUri.isNullOrBlank()) {
            return if (rawArtUri.startsWith("http", ignoreCase = true)) {
                if (!isNetworkConnected() && localSaved != null) localSaved else rawArtUri
            } else {
                localSaved ?: rawArtUri
            }
        }
        return localSaved ?: mediaUri?.takeIf {
            it.startsWith("content://", ignoreCase = true) || it.startsWith("file://", ignoreCase = true)
        }
    }

    suspend fun reconcileInterruptedDownloads() {
        runCatching {
            val resetDownloads = downloadDao.resetInterruptedDownloads()
            val resetFolders = playlistDao.resetStuckSyncingDownloadFolders()
            downloadDao.folderIds().forEach { reconcileFolderSyncState(it) }
            hydrateCacheFromDb()
            if (resetDownloads > 0 || resetFolders > 0) {
                ObsidianLog.i("DownloadRepository", "Reconciled $resetDownloads interrupted downloads and $resetFolders syncing folders on startup")
            }
        }.onFailure { e ->
            ObsidianLog.w("DownloadRepository", "Startup download reconciliation failed", e)
        }
    }

    fun getDownloadFolders(): Flow<List<PlaylistEntity>> {
        return playlistDao.getDownloadFolders()
    }

    suspend fun createDownloadFolder(name: String): Long = folderSyncMutex.withLock {
        val cleanName = name.trim()
        if (cleanName.isBlank()) return -1L
        val existing = playlistDao.getDownloadFolderByName(cleanName)
        if (existing != null) {
            ObsidianLog.d("DownloadRepository", "Download folder '$cleanName' already exists (id=${existing.id}), reusing")
            return existing.id
        }
        val folder = PlaylistEntity(
            name = cleanName,
            isDownloadFolder = true
        )
        playlistDao.insertPlaylist(folder)
    }

    suspend fun getOrCreateDownloadFolder(name: String): Long {
        val cleanName = name.trim()
        val existing = playlistDao.getDownloadFolderByName(cleanName)
        if (existing != null) return existing.id
        return createDownloadFolder(cleanName)
    }

    /**
     * Finds or creates the folder for a collection download. [sourceId] is the stable
     * online identity (for example "album:MPRE..."); folders with that identity are reused
     * even after a rename, and same-title collections with a different identity get their own
     * uniquely named folder on disk.
     */
    suspend fun getOrCreateCollectionDownloadFolder(name: String, sourceId: String?): Long =
        folderSyncMutex.withLock {
            val cleanName = name.trim()
            if (cleanName.isBlank()) return@withLock -1L
            val cleanSource = sourceId?.trim()?.takeIf { it.isNotBlank() }

            if (cleanSource != null) {
                playlistDao.getDownloadFolderBySourceId(cleanSource)?.let { return@withLock it.id }
            }

            val existingByName = playlistDao.getDownloadFolderByName(cleanName)
            if (existingByName != null &&
                (cleanSource == null || existingByName.sourceId == null || existingByName.sourceId == cleanSource)
            ) {
                if (cleanSource != null && existingByName.sourceId == null) {
                    playlistDao.updateDownloadFolderSourceId(existingByName.id, cleanSource)
                }
                return@withLock existingByName.id
            }

            val existingFolders = playlistDao.getDownloadFoldersSync()
            val uniqueName = nextAvailableDownloadFolderName(
                baseName = cleanName,
                existingNames = existingFolders.map { it.name },
            )
            val folder = PlaylistEntity(
                name = uniqueName,
                isDownloadFolder = true,
                sourceId = cleanSource,
            )
            playlistDao.insertPlaylist(folder)
        }

    suspend fun getDownloadFolderByName(name: String): PlaylistEntity? {
        return playlistDao.getDownloadFolderByName(name.trim())
    }

    suspend fun canCreateDownloadFolder(name: String): Boolean {
        val clean = name.trim()
        if (clean.isBlank()) return false
        return playlistDao.getDownloadFolderByName(clean) == null
    }

    suspend fun canRenameDownloadFolder(folderId: Long, newName: String): Boolean {
        val clean = newName.trim()
        if (clean.isBlank()) return false
        return playlistDao.getOtherDownloadFolderByName(clean, folderId) == null
    }
    
    suspend fun deleteDownloadFolder(folderId: Long) = withContext(Dispatchers.IO + NonCancellable) {
        val playlist = playlistDao.getPlaylistByIdSync(folderId) ?: return@withContext
        check(playlist.isDownloadFolder)
        val cleanPlaylistName = sanitizeDownloadFolderName(playlist.name)
        val tracks = playlistDao.getTracksForPlaylistSync(folderId)
        val dm = downloadManagerProvider.get()

        // Remove the parent first so a late batch cannot attach new entries during cleanup.
        playlistDao.deletePlaylist(folderId)
        for (track in tracks) {
            val id = track.videoId
            if (playlistDao.getTrackUsageInOtherDownloadFolders(id, folderId) > 0) continue
            dm.cancelDownloadAndAwait(id, deleteDbRow = false)
            val download = downloadDao.getDownloadSync(id) ?: continue
            if (playlistDao.getTrackUsageInOtherDownloadFolders(id, folderId) > 0) continue
            val deleted = deleteLocalTarget(download.localFilePath)
            if (!deleted) {
                // Keep the reference if the provider revoked access, so it can be recovered.
                ObsidianLog.w("DownloadRepository", "Could not remove stored download after folder deletion")
                continue
            }
            deleteLocalTarget(download.localArtworkPath)
            downloadDao.deleteDownload(id)
            unindexEntity(id)
        }
        deleteOwnedCover(context.filesDir, folderId, playlist.customCoverUri)
        dm.invalidateSafFolderCache(cleanPlaylistName)
        // Only remove empty directories. A similarly named file could be the user's original.
        File(context.filesDir, "Obsidian Music/$cleanPlaylistName").takeIf { it.isDirectory }?.delete()
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
            "Obsidian Music/$cleanPlaylistName").takeIf { it.isDirectory }?.delete()
        runCatching { downloadDao.clearFolderOverrides(folderId) }
    }

    /**
     * Renames a download folder on storage (local + SAF) and keeps `downloads.localFilePath`
     * synchronized so subsequent playback and deletion still locate every track.
     */
    suspend fun onDownloadFolderRenamed(folderId: Long, oldName: String, newName: String) = withContext(Dispatchers.IO + NonCancellable) {
        val oldClean = sanitizeDownloadFolderName(oldName)
        val newClean = sanitizeDownloadFolderName(newName)
        if (oldClean == newClean) return@withContext
        downloadManagerProvider.get().invalidateSafFolderCache(oldClean)
        downloadManagerProvider.get().invalidateSafFolderCache(newClean)

        val tracks = playlistDao.getTracksForPlaylistSync(folderId)
        val newSafFilesByName = HashMap<String, String>()
        val customTreeUriStr = userPreferencesManager.downloadDirectoryUri
        if (!customTreeUriStr.isNullOrBlank()) {
            runCatching {
                val rootDoc = DocumentFile.fromTreeUri(context, Uri.parse(customTreeUriStr))
                val obsidianDir = rootDoc?.findFile("Obsidian Music")
                val oldSafDir = obsidianDir?.findFile(oldClean)
                if (oldSafDir != null && oldSafDir.exists() && obsidianDir.findFile(newClean) == null) {
                    if (oldSafDir.renameTo(newClean)) {
                        oldSafDir.listFiles().forEach { f ->
                            val name = f.name
                            if (!name.isNullOrBlank()) newSafFilesByName[name] = f.uri.toString()
                        }
                    }
                }
            }.onFailure {
                ObsidianLog.w("DownloadRepository", "SAF folder rename failed ($oldClean -> $newClean): ${it.message}")
            }
        }

        val internalOldDir = File(context.filesDir, "Obsidian Music/$oldClean")
        val internalNewDir = File(context.filesDir, "Obsidian Music/$newClean")
        if (internalOldDir.exists() && !internalNewDir.exists()) {
            internalOldDir.renameTo(internalNewDir)
        }

        for (track in tracks) {
            val dl = downloadDao.getDownloadSync(track.videoId) ?: continue
            val currentPath = dl.localFilePath ?: continue
            val updatedPath = if (currentPath.startsWith("content://media/") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/Obsidian Music/$newClean/")
                    }
                    context.contentResolver.update(Uri.parse(currentPath), values, null, null)
                }
                currentPath
            } else if (currentPath.startsWith("content://")) {
                val fileName = runCatching {
                    DocumentFile.fromSingleUri(context, Uri.parse(currentPath))?.name
                        ?: Uri.decode(currentPath).substringAfterLast('/')
                }.getOrNull()
                fileName?.let { newSafFilesByName[it] }
            } else {
                val oldPrefix = internalOldDir.absolutePath
                val raw = currentPath.removePrefix("file://")
                if (raw.startsWith(oldPrefix)) {
                    val candidate = internalNewDir.absolutePath + raw.removePrefix(oldPrefix)
                    if (File(candidate).exists()) candidate else null
                } else null
            }
            if (updatedPath != null && updatedPath != currentPath) {
                markCompleted(dl.videoId, updatedPath, dl.localArtworkPath)
            }
        }
    }

    private fun deleteLocalTarget(path: String?): Boolean {
        if (path.isNullOrBlank()) return true
        return try {
            if (path.startsWith("content://")) {
                val uri = Uri.parse(path)
                val deletedByDoc = runCatching { DocumentFile.fromSingleUri(context, uri)?.delete() == true }.getOrDefault(false)
                if (deletedByDoc) return true
                val deletedByContract = runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }.getOrDefault(false)
                if (deletedByContract) return true
                val deletedByResolver = runCatching { context.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
                if (!deletedByResolver) {
                    ObsidianLog.w("DownloadRepository", "Failed to delete SAF document: $path")
                }
                deletedByResolver
            } else {
                val f = if (path.startsWith("file:")) File(Uri.parse(path).path ?: return false) else File(path)
                !f.exists() || f.delete()
            }
        } catch (e: Exception) {
            ObsidianLog.w("DownloadRepository", "Delete failed for $path: ${e.message}")
            false
        }
    }

    fun getAllDownloads(): Flow<List<DownloadEntity>> {
        return downloadDao.getAllDownloads()
    }

    /** Folder-scoped download state that honours per-folder cancellations for shared tracks. */
    fun getDownloadsForFolder(folderId: Long): Flow<List<DownloadEntity>> {
        return downloadDao.getDownloadsForFolder(folderId)
    }

    fun getDownload(videoId: String): Flow<DownloadEntity?> {
        return downloadDao.getDownload(videoId)
    }

    suspend fun getDownloadSync(videoId: String): DownloadEntity? {
        return downloadDao.getDownloadSync(videoId)?.also(::indexEntity)
    }

    /** Fast in-memory check whether [videoId] currently has a completed download record. */
    fun hasCachedCompletedDownload(videoId: String): Boolean {
        val entry = downloadsById[videoId] ?: return false
        return entry.status == DownloadState.COMPLETED.name && !entry.localFilePath.isNullOrBlank()
    }

    /** Removes a stale download record whose backing file was deleted externally. */
    suspend fun forgetMissingDownload(videoId: String) = withContext(Dispatchers.IO) {
        unindexEntity(videoId)
        runCatching { downloadDao.deleteDownload(videoId) }
            .onFailure { ObsidianLog.w("DownloadRepository", "Failed to forget missing download $videoId: ${it.message}") }
    }

    suspend fun insertDownload(folderId: Long, download: DownloadEntity) {
        val cancelledInFolder = folderId > 0L && runCatching {
            downloadDao.isTrackCancelledInFolder(folderId, download.videoId)
        }.getOrDefault(false)
        downloadDao.insertDownload(download)
        indexEntity(download)
        // If the folder was cancelled while the job was starting, keep its override intact. The
        // shared transfer can still finish for another folder without un-cancelling this one.
        if (!cancelledInFolder) {
            downloadDao.beginTransfer(folderId)
            val folderName = runCatching { playlistDao.getPlaylistByIdSync(folderId)?.name }.getOrNull().orEmpty()
            DownloadNotificationManager.onDownloadStarted(
                videoId = download.videoId,
                title = download.title,
                artist = download.artist,
                folderId = folderId,
                folderName = folderName,
            )
        }
    }

    /**
     * Registers a folder that joined an already running shared transfer for [videoId].
     * Runs under the cancellation mutex so a concurrent folder cancellation cannot be overwritten.
     */
    suspend fun onFolderJoinedSharedDownload(
        folderId: Long,
        videoId: String,
        title: String,
        artist: String,
    ) {
        if (folderId <= 0L || videoId.isBlank()) return
        cancellationMutex.withLock {
            val manager = downloadManagerProvider.get()
            if (!manager.isFolderWaiting(videoId, folderId)) {
                // The owner may have completed just before this join registered; a completed song
                // is available to the folder, so do not leave a stale cancellation override.
                val current = downloadDao.getDownloadSync(videoId)
                if (current?.status == DownloadState.COMPLETED.name) {
                    downloadDao.clearFolderOverride(folderId, videoId)
                    reconcileFolderSyncState(folderId)
                }
                return@withLock
            }
            val folder = playlistDao.getPlaylistByIdSync(folderId)?.takeIf { it.isDownloadFolder }
                ?: return@withLock
            downloadDao.clearFolderOverride(folderId, videoId)
            downloadDao.beginTransfer(folderId)
            DownloadNotificationManager.onDownloadStarted(
                videoId = videoId,
                title = title,
                artist = artist,
                folderId = folderId,
                folderName = folder.name,
            )
        }
    }

    suspend fun updateProgress(videoId: String, progress: Float, status: String) {
        downloadDao.updateProgress(videoId, progress, status)
        downloadsById[videoId]?.let { downloadsById[videoId] = it.copy(progress = progress, status = status) }
        DownloadNotificationManager.onProgress(videoId, progress, status)
    }

    fun notifyDownloadFailed(videoId: String, title: String, reason: String) {
        DownloadNotificationManager.onFailed(videoId, title, reason)
    }

    suspend fun markCompleted(videoId: String, path: String, artworkPath: String? = null) {
        downloadDao.markCompleted(videoId, path, artworkPath)
        val existing = downloadsById[videoId] ?: downloadDao.getDownloadSync(videoId)
        if (existing != null) {
            indexEntity(
                existing.copy(
                    localFilePath = path,
                    localArtworkPath = artworkPath,
                    status = DownloadState.COMPLETED.name,
                    progress = 1.0f
                )
            )
            DownloadNotificationManager.onCompleted(videoId, existing.title)
        }
    }

    suspend fun markCompletedWithMetadata(
        videoId: String,
        path: String,
        artworkPath: String? = null,
        title: String,
        artist: String,
        thumbnailUrl: String = "",
    ) {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        val updated = downloadDao.markCompletedWithMetadata(
            videoId = videoId,
            path = path,
            artworkPath = artworkPath,
            title = cleanTitle,
            artist = cleanArtist,
            thumbnailUrl = thumbnailUrl,
        )
        check(updated == 1) { "Download was removed during publication" }
        runCatching {
            playlistDao.updateDownloadFolderTrackMetadata(
                videoId = videoId,
                title = cleanTitle,
                artist = cleanArtist,
                thumbnailUrl = thumbnailUrl,
            )
        }
        val existing = downloadsById[videoId] ?: downloadDao.getDownloadSync(videoId)
        if (existing != null) {
            indexEntity(
                existing.copy(
                    title = cleanTitle.ifBlank { existing.title },
                    artist = cleanArtist.ifBlank { existing.artist },
                    thumbnailUrl = thumbnailUrl.ifBlank { existing.thumbnailUrl },
                    localFilePath = path,
                    localArtworkPath = artworkPath,
                    status = DownloadState.COMPLETED.name,
                    progress = 1.0f,
                )
            )
            DownloadNotificationManager.onCompleted(videoId, cleanTitle.ifBlank { existing.title })
        }
    }

    suspend fun updateArtworkPath(videoId: String, artworkPath: String) {
        downloadDao.updateArtworkPath(videoId, artworkPath)
        val existing = downloadsById[videoId] ?: downloadDao.getDownloadSync(videoId)
        if (existing != null) {
            indexEntity(existing.copy(localArtworkPath = artworkPath))
        }
    }

    suspend fun markFailed(videoId: String, reason: String? = null) {
        val previous = downloadsById[videoId] ?: downloadDao.getDownloadSync(videoId)
        downloadDao.markFailed(videoId)
        downloadsById[videoId]?.let { downloadsById[videoId] = it.copy(status = DownloadState.FAILED.name, progress = 0f) }
        if (previous != null && previous.status in ACTIVE_DOWNLOAD_STATUSES) {
            DownloadNotificationManager.onFailed(
                videoId = videoId,
                title = previous.title,
                reason = reason?.takeIf { it.isNotBlank() } ?: "Download failed",
            )
        }
    }

    suspend fun discardCancelledDownload(videoId: String) {
        // Cancelled rows remain visible as CANCELLED; this only removes legacy FAILED remnants.
        if (downloadDao.deleteFailedDownload(videoId) == 1) unindexEntity(videoId)
    }

    /** Marks an existing active row as cancelled and reports the transition once. */
    suspend fun markCancelled(videoId: String, title: String? = null): Boolean {
        val previous = downloadsById[videoId] ?: downloadDao.getDownloadSync(videoId)
        if (previous?.status == DownloadState.COMPLETED.name) return false
        val updated = downloadDao.markCancelled(videoId)
        if (updated <= 0) return false
        val cached = downloadsById[videoId]
        if (cached != null) {
            downloadsById[videoId] = cached.copy(
                status = DownloadState.CANCELLED.name,
                progress = 0f,
            )
        } else if (previous != null) {
            indexEntity(previous.copy(status = DownloadState.CANCELLED.name, progress = 0f))
        }
        if (previous?.status in ACTIVE_DOWNLOAD_STATUSES) {
            DownloadNotificationManager.onCancelledIfTracked(
                videoId = videoId,
                title = title?.takeIf { it.isNotBlank() } ?: previous?.title,
            )
        }
        reconcileFoldersContainingVideo(videoId)
        return true
    }

    /**
     * Persists a cancelled outcome even when the job was cancelled before writing its row.
     * Safe to call repeatedly: the first transition to CANCELLED is reported to notifications.
     */
    suspend fun recordCancelledDownload(
        videoId: String,
        title: String,
        artist: String,
        thumbnailUrl: String,
        folderId: Long,
    ): Boolean {
        if (videoId.isBlank()) return false
        val existing = downloadsById[videoId] ?: downloadDao.getDownloadSync(videoId)
        if (existing?.status == DownloadState.COMPLETED.name) return false
        val wasActive = existing == null || existing.status in ACTIVE_DOWNLOAD_STATUSES
        if (existing == null) {
            val entity = DownloadEntity(
                videoId = videoId,
                title = title,
                artist = artist,
                thumbnailUrl = thumbnailUrl,
                status = DownloadState.CANCELLED.name,
                progress = 0f,
            )
            downloadDao.insertDownload(entity)
            indexEntity(entity)
        } else if (existing.status != DownloadState.CANCELLED.name) {
            downloadDao.markCancelled(videoId)
            indexEntity(existing.copy(status = DownloadState.CANCELLED.name, progress = 0f))
        }
        if (folderId > 0L) {
            downloadDao.upsertFolderOverride(
                DownloadFolderOverrideEntity(
                    folderId = folderId,
                    videoId = videoId,
                    status = DownloadState.CANCELLED.name,
                )
            )
        }
        if (wasActive) {
            DownloadNotificationManager.onCancelledIfTracked(
                videoId = videoId,
                title = title.ifBlank { existing?.title.orEmpty() },
            )
        }
        if (folderId > 0L) reconcileFolderSyncState(folderId)
        reconcileFoldersContainingVideo(videoId)
        return true
    }

    suspend fun ensureCancelledAfterCancel(videoId: String) {
        cancellationMutex.withLock {
            val existing = downloadDao.getDownloadSync(videoId) ?: return@withLock
            if (existing.status == DownloadState.COMPLETED.name) return@withLock
            if (existing.status != DownloadState.CANCELLED.name) {
                markCancelled(videoId, existing.title)
            }
            val folderIds = downloadDao.downloadFolderIdsForVideo(videoId)
            for (folderId in folderIds) {
                downloadDao.upsertFolderOverride(
                    DownloadFolderOverrideEntity(
                        folderId = folderId,
                        videoId = videoId,
                        status = DownloadState.CANCELLED.name,
                    )
                )
            }
            folderIds.forEach { reconcileFolderSyncState(it) }
        }
    }

    private suspend fun reconcileFoldersContainingVideo(videoId: String) {
        runCatching {
            downloadDao.downloadFolderIdsForVideo(videoId).forEach { reconcileFolderSyncState(it) }
        }
    }

    /**
     * Cancels a single track for one folder. Stops queued and active jobs, deletes partial files,
     * keeps already-completed downloads, and never stops a shared transfer another folder still needs.
     */
    suspend fun cancelTrackDownload(
        folderId: Long,
        videoId: String,
        title: String? = null,
        artist: String? = null,
        thumbnailUrl: String? = null,
    ): Boolean = cancellationMutex.withLock {
        cancelTrackDownloadLocked(folderId, videoId, title, artist, thumbnailUrl)
    }

    private suspend fun cancelTrackDownloadLocked(
        folderId: Long,
        videoId: String,
        title: String?,
        artist: String?,
        thumbnailUrl: String?,
    ): Boolean {
        if (videoId.isBlank()) return false
        val manager = downloadManagerProvider.get()
        val track = if (folderId > 0L) {
            playlistDao.getTracksForPlaylistSync(folderId).firstOrNull { it.videoId == videoId }
        } else null
        val current = downloadDao.getDownloadSync(videoId)
        val cancelledInFolder = if (folderId > 0L) {
            downloadDao.isTrackCancelledInFolder(folderId, videoId)
        } else false
        val folderIsWaiting = folderId > 0L && !cancelledInFolder &&
            manager.isFolderWaiting(videoId, folderId)
        val isGloballyActive = manager.isVideoActive(videoId) ||
            current?.status in ACTIVE_DOWNLOAD_STATUSES
        val otherWaitingFolders = manager.folderWaiterIds(videoId)
            .filterTo(HashSet()) { it != folderId }
        val decision = decideTrackCancel(
            currentStatus = current?.status,
            folderId = folderId,
            folderIsWaiting = folderIsWaiting,
            isGloballyActive = isGloballyActive,
            otherWaitingFolderIds = otherWaitingFolders,
        )
        if (decision == TrackCancelDecision.NONE) return false
        if (decision == TrackCancelDecision.DETACH_FROM_FOLDER) {
            if (!manager.isVideoActive(videoId)) {
                // Only a stale active row was left behind (for example after process death):
                // no shared job needs protecting, so persist cancellation for the row as well.
                recordCancelledDownload(
                    videoId = videoId,
                    title = title?.takeIf { it.isNotBlank() } ?: track?.title?.takeIf { it.isNotBlank() } ?: current?.title.orEmpty(),
                    artist = artist?.takeIf { it.isNotBlank() } ?: track?.artist?.takeIf { it.isNotBlank() } ?: current?.artist.orEmpty(),
                    thumbnailUrl = thumbnailUrl?.takeIf { it.isNotBlank() } ?: track?.thumbnailUrl?.takeIf { it.isNotBlank() } ?: current?.thumbnailUrl.orEmpty(),
                    folderId = folderId,
                )
                return true
            }
            // Another folder still needs this song: only detach this folder from the shared job.
            downloadDao.upsertFolderOverride(
                DownloadFolderOverrideEntity(
                    folderId = folderId,
                    videoId = videoId,
                    status = DownloadState.CANCELLED.name,
                )
            )
            manager.detachFolderWaiter(videoId, folderId)
            updateNotificationAfterFolderDetach(manager, folderId, videoId)
            reconcileFolderSyncState(folderId)
            return true
        }

        manager.cancelDownloadAndAwait(videoId, deleteDbRow = false)
        val after = downloadDao.getDownloadSync(videoId)
        if (after?.status == DownloadState.COMPLETED.name) {
            // Publication committed before cancellation could stop the job: keep the downloaded song.
            if (folderId > 0L) {
                downloadDao.clearFolderOverride(folderId, videoId)
                reconcileFolderSyncState(folderId)
            }
            return false
        }
        recordCancelledDownload(
            videoId = videoId,
            title = title?.takeIf { it.isNotBlank() } ?: track?.title?.takeIf { it.isNotBlank() } ?: after?.title.orEmpty(),
            artist = artist?.takeIf { it.isNotBlank() } ?: track?.artist?.takeIf { it.isNotBlank() } ?: after?.artist.orEmpty(),
            thumbnailUrl = thumbnailUrl?.takeIf { it.isNotBlank() } ?: track?.thumbnailUrl?.takeIf { it.isNotBlank() } ?: after?.thumbnailUrl.orEmpty(),
            folderId = folderId,
        )
        return true
    }

    private suspend fun updateNotificationAfterFolderDetach(
        manager: DownloadManager,
        detachedFolderId: Long,
        videoId: String,
    ) {
        val remainingFolderIds = manager.folderWaiterIds(videoId)
            .filter { it != detachedFolderId }
        val nextFolder = remainingFolderIds.firstNotNullOfOrNull { folderId ->
            playlistDao.getPlaylistByIdSync(folderId)?.takeIf { it.isDownloadFolder }
        } ?: return
        DownloadNotificationManager.onFolderChanged(
            videoId = videoId,
            folderId = nextFolder.id,
            folderName = nextFolder.name,
        )
    }

    /**
     * Cancels all active or queued downloads in [folderId], or only [videoIds] when provided.
     * Returns how many distinct active tracks were cancelled.
     */
    suspend fun cancelTracksInFolder(folderId: Long, videoIds: Collection<String>? = null): Int {
        if (folderId <= 0L) return 0
        val cancelled = cancellationMutex.withLock {
            val manager = downloadManagerProvider.get()
            val tracksByVideo = playlistDao.getTracksForPlaylistSync(folderId).associateBy { it.videoId }
            val targets = resolveFolderCancelTargets(
                activeWaiterVideoIds = manager.activeVideoIdsForFolder(folderId),
                activeGlobalVideoIdsInFolder = downloadDao.activeTrackIds(folderId).toSet(),
                cancelledVideoIdsInFolder = downloadDao.cancelledVideoIdsForFolder(folderId).toSet(),
                requestedVideoIds = videoIds,
            )
            if (targets.isEmpty()) {
                0
            } else {
                val count = java.util.concurrent.atomic.AtomicInteger(0)
                coroutineScope {
                    targets.map { videoId ->
                        async {
                            val track = tracksByVideo[videoId]
                            val didCancel = cancelTrackDownloadLocked(
                                folderId = folderId,
                                videoId = videoId,
                                title = track?.title,
                                artist = track?.artist,
                                thumbnailUrl = track?.thumbnailUrl,
                            )
                            if (didCancel) count.incrementAndGet()
                        }
                    }.forEach { it.await() }
                }
                count.get()
            }
        }
        reconcileFolderSyncState(folderId)
        return cancelled
    }

    suspend fun cancelFolderDownloads(folderId: Long): Int =
        cancelTracksInFolder(folderId, videoIds = null)

    /** Stops every active or queued download across all folders while keeping completed files. */
    suspend fun cancelAllDownloads(): Int = cancellationMutex.withLock {
        val manager = downloadManagerProvider.get()
        val activeIds = resolveCancelAllVideoIds(
            managerActiveVideoIds = manager.activeVideoIds(),
            dbActiveVideoIds = downloadDao.activeVideoIds().toSet(),
        )
        if (activeIds.isEmpty()) return@withLock 0

        val folderIds = downloadDao.folderIds()
        val tracksByVideo = HashMap<String, PlaylistTrackEntity>()
        for (folderId in folderIds) {
            playlistDao.getTracksForPlaylistSync(folderId).forEach { track ->
                tracksByVideo.putIfAbsent(track.videoId, track)
            }
        }
        var cancelled = 0
        for (videoId in activeIds) {
            val current = downloadDao.getDownloadSync(videoId)
            if (current?.status == DownloadState.COMPLETED.name) continue
            val containingFolders = downloadDao.downloadFolderIdsForVideo(videoId)
            // Persist folder isolation before stopping the shared job: retrying in one folder later
            // must not resurrect a cancellation that was requested for another folder.
            for (folderId in containingFolders) {
                downloadDao.upsertFolderOverride(
                    DownloadFolderOverrideEntity(
                        folderId = folderId,
                        videoId = videoId,
                        status = DownloadState.CANCELLED.name,
                    )
                )
                manager.detachFolderWaiter(videoId, folderId)
            }
            manager.cancelDownloadAndAwait(videoId, deleteDbRow = false)
            val after = downloadDao.getDownloadSync(videoId)
            if (after?.status == DownloadState.COMPLETED.name) {
                // Publication won the race: keep the downloaded song and remove synthetic overrides.
                containingFolders.forEach { downloadDao.clearFolderOverride(it, videoId) }
                continue
            }
            val track = tracksByVideo[videoId]
            recordCancelledDownload(
                videoId = videoId,
                title = current?.title?.takeIf { it.isNotBlank() }
                    ?: track?.title?.takeIf { it.isNotBlank() }
                    ?: "song",
                artist = current?.artist?.takeIf { it.isNotBlank() } ?: track?.artist.orEmpty(),
                thumbnailUrl = current?.thumbnailUrl?.takeIf { it.isNotBlank() } ?: track?.thumbnailUrl.orEmpty(),
                folderId = -1L,
            )
            cancelled += 1
        }
        folderIds.forEach { reconcileFolderSyncState(it) }
        cancelled
    }

    fun isDownloadsAllowedNow(): Boolean = userPreferencesManager.downloadsAllowedNow

    /**
     * Single-track download entry point shared by the player, track action sheets and discovery.
     *
     * Unlike the old path, this verifies that the folder membership actually exists before the
     * download job is launched. Previously the job could exit immediately at its folder-membership
     * guard when `addTrackToPlaylist` rejected or skipped the row, while the UI still showed
     * "Downloading...", making the download appear to cancel itself.
     */
    suspend fun enqueueSingleTrackDownload(
        folderId: Long,
        videoId: String,
        title: String,
        artist: String,
        thumbnailUrl: String,
        metadata: com.varun.obsidian.core.download.DownloadTrackMetadata? = null,
        onComplete: suspend () -> Unit = {},
    ): Boolean {
        if (videoId.isBlank()) {
            ObsidianLog.w("DownloadRepository", "Single download skipped: empty video id")
            return false
        }
        return cancellationMutex.withLock {
            val folder = playlistDao.getPlaylistByIdSync(folderId)?.takeIf { it.isDownloadFolder }
            if (folder == null) {
                ObsidianLog.w("DownloadRepository", "Single download skipped for $videoId: folder $folderId not found")
                return@withLock false
            }
            folderSyncMutex.withLock {
                if (playlistDao.isTrackInPlaylist(folderId, videoId)) return@withLock
                val inserted = playlistDao.insertTracks(listOf(
                    PlaylistTrackEntity(
                        playlistId = folderId,
                        videoId = videoId,
                        title = title,
                        artist = artist,
                        thumbnailUrl = thumbnailUrl,
                    )
                ))
                if (inserted.any { it != -1L } || playlistDao.isTrackInPlaylist(folderId, videoId)) {
                    playlistDao.updateTrackCount(folderId)
                    playlistDao.updateCoverArtUrl(
                        folderId,
                        playlistDao.getTopThumbnailsForPlaylist(folderId).joinToString(",")
                    )
                }
            }
            if (!playlistDao.isTrackInPlaylist(folderId, videoId)) {
                ObsidianLog.w("DownloadRepository", "Single download skipped for $videoId: folder membership was not created")
                return@withLock false
            }
            // Starting/retrying clears only this folder's previous cancellation. Both operations
            // are serialized with cancellation so a queued start cannot cancel itself later.
            downloadDao.clearFolderOverride(folderId, videoId)
            ObsidianLog.i("DownloadRepository", "Single download enqueued for $videoId in folder ${folder.id}")
            downloadManagerProvider.get().startDownload(
                videoId = videoId,
                title = title,
                artist = artist,
                thumbnailUrl = thumbnailUrl,
                playlistName = folder.name,
                metadata = metadata,
                folderId = folderId,
                onComplete = {
                    reconcileFolderSyncState(folderId)
                    onComplete()
                }
            )
            true
        }
    }

    suspend fun enqueueBatchFolderDownload(
        playlistName: String,
        tracks: List<PlaylistTrackEntity>,
        onMessage: ((String) -> Unit)? = null,
        sourceId: String? = null,
    ) = cancellationMutex.withLock {
        val assets = tracks.distinctBy { it.videoId }
        val missing = withContext(Dispatchers.IO) {
            val verified = assets.map { it.videoId }.chunked(500)
                .flatMap { downloadDao.getDownloads(it) }
                .filter { it.status == DownloadState.COMPLETED.name && resolveValidLocalUri(it.localFilePath) != null }
                .mapTo(HashSet()) { it.videoId }
            assets.filter { it.videoId !in verified }
        }
        val decision = resolveBatchDownloadDecision(
            playlistName, assets.size, missing.size,
            isDownloadsAllowedNow() || missing.all { AudioStreamRepository.isLocalMediaId(it.videoId) }
        )
        onMessage?.invoke(decision.message)
        if (assets.isEmpty() || (!decision.shouldEnqueue && missing.isNotEmpty())) return@withLock

        val folderId = getOrCreateCollectionDownloadFolder(playlistName, sourceId)
        if (folderId < 0L) return@withLock
        val folder = playlistDao.getPlaylistByIdSync(folderId)
        if (folder?.isDownloadFolder != true) {
            ObsidianLog.w("DownloadRepository", "Batch download skipped for '$playlistName': folder $folderId is not a download folder")
            return@withLock
        }
        val folderName = folder.name
        // A shared file needs membership in every requested folder, even when already stored.
        val folderReady = folderSyncMutex.withLock {
            if (playlistDao.getPlaylistByIdSync(folderId)?.isDownloadFolder != true) {
                return@withLock false
            }
            val members = playlistDao.getTracksForPlaylistSync(folderId).mapTo(HashSet()) { it.videoId }
            val additions = assets.filter { it.videoId !in members }.map {
                PlaylistTrackEntity(playlistId = folderId, videoId = it.videoId, title = it.title,
                    artist = it.artist, thumbnailUrl = it.thumbnailUrl)
            }
            if (additions.isNotEmpty()) {
                playlistDao.insertTracks(additions)
                playlistDao.updateTrackCount(folderId)
                playlistDao.updateCoverArtUrl(folderId, playlistDao.getTopThumbnailsForPlaylist(folderId).joinToString(","))
            }
            if (missing.isNotEmpty()) {
                val total = members.size + additions.size
                playlistDao.updateSyncState(folderId, "SYNCING", total - missing.size, total)
            }
            true
        }
        if (!folderReady) {
            ObsidianLog.w("DownloadRepository", "Batch download skipped for '$folderName': folder $folderId is not a download folder")
            return@withLock
        }
        if (missing.isEmpty()) {
            reconcileFolderSyncState(folderId)
            return@withLock
        }
        // Starting a fresh batch clears this folder's earlier cancellations, but never
        // another folder's cancellation for a shared track. The cancellation mutex is held across
        // the whole launch so "Cancel playlist download" cannot be lost mid-batch.
        val dm = downloadManagerProvider.get()
        DownloadNotificationManager.prepareBatch(
            folderId = folderId,
            folderName = folderName,
            tracks = missing.map { Triple(it.videoId, it.title, it.artist) },
        )
        for (track in missing) {
            downloadDao.clearFolderOverride(folderId, track.videoId)
            dm.startDownload(
                videoId = track.videoId,
                title = track.title,
                artist = track.artist,
                thumbnailUrl = track.thumbnailUrl,
                playlistName = folderName,
                folderId = folderId,
                onComplete = { reconcileFolderSyncState(folderId) }
            )
        }
    }

    suspend fun activeTrackIds(folderId: Long): Set<String> = downloadDao.activeTrackIds(folderId).toSet()

    suspend fun isFolderMember(folderId: Long, videoId: String): Boolean =
        playlistDao.isTrackInPlaylist(folderId, videoId)

    suspend fun reconcileFolderSyncState(folderId: Long) {
        folderSyncMutex.withLock {
            val folder = playlistDao.getPlaylistByIdSync(folderId) ?: return@withLock
            if (!folder.isDownloadFolder) return@withLock
            val counts = downloadDao.folderCounts(folderId)
            if (folder.syncState != counts.state || folder.syncProgress != counts.completed || folder.syncTotal != counts.total) {
                playlistDao.updateSyncState(folderId, counts.state, counts.completed, counts.total)
            }
        }
    }
}

internal data class BatchDownloadDecision(
    val shouldEnqueue: Boolean,
    val message: String
)

internal fun resolveBatchDownloadDecision(
    playlistName: String,
    totalTracks: Int,
    missingTracksCount: Int,
    downloadsAllowedNow: Boolean
): BatchDownloadDecision = when {
    totalTracks <= 0 -> BatchDownloadDecision(false, "No songs to download in '$playlistName'.")
    missingTracksCount <= 0 -> BatchDownloadDecision(false, "All $totalTracks songs are already downloaded offline!")
    !downloadsAllowedNow -> BatchDownloadDecision(
        false,
        "Download over Wi-Fi only is enabled. Connect to Wi-Fi to download."
    )
    missingTracksCount == totalTracks -> BatchDownloadDecision(
        true,
        "Downloading $totalTracks songs to '$playlistName'..."
    )
    else -> BatchDownloadDecision(
        true,
        "Downloading $missingTracksCount new songs to '$playlistName'..."
    )
}

internal fun computeFolderActiveProgress(
    folderTrackIds: Set<String>,
    activeDownloads: List<DownloadEntity>,
    syncProgress: Int,
    syncTotal: Int
): Float {
    if (folderTrackIds.isEmpty() || activeDownloads.isEmpty() || syncTotal <= syncProgress) return 0f
    val maxRemaining = (syncTotal - syncProgress).coerceAtLeast(0).toFloat()
    val sum = activeDownloads
        .asSequence()
        .filter { it.videoId in folderTrackIds }
        .sumOf { it.progress.toDouble() }
        .toFloat()
    return sum.coerceIn(0f, maxRemaining)
}
