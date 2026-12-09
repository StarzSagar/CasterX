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

data class CastPlaybackUiState(
    val status: CastPlaybackStatus = CastPlaybackStatus.IDLE,
    val videoName: String? = null,
    val error: String? = null,
)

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
