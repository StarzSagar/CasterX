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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

class LocalStreamingForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var streamingManager: StreamingManager? = null
    private var streamStateJob: Job? = null
    private var activeVideo: SelectedVideo? = null
    private var isForeground = false
    private var isStopping = false
    private var preserveErrorOnStop = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startServer(intent, startId)
            ACTION_STOP -> stopServer(startId = startId)
            else -> {
                Log.w(TAG, "Ignoring an unrecognized local-streaming action")
                stopSelf(startId)
            }
        }
        return if (intent?.action == ACTION_START) START_REDELIVER_INTENT else START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        streamStateJob?.cancel()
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

    private fun startServer(intent: Intent, startId: Int) {
        val video = selectedVideoFrom(intent)
        if (video == null || !video.mimeType.startsWith("video/", ignoreCase = true)) {
            reportStartError(null, "The selected video is unavailable. Select it again.")
            stopServer(preserveError = true, startId = startId)
            return
        }

        if (activeVideo?.uri != null && activeVideo?.uri != video.uri) {
            streamStateJob?.cancel()
            streamingManager?.close()
            streamingManager = null
        }
        activeVideo = video
        isStopping = false
        preserveErrorOnStop = false

        try {
            if (!isForeground) {
                startForegroundCompat(buildNotification())
                isForeground = true
            }
        } catch (exception: SecurityException) {
            Log.e(TAG, "The local-streaming foreground service could not be started", exception)
            reportStartError(
                video,
                "Local streaming couldn't start. Allow CasterX notifications and try again.",
            )
            stopServer(preserveError = true, startId = startId)
            return
        } catch (exception: IllegalStateException) {
            Log.e(TAG, "The local-streaming service could not be promoted", exception)
            reportStartError(
                video,
                "Local streaming couldn't start. Return to CasterX and try again.",
            )
            stopServer(preserveError = true, startId = startId)
            return
        }

        val manager = streamingManager ?: (application as CasterXApplication).let { app ->
            try {
                StreamingManager(
                    context = this,
                    videoRepository = app.videoRepository,
                    port = LOCAL_STREAMING_PORT,
                ).also { streamingManager = it }
            } catch (exception: SecurityException) {
                Log.e(TAG, "Permission denied while initializing the local video server", exception)
                reportStartError(video, "Couldn't initialize the local video server.")
                stopServer(preserveError = true, startId = startId)
                return
            } catch (exception: IllegalArgumentException) {
                Log.e(TAG, "Invalid local video server configuration", exception)
                reportStartError(video, "The local video server configuration is invalid.")
                stopServer(preserveError = true, startId = startId)
                return
            } catch (exception: IllegalStateException) {
                Log.e(TAG, "Unable to initialize the local video server", exception)
                reportStartError(video, "Couldn't initialize the local video server.")
                stopServer(preserveError = true, startId = startId)
                return
            }
        }

        manager.start(video)
        observeStreamingState(manager)
    }

    private fun observeStreamingState(manager: StreamingManager) {
        streamStateJob?.cancel()
        streamStateJob = serviceScope.launch {
            manager.state.collect { state ->
                _state.value = state
                updateNotification(state)
                if (state.status == StreamingStatus.ERROR && !manager.isRequestActive) {
                    stopServer(preserveError = true)
                }
            }
        }
    }

    private fun stopServer(preserveError: Boolean = false, startId: Int? = null) {
        if (isStopping) return
        isStopping = true
        preserveErrorOnStop = preserveError
        streamStateJob?.cancel()
        streamStateJob = null
        streamingManager?.close()
        streamingManager = null
        activeVideo = null
        if (!preserveError) {
            _state.value = StreamingUiState()
        }
        finishService(startId)
    }

    private fun finishService(startId: Int?) {
        if (isForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForeground = false
        }
        if (startId == null) {
            stopSelf()
        } else {
            stopSelf(startId)
        }
    }

    private fun selectedVideoFrom(intent: Intent): SelectedVideo? {
        val uri = intent.getStringExtra(StreamingForegroundService.EXTRA_VIDEO_URI)
            ?.let(Uri::parse) ?: return null
        val displayName = intent.getStringExtra(StreamingForegroundService.EXTRA_VIDEO_NAME)
            ?.takeIf(String::isNotBlank) ?: "Selected video"
        val mimeType = intent.getStringExtra(StreamingForegroundService.EXTRA_VIDEO_MIME_TYPE)
            ?.takeIf(String::isNotBlank) ?: return null
        return SelectedVideo(
            uri = uri,
            displayName = displayName,
            sizeBytes = intent.getLongExtra(StreamingForegroundService.EXTRA_VIDEO_SIZE, -1L)
                .takeIf { it >= 0L },
            mimeType = mimeType,
            durationMillis = intent.getLongExtra(
                StreamingForegroundService.EXTRA_VIDEO_DURATION,
                -1L,
            ).takeIf { it >= 0L },
        )
    }

    private fun buildNotification(state: StreamingUiState = _state.value): Notification {
        val contentText = when (state.status) {
            StreamingStatus.RUNNING -> state.url ?: "Serving on your Wi-Fi network"
            StreamingStatus.STARTING -> "Starting local server…"
            StreamingStatus.ERROR -> state.error ?: "Local streaming error"
            StreamingStatus.STOPPED -> "Local server stopped"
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
            .setContentTitle(activeVideo?.displayName ?: "Local video streaming")
            .setContentText(contentText)
            .setSubText(getString(R.string.app_name))
            .setContentIntent(contentIntent)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_notification_stop),
                    "Stop Server",
                    serviceAction(ACTION_STOP, STOP_REQUEST_CODE),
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

    private fun updateNotification(state: StreamingUiState) {
        if (!isForeground || activeVideo == null) return
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, buildNotification(state))
    }

    private fun serviceAction(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, LocalStreamingForegroundService::class.java).setAction(action),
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
            getString(R.string.local_streaming_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.local_streaming_notification_channel_description)
            setShowBadge(false)
        }
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    companion object {
        const val TAG = "LocalStreamingService"
        const val ACTION_START = "com.casterx.app.action.START_LOCAL_STREAMING"
        const val ACTION_STOP = "com.casterx.app.action.STOP_LOCAL_STREAMING"
        const val LOCAL_STREAMING_PORT = 8766
        const val NOTIFICATION_CHANNEL_ID = "casterx_local_streaming"
        const val NOTIFICATION_ID = 7005
        const val CONTENT_REQUEST_CODE = 7006
        const val STOP_REQUEST_CODE = 7007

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
            val intent = Intent(context, LocalStreamingForegroundService::class.java)
                .setAction(ACTION_START)
                .putExtra(StreamingForegroundService.EXTRA_VIDEO_URI, video.uri.toString())
                .putExtra(StreamingForegroundService.EXTRA_VIDEO_NAME, video.displayName)
                .putExtra(StreamingForegroundService.EXTRA_VIDEO_MIME_TYPE, video.mimeType)
                .putExtra(StreamingForegroundService.EXTRA_VIDEO_SIZE, video.sizeBytes ?: -1L)
                .putExtra(
                    StreamingForegroundService.EXTRA_VIDEO_DURATION,
                    video.durationMillis ?: -1L,
                )
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (exception: SecurityException) {
                Log.e(TAG, "Unable to request the local-streaming foreground service", exception)
                reportStartError(
                    video,
                    "Local streaming couldn't start. Allow CasterX notifications and try again.",
                )
                false
            } catch (exception: IllegalStateException) {
                Log.e(TAG, "Unable to start the local-streaming foreground service", exception)
                reportStartError(
                    video,
                    "Local streaming couldn't start. Return to CasterX and try again.",
                )
                false
            }
        }

        fun stop(context: Context) {
            _state.value = StreamingUiState()
            context.stopService(Intent(context, LocalStreamingForegroundService::class.java))
        }

        fun reportStartError(video: SelectedVideo?, message: String) {
            _state.value = StreamingUiState(
                status = StreamingStatus.ERROR,
                videoName = video?.displayName,
                videoUri = video?.uri,
                error = message,
            )
        }

    }
}
