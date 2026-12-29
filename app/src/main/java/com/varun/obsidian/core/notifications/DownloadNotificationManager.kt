package com.varun.obsidian.core.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager as AndroidNotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.varun.obsidian.BuildConfig
import com.varun.obsidian.core.utils.ObsidianLog

data class DownloadNotificationFailure(val title: String, val reason: String)

data class DownloadCancelTarget(
    val videoId: String,
    val title: String,
    val folderId: Long,
    val folderName: String,
)

internal fun formatDownloadSummary(
    completed: Int,
    failed: List<DownloadNotificationFailure>,
    cancelled: Int,
): String {
    val parts = ArrayList<String>(3)
    parts += "$completed downloaded"
    if (failed.isNotEmpty()) parts += "${failed.size} failed"
    if (cancelled > 0) parts += "$cancelled cancelled"
    return parts.joinToString(", ")
}

internal fun formatDownloadFailureDetails(failed: List<DownloadNotificationFailure>, maxLines: Int = 12): String {
    if (failed.isEmpty()) return ""
    return failed.take(maxLines).joinToString("\n") { failure ->
        val cleanTitle = failure.title.trim().ifBlank { "Unknown song" }
        val cleanReason = failure.reason.trim().ifBlank { "Unknown error" }
        "• $cleanTitle — $cleanReason"
    } + if (failed.size > maxLines) "\n…and ${failed.size - maxLines} more" else ""
}

internal fun formatDownloadedSuccessTitle(title: String): String =
    "Downloaded: ${title.trim().ifBlank { "Unknown song" }}"

internal fun formatBatchDownloadedSummary(count: Int): String =
    if (count == 1) "1 song downloaded" else "$count songs downloaded"

internal fun formatBatchDownloadedDetails(titles: List<String>, maxLines: Int = 10): String {
    if (titles.isEmpty()) return ""
    val lines = titles.map(::formatDownloadedSuccessTitle)
    if (lines.size <= maxLines) return lines.joinToString("\n")
    val hidden = lines.size - maxLines
    return "…and $hidden more\n" + lines.takeLast(maxLines).joinToString("\n")
}

/**
 * Single, throttled system notification for active downloads and their final outcome.
 *
 * State is updated directly by DownloadRepository on the download lifecycle so updates keep
 * working while the app is backgrounded as long as the process is alive. The channel is a quiet
 * low-importance channel (no sound/vibration) and posting respects POST_NOTIFICATIONS on 33+.
 */
object DownloadNotificationManager {
    private const val TAG = "DownloadNotifications"
    internal const val CHANNEL_ID = "OBSIDIAN_DOWNLOADS"
    val ACTION_CANCEL_DOWNLOADS = "${BuildConfig.APPLICATION_ID}.action.CANCEL_DOWNLOADS"
    val ACTION_OPEN_DOWNLOADS = "${BuildConfig.APPLICATION_ID}.action.OPEN_DOWNLOADS"
    private const val NOTIFICATION_ID = 4101
    private const val SINGLE_SUCCESS_NOTIFICATION_ID = 4102
    private const val BATCH_SUCCESS_NOTIFICATION_ID = 4104
    private const val SUCCESS_GROUP_KEY = "com.varun.obsidian.DOWNLOAD_SUCCESS"
    private const val THROTTLE_MS = 900L

    private data class ActiveDownload(
        val videoId: String,
        val title: String,
        val artist: String,
        val folderId: Long,
        val folderName: String,
        val isBatch: Boolean = false,
        val progress: Float = 0f,
        val status: String = "PENDING",
    )

    private data class SessionState(
        val active: LinkedHashMap<String, ActiveDownload> = LinkedHashMap(),
        var total: Int = 0,
        var completed: Int = 0,
        val failed: MutableList<DownloadNotificationFailure> = ArrayList(),
        var cancelled: Int = 0,
        var currentVideoId: String? = null,
        var lastPostedAt: Long = 0L,
        var batchFolderName: String = "",
        val batchCompletedTitles: MutableList<String> = ArrayList(),
        var lastSingleSuccessTitle: String? = null,
    )

    private var context: Context? = null
    private var session: SessionState? = null

    @Synchronized
    fun init(ctx: Context) {
        val appContext = ctx.applicationContext
        context = appContext
        ensureChannel(appContext)
        // Reconcile a notification left over from a previous process if nothing is active.
        if (session == null) {
            runCatching { NotificationManagerCompat.from(appContext).cancel(NOTIFICATION_ID) }
        }
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? AndroidNotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Download progress",
            AndroidNotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Quiet progress and results for music downloads"
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    /** Pre-registers a batch so the denominator ("3 of 20") is stable from the first update. */
    @Synchronized
    fun prepareBatch(folderId: Long, folderName: String, tracks: List<Triple<String, String, String>>) {
        if (tracks.isEmpty()) return
        val state = ensureSession()
        if (state.active.isEmpty() && state.batchCompletedTitles.isEmpty()) {
            cancelNotification(BATCH_SUCCESS_NOTIFICATION_ID)
        }
        state.batchFolderName = folderName.ifBlank { state.batchFolderName }
        for ((videoId, title, artist) in tracks) {
            if (videoId.isBlank()) continue
            val existing = state.active[videoId]
            if (existing != null) {
                state.active[videoId] = existing.copy(isBatch = true)
                continue
            }
            state.active[videoId] = ActiveDownload(videoId, title, artist, folderId, folderName, isBatch = true)
            state.total += 1
            if (state.currentVideoId == null) state.currentVideoId = videoId
        }
        postProgress(force = true)
    }

    @Synchronized
    fun onDownloadStarted(
        videoId: String,
        title: String,
        artist: String,
        folderId: Long,
        folderName: String = "",
    ) {
        if (videoId.isBlank()) return
        val state = ensureSession()
        val existing = state.active[videoId]
        if (existing != null) {
            state.active[videoId] = existing.copy(
                title = title.ifBlank { existing.title },
                artist = artist.ifBlank { existing.artist },
                folderId = folderId,
                folderName = folderName.ifBlank { existing.folderName },
            )
        } else {
            state.active[videoId] = ActiveDownload(videoId, title, artist, folderId, folderName)
            state.total += 1
        }
        state.currentVideoId = videoId
        postProgress(force = true)
    }

    /** Switches the folder shown for a shared transfer after another folder detached. */
    @Synchronized
    fun onFolderChanged(videoId: String, folderId: Long, folderName: String) {
        val state = session ?: return
        val existing = state.active[videoId] ?: return
        state.active[videoId] = existing.copy(folderId = folderId, folderName = folderName)
        if (state.currentVideoId == videoId) postProgress(force = true)
    }

    @Synchronized
    fun onProgress(videoId: String, progress: Float, status: String) {
        val state = session ?: return
        val existing = state.active[videoId] ?: return
        state.active[videoId] = existing.copy(
            progress = progress.coerceIn(0f, 1f),
            status = status,
        )
        if (status == "DOWNLOADING") state.currentVideoId = videoId
        postProgress(force = false)
    }

    @Synchronized
    fun onCompleted(videoId: String, title: String) {
        val state = session ?: return
        val existing = state.active.remove(videoId) ?: return
        state.completed += 1
        val cleanTitle = title.trim().ifBlank { existing.title.trim() }.ifBlank { "Unknown song" }
        if (existing.isBatch) {
            state.batchCompletedTitles += cleanTitle
            postBatchSuccess(state, cleanTitle)
        } else {
            state.lastSingleSuccessTitle = cleanTitle
            val isPureSingleSuccess = state.active.isEmpty() &&
                state.total == 1 &&
                state.failed.isEmpty() &&
                state.cancelled == 0
            if (!isPureSingleSuccess) {
                postSingleSuccess(cleanTitle, SINGLE_SUCCESS_NOTIFICATION_ID)
            }
        }
        advanceCurrent(state)
        maybeFinish(state)
    }

    @Synchronized
    fun onFailed(videoId: String, title: String, reason: String) {
        val state = ensureSession()
        val existing = state.active.remove(videoId)
        if (existing == null && videoId.isNotBlank()) {
            // A pre-start failure that was not part of a prepared batch belongs to this session.
            state.total += 1
        }
        state.failed += DownloadNotificationFailure(
            title = title.ifBlank { existing?.title.orEmpty() },
            reason = reason,
        )
        advanceCurrent(state)
        maybeFinish(state)
    }

    @Synchronized
    fun onCancelled(videoId: String, title: String) {
        val state = ensureSession()
        val existing = state.active.remove(videoId)
        if (existing == null && videoId.isNotBlank()) state.total += 1
        state.cancelled += 1
        advanceCurrent(state)
        maybeFinish(state)
    }

    /** Records a cancellation only when the session still tracks this song as active. */
    @Synchronized
    fun onCancelledIfTracked(videoId: String, title: String? = null) {
        val state = session ?: return
        val existing = state.active.remove(videoId) ?: return
        state.cancelled += 1
        advanceCurrent(state)
        maybeFinish(state)
    }

    @Synchronized
    fun currentCancelTarget(): DownloadCancelTarget? {
        val state = session ?: return null
        val current = state.currentVideoId?.let { state.active[it] }
            ?: state.active.values.lastOrNull()
            ?: return null
        return DownloadCancelTarget(
            videoId = current.videoId,
            title = current.title,
            folderId = current.folderId,
            folderName = current.folderName,
        )
    }

    @Synchronized
    fun clear() {
        session = null
        cancelNotification(NOTIFICATION_ID)
        cancelNotification(SINGLE_SUCCESS_NOTIFICATION_ID)
        cancelNotification(BATCH_SUCCESS_NOTIFICATION_ID)
    }

    private fun ensureSession(): SessionState {
        val existing = session
        if (existing != null) return existing
        return SessionState().also { session = it }
    }

    private fun advanceCurrent(state: SessionState) {
        if (state.currentVideoId != null && state.active.containsKey(state.currentVideoId)) return
        state.currentVideoId = state.active.keys.lastOrNull()
    }

    private fun maybeFinish(state: SessionState) {
        if (state.active.isNotEmpty()) {
            postProgress(force = true)
            return
        }
        val pureSingleSuccess = state.total == 1 &&
            state.failed.isEmpty() &&
            state.cancelled == 0 &&
            state.batchCompletedTitles.isEmpty() &&
            state.lastSingleSuccessTitle != null
        if (pureSingleSuccess) {
            postSingleSuccess(state.lastSingleSuccessTitle.orEmpty(), NOTIFICATION_ID)
        } else {
            postSummary(state)
        }
        session = null
    }

    private fun postProgress(force: Boolean) {
        val ctx = context ?: return
        val state = session ?: return
        if (state.total <= 0) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - state.lastPostedAt < THROTTLE_MS) return
        state.lastPostedAt = now
        val current = state.currentVideoId?.let { state.active[it] }
            ?: state.active.values.lastOrNull()
        val done = state.completed + state.failed.size + state.cancelled
        val currentNumber = (done + 1).coerceAtMost(state.total.coerceAtLeast(1))
        val activeProgress = state.active.values.sumOf { it.progress.toDouble() }.toFloat()
        val overall = ((done + activeProgress) / state.total.toFloat()).coerceIn(0f, 1f)
        val currentTitle = current?.title.orEmpty().ifBlank { "song" }

        val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading $currentTitle")
            .setContentText("$currentNumber of ${state.total}")
            .setSubText(current?.artist?.takeIf { it.isNotBlank() })
            .setStyle(NotificationCompat.BigTextStyle().bigText("$currentTitle\n$currentNumber of ${state.total}"))
            .setProgress(100, (overall * 100f).toInt(), false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openDownloadsIntent(ctx))

        builder.addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            "Cancel",
            cancelChoiceIntent(ctx),
        )
        postIfAllowed(ctx, builder)
    }

    private fun postSingleSuccess(title: String, notificationId: Int) {
        val ctx = context ?: return
        val successTitle = formatDownloadedSuccessTitle(title)
        val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(successTitle)
            .setContentText("Tap to open Downloads")
            .setStyle(NotificationCompat.BigTextStyle().bigText(successTitle))
            .setOngoing(false)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openDownloadsIntent(ctx))
        postIfAllowed(ctx, builder, notificationId)
    }

    private fun postBatchSuccess(state: SessionState, latestTitle: String) {
        val ctx = context ?: return
        val count = state.batchCompletedTitles.size
        val successTitle = formatDownloadedSuccessTitle(latestTitle)
        val summary = formatBatchDownloadedSummary(count)
        val details = formatBatchDownloadedDetails(state.batchCompletedTitles)
        val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(successTitle)
            .setContentText(summary)
            .setSubText(state.batchFolderName.takeIf { it.isNotBlank() })
            .setStyle(NotificationCompat.BigTextStyle().bigText(details.ifBlank { summary }))
            .setNumber(count)
            .setOngoing(false)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setGroup(SUCCESS_GROUP_KEY)
            .setGroupSummary(true)
            .setContentIntent(openDownloadsIntent(ctx))
        postIfAllowed(ctx, builder, BATCH_SUCCESS_NOTIFICATION_ID)
    }

    private fun postSummary(state: SessionState) {
        val ctx = context ?: return
        val summary = formatDownloadSummary(state.completed, state.failed, state.cancelled)
        val details = formatDownloadFailureDetails(state.failed)
        val title = when {
            state.failed.isNotEmpty() -> "Download finished with errors"
            state.cancelled > 0 && state.completed == 0 -> "Downloads cancelled"
            else -> "Download complete"
        }
        val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(
                if (state.failed.isEmpty()) android.R.drawable.stat_sys_download_done
                else android.R.drawable.stat_notify_error
            )
            .setContentTitle(title)
            .setContentText(summary)
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    if (details.isNotBlank()) "$summary\n$details" else summary
                )
            )
            .setOngoing(false)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openDownloadsIntent(ctx))
        postIfAllowed(ctx, builder)
    }

    private fun cancelChoiceIntent(ctx: Context): PendingIntent {
        val intent = Intent(ctx, com.varun.obsidian.MainActivity::class.java).apply {
            action = ACTION_CANCEL_DOWNLOADS
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            ctx,
            4103,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun openDownloadsIntent(ctx: Context): PendingIntent {
        val intent = Intent(ctx, com.varun.obsidian.MainActivity::class.java).apply {
            action = ACTION_OPEN_DOWNLOADS
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            ctx,
            4102,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun cancelNotification(notificationId: Int) {
        val ctx = context ?: return
        runCatching { NotificationManagerCompat.from(ctx).cancel(notificationId) }
    }

    private fun postIfAllowed(
        ctx: Context,
        builder: NotificationCompat.Builder,
        notificationId: Int = NOTIFICATION_ID,
    ) {
        val hasPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        }
        if (!hasPermission) {
            ObsidianLog.d(TAG, "Download notification skipped: notification permission not granted")
            return
        }
        try {
            NotificationManagerCompat.from(ctx).notify(notificationId, builder.build())
        } catch (e: SecurityException) {
            ObsidianLog.w(TAG, "Download notification rejected: ${ObsidianLog.describe(e)}")
        }
    }

}
