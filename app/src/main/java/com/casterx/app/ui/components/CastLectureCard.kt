package com.casterx.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.casterx.app.services.CastConnectionStatus
import com.casterx.app.services.CastPlaybackStatus
import com.casterx.app.services.CastPlaybackUiState
import com.casterx.app.services.isCastLectureEnabled

@Composable
fun CastLectureCard(
    playbackState: CastPlaybackUiState,
    castStatus: CastConnectionStatus,
    hasSelectedVideo: Boolean,
    isRequestInProgress: Boolean,
    requestError: String?,
    onCastLecture: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isLoading = isRequestInProgress ||
        playbackState.status == CastPlaybackStatus.LOADING
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Cast lecture",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = onCastLecture,
                enabled = isCastLectureEnabled(
                    hasSelectedVideo = hasSelectedVideo,
                    castStatus = castStatus,
                    isRequestInProgress = isLoading,
                ),
            ) {
                if (isLoading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                }
                Text(
                    modifier = Modifier.padding(start = if (isLoading) 10.dp else 0.dp),
                    text = if (isLoading) "Starting playback…" else "Cast Lecture",
                )
            }

            if (playbackState.videoName != null) {
                Text(
                    text = playbackState.videoName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (playbackState.status != CastPlaybackStatus.IDLE) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Playback: ${playbackStatusLabel(playbackState.status)}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (playbackState.status == CastPlaybackStatus.ERROR) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }

            (requestError ?: playbackState.error)?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

private fun playbackStatusLabel(status: CastPlaybackStatus): String = when (status) {
    CastPlaybackStatus.IDLE -> "Idle"
    CastPlaybackStatus.LOADING -> "Loading"
    CastPlaybackStatus.PLAYING -> "Playing"
    CastPlaybackStatus.PAUSED -> "Paused"
    CastPlaybackStatus.BUFFERING -> "Buffering"
    CastPlaybackStatus.FINISHED -> "Finished"
    CastPlaybackStatus.ERROR -> "Error"
}
