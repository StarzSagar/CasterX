package com.casterx.app.ui.viewmodel

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.mediarouter.app.MediaRouteButton
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.casterx.app.CasterXApplication
import com.casterx.app.data.UnsupportedVideoTypeException
import com.casterx.app.domain.SelectedVideo
import com.casterx.app.services.CastConnectionStatus
import com.casterx.app.services.CastManager
import com.casterx.app.services.CastPlaybackStatus
import com.casterx.app.services.CastPlaybackUiState
import com.casterx.app.services.CastUiState
import com.casterx.app.services.LocalStreamingForegroundService
import com.casterx.app.services.StreamingForegroundService
import com.casterx.app.services.StreamingStatus
import com.casterx.app.services.StreamingUiState
import com.casterx.app.services.shouldOpenRemoteControls
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class HomeUiState(
    val selectedVideo: SelectedVideo? = null,
    val castState: CastUiState = CastUiState(),
    val playbackState: CastPlaybackUiState = CastPlaybackUiState(),
    val showRemoteControls: Boolean = false,
    val isCastRequestInProgress: Boolean = false,
    val castRequestError: String? = null,
    val isLoadingVideo: Boolean = false,
    val selectionError: String? = null,
    val castStreamingState: StreamingUiState = StreamingUiState(),
    val localStreamingState: StreamingUiState = StreamingUiState(),
)

class HomeViewModel(application: Application) : AndroidViewModel(application) {
    private val casterXApplication = application as CasterXApplication
    private val videoRepository = casterXApplication.videoRepository
    private val castManager: CastManager = casterXApplication.castManager

    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()
    val playbackState: StateFlow<CastPlaybackUiState> = castManager.playbackState

    private var selectionJob: Job? = null
    private var castRequestJob: Job? = null
    private var selectionRequestId = 0
    private var pendingUri: Uri? = null
    private var explicitlyReturnedHome = false

    init {
        viewModelScope.launch {
            var previousStatus = _uiState.value.castState.status
            castManager.state.collect { castState ->
                _uiState.update { it.copy(castState = castState) }
                restoreRemoteControlsIfNeeded()
                if (previousStatus in ACTIVE_CAST_STATUSES &&
                    castState.status in DISCONNECTED_CAST_STATUSES
                ) {
                    stopCastingResources()
                }

                previousStatus = castState.status
            }
        }
        viewModelScope.launch {
            StreamingForegroundService.state.collect { streamingState ->
                _uiState.update { it.copy(castStreamingState = streamingState) }
                restoreRemoteControlsIfNeeded()
            }
        }
        viewModelScope.launch {
            LocalStreamingForegroundService.state.collect { streamingState ->
                _uiState.update { it.copy(localStreamingState = streamingState) }
            }
        }
        viewModelScope.launch {
            var previousPlaybackStatus = _uiState.value.playbackState.status
            castManager.playbackState.collect { playbackState ->
                _uiState.update { current ->
                    val started = shouldOpenRemoteControls(
                        previousStatus = previousPlaybackStatus,
                        currentStatus = playbackState.status,
                    )
                    val summary = playbackState.copy(positionMillis = 0L, durationMillis = 0L)
                    val summaryChanged = current.playbackState != summary
                    if (summaryChanged || (started && !current.showRemoteControls)) {
                        current.copy(
                            playbackState = summary,
                            showRemoteControls = current.showRemoteControls || started,
                        )
                    } else {
                        current
                    }
                }
                previousPlaybackStatus = playbackState.status
                restoreRemoteControlsIfNeeded()
            }
        }
    }

    fun prepareForSelection() {
        _uiState.update { it.copy(selectionError = null) }
    }

    fun selectVideo(uri: Uri) {
        val requestId = ++selectionRequestId
        selectionJob?.cancel()
        pendingUri = uri
        _uiState.update {
            it.copy(isLoadingVideo = true, selectionError = null)
        }
        selectionJob = viewModelScope.launch {
            try {
                val selectedVideo = withContext(Dispatchers.IO) {
                    videoRepository.loadVideo(uri)
                }
                if (requestId != selectionRequestId) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        videoRepository.releasePersistedPermission(uri)
                    }
                    return@launch
                }

                val previousUri = _uiState.value.selectedVideo?.uri
                if (previousUri != null && previousUri != uri) {
                    stopCurrentCasting()
                    LocalStreamingForegroundService.stop(getApplication())
                }
                _uiState.update {
                    it.copy(
                        selectedVideo = selectedVideo,
                        isLoadingVideo = false,
                        selectionError = null,
                    )
                }
                pendingUri = null
                if (previousUri != null && previousUri != uri) {
                    viewModelScope.launch(Dispatchers.IO) {
                        videoRepository.releasePersistedPermission(previousUri)
                    }
                }
            } catch (exception: CancellationException) {
                if (pendingUri == uri) {
                    pendingUri = null
                }
                withContext(NonCancellable + Dispatchers.IO) {
                    videoRepository.releasePersistedPermission(uri)
                }
                throw exception
            } catch (exception: UnsupportedVideoTypeException) {
                reportSelectionError(
                    requestId,
                    uri,
                    exception.message ?: DEFAULT_SELECTION_ERROR,
                )
            } catch (exception: FileNotFoundException) {
                reportSelectionError(requestId, uri, INACCESSIBLE_FILE_ERROR)
            } catch (exception: IOException) {
                Log.w(TAG, "Unable to open the selected document", exception)
                reportSelectionError(requestId, uri, INACCESSIBLE_FILE_ERROR)
            } catch (exception: SecurityException) {
                reportSelectionError(requestId, uri, INACCESSIBLE_FILE_ERROR)
            } catch (exception: IllegalArgumentException) {
                Log.w(TAG, "The selected document could not be read", exception)
                reportSelectionError(requestId, uri, DEFAULT_SELECTION_ERROR)
            } catch (exception: IllegalStateException) {
                Log.w(TAG, "The selected document provider could not be queried", exception)
                reportSelectionError(requestId, uri, DEFAULT_SELECTION_ERROR)
            }
        }
    }

    fun clearSelection() {
        stopCurrentCasting()
        LocalStreamingForegroundService.stop(getApplication())
        selectionRequestId++
        selectionJob?.cancel()
        selectionJob = null
        val urisToRelease = listOfNotNull(
            _uiState.value.selectedVideo?.uri,
            pendingUri,
        ).distinct()
        pendingUri = null
        _uiState.update {
            it.copy(
                selectedVideo = null,
                isLoadingVideo = false,
                selectionError = null,
            )
        }
        urisToRelease.forEach { uri ->
            viewModelScope.launch(Dispatchers.IO) {
                videoRepository.releasePersistedPermission(uri)
            }
        }
    }

    fun castLecture() {
        if (castRequestJob?.isActive == true) return
        val video = _uiState.value.selectedVideo ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            getApplication<Application>().checkSelfPermission(
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            onNotificationPermissionDenied()
            return
        }
        if (!castManager.hasConnectedSession()) {
            _uiState.update {
                it.copy(castRequestError = "Connect to a Cast device before casting a lecture.")
            }
            return
        }

        castRequestJob = viewModelScope.launch {
            _uiState.update {
                it.copy(isCastRequestInProgress = true, castRequestError = null)
            }
            explicitlyReturnedHome = false
            try {
                if (!StreamingForegroundService.start(getApplication(), video)) {
                    _uiState.update {
                        it.copy(
                            castRequestError = StreamingForegroundService.state.value.error
                                ?: "Background casting couldn't start. Try again.",
                        )
                    }
                    return@launch
                }
                val streamingState = StreamingForegroundService.state.first {
                    it.status != StreamingStatus.STARTING
                }
                if (streamingState.status != StreamingStatus.RUNNING ||
                    streamingState.url == null
                ) {
                    _uiState.update {
                        it.copy(
                            castRequestError = streamingState.error
                                ?: "The local video server couldn't be started.",
                        )
                    }
                    return@launch
                }
                if (!castManager.hasConnectedSession()) {
                    _uiState.update {
                        it.copy(castRequestError = "The Cast connection ended before playback could start.")
                    }
                    return@launch
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: IllegalStateException) {
                Log.e(TAG, "Unable to prepare the selected video for casting", exception)
                _uiState.update {
                    it.copy(
                        castRequestError = exception.message
                            ?: "The selected video couldn't be prepared for casting.",
                    )
                }
            } catch (exception: SecurityException) {
                Log.e(TAG, "Access to the selected video was denied while casting", exception)
                _uiState.update {
                    it.copy(castRequestError = INACCESSIBLE_FILE_ERROR)
                }
            } finally {
                _uiState.update { it.copy(isCastRequestInProgress = false) }
            }
        }
    }

    fun onHostStarted() {
        castManager.onHostStarted()
    }

    fun startLocalStreaming() {
        val video = _uiState.value.selectedVideo ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            getApplication<Application>().checkSelfPermission(
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            onLocalStreamingNotificationPermissionDenied()
            return
        }
        LocalStreamingForegroundService.start(getApplication(), video)
    }

    fun stopLocalStreaming() {
        LocalStreamingForegroundService.stop(getApplication())
    }

    fun onLocalStreamingNotificationPermissionDenied() {
        LocalStreamingForegroundService.reportStartError(
            video = _uiState.value.selectedVideo,
            message = "Allow CasterX notifications to start local streaming.",
        )
    }

    fun onHostStopped() {
        castManager.onHostStopped()
    }

    fun returnToHome() {
        explicitlyReturnedHome = true
        _uiState.update { it.copy(showRemoteControls = false) }
    }

    fun onNotificationPermissionDenied() {
        _uiState.update {
            it.copy(
                castRequestError =
                    "Allow CasterX notifications to start background casting and show playback controls.",
            )
        }
    }

    fun toggleRemotePlayback() {
        castManager.togglePlayback()
    }

    fun seekBackward() {
        castManager.seekBackward()
    }

    fun seekForward() {
        castManager.seekForward()
    }

    fun seekTo(positionMillis: Long) {
        castManager.seekTo(positionMillis)
    }

    fun setPlaybackRate(rate: Double) {
        castManager.setPlaybackRate(rate)
    }

    fun disconnectFromCast() {
        castManager.disconnectFromCast()
    }

    fun setupCastButton(button: MediaRouteButton) {
        castManager.setupCastButton(button)
    }

    private fun stopCurrentCasting() {
        castRequestJob?.cancel()
        castRequestJob = null
        castManager.stopCurrentMedia()
        StreamingForegroundService.stop(getApplication())
        _uiState.update {
            it.copy(
                showRemoteControls = false,
                isCastRequestInProgress = false,
                castRequestError = null,
            )
        }
    }

    private fun stopCastingResources() {
        castRequestJob?.cancel()
        castRequestJob = null
        StreamingForegroundService.stop(getApplication())
        _uiState.update {
            it.copy(
                showRemoteControls = false,
                isCastRequestInProgress = false,
                castRequestError = null,
            )
        }
    }

    private fun restoreRemoteControlsIfNeeded() {
        if (explicitlyReturnedHome) return
        val playbackStatus = castManager.playbackState.value.status
        if (_uiState.value.castStreamingState.status == StreamingStatus.RUNNING &&
            castManager.hasConnectedSession() &&
            playbackStatus in ACTIVE_PLAYBACK_STATUSES
        ) {
            _uiState.update { it.copy(showRemoteControls = true) }
        }
    }

    private suspend fun reportSelectionError(requestId: Int, uri: Uri, message: String) {
        if (requestId != selectionRequestId) {
            withContext(Dispatchers.IO) {
                videoRepository.releasePersistedPermission(uri)
            }
            return
        }

        if (_uiState.value.selectedVideo?.uri != uri) {
            withContext(Dispatchers.IO) {
                videoRepository.releasePersistedPermission(uri)
            }
        }
        if (pendingUri == uri) {
            pendingUri = null
        }
        _uiState.update {
            it.copy(isLoadingVideo = false, selectionError = message)
        }
    }

    private companion object {
        const val TAG = "HomeViewModel"
        const val INACCESSIBLE_FILE_ERROR =
            "This video can't be accessed. It may have been moved or deleted. Please choose another."
        const val DEFAULT_SELECTION_ERROR =
            "Couldn't read this video. Please choose a different file."
        val ACTIVE_CAST_STATUSES = setOf(
            CastConnectionStatus.CONNECTING,
            CastConnectionStatus.CONNECTED,
            CastConnectionStatus.RECONNECTING,
            CastConnectionStatus.DISCONNECTING,
        )
        val DISCONNECTED_CAST_STATUSES = setOf(
            CastConnectionStatus.NOT_CONNECTED,
            CastConnectionStatus.CONNECTION_FAILED,
            CastConnectionStatus.UNAVAILABLE,
        )
        val ACTIVE_PLAYBACK_STATUSES = setOf(
            CastPlaybackStatus.PLAYING,
            CastPlaybackStatus.PAUSED,
            CastPlaybackStatus.BUFFERING,
        )
    }
}
