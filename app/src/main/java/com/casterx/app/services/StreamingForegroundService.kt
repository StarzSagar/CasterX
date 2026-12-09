package com.casterx.app.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.casterx.app.CasterXApplication
import com.casterx.app.MainActivity
import com.casterx.app.R
import com.casterx.app.domain.SelectedVideo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal fun notificationPlaybackLabel(status: CastPlaybackStatus): String = when (status) {
    CastPlaybackStatus.IDLE -> "Ready"
    CastPlaybackStatus.LOADING -> "Loading"
    CastPlaybackStatus.PLAYING -> "Playing"
    CastPlaybackStatus.PAUSED -> "Paused"
    CastPlaybackStatus.BUFFERING -> "Buffering"
    CastPlaybackStatus.FINISHED -> "Finished"
    CastPlaybackStatus.ERROR -> "Playback error"
}

internal fun notificationActionLabel(status: CastPlaybackStatus): String =
    if (status == CastPlaybackStatus.PLAYING) "Pause" else "Play"

internal fun notificationStatusText(
    castState: CastUiState,
    playbackState: CastPlaybackUiState,
): String {
    val deviceName = castState.deviceName ?: "Cast device"
    val connectionLabel = when (castState.status) {
        CastConnectionStatus.RECONNECTING -> "Reconnecting to $deviceName"
        CastConnectionStatus.DISCONNECTING -> "Disconnecting from $deviceName"
        else -> "Casting to $deviceName"
    }
    return "$connectionLabel · ${notificationPlaybackLabel(playbackState.status)}"
}

internal fun shouldStopForEndedCastSession(
    status: CastConnectionStatus,
    sessionWasActive: Boolean,
): Boolean =
    sessionWasActive && status in setOf(
        CastConnectionStatus.NOT_CONNECTED,
        CastConnectionStatus.CONNECTION_FAILED,
        CastConnectionStatus.UNAVAILABLE,
    )

class StreamingForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var castManager: CastManager
    private var streamingManager: StreamingManager? = null
    private var streamStateJob: Job? = null
    private var castStateJob: Job? = null
    private var playbackStateJob: Job? = null
    private var recoveryGraceJob: Job? = null
    private var activeVideo: SelectedVideo? = null
    private var currentStreamingState = StreamingUiState()
    private var lastLoadedUrl: String? = null
    private var forceMediaReload = false
    private var sessionWasActive = false
    private var mediaWasActive = false
    private var isForeground = false
    private var isStopping = false
    private var preserveErrorOnStop = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        castManager = (application as CasterXApplication).castManager
        observeCastState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startStreaming(intent, startId)
            ACTION_TOGGLE_PLAYBACK -> castManager.togglePlayback()
            ACTION_STOP_CASTING -> {
                castManager.disconnectFromCast()
                stopStreaming()
            }
            else -> {
                Log.w(TAG, "Ignoring an unrecognized streaming-service action")
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
        return if (intent?.action == ACTION_START) START_REDELIVER_INTENT else START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        streamStateJob?.cancel()
        castStateJob?.cancel()
        playbackStateJob?.cancel()
        recoveryGraceJob?.cancel()
        serviceScope.cancel()
        streamingManager?.close()
        streamingManager = null
        if (!preserveErrorOnStop) {
            _state.value = StreamingUiState()
        }
        if (isForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        super.onDestroy()
    }

    private fun startStreaming(intent: Intent, startId: Int) {
        val video = selectedVideoFrom(intent)
        if (video == null || !video.mimeType.startsWith("video/", ignoreCase = true)) {
            _state.value = StreamingUiState(
                status = StreamingStatus.ERROR,
                error = "The selected video is unavailable. Select it again.",
            )
            preserveErrorOnStop = true
            stopSelf(startId)
            return
        }

        val previousVideo = activeVideo
        if (previousVideo != null && previousVideo.uri != video.uri) {
            lastLoadedUrl = null
            mediaWasActive = false
            forceMediaReload = true
        }
        activeVideo = video
        isStopping = false
        preserveErrorOnStop = false
        if (!sessionWasActive && recoveryGraceJob == null) {
            recoveryGraceJob = serviceScope.launch {
                delay(SESSION_RECOVERY_TIMEOUT_MILLIS)
                if (!sessionWasActive) {
                    Log.w(TAG, "The Cast session did not resume after service restart")
                    stopStreaming()
                }
            }
        }
        try {
            if (!isForeground) {
                startForegroundCompat(buildNotification())
                isForeground = true
            }
        } catch (exception: SecurityException) {
            Log.e(TAG, "The streaming foreground service could not be started", exception)
            _state.value = StreamingUiState(
                status = StreamingStatus.ERROR,
                videoName = video.displayName,
                videoUri = video.uri,
                error = "Background casting couldn't start. Allow notifications and try again.",
            )
            preserveErrorOnStop = true
            stopSelf(startId)
            return
        } catch (exception: IllegalStateException) {
            Log.e(TAG, "The streaming foreground service could not be promoted", exception)
            _state.value = StreamingUiState(
                status = StreamingStatus.ERROR,
                videoName = video.displayName,
                videoUri = video.uri,
                error = "Background casting couldn't start. Return to CasterX and try again.",
            )
            preserveErrorOnStop = true
            stopSelf(startId)
            return
        }

        val manager = streamingManager ?: (application as CasterXApplication).let { app ->
            StreamingManager(this, app.videoRepository).also { streamingManager = it }
        }
        currentStreamingState = manager.state.value
        if (currentStreamingState.status != StreamingStatus.RUNNING ||
            currentStreamingState.videoUri != video.uri
        ) {
            manager.start(video)
        }
        observeStreamingState(manager)
        updateNotification()
        maybeLoadVideo()
    }

    private fun observeStreamingState(manager: StreamingManager) {
        streamStateJob?.cancel()
        streamStateJob = serviceScope.launch {
            manager.state.collect { state ->
                currentStreamingState = state
                _state.value = state
                updateNotification()
                if (state.status == StreamingStatus.RUNNING) {
                    maybeLoadVideo()
                } else if (
                    state.status == StreamingStatus.ERROR &&
                    !manager.isRequestActive
                ) {
                    stopStreaming(preserveError = true)
                }
            }
        }
    }

    private fun observeCastState() {
        castStateJob = serviceScope.launch {
            castManager.state.collect { state ->
                if (state.status in ACTIVE_CAST_STATUSES) {
                    sessionWasActive = true
                    if (state.status == CastConnectionStatus.CONNECTED) {
                        maybeLoadVideo()
                    }
                } else if (shouldStopForEndedCastSession(state.status, sessionWasActive)) {
                    stopStreaming()
                }
                updateNotification()
            }
        }
        playbackStateJob = serviceScope.launch {
            castManager.playbackState.collect { playback ->
                updateNotification(playback)
                if (playback.videoName == activeVideo?.displayName &&
                    playback.status in ACTIVE_PLAYBACK_STATUSES
                ) {
                    mediaWasActive = true
                } else if (
                    mediaWasActive &&
                    lastLoadedUrl != null &&
                    playback.videoName == activeVideo?.displayName &&
                    playback.status in INACTIVE_PLAYBACK_STATUSES
                ) {
                    stopStreaming()
                }
            }
        }
    }

    private fun maybeLoadVideo() {
        val video = activeVideo ?: return
        val streamState = currentStreamingState
        val url = streamState.url ?: return
        if (streamState.status != StreamingStatus.RUNNING ||
            !castManager.hasConnectedSession() ||
            lastLoadedUrl == url
        ) {
            return
        }
        if (!forceMediaReload && castManager.isCurrentMedia(video, url)) {
            lastLoadedUrl = url
            if (castManager.playbackState.value.status in INACTIVE_PLAYBACK_STATUSES) {
                stopStreaming()
            }
            return
        }
        if (castManager.loadVideo(video, url)) {
            lastLoadedUrl = url
            forceMediaReload = false
        }
    }

    private fun stopStreaming(preserveError: Boolean = false) {
        if (isStopping) return
        isStopping = true
        preserveErrorOnStop = preserveError
        streamStateJob?.cancel()
        streamStateJob = null

        val manager = streamingManager
        if (manager == null) {
            finishService()
            return
        }

        manager.stop()
        serviceScope.launch {
            withTimeoutOrNull(STOP_TIMEOUT_MILLIS) {
                manager.state.first { it.status == StreamingStatus.STOPPED }
            }
            manager.close()
            if (streamingManager === manager) {
                streamingManager = null
            }
            if (!preserveErrorOnStop) {
                _state.value = StreamingUiState()
            }
            finishService()
        }
    }

    private fun finishService() {
        if (isForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForeground = false
        }
        stopSelf()
    }

    private fun selectedVideoFrom(intent: Intent): SelectedVideo? {
        val uri = intent.getStringExtra(EXTRA_VIDEO_URI)?.let(Uri::parse) ?: return null
        val displayName = intent.getStringExtra(EXTRA_VIDEO_NAME)?.takeIf(String::isNotBlank)
            ?: "Selected video"
        val mimeType = intent.getStringExtra(EXTRA_VIDEO_MIME_TYPE)?.takeIf(String::isNotBlank)
            ?: return null
        return SelectedVideo(
            uri = uri,
            displayName = displayName,
            sizeBytes = intent.getLongExtra(EXTRA_VIDEO_SIZE, -1L).takeIf { it >= 0L },
            mimeType = mimeType,
            durationMillis = intent.getLongExtra(EXTRA_VIDEO_DURATION, -1L)
                .takeIf { it >= 0L },
        )
    }

    private fun buildNotification(
        playbackState: CastPlaybackUiState = castManager.playbackState.value,
    ): Notification {
        val castState = castManager.state.value
        val videoName = activeVideo?.displayName ?: "Lecture"
        val actionLabel = notificationActionLabel(playbackState.status)
        val actionIcon = if (actionLabel == "Pause") {
            R.drawable.ic_notification_pause
        } else {
            R.drawable.ic_notification_play
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            CONTENT_REQUEST_CODE,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            pendingIntentFlags(),
        )
        return createNotificationBuilder()
            .setSmallIcon(R.drawable.ic_cast)
            .setContentTitle(videoName)
            .setContentText(notificationStatusText(castState, playbackState))
            .setSubText(getString(R.string.app_name))
            .setContentIntent(contentIntent)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, actionIcon),
                    actionLabel,
                    serviceAction(ACTION_TOGGLE_PLAYBACK, TOGGLE_REQUEST_CODE),
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_notification_stop),
                    "Stop Casting",
                    serviceAction(ACTION_STOP_CASTING, STOP_REQUEST_CODE),
                ).build(),
            )
            .build()
    }

    @Suppress("DEPRECATION")
    private fun createNotificationBuilder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
        } else {
            Notification.Builder(this).setPriority(Notification.PRIORITY_LOW)
        }

    private fun updateNotification(
        playbackState: CastPlaybackUiState = castManager.playbackState.value,
    ) {
        if (!isForeground || activeVideo == null) return
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, buildNotification(playbackState))
    }

    private fun serviceAction(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, StreamingForegroundService::class.java).setAction(action),
            pendingIntentFlags(),
        )

    private fun pendingIntentFlags(): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.casting_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.casting_notification_channel_description)
            setShowBadge(false)
        }
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    companion object {
        const val TAG = "StreamingForegroundService"
        const val ACTION_START = "com.casterx.app.action.START_STREAMING"
        const val ACTION_TOGGLE_PLAYBACK = "com.casterx.app.action.TOGGLE_PLAYBACK"
        const val ACTION_STOP_CASTING = "com.casterx.app.action.STOP_CASTING"
        const val EXTRA_VIDEO_URI = "com.casterx.app.extra.VIDEO_URI"
        const val EXTRA_VIDEO_NAME = "com.casterx.app.extra.VIDEO_NAME"
        const val EXTRA_VIDEO_MIME_TYPE = "com.casterx.app.extra.VIDEO_MIME_TYPE"
        const val EXTRA_VIDEO_SIZE = "com.casterx.app.extra.VIDEO_SIZE"
        const val EXTRA_VIDEO_DURATION = "com.casterx.app.extra.VIDEO_DURATION"
        const val NOTIFICATION_CHANNEL_ID = "casterx_active_cast"
        const val NOTIFICATION_ID = 7001
        const val CONTENT_REQUEST_CODE = 7002
        const val TOGGLE_REQUEST_CODE = 7003
        const val STOP_REQUEST_CODE = 7004
        const val STOP_TIMEOUT_MILLIS = 5_000L
        const val SESSION_RECOVERY_TIMEOUT_MILLIS = 30_000L
        val ACTIVE_PLAYBACK_STATUSES = setOf(
            CastPlaybackStatus.LOADING,
            CastPlaybackStatus.PLAYING,
            CastPlaybackStatus.PAUSED,
            CastPlaybackStatus.BUFFERING,
        )
        val INACTIVE_PLAYBACK_STATUSES = setOf(
            CastPlaybackStatus.IDLE,
            CastPlaybackStatus.FINISHED,
        )

        val ACTIVE_CAST_STATUSES = setOf(
            CastConnectionStatus.CONNECTING,
            CastConnectionStatus.CONNECTED,
            CastConnectionStatus.RECONNECTING,
            CastConnectionStatus.DISCONNECTING,
        )
        private val _state = MutableStateFlow(StreamingUiState())
        val state: StateFlow<StreamingUiState> = _state.asStateFlow()

        fun start(context: Context, video: SelectedVideo): Boolean {
            val current = _state.value
            if (current.videoUri == video.uri &&
                current.status in setOf(StreamingStatus.STARTING, StreamingStatus.RUNNING)
            ) {
                return true
            }
            _state.value = StreamingUiState(
                status = StreamingStatus.STARTING,
                videoName = video.displayName,
                videoUri = video.uri,
            )
            val intent = Intent(context, StreamingForegroundService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_VIDEO_URI, video.uri.toString())
                .putExtra(EXTRA_VIDEO_NAME, video.displayName)
                .putExtra(EXTRA_VIDEO_MIME_TYPE, video.mimeType)
                .putExtra(EXTRA_VIDEO_SIZE, video.sizeBytes ?: -1L)
                .putExtra(EXTRA_VIDEO_DURATION, video.durationMillis ?: -1L)
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (exception: SecurityException) {
                Log.e(TAG, "Unable to request the streaming foreground service", exception)
                _state.value = StreamingUiState(
                    status = StreamingStatus.ERROR,
                    videoName = video.displayName,
                    videoUri = video.uri,
                    error = "Background casting couldn't start. Allow notifications and try again.",
                )
                false
            } catch (exception: IllegalStateException) {
                Log.e(TAG, "Unable to start the streaming foreground service", exception)
                _state.value = StreamingUiState(
                    status = StreamingStatus.ERROR,
                    videoName = video.displayName,
                    videoUri = video.uri,
                    error = "Background casting couldn't start. Return to CasterX and try again.",
                )
                false
            }
        }

        fun stop(context: Context) {
            _state.value = StreamingUiState()
            context.stopService(Intent(context, StreamingForegroundService::class.java))
        }
    }
}
