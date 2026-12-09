package com.casterx.app.services

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.mediarouter.app.MediaRouteButton
import com.casterx.app.domain.SelectedVideo
import com.google.android.gms.cast.MediaError
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.CastStatusCodes
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastReasonCodes
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.CastState
import com.google.android.gms.cast.framework.CastStateListener
import com.google.android.gms.cast.framework.SessionManager
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.api.PendingResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class CastConnectionStatus {
    INITIALIZING,
    NOT_CONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    DISCONNECTING,
    CONNECTION_FAILED,
    UNAVAILABLE,
}

data class CastUiState(
    val status: CastConnectionStatus = CastConnectionStatus.INITIALIZING,
    val deviceName: String? = null,
    val message: String? = null,
    val isReady: Boolean = false,
)

enum class CastSessionEvent {
    STARTING,
    STARTED,
    START_FAILED,
    RESUMING,
    RESUMED,
    RESUME_FAILED,
    SUSPENDED,
    ENDING,
    ENDED,
}

fun reduceCastSessionState(
    state: CastUiState,
    event: CastSessionEvent,
    deviceName: String? = null,
    failureMessage: String? = null,
): CastUiState = when (event) {
    CastSessionEvent.STARTING -> state.copy(
        status = CastConnectionStatus.CONNECTING,
        deviceName = deviceName,
        message = null,
    )
    CastSessionEvent.STARTED,
    CastSessionEvent.RESUMED,
    -> state.copy(
        status = CastConnectionStatus.CONNECTED,
        deviceName = deviceName,
        message = null,
    )
    CastSessionEvent.START_FAILED,
    CastSessionEvent.ENDED,
    -> if (failureMessage == null) {
        state.copy(
            status = CastConnectionStatus.NOT_CONNECTED,
            deviceName = null,
            message = null,
        )
    } else {
        state.copy(
            status = CastConnectionStatus.CONNECTION_FAILED,
            deviceName = deviceName,
            message = failureMessage,
        )
    }
    CastSessionEvent.RESUMING -> state.copy(
        status = CastConnectionStatus.RECONNECTING,
        deviceName = deviceName,
        message = "Reconnecting to the Cast device…",
    )
    CastSessionEvent.RESUME_FAILED -> state.copy(
        status = CastConnectionStatus.CONNECTION_FAILED,
        deviceName = deviceName,
        message = failureMessage ?: "Couldn't reconnect to the Cast device. Select it again.",
    )
    CastSessionEvent.SUSPENDED -> state.copy(
        status = CastConnectionStatus.RECONNECTING,
        deviceName = deviceName,
        message = "Connection interrupted. Trying to reconnect…",
    )
    CastSessionEvent.ENDING -> state.copy(
        status = CastConnectionStatus.DISCONNECTING,
        deviceName = deviceName,
        message = null,
    )
}

class CastManager(context: Context) {
    private val appContext = context.applicationContext
    private val _state = MutableStateFlow(CastUiState())
    val state: StateFlow<CastUiState> = _state.asStateFlow()
    private val _playbackState = MutableStateFlow(CastPlaybackUiState())
    val playbackState: StateFlow<CastPlaybackUiState> = _playbackState.asStateFlow()

    private var castContext: CastContext? = null
    private var sessionManager: SessionManager? = null
    private var remoteMediaClient: RemoteMediaClient? = null
    private var mediaRequestId = 0
    private var playbackRateRequestId = 0
    private var playbackRateTimeout: Runnable? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var hostStarted = false
    private var sessionListenerRegistered = false
    private var castStateListenerRegistered = false
    private var progressListenerRegistered = false
    private var closed = false

    private val remoteMediaCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            remoteMediaClient?.let(::updatePlaybackState)
        }

        override fun onMetadataUpdated() {
            remoteMediaClient?.let(::updatePlaybackState)
        }

        override fun onMediaError(mediaError: MediaError) {
            Log.w(TAG, "Cast receiver reported a media error: ${mediaError.reason}")
            reportPlaybackError(UNSUPPORTED_MEDIA_MESSAGE)
        }
    }

    private val progressListener = RemoteMediaClient.ProgressListener { progressMs, durationMs ->
        val state = _playbackState.value
        _playbackState.value = state.copy(
            positionMillis = progressMs.coerceAtLeast(0L),
            durationMillis = durationMs.takeIf { it > 0L } ?: state.durationMillis,
        )
    }

    private val sessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) {
            updateSession(CastSessionEvent.STARTING, session)
        }

        override fun onSessionStarted(session: CastSession, sessionId: String) {
            updateSession(CastSessionEvent.STARTED, session)
        }

        override fun onSessionStartFailed(session: CastSession, error: Int) {
            val reason = reasonCode(error)
            val failureMessage = if (reason == CastReasonCodes.CAST_CANCELLED) {
                null
            } else {
                messageForReason(reason)
            }
            updateSession(CastSessionEvent.START_FAILED, session, failureMessage)
        }

        override fun onSessionResuming(session: CastSession, sessionId: String) {
            updateSession(CastSessionEvent.RESUMING, session)
        }

        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            updateSession(CastSessionEvent.RESUMED, session)
        }

        override fun onSessionResumeFailed(session: CastSession, error: Int) {
            updateSession(
                CastSessionEvent.RESUME_FAILED,
                session,
                messageForReason(reasonCode(error)),
            )
        }

        override fun onSessionSuspended(session: CastSession, reason: Int) {
            updateSession(CastSessionEvent.SUSPENDED, session)
        }

        override fun onSessionEnding(session: CastSession) {
            updateSession(CastSessionEvent.ENDING, session)
        }

        override fun onSessionEnded(session: CastSession, error: Int) {
            val reason = reasonCode(error)
            val failureMessage = if (
                error == CastStatusCodes.SUCCESS ||
                reason == CastReasonCodes.CASTING_STOPPED ||
                reason == CastReasonCodes.CAST_CANCELLED
            ) {
                null
            } else {
                messageForReason(reason)
            }
            updateSession(CastSessionEvent.ENDED, session, failureMessage)
        }
    }

    private val castStateListener = CastStateListener { castState ->
        if (_state.value.status == CastConnectionStatus.NOT_CONNECTED) {
            _state.value = _state.value.copy(
                message = if (castState == CastState.NO_DEVICES_AVAILABLE) {
                    NO_DEVICES_MESSAGE
                } else if (_state.value.message == NO_DEVICES_MESSAGE) {
                    null
                } else {
                    _state.value.message
                },
            )
        }
    }

    init {
        initializeCastContext()
    }

    fun onHostStarted() {
        if (closed) return
        hostStarted = true
        registerListenersIfReady()
        registerProgressListener()
    }

    fun onHostStopped() {
        hostStarted = false
        unregisterCastStateListener()
        unregisterProgressListener()
    }

    fun hasConnectedSession(): Boolean =
        sessionManager?.currentCastSession?.isConnected == true

    fun isCurrentMedia(video: SelectedVideo, contentUrl: String): Boolean {
        val mediaInfo = remoteMediaClient?.mediaInfo ?: return false
        return mediaInfo.contentId == contentUrl &&
            mediaInfo.metadata?.getString(MediaMetadata.KEY_TITLE) == video.displayName
    }

    fun loadVideo(video: SelectedVideo, contentUrl: String): Boolean {
        val session = sessionManager?.currentCastSession
        val client = session?.takeIf { it.isConnected }?.remoteMediaClient
        if (client == null) {
            reportPlaybackError("Connect to a Cast device before casting a lecture.")
            return false
        }

        val request = try {
            buildMediaLoadRequest(video, contentUrl)
        } catch (exception: IllegalArgumentException) {
            Log.w(TAG, "The Cast media request is invalid", exception)
            reportPlaybackError(exception.message ?: UNSUPPORTED_MEDIA_MESSAGE)
            return false
        }

        attachRemoteMediaClient(client)
        val requestId = ++mediaRequestId
        _playbackState.value = CastPlaybackUiState(
            status = CastPlaybackStatus.LOADING,
            videoName = video.displayName,
        )
        try {
            client.load(request).setResultCallback { result ->
                if (closed || requestId != mediaRequestId || remoteMediaClient !== client) {
                    return@setResultCallback
                }
                if (result.status.isSuccess) {
                    updatePlaybackState(client)
                    if (_playbackState.value.status == CastPlaybackStatus.IDLE) {
                        _playbackState.value = _playbackState.value.copy(
                            status = CastPlaybackStatus.LOADING,
                        )
                    }
                } else {
                    reportPlaybackError(UNSUPPORTED_MEDIA_MESSAGE)
                }
            }
        } catch (exception: RuntimeException) {
            Log.e(TAG, "Unable to send the video to the Cast receiver", exception)
            reportPlaybackError(UNSUPPORTED_MEDIA_MESSAGE)
            return false
        }
        return true
    }

    fun stopCurrentMedia() {
        mediaRequestId++
        val client = remoteMediaClient
        if (client != null) {
            try {
                client.stop().setResultCallback { result ->
                    if (!result.status.isSuccess) {
                        Log.w(TAG, "The Cast receiver did not stop its current media")
                    }
                }
            } catch (exception: RuntimeException) {
                Log.w(TAG, "Unable to stop the current Cast media", exception)
            }
        }
        _playbackState.value = CastPlaybackUiState()
    }

    fun togglePlayback() {
        val client = readyMediaClient() ?: return
        val playerState = client.mediaStatus?.playerState ?: MediaStatus.PLAYER_STATE_UNKNOWN
        val action = playbackToggleAction(playerState)
        val isPlaying = action == PlaybackToggleAction.PAUSE
        if (isPlaying &&
            client.mediaStatus?.isMediaCommandSupported(MediaStatus.COMMAND_PAUSE) != true
        ) {
            reportCommandError("The receiver doesn't support pausing this video.")
            return
        }
        runMediaCommand("playback", client) {
            if (action == PlaybackToggleAction.PAUSE) client.pause() else client.play()
        }
    }

    fun seekBackward() {
        seekBy(-SEEK_INTERVAL_MILLIS)
    }

    fun seekForward() {
        seekBy(SEEK_INTERVAL_MILLIS)
    }

    fun seekTo(positionMillis: Long) {
        val client = readyMediaClient() ?: return
        val mediaStatus = client.mediaStatus
        if (mediaStatus?.isMediaCommandSupported(MediaStatus.COMMAND_SEEK) != true) {
            reportCommandError("The receiver doesn't support seeking in this video.")
            return
        }
        val duration = client.streamDuration.takeIf { it > 0L } ?: 0L
        val target = clampSeekPosition(positionMillis, duration)
        runMediaCommand("seek", client) {
            client.seek(MediaSeekOptions.Builder().setPosition(target).build())
        }
    }

    fun setPlaybackRate(rate: Double) {
        if (rate !in CAST_PLAYBACK_RATES) {
            reportCommandError("Select a playback speed between 1x and 2x.")
            return
        }
        val client = readyMediaClient() ?: return
        val mediaStatus = client.mediaStatus
        if (mediaStatus?.isMediaCommandSupported(MediaStatus.COMMAND_PLAYBACK_RATE) != true) {
            reportCommandError("This receiver doesn't support playback speed controls.")
            return
        }
        if (isPlaybackRateConfirmed(mediaStatus.playbackRate, rate)) {
            _playbackState.value = _playbackState.value.copy(
                playbackRate = mediaStatus.playbackRate,
                pendingPlaybackRate = null,
                commandError = null,
            )
            return
        }

        val requestId = ++playbackRateRequestId
        playbackRateTimeout?.let(mainHandler::removeCallbacks)
        _playbackState.value = _playbackState.value.copy(
            pendingPlaybackRate = rate,
            commandError = null,
        )
        try {
            client.setPlaybackRate(rate).setResultCallback { result ->
                if (closed || requestId != playbackRateRequestId || remoteMediaClient !== client) {
                    return@setResultCallback
                }
                if (!result.status.isSuccess) {
                    failPlaybackRateRequest(
                        requestId,
                        "The receiver couldn't apply that playback speed. The previous speed is unchanged.",
                    )
                } else {
                    updatePlaybackState(client)
                    if (_playbackState.value.pendingPlaybackRate == rate) {
                        verifyPlaybackRateLater(requestId, client, rate)
                    }
                }
            }
        } catch (exception: RuntimeException) {
            Log.w(TAG, "Unable to request the selected playback speed", exception)
            failPlaybackRateRequest(
                requestId,
                "The receiver couldn't apply that playback speed. The previous speed is unchanged.",
            )
        }
    }

    fun disconnectFromCast() {
        try {
            sessionManager?.endCurrentSession(true)
        } catch (exception: RuntimeException) {
            Log.w(TAG, "Unable to disconnect from the Cast receiver", exception)
            reportCommandError("Couldn't disconnect from the Cast device. Please try again.")
        }
    }

    fun setupCastButton(button: MediaRouteButton) {
        if (closed || castContext == null) return
        try {
            CastButtonFactory.setUpMediaRouteButton(appContext, button)
        } catch (exception: RuntimeException) {
            Log.e(TAG, "Unable to initialize the Cast button", exception)
            _state.value = _state.value.copy(
                status = CastConnectionStatus.UNAVAILABLE,
                message = PLAY_SERVICES_MESSAGE,
                isReady = false,
            )
        }
    }

    fun close() {
        if (closed) return
        closed = true
        hostStarted = false
        unregisterListeners()
        detachRemoteMediaClient()
    }

    private fun initializeCastContext() {
        try {
            val initializedContext = CastContext.getSharedInstance(appContext)
            if (closed) return
            castContext = initializedContext
            sessionManager = initializedContext.sessionManager
            _state.value = CastUiState(
                status = CastConnectionStatus.NOT_CONNECTED,
                isReady = true,
            )
            registerListenersIfReady()
        } catch (exception: RuntimeException) {
            reportInitializationFailure(exception)
        }
    }

    private fun reportInitializationFailure(exception: Exception) {
        if (closed) return
        Log.e(TAG, "Cast SDK initialization failed", exception)
        _state.value = CastUiState(
            status = CastConnectionStatus.UNAVAILABLE,
            message = PLAY_SERVICES_MESSAGE,
        )
    }

    private fun registerListenersIfReady() {
        if (closed) return
        val manager = sessionManager ?: return
        val context = castContext ?: return
        try {
            if (!sessionListenerRegistered) {
                manager.addSessionManagerListener(sessionListener, CastSession::class.java)
                sessionListenerRegistered = true
            }
            if (hostStarted && !castStateListenerRegistered) {
                context.addCastStateListener(castStateListener)
                castStateListenerRegistered = true
            }
            syncCurrentSession(manager)
        } catch (exception: RuntimeException) {
            Log.e(TAG, "Unable to register Cast session listeners", exception)
            unregisterListeners()
            _state.value = _state.value.copy(
                status = CastConnectionStatus.UNAVAILABLE,
                message = "Cast session management couldn't be started. Please try again.",
                isReady = false,
            )
        }
    }

    private fun unregisterListeners() {
        unregisterCastStateListener()
        if (!sessionListenerRegistered) {
            detachRemoteMediaClient()
            return
        }
        try {
            sessionManager?.removeSessionManagerListener(
                sessionListener,
                CastSession::class.java,
            )
        } catch (exception: RuntimeException) {
            Log.w(TAG, "Unable to remove Cast session listeners cleanly", exception)
        } finally {
            sessionListenerRegistered = false
            detachRemoteMediaClient()
        }
    }

    private fun unregisterCastStateListener() {
        if (!castStateListenerRegistered) return
        try {
            castContext?.removeCastStateListener(castStateListener)
        } catch (exception: RuntimeException) {
            Log.w(TAG, "Unable to remove the Cast state listener cleanly", exception)
        } finally {
            castStateListenerRegistered = false
        }
    }

    private fun syncCurrentSession(manager: SessionManager) {
        val session = manager.currentCastSession
        if (session == null) {
            if (_state.value.status in ACTIVE_SESSION_STATUSES) {
                _state.value = reduceCastSessionState(
                    state = _state.value,
                    event = CastSessionEvent.ENDED,
                )
            }
            return
        }
        val event = when {
            session.isResuming -> CastSessionEvent.RESUMING
            session.isConnected -> CastSessionEvent.STARTED
            else -> CastSessionEvent.STARTING
        }
        updateSession(event, session)
    }

    private fun updateSession(
        event: CastSessionEvent,
        session: CastSession,
        failureMessage: String? = null,
    ) {
        if (closed) return
        _state.value = reduceCastSessionState(
            state = _state.value,
            event = event,
            deviceName = session.castDevice?.friendlyName,
            failureMessage = failureMessage,
        )
        when (event) {
            CastSessionEvent.STARTED,
            CastSessionEvent.RESUMED,
            -> attachRemoteMediaClient(session.remoteMediaClient)
            CastSessionEvent.START_FAILED,
            CastSessionEvent.ENDED,
            -> {
                detachRemoteMediaClient()
                _playbackState.value = CastPlaybackUiState()
            }
            else -> Unit
        }
    }

    private fun attachRemoteMediaClient(client: RemoteMediaClient?) {
        if (remoteMediaClient === client) return
        detachRemoteMediaClient()
        if (client == null) return
        remoteMediaClient = client
        client.registerCallback(remoteMediaCallback)
        registerProgressListener()
        updatePlaybackState(client)
    }

    private fun detachRemoteMediaClient() {
        mediaRequestId++
        playbackRateRequestId++
        playbackRateTimeout?.let(mainHandler::removeCallbacks)
        playbackRateTimeout = null
        remoteMediaClient?.let { client ->
            client.unregisterCallback(remoteMediaCallback)
        }
        unregisterProgressListener()
        remoteMediaClient = null
    }

    private fun registerProgressListener() {
        if (!hostStarted || progressListenerRegistered || closed) return
        val client = remoteMediaClient ?: return
        try {
            client.addProgressListener(progressListener, PROGRESS_UPDATE_INTERVAL_MILLIS)
            progressListenerRegistered = true
        } catch (exception: RuntimeException) {
            Log.w(TAG, "Unable to register Cast playback progress updates", exception)
        }
    }

    private fun unregisterProgressListener() {
        if (!progressListenerRegistered) return
        try {
            remoteMediaClient?.removeProgressListener(progressListener)
        } catch (exception: RuntimeException) {
            Log.w(TAG, "Unable to remove Cast playback progress updates", exception)
        } finally {
            progressListenerRegistered = false
        }
    }

    private fun updatePlaybackState(client: RemoteMediaClient) {
        if (client !== remoteMediaClient) return
        val mediaStatus = client.mediaStatus ?: return
        val status = mapRemotePlaybackStatus(mediaStatus.playerState, mediaStatus.idleReason)
        if (status == CastPlaybackStatus.IDLE &&
            _playbackState.value.status == CastPlaybackStatus.LOADING
        ) {
            return
        }
        val current = _playbackState.value
        val reportedRate = mediaStatus.playbackRate
        val pendingRate = current.pendingPlaybackRate
        val rateConfirmed = pendingRate != null &&
            isPlaybackRateConfirmed(reportedRate, pendingRate)
        if (rateConfirmed) {
            playbackRateTimeout?.let(mainHandler::removeCallbacks)
            playbackRateTimeout = null
        }
        val title = mediaStatus.mediaInfo?.metadata
            ?.getString(MediaMetadata.KEY_TITLE)
            ?.takeIf(String::isNotBlank)
        val next = reducePlaybackSnapshot(
            previous = current,
            playerState = mediaStatus.playerState,
            idleReason = mediaStatus.idleReason,
            positionMillis = client.approximateStreamPosition,
            durationMillis = client.streamDuration,
            playbackRate = reportedRate,
            isSeekable = mediaStatus.isMediaCommandSupported(MediaStatus.COMMAND_SEEK),
        )
        _playbackState.value = next.copy(
            videoName = title ?: current.videoName,
            error = if (status == CastPlaybackStatus.ERROR) {
                UNSUPPORTED_MEDIA_MESSAGE
            } else {
                next.error
            }
        )
    }

    private fun seekBy(deltaMillis: Long) {
        val client = readyMediaClient() ?: return
        val mediaStatus = client.mediaStatus
        if (mediaStatus?.isMediaCommandSupported(MediaStatus.COMMAND_SEEK) != true) {
            reportCommandError("The receiver doesn't support seeking in this video.")
            return
        }
        val target = seekTarget(
            currentPositionMillis = client.approximateStreamPosition,
            deltaMillis = deltaMillis,
            durationMillis = client.streamDuration.takeIf { it > 0L } ?: 0L,
        )
        runMediaCommand("seek", client) {
            client.seek(MediaSeekOptions.Builder().setPosition(target).build())
        }
    }

    private fun readyMediaClient(): RemoteMediaClient? {
        val client = remoteMediaClient
        if (client == null || !hasConnectedSession()) {
            reportCommandError("Connect to a Cast device to control playback.")
            return null
        }
        if (!client.hasMediaSession() || client.mediaStatus == null) {
            reportCommandError("The receiver isn't ready for playback controls yet.")
            return null
        }
        return client
    }

    private fun runMediaCommand(
        name: String,
        client: RemoteMediaClient,
        command: () -> PendingResult<RemoteMediaClient.MediaChannelResult>,
    ) {
        _playbackState.value = _playbackState.value.copy(
            isCommandInProgress = true,
            commandError = null,
        )
        try {
            command().setResultCallback { result ->
                if (closed || remoteMediaClient !== client) return@setResultCallback
                if (result.status.isSuccess) {
                    updatePlaybackState(client)
                    _playbackState.value = _playbackState.value.copy(
                        isCommandInProgress = false,
                        commandError = null,
                    )
                } else {
                    Log.w(TAG, "Cast $name command failed: ${result.status.statusCode}")
                    reportCommandError("The receiver couldn't complete that $name command.")
                }
            }
        } catch (exception: RuntimeException) {
            Log.w(TAG, "Unable to send Cast $name command", exception)
            reportCommandError("The receiver couldn't complete that $name command.")
        }
    }

    private fun verifyPlaybackRateLater(
        requestId: Int,
        client: RemoteMediaClient,
        requestedRate: Double,
    ) {
        val timeout = Runnable {
            if (closed || requestId != playbackRateRequestId ||
                remoteMediaClient !== client ||
                _playbackState.value.pendingPlaybackRate != requestedRate
            ) {
                return@Runnable
            }
            try {
                client.requestStatus()
            } catch (exception: RuntimeException) {
                Log.w(TAG, "Unable to verify the receiver playback speed", exception)
            }
            val confirmationTimeout = Runnable {
                if (_playbackState.value.pendingPlaybackRate == requestedRate) {
                    failPlaybackRateRequest(
                        requestId,
                        "The receiver doesn't support that speed. The previous speed is unchanged.",
                    )
                }
            }
            playbackRateTimeout = confirmationTimeout
            mainHandler.postDelayed(confirmationTimeout, RATE_CONFIRMATION_TIMEOUT_MILLIS)
        }
        playbackRateTimeout = timeout
        mainHandler.postDelayed(timeout, RATE_STATUS_REQUEST_DELAY_MILLIS)
    }

    private fun failPlaybackRateRequest(requestId: Int, message: String) {
        if (requestId != playbackRateRequestId) return
        playbackRateTimeout?.let(mainHandler::removeCallbacks)
        playbackRateTimeout = null
        _playbackState.value = _playbackState.value.copy(
            pendingPlaybackRate = null,
            commandError = message,
        )
    }

    private fun reportCommandError(message: String) {
        _playbackState.value = _playbackState.value.copy(
            isCommandInProgress = false,
            commandError = message,
        )
    }

    private fun reportPlaybackError(message: String) {
        _playbackState.value = _playbackState.value.copy(
            status = CastPlaybackStatus.ERROR,
            error = message,
        )
    }

    private fun reasonCode(error: Int): Int {
        return try {
            castContext?.getCastReasonCodeForCastStatusCode(error)
                ?: CastReasonCodes.UNKNOWN_REASON
        } catch (exception: RuntimeException) {
            Log.w(TAG, "Unable to resolve Cast error code", exception)
            CastReasonCodes.UNKNOWN_REASON
        }
    }

    private fun messageForReason(reason: Int): String = when (reason) {
        CastReasonCodes.APPLICATION_LAUNCH_ERROR ->
            "The Default Media Receiver couldn't be launched. Check the device and try again."
        CastReasonCodes.NETWORK_ERROR,
        CastReasonCodes.CAST_SOCKET_ERROR,
        CastReasonCodes.CAST_TIMEOUT,
        ->
            "Connection failed. Check that both devices are on the same Wi-Fi network."
        CastReasonCodes.SESSION_RESUME_FAILED ->
            "Couldn't reconnect to the Cast device. Select it again to reconnect."
        else -> "Couldn't connect to the Cast device. Please try again."
    }

    private companion object {
        const val TAG = "CastManager"
        const val NO_DEVICES_MESSAGE =
            "No Cast devices found. Check that your phone and TV are on the same Wi-Fi network."
        const val PLAY_SERVICES_MESSAGE =
            "Google Cast isn't available. Check that Google Play services is installed and updated."
        const val UNSUPPORTED_MEDIA_MESSAGE =
            "The TV couldn't load this video. Its format or codec may not be supported."
        const val SEEK_INTERVAL_MILLIS = 10_000L
        const val PROGRESS_UPDATE_INTERVAL_MILLIS = 1_000L
        const val RATE_STATUS_REQUEST_DELAY_MILLIS = 500L
        const val RATE_CONFIRMATION_TIMEOUT_MILLIS = 1_500L
        val ACTIVE_SESSION_STATUSES = setOf(
            CastConnectionStatus.CONNECTING,
            CastConnectionStatus.CONNECTED,
            CastConnectionStatus.RECONNECTING,
            CastConnectionStatus.DISCONNECTING,
        )
    }
}
