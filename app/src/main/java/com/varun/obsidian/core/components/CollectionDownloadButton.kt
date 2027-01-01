package com.varun.obsidian.core.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.varun.obsidian.core.data.repository.CollectionDownloadPhase
import com.varun.obsidian.core.data.repository.CollectionDownloadStatus
import com.varun.obsidian.core.utils.rememberReducedMotion
import com.varun.obsidian.theme.ObsidianChrome

/**
 * Shared collection action button used by album, playlist, chart, liked-songs and
 * library headers. Shows determinate download progress while running and transitions
 * to a checkmark when every track is available offline.
 */
@Composable
fun CollectionDownloadButton(
    status: CollectionDownloadStatus,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 50.dp,
    iconSize: Dp = 22.dp,
    containerColor: Color = ObsidianChrome.detailInk.copy(alpha = if (enabled) 0.14f else 0.07f),
    contentColor: Color = ObsidianChrome.detailInk.copy(alpha = if (enabled) 1f else 0.38f),
    progressColor: Color = MaterialTheme.colorScheme.primary,
    contentDescription: String = "Download all",
) {
    val reducedMotion = rememberReducedMotion()
    val interactive = enabled && !status.isDownloading
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(containerColor)
            .pressableScale(enabled = interactive, hapticsEnabled = false)
            .tapHapticClickable(enabled = interactive, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = status.phase,
            transitionSpec = {
                if (reducedMotion) {
                    fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                } else {
                    (fadeIn(tween(180)) + scaleIn(tween(180), initialScale = 0.72f))
                        .togetherWith(fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.72f))
                }
            },
            contentKey = { it },
            label = "collection_download_state",
        ) { phase ->
            when (phase) {
                CollectionDownloadPhase.DOWNLOADING -> {
                    if (status.progress > 0f) {
                        CircularProgressIndicator(
                            progress = { status.progress.coerceIn(0f, 1f) },
                            modifier = Modifier.size(iconSize + 2.dp),
                            color = progressColor,
                            strokeWidth = 2.5.dp,
                        )
                    } else {
                        CircularProgressIndicator(
                            modifier = Modifier.size(iconSize + 2.dp),
                            color = progressColor,
                            strokeWidth = 2.5.dp,
                        )
                    }
                }
                CollectionDownloadPhase.DOWNLOADED -> Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = "All songs downloaded",
                    tint = progressColor,
                    modifier = Modifier.size(iconSize),
                )
                CollectionDownloadPhase.IDLE -> Icon(
                    imageVector = Icons.Rounded.FileDownload,
                    contentDescription = contentDescription,
                    tint = contentColor,
                    modifier = Modifier.size(iconSize),
                )
            }
        }
    }
}
