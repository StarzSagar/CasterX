package com.casterx.app.services

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.casterx.app.domain.SelectedVideo
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertArrayEquals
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

    @Test
    fun keepsSeekTargetsWithinMediaBounds() {
        assertEquals(0L, seekTarget(5_000L, -10_000L, 60_000L))
        assertEquals(60_000L, seekTarget(55_000L, 10_000L, 60_000L))
        assertEquals(45_000L, seekTarget(35_000L, 10_000L, 0L))
        assertEquals(60_000L, clampSeekPosition(70_000L, 60_000L))
        assertEquals(0L, clampSeekPosition(-1L, 60_000L))
    }

    @Test
    fun offersOnlyTheRequestedSpeedOptionsAndRequiresReceiverConfirmation() {
        assertArrayEquals(
            doubleArrayOf(1.0, 1.25, 1.5, 2.0),
            CAST_PLAYBACK_RATES.toDoubleArray(),
            0.0,
        )
        assertTrue(isPlaybackRateConfirmed(1.5, 1.5))
        assertFalse(isPlaybackRateConfirmed(1.0, 1.5))
        assertFalse(isPlaybackRateConfirmed(2.5, 2.0))
    }

    @Test
    fun receiverSnapshotsSynchronizeProgressAndOnlyCommitConfirmedPlaybackRates() {
        val previous = CastPlaybackUiState(
            status = CastPlaybackStatus.PLAYING,
            playbackRate = 1.0,
            pendingPlaybackRate = 1.5,
            commandError = null,
        )
        val unconfirmed = reducePlaybackSnapshot(
            previous = previous,
            playerState = MediaStatus.PLAYER_STATE_BUFFERING,
            idleReason = MediaStatus.IDLE_REASON_NONE,
            positionMillis = 21_000L,
            durationMillis = 90_000L,
            playbackRate = 1.0,
            isSeekable = true,
        )
        assertEquals(CastPlaybackStatus.BUFFERING, unconfirmed.status)
        assertEquals(21_000L, unconfirmed.positionMillis)
        assertEquals(90_000L, unconfirmed.durationMillis)
        assertEquals(1.0, unconfirmed.playbackRate, 0.0)
        assertEquals(1.5, unconfirmed.pendingPlaybackRate!!, 0.0)

        val confirmed = reducePlaybackSnapshot(
            previous = unconfirmed,
            playerState = MediaStatus.PLAYER_STATE_PLAYING,
            idleReason = MediaStatus.IDLE_REASON_NONE,
            positionMillis = 22_000L,
            durationMillis = 90_000L,
            playbackRate = 1.5,
            isSeekable = true,
        )
        assertEquals(CastPlaybackStatus.PLAYING, confirmed.status)
        assertEquals(1.5, confirmed.playbackRate, 0.0)
        assertEquals(null, confirmed.pendingPlaybackRate)
        assertTrue(confirmed.isSeekable)
    }

    @Test
    fun playbackToggleTracksReceiverStateAndKeepsRemoteScreenBehaviorExplicit() {
        assertEquals(
            PlaybackToggleAction.PAUSE,
            playbackToggleAction(MediaStatus.PLAYER_STATE_PLAYING),
        )
        assertEquals(
            PlaybackToggleAction.PLAY,
            playbackToggleAction(MediaStatus.PLAYER_STATE_PAUSED),
        )
        assertEquals(
            PlaybackToggleAction.PLAY,
            playbackToggleAction(MediaStatus.PLAYER_STATE_IDLE),
        )
    }

    @Test
    fun opensRemoteControlsOnlyAfterLoadingBecomesActiveAndPreservesHomeNavigation() {
        assertTrue(
            shouldOpenRemoteControls(
                CastPlaybackStatus.LOADING,
                CastPlaybackStatus.PLAYING,
            ),
        )
        assertTrue(
            shouldOpenRemoteControls(
                CastPlaybackStatus.LOADING,
                CastPlaybackStatus.BUFFERING,
            ),
        )
        assertFalse(
            shouldOpenRemoteControls(
                CastPlaybackStatus.PLAYING,
                CastPlaybackStatus.PAUSED,
            ),
        )
        assertFalse(
            shouldOpenRemoteControls(
                CastPlaybackStatus.LOADING,
                CastPlaybackStatus.ERROR,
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
