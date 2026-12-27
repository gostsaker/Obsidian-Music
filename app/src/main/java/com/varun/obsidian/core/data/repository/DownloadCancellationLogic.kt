package com.varun.obsidian.core.data.repository

import com.varun.obsidian.core.data.local.DownloadState

internal enum class TrackCancelDecision {
    NONE,
    DETACH_FROM_FOLDER,
    STOP_SHARED_TRANSFER,
}

/**
 * Decides what cancelling one track in [folderId] means for the shared download job.
 *
 * The same song is stored once globally but can belong to several download folders. Only a
 * folder that is actually registered as waiting for the transfer may stop it, and only when no
 * other folder still waits for it. Otherwise cancellation stays folder-local (an override) and
 * leaves the shared transfer running for the other folder.
 *
 * Cancelling never applies to an already completed download.
 */
internal fun decideTrackCancel(
    currentStatus: String?,
    folderId: Long,
    folderIsWaiting: Boolean,
    isGloballyActive: Boolean = currentStatus == DownloadState.PENDING.name ||
        currentStatus == DownloadState.DOWNLOADING.name,
    activeDownloadStatuses: Set<String> = setOf(
        DownloadState.PENDING.name,
        DownloadState.DOWNLOADING.name,
    ),
    otherWaitingFolderIds: Set<Long> = emptySet(),
): TrackCancelDecision {
    // Already-completed songs are never cancelled or unlinked.
    if (currentStatus == DownloadState.COMPLETED.name) return TrackCancelDecision.NONE
    val globallyActive = isGloballyActive || currentStatus in activeDownloadStatuses || folderIsWaiting
    if (folderId <= 0L) {
        // Generic, non-folder-scoped cancel (legacy action) stops an active shared transfer.
        return if (globallyActive) TrackCancelDecision.STOP_SHARED_TRANSFER else TrackCancelDecision.NONE
    }
    if (!globallyActive) return TrackCancelDecision.NONE
    if (!folderIsWaiting) {
        // This folder is only showing the shared transfer requested by another folder.
        // Record a folder-local cancellation without stopping the other folder's download.
        return TrackCancelDecision.DETACH_FROM_FOLDER
    }
    if (otherWaitingFolderIds.any { it != folderId }) {
        return TrackCancelDecision.DETACH_FROM_FOLDER
    }
    return TrackCancelDecision.STOP_SHARED_TRANSFER
}

/**
 * Chooses the active tracks a folder-scoped cancel should act on.
 *
 * [requestedVideoIds] is null for "Cancel playlist download" and contains the selected track ids
 * for "Cancel selected". Cancelled overrides are removed so a song already marked Cancelled in
 * this folder is not counted twice (and queued/running shared jobs for other folders stay intact).
 */
internal fun resolveFolderCancelTargets(
    activeWaiterVideoIds: Set<String>,
    activeGlobalVideoIdsInFolder: Set<String>,
    cancelledVideoIdsInFolder: Set<String>,
    requestedVideoIds: Collection<String>? = null,
): Set<String> {
    val active = LinkedHashSet<String>()
    active.addAll(activeWaiterVideoIds)
    active.addAll(activeGlobalVideoIdsInFolder)
    active.removeAll(cancelledVideoIdsInFolder.toSet())
    if (requestedVideoIds == null) return active
    val requested = requestedVideoIds.toSet()
    return active.filterTo(LinkedHashSet()) { it in requested }
}

/** Every distinct queued or running video known either to the manager or persisted in Room. */
internal fun resolveCancelAllVideoIds(
    managerActiveVideoIds: Set<String>,
    dbActiveVideoIds: Set<String>,
): Set<String> {
    val targets = LinkedHashSet<String>(managerActiveVideoIds)
    targets.addAll(dbActiveVideoIds)
    return targets
}
