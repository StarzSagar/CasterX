package com.casterx.app.ui.screens

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager as AndroidClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.mediarouter.app.MediaRouteButton
import com.casterx.app.R
import com.casterx.app.services.CastConnectionStatus
import com.casterx.app.services.CastUiState
import com.casterx.app.ui.components.CastLectureCard
import com.casterx.app.ui.components.SelectionCard
import com.casterx.app.ui.components.StreamingCard
import com.casterx.app.ui.viewmodel.HomeViewModel

@Composable
fun HomeScreen(viewModel: HomeViewModel, modifier: Modifier = Modifier) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val documentPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.selectVideo(uri)
        }
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            viewModel.castLecture()
        } else {
            viewModel.onNotificationPermissionDenied()
        }
    }
    val localStreamingPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            viewModel.startLocalStreaming()
        } else {
            viewModel.onLocalStreamingNotificationPermissionDenied()
        }
    }
    val startCasting = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.castLecture()
        }
    }
    val startLocalStreaming = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            localStreamingPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.startLocalStreaming()
        }
    }

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.onHostStarted()
                Lifecycle.Event.ON_STOP -> viewModel.onHostStopped()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            viewModel.onHostStarted()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.onHostStopped()
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
    ) { contentPadding ->
        if (uiState.showRemoteControls) {
            RemoteControlScreen(
                playbackState = viewModel.playbackState,
                deviceName = uiState.castState.deviceName,
                connectionStatus = uiState.castState.status,
                onBack = viewModel::returnToHome,
                onPlayPause = viewModel::toggleRemotePlayback,
                onSeekBackward = viewModel::seekBackward,
                onSeekForward = viewModel::seekForward,
                onSeekTo = viewModel::seekTo,
                onPlaybackRateSelected = viewModel::setPlaybackRate,
                onDisconnect = viewModel::disconnectFromCast,
                modifier = Modifier.padding(contentPadding),
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(contentPadding)
                    .padding(horizontal = 24.dp, vertical = 20.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
            Header(
                castState = uiState.castState,
                onSetupCastButton = viewModel::setupCastButton,
            )

            Spacer(modifier = Modifier.height(44.dp))

            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "LECTURE CASTING",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "Your next lecture,\non the big screen.",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    fontWeight = FontWeight.SemiBold,
                    lineHeight = MaterialTheme.typography.headlineMedium.lineHeight,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "Choose a video to get started",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.height(36.dp))

            SelectionCard(
                selectedVideo = uiState.selectedVideo,
                isLoading = uiState.isLoadingVideo,
                selectionError = uiState.selectionError,
                onSelectLecture = {
                    viewModel.prepareForSelection()
                    documentPicker.launch(arrayOf("video/*"))
                },
                onClearSelection = viewModel::clearSelection,
            )

            Spacer(modifier = Modifier.height(20.dp))

            ConnectionStatus(state = uiState.castState)

            Spacer(modifier = Modifier.height(14.dp))

            CastLectureCard(
                playbackState = uiState.playbackState,
                castStatus = uiState.castState.status,
                hasSelectedVideo = uiState.selectedVideo != null,
                isRequestInProgress = uiState.isCastRequestInProgress,
                requestError = uiState.castRequestError,
                onCastLecture = startCasting,
            )

            Spacer(modifier = Modifier.height(14.dp))

            StreamingCard(
                state = uiState.localStreamingState,
                hasSelectedVideo = uiState.selectedVideo != null,
                onStartServer = startLocalStreaming,
                onStopServer = viewModel::stopLocalStreaming,
                onCopyUrl = {
                    uiState.localStreamingState.url?.let { url ->
                        val clipboardManager = context.getSystemService(
                            Context.CLIPBOARD_SERVICE,
                        ) as AndroidClipboardManager
                        clipboardManager.setPrimaryClip(
                            ClipData.newPlainText("CasterX streaming URL", url),
                        )
                        Toast.makeText(context, "Streaming URL copied", Toast.LENGTH_SHORT).show()
                    }
                },
            )
            }
        }
    }
}

@Composable
private fun Header(
    castState: CastUiState,
    onSetupCastButton: (MediaRouteButton) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(
                modifier = Modifier.size(38.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
            ) {
                Icon(
                    imageVector = Icons.Outlined.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.padding(7.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = "CasterX",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
            )
        }

        if (castState.isReady) {
            AndroidView(
                factory = { viewContext ->
                    MediaRouteButton(viewContext).also(onSetupCastButton)
                },
                modifier = Modifier.size(48.dp),
            )
        } else {
            IconButton(onClick = {}, enabled = false) {
                Icon(
                    painter = painterResource(R.drawable.ic_cast),
                    contentDescription = "Cast unavailable",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ConnectionStatus(state: CastUiState) {
    val statusText = when (state.status) {
        CastConnectionStatus.INITIALIZING -> "Preparing Cast…"
        CastConnectionStatus.NOT_CONNECTED -> "Not connected"
        CastConnectionStatus.CONNECTING -> "Connecting…"
        CastConnectionStatus.CONNECTED ->
            "Connected to ${state.deviceName ?: "Cast device"}"
        CastConnectionStatus.RECONNECTING -> "Reconnecting…"
        CastConnectionStatus.DISCONNECTING -> "Disconnecting…"
        CastConnectionStatus.CONNECTION_FAILED -> "Connection failed"
        CastConnectionStatus.UNAVAILABLE -> "Cast unavailable"
    }
    val statusColor = when (state.status) {
        CastConnectionStatus.CONNECTED -> MaterialTheme.colorScheme.primary
        CastConnectionStatus.CONNECTION_FAILED,
        CastConnectionStatus.UNAVAILABLE,
        -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.status == CastConnectionStatus.CONNECTING ||
                state.status == CastConnectionStatus.RECONNECTING
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = MaterialTheme.colorScheme.primary,
                    strokeWidth = 2.dp,
                )
            } else {
                Surface(
                    modifier = Modifier.size(9.dp),
                    shape = CircleShape,
                    color = statusColor.copy(alpha = 0.8f),
                ) {}
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = statusColor,
                )
                state.message?.let { message ->
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
