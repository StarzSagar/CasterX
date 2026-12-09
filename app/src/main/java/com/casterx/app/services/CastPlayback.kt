package com.casterx.app.services

import com.casterx.app.domain.SelectedVideo
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException

enum class CastPlaybackStatus {
    IDLE,
    LOADING,
    PLAYING,
    PAUSED,
    BUFFERING,
    FINISHED,
    ERROR,
}

enum class PlaybackToggleAction {
    PLAY,
    PAUSE,
}

private const val RATE_CONFIRMATION_TOLERANCE = 0.01

data class CastPlaybackUiState(
    val status: CastPlaybackStatus = CastPlaybackStatus.IDLE,
    val videoName: String? = null,
    val error: String? = null,
    val commandError: String? = null,
    val positionMillis: Long = 0L,
    val durationMillis: Long = 0L,
    val playbackRate: Double = 1.0,
    val pendingPlaybackRate: Double? = null,
    val isSeekable: Boolean = false,
    val isCommandInProgress: Boolean = false,
)

val CAST_PLAYBACK_RATES = listOf(1.0, 1.25, 1.5, 2.0)

fun isCastLectureEnabled(
    hasSelectedVideo: Boolean,
    castStatus: CastConnectionStatus,
    isRequestInProgress: Boolean,
): Boolean =
    hasSelectedVideo &&
        castStatus == CastConnectionStatus.CONNECTED &&
        !isRequestInProgress

fun mapRemotePlaybackStatus(playerState: Int, idleReason: Int): CastPlaybackStatus =
    when (playerState) {
        MediaStatus.PLAYER_STATE_LOADING -> CastPlaybackStatus.LOADING
        MediaStatus.PLAYER_STATE_PLAYING -> CastPlaybackStatus.PLAYING
        MediaStatus.PLAYER_STATE_PAUSED -> CastPlaybackStatus.PAUSED
        MediaStatus.PLAYER_STATE_BUFFERING -> CastPlaybackStatus.BUFFERING
        MediaStatus.PLAYER_STATE_IDLE -> when (idleReason) {
            MediaStatus.IDLE_REASON_FINISHED -> CastPlaybackStatus.FINISHED
            MediaStatus.IDLE_REASON_ERROR -> CastPlaybackStatus.ERROR
            else -> CastPlaybackStatus.IDLE
        }
        else -> CastPlaybackStatus.IDLE
    }

fun playbackToggleAction(playerState: Int): PlaybackToggleAction =
    if (playerState == MediaStatus.PLAYER_STATE_PLAYING) {
        PlaybackToggleAction.PAUSE
    } else {
        PlaybackToggleAction.PLAY
    }

fun reducePlaybackSnapshot(
    previous: CastPlaybackUiState,
    playerState: Int,
    idleReason: Int,
    positionMillis: Long,
    durationMillis: Long,
    playbackRate: Double,
    isSeekable: Boolean,
): CastPlaybackUiState {
    val status = mapRemotePlaybackStatus(playerState, idleReason)
    val pendingRate = previous.pendingPlaybackRate
    val rateConfirmed = pendingRate != null &&
        isPlaybackRateConfirmed(playbackRate, pendingRate)
    return previous.copy(
        status = status,
        positionMillis = positionMillis.coerceAtLeast(0L),
        durationMillis = durationMillis.coerceAtLeast(0L),
        playbackRate = if (pendingRate == null || rateConfirmed) {
            playbackRate
        } else {
            previous.playbackRate
        },
        pendingPlaybackRate = if (rateConfirmed) null else pendingRate,
        isSeekable = isSeekable,
        commandError = if (rateConfirmed) null else previous.commandError,
        error = if (status == CastPlaybackStatus.ERROR) previous.error else null,
    )
}

fun seekTarget(currentPositionMillis: Long, deltaMillis: Long, durationMillis: Long): Long {
    val current = currentPositionMillis.coerceAtLeast(0L)
    val target = (
        if (deltaMillis > 0L && current > Long.MAX_VALUE - deltaMillis) Long.MAX_VALUE
        else current + deltaMillis
    ).coerceAtLeast(0L)
    return if (durationMillis > 0L) target.coerceAtMost(durationMillis) else target
}

fun clampSeekPosition(positionMillis: Long, durationMillis: Long): Long =
    positionMillis.coerceAtLeast(0L).let { position ->
        if (durationMillis > 0L) position.coerceAtMost(durationMillis) else position
    }

fun isPlaybackRateConfirmed(actualRate: Double, requestedRate: Double): Boolean =
    actualRate.isFinite() && kotlin.math.abs(actualRate - requestedRate) < RATE_CONFIRMATION_TOLERANCE

fun shouldOpenRemoteControls(
    previousStatus: CastPlaybackStatus,
    currentStatus: CastPlaybackStatus,
): Boolean =
    previousStatus == CastPlaybackStatus.LOADING && currentStatus in setOf(
        CastPlaybackStatus.PLAYING,
        CastPlaybackStatus.PAUSED,
        CastPlaybackStatus.BUFFERING,
    )

fun buildMediaLoadRequest(video: SelectedVideo, contentUrl: String): MediaLoadRequestData {
    validateCastContentUrl(contentUrl)
    require(video.mimeType.trim().startsWith("video/", ignoreCase = true)) {
        "The selected file does not have a supported video MIME type."
    }

    val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
        putString(MediaMetadata.KEY_TITLE, video.displayName)
    }
    val mediaInfoBuilder = MediaInfo.Builder(contentUrl)
        .setContentUrl(contentUrl)
        .setContentType(video.mimeType)
        .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
        .setMetadata(metadata)
    video.durationMillis
        ?.takeIf { it > 0L }
        ?.let(mediaInfoBuilder::setStreamDuration)

    return MediaLoadRequestData.Builder()
        .setMediaInfo(mediaInfoBuilder.build())
        .setAutoplay(true)
        .setCurrentTime(0L)
        .build()
}

private fun validateCastContentUrl(contentUrl: String) {
    val uri = try {
        URI(contentUrl)
    } catch (exception: URISyntaxException) {
        throw IllegalArgumentException("The streaming URL is invalid.", exception)
    }
    require(uri.scheme.equals("http", ignoreCase = true)) {
        "The streaming URL must use HTTP on the local network."
    }
    require(uri.userInfo == null && uri.path == "/video" && uri.query == null && uri.fragment == null) {
        "The streaming URL does not identify the selected video."
    }
    require(uri.port in 1..65_535) { "The streaming URL has an invalid port." }

    val host = uri.host ?: throw IllegalArgumentException("The streaming URL has no IP address.")
    val octets = host.split('.')
        .mapNotNull { it.toIntOrNull()?.takeIf { value -> value in 0..255 } }
    require(octets.size == 4 && host.split('.').size == 4) {
        "The streaming URL must use the phone's LAN IPv4 address."
    }
    val address = InetAddress.getByAddress(octets.map { it.toByte() }.toByteArray())
    require(address is Inet4Address && !address.isLoopbackAddress && !address.isAnyLocalAddress) {
        "The streaming URL must not use a loopback address."
    }
}
