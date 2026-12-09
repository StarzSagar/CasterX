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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.casterx.app.services.StreamingStatus
import com.casterx.app.services.StreamingUiState

@Composable
fun StreamingCard(
    state: StreamingUiState,
    hasSelectedVideo: Boolean,
    onStartServer: () -> Unit,
    onStopServer: () -> Unit,
    onCopyUrl: () -> Unit,
    modifier: Modifier = Modifier,
) {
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
                text = "Local streaming",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = when (state.status) {
                    StreamingStatus.STOPPED -> "Server stopped"
                    StreamingStatus.STARTING -> "Starting server…"
                    StreamingStatus.RUNNING -> "Server running"
                    StreamingStatus.ERROR -> "Server error"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (state.status == StreamingStatus.ERROR) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )

            if (state.status == StreamingStatus.STARTING) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    color = MaterialTheme.colorScheme.primary,
                    strokeWidth = 2.dp,
                )
            }

            if (state.status == StreamingStatus.RUNNING) {
                state.videoName?.let { name ->
                    Text(
                        text = name,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                state.url?.let { url ->
                    Text(
                        text = url,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    if (state.url != null) {
                        OutlinedButton(onClick = onCopyUrl) {
                            Text("Copy URL")
                        }
                    }
                    OutlinedButton(onClick = onStopServer) {
                        Text("Stop Server")
                    }
                }
            }

            if (state.status == StreamingStatus.ERROR) {
                state.error?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            if (state.status != StreamingStatus.RUNNING) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Button(
                        onClick = onStartServer,
                        enabled = hasSelectedVideo && state.status != StreamingStatus.STARTING,
                    ) {
                        Text("Start Server")
                    }
                    if (state.status == StreamingStatus.STARTING ||
                        state.status == StreamingStatus.ERROR
                    ) {
                        OutlinedButton(onClick = onStopServer) {
                            Text("Stop Server")
                        }
                    }
                }
                if (!hasSelectedVideo && state.status == StreamingStatus.STOPPED) {
                    Text(
                        text = "Select a lecture before starting local streaming.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
