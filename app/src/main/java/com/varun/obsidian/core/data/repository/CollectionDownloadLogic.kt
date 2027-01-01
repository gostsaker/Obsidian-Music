package com.varun.obsidian.core.data.repository

import com.varun.obsidian.core.data.local.DownloadEntity
import com.varun.obsidian.core.data.local.DownloadState
import com.varun.obsidian.core.data.local.PlaylistEntity
import com.varun.obsidian.core.data.local.PlaylistTrackEntity

enum class CollectionDownloadPhase {
    IDLE,
    DOWNLOADING,
    DOWNLOADED,
}

/** Shared header-button state for any downloadable collection. */
data class CollectionDownloadStatus(
    val phase: CollectionDownloadPhase = CollectionDownloadPhase.IDLE,
    val progress: Float = 0f,
    val completedTracks: Int = 0,
    val totalTracks: Int = 0,
    val folderId: Long? = null,
    val folderName: String? = null,
) {
    val isDownloading: Boolean get() = phase == CollectionDownloadPhase.DOWNLOADING
    val isDownloaded: Boolean get() = phase == CollectionDownloadPhase.DOWNLOADED
}

internal fun sanitizeDownloadFolderName(name: String): String {
    return name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        .takeUnless { it.isBlank() || it == "." || it == ".." } ?: "Untitled"
}

/**
 * Returns [baseName] when free, otherwise "Name (2)", "Name (3)", ... checking both
 * display-name and on-disk-safe-name collisions so two collections never share a folder.
 */
internal fun nextAvailableDownloadFolderName(
    baseName: String,
    existingNames: Collection<String>,
): String {
    val cleanBase = baseName.trim()
        .takeUnless { it.isBlank() || it == "." || it == ".." } ?: "Untitled"
    val usedRaw = HashSet<String>()
    val usedSanitized = HashSet<String>()
    existingNames.forEach { existing ->
        usedRaw += existing.trim().lowercase()
        usedSanitized += sanitizeDownloadFolderName(existing).lowercase()
    }
    fun isFree(candidate: String): Boolean =
        candidate.trim().lowercase() !in usedRaw &&
            sanitizeDownloadFolderName(candidate).lowercase() !in usedSanitized

    if (isFree(cleanBase)) return cleanBase
    var suffix = 2
    while (true) {
        val candidate = "$cleanBase ($suffix)"
        if (isFree(candidate)) return candidate
        suffix++
    }
}

internal fun findCollectionDownloadFolder(
    folders: List<PlaylistEntity>,
    sourceId: String?,
    title: String,
): PlaylistEntity? {
    val cleanSource = sourceId?.trim()?.takeIf { it.isNotBlank() }
    if (cleanSource != null) {
        folders.firstOrNull { it.sourceId == cleanSource }?.let { return it }
        // Legacy folders created before v17 have no source identity; reuse one by name.
        return folders.firstOrNull {
            it.sourceId == null && it.name.trim().equals(title.trim(), ignoreCase = true)
        }
    }
    return folders.firstOrNull {
        (it.sourceId == null || it.name.trim().equals(title.trim(), ignoreCase = true)) &&
            it.name.trim().equals(title.trim(), ignoreCase = true)
    }
}

/**
 * Derives header progress/check state from the collection's track list, all download rows,
 * and the matching download folder (when it has already been created).
 */
internal fun computeCollectionDownloadStatus(
    tracks: List<PlaylistTrackEntity>,
    downloads: List<DownloadEntity>,
    folder: PlaylistEntity?,
): CollectionDownloadStatus {
    val trackIds = tracks.asSequence()
        .map { it.videoId }
        .filter { it.isNotBlank() }
        .distinct()
        .toList()
    if (trackIds.isEmpty()) {
        return CollectionDownloadStatus(folderId = folder?.id, folderName = folder?.name)
    }
    val downloadsById = downloads.associateBy { it.videoId }
    var completed = 0
    var active = 0
    var activeProgress = 0f
    trackIds.forEach { id ->
        val download = downloadsById[id]
        when (download?.status) {
            DownloadState.COMPLETED.name -> completed++
            DownloadState.DOWNLOADING.name -> {
                active++
                activeProgress += download.progress.coerceIn(0f, 1f)
            }
            DownloadState.PENDING.name -> active++
        }
    }
    val total = trackIds.size
    val folderSyncing = folder?.syncState == "SYNCING"
    val isDownloading = completed < total && (active > 0 || folderSyncing)
    val fraction = if (completed >= total) 1f else (completed + activeProgress) / total.toFloat()
    val phase = when {
        completed >= total -> CollectionDownloadPhase.DOWNLOADED
        isDownloading -> CollectionDownloadPhase.DOWNLOADING
        else -> CollectionDownloadPhase.IDLE
    }
    return CollectionDownloadStatus(
        phase = phase,
        progress = fraction.coerceIn(0f, 1f),
        completedTracks = completed,
        totalTracks = total,
        folderId = folder?.id,
        folderName = folder?.name,
    )
}

/**
 * Derives collection status from a persisted download folder. Used by compact list rows
 * where the full track list is not loaded, so the row can still show live progress or the
 * downloaded checkmark without querying every track.
 */
internal fun computeCollectionDownloadStatusFromFolder(
    folder: PlaylistEntity?,
    activeProgress: Float = 0f,
    expectedTrackCount: Int = 0,
): CollectionDownloadStatus {
    val expected = expectedTrackCount.coerceAtLeast(0)
    if (folder == null) {
        return CollectionDownloadStatus(totalTracks = expected)
    }
    val folderTotal = if (folder.syncTotal > 0) folder.syncTotal else folder.trackCount
    val total = maxOf(folderTotal, expected)
    val completed = folder.syncProgress.coerceIn(0, total)
    val syncing = folder.syncState == "SYNCING"
    val allComplete = folder.syncState == "COMPLETED" && total > 0 && completed >= total
    val phase = when {
        allComplete -> CollectionDownloadPhase.DOWNLOADED
        syncing -> CollectionDownloadPhase.DOWNLOADING
        else -> CollectionDownloadPhase.IDLE
    }
    val progress = when {
        allComplete -> 1f
        syncing && total > 0 -> ((completed + activeProgress.coerceAtLeast(0f)) / total).coerceIn(0f, 1f)
        else -> 0f
    }
    return CollectionDownloadStatus(
        phase = phase,
        progress = progress,
        completedTracks = completed,
        totalTracks = total,
        folderId = folder.id,
        folderName = folder.name,
    )
}

/** Stable source identity used to keep collection downloads distinct without relying on title. */
internal fun sourceIdForCollection(kind: String, id: String): String {
    val cleanKind = kind.trim().lowercase()
    val cleanId = id.removePrefix("VL").trim()
    return "$cleanKind:$cleanId"
}

internal fun downloadSourceIdForPlaylist(playlist: PlaylistEntity): String? = when {
    playlist.isLikedSongs -> "liked_songs"
    playlist.isDownloadFolder -> playlist.sourceId
    !playlist.spotifyPlaylistId.isNullOrBlank() -> {
        val raw = playlist.spotifyPlaylistId
            .removePrefix("yt:")
            .removePrefix("spotify:playlist:")
            .removePrefix("VL")
        "playlist:$raw"
    }
    else -> "local_playlist:${playlist.id}"
}
