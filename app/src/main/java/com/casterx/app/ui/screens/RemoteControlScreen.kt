package com.casterx.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import com.casterx.app.services.CAST_PLAYBACK_RATES
import com.casterx.app.services.CastConnectionStatus
import com.casterx.app.services.CastPlaybackStatus
import com.casterx.app.services.CastPlaybackUiState
import com.casterx.app.services.isPlaybackRateConfirmed
import kotlin.math.roundToLong

@Composable
fun RemoteControlScreen(
    playbackState: StateFlow<CastPlaybackUiState>,
    deviceName: String?,
    connectionStatus: CastConnectionStatus,
    onBack: () -> Unit,
    onPlayPause: () -> Unit,
    onSeekBackward: () -> Unit,
    onSeekForward: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onPlaybackRateSelected: (Double) -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by playbackState.collectAsStateWithLifecycle()
    BackHandler(onBack = onBack)
    var isDragging by remember { mutableStateOf(false) }
    var sliderPosition by remember { mutableFloatStateOf(0f) }
    val duration = state.durationMillis.coerceAtLeast(0L)
    val progress = if (duration > 0L) {
        (state.positionMillis.toFloat() / duration).coerceIn(0f, 1f)
    } else {
        0f
    }

    LaunchedEffect(state.positionMillis, duration) {
        if (!isDragging) sliderPosition = progress
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back to home",
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
                Text(
                    modifier = Modifier.weight(1f),
                    text = "Now casting",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                TextButton(onClick = onDisconnect) {
                    Text("Disconnect")
                }
            }

            Spacer(modifier = Modifier.height(32.dp))

            Surface(
                modifier = Modifier.size(92.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
            ) {
                Text(
                    modifier = Modifier.padding(22.dp),
                    text = "CX",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = state.videoName ?: "Lecture",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = when (connectionStatus) {
                    CastConnectionStatus.CONNECTED ->
                        "Playing on ${deviceName ?: "Cast device"}"
                    CastConnectionStatus.RECONNECTING -> "Reconnecting to ${deviceName ?: "Cast device"}…"
                    else -> "Cast connection unavailable"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(20.dp))

            PlaybackStatus(state.status)

            Spacer(modifier = Modifier.height(18.dp))

            Slider(
                value = sliderPosition,
                onValueChange = { value ->
                    isDragging = true
                    sliderPosition = value
                },
                onValueChangeFinished = {
                    isDragging = false
                    if (duration > 0L && state.isSeekable) {
                        onSeekTo((sliderPosition * duration).roundToLong())
                    }
                },
                enabled = duration > 0L && state.isSeekable &&
                    !state.isCommandInProgress &&
                    connectionStatus == CastConnectionStatus.CONNECTED,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = formatDuration(state.positionMillis),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = if (duration > 0L) formatDuration(duration) else "--:--",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.height(22.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    modifier = Modifier
                        .size(64.dp)
                        .semantics { contentDescription = "Seek backward 10 seconds" },
                    onClick = onSeekBackward,
                    enabled = state.isSeekable && !state.isCommandInProgress &&
                        connectionStatus == CastConnectionStatus.CONNECTED,
                ) {
                    Text(
                        text = "−10",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                }
                Surface(
                    modifier = Modifier.padding(horizontal = 20.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                ) {
                    IconButton(
                        modifier = Modifier
                            .size(76.dp)
                            .semantics {
                                contentDescription = if (
                                    state.status == CastPlaybackStatus.PLAYING
                                ) {
                                    "Pause remote playback"
                                } else {
                                    "Resume remote playback"
                                }
                            },
                        onClick = onPlayPause,
                        enabled = !state.isCommandInProgress &&
                            connectionStatus == CastConnectionStatus.CONNECTED &&
                            state.status !in setOf(
                                CastPlaybackStatus.IDLE,
                                CastPlaybackStatus.LOADING,
                                CastPlaybackStatus.BUFFERING,
                                CastPlaybackStatus.ERROR,
                            ),
                    ) {
                        if (state.status == CastPlaybackStatus.LOADING ||
                            state.status == CastPlaybackStatus.BUFFERING
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(30.dp),
                                color = MaterialTheme.colorScheme.onPrimary,
                                strokeWidth = 3.dp,
                            )
                        } else {
                            if (state.status == CastPlaybackStatus.PLAYING) {
                                Text(
                                    text = "Ⅱ",
                                    style = MaterialTheme.typography.headlineMedium,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Default.PlayArrow,
                                    contentDescription = null,
                                    modifier = Modifier.size(38.dp),
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                )
                            }
                        }
                    }
                }
                IconButton(
                    modifier = Modifier
                        .size(64.dp)
                        .semantics { contentDescription = "Seek forward 10 seconds" },
                    onClick = onSeekForward,
                    enabled = state.isSeekable && !state.isCommandInProgress &&
                        connectionStatus == CastConnectionStatus.CONNECTED,
                ) {
                    Text(
                        text = "+10",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                }
            }

            Spacer(modifier = Modifier.height(28.dp))

            Text(
                text = "Playback speed",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            ) {
                CAST_PLAYBACK_RATES.forEach { rate ->
                    FilterChip(
                        selected = isPlaybackRateConfirmed(state.playbackRate, rate),
                        onClick = { onPlaybackRateSelected(rate) },
                        enabled = state.pendingPlaybackRate == null &&
                            connectionStatus == CastConnectionStatus.CONNECTED &&
                            state.status !in setOf(
                                CastPlaybackStatus.IDLE,
                                CastPlaybackStatus.ERROR,
                                CastPlaybackStatus.FINISHED,
                            ),
                        label = { Text(formatRate(rate)) },
                    )
                }
            }
            if (state.pendingPlaybackRate != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Waiting for receiver…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            (state.commandError ?: state.error)?.let { message ->
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }

@Composable
private fun PlaybackStatus(status: CastPlaybackStatus) {
    val (label, loading) = when (status) {
        CastPlaybackStatus.IDLE -> "Idle" to false
        CastPlaybackStatus.LOADING -> "Loading" to true
        CastPlaybackStatus.PLAYING -> "Playing" to false
        CastPlaybackStatus.PAUSED -> "Paused" to false
        CastPlaybackStatus.BUFFERING -> "Buffering" to true
        CastPlaybackStatus.FINISHED -> "Finished" to false
        CastPlaybackStatus.ERROR -> "Playback error" to false
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.size(8.dp))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (status == CastPlaybackStatus.ERROR) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.primary
            },
        )
    }
}

private fun formatDuration(durationMillis: Long): String {
    val totalSeconds = durationMillis.coerceAtLeast(0L) / 1_000L
    val hours = totalSeconds / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%d:%02d".format(minutes, seconds)
    }
}

private fun formatRate(rate: Double): String =
    if (rate % 1.0 == 0.0) "${rate.toInt()}x" else "${rate}x"
