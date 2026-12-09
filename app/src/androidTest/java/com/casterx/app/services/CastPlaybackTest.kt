package com.casterx.app.services

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.casterx.app.domain.SelectedVideo
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CastPlaybackTest {
    @Test
    fun createsBufferedAutoplayRequestWithVideoMetadata() {
        val video = SelectedVideo(
            uri = Uri.parse("content://videos/lecture"),
            displayName = "Lecture 01.mp4",
            sizeBytes = 10_000L,
            mimeType = "video/mp4",
            durationMillis = 45_000L,
        )

        val request = buildMediaLoadRequest(video, STREAM_URL)

        assertEquals(true, request.autoplay)
        assertEquals(0L, request.currentTime)
        val mediaInfo = requireNotNull(request.mediaInfo)
        assertEquals(STREAM_URL, mediaInfo.contentId)
        assertEquals(STREAM_URL, mediaInfo.contentUrl)
        assertEquals("video/mp4", mediaInfo.contentType)
        assertEquals(MediaInfo.STREAM_TYPE_BUFFERED, mediaInfo.streamType)
        assertEquals(45_000L, mediaInfo.streamDuration)
        assertEquals(
            "Lecture 01.mp4",
            requireNotNull(mediaInfo.metadata).getString(MediaMetadata.KEY_TITLE),
        )
    }

    @Test
    fun omitsUnavailableDurationAndRejectsUnsafeOrInvalidMediaRequests() {
        val video = SelectedVideo(
            uri = Uri.parse("content://videos/lecture"),
            displayName = "Lecture",
            sizeBytes = null,
            mimeType = "video/webm",
            durationMillis = null,
        )

        val mediaInfo = requireNotNull(buildMediaLoadRequest(video, STREAM_URL).mediaInfo)
        assertEquals(MediaInfo.STREAM_TYPE_BUFFERED, mediaInfo.streamType)
        assertEquals(-1L, mediaInfo.streamDuration)
        assertThrows<IllegalArgumentException> {
            buildMediaLoadRequest(video, "http://127.0.0.1:8765/video")
        }
        assertThrows<IllegalArgumentException> {
            buildMediaLoadRequest(video, "http://192.168.1.25:8765/files")
        }
        assertThrows<IllegalArgumentException> {
            buildMediaLoadRequest(video, "http://bad host:8765/video")
        }
        assertThrows<IllegalArgumentException> {
            buildMediaLoadRequest(video.copy(mimeType = "application/octet-stream"), STREAM_URL)
        }
    }

    @Test
    fun mapsReceiverPlaybackStatesAndChecksCastLectureRequirements() {
        assertEquals(
            CastPlaybackStatus.PLAYING,
            mapRemotePlaybackStatus(MediaStatus.PLAYER_STATE_PLAYING, MediaStatus.IDLE_REASON_NONE),
        )
        assertEquals(
            CastPlaybackStatus.BUFFERING,
            mapRemotePlaybackStatus(MediaStatus.PLAYER_STATE_BUFFERING, MediaStatus.IDLE_REASON_NONE),
        )
        assertEquals(
            CastPlaybackStatus.FINISHED,
            mapRemotePlaybackStatus(MediaStatus.PLAYER_STATE_IDLE, MediaStatus.IDLE_REASON_FINISHED),
        )
        assertEquals(
            CastPlaybackStatus.ERROR,
            mapRemotePlaybackStatus(MediaStatus.PLAYER_STATE_IDLE, MediaStatus.IDLE_REASON_ERROR),
        )
        assertTrue(
            isCastLectureEnabled(
                hasSelectedVideo = true,
                castStatus = CastConnectionStatus.CONNECTED,
                isRequestInProgress = false,
            ),
        )
        assertFalse(
            isCastLectureEnabled(
                hasSelectedVideo = false,
                castStatus = CastConnectionStatus.CONNECTED,
                isRequestInProgress = false,
            ),
        )
        assertFalse(
            isCastLectureEnabled(
                hasSelectedVideo = true,
                castStatus = CastConnectionStatus.NOT_CONNECTED,
                isRequestInProgress = false,
            ),
        )
        assertFalse(
            isCastLectureEnabled(
                hasSelectedVideo = true,
                castStatus = CastConnectionStatus.CONNECTED,
                isRequestInProgress = true,
            ),
        )
    }

    private inline fun <reified T : Throwable> assertThrows(block: () -> Unit) {
        try {
            block()
        } catch (exception: Throwable) {
            assertTrue("Unexpected exception: $exception", exception is T)
            return
        }
        fail("Expected ${T::class.java.simpleName}")
    }

    private companion object {
        const val STREAM_URL = "http://192.168.1.25:8765/video"
    }
}
