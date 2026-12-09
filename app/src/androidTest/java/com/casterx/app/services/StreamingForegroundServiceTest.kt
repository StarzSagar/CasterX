package com.casterx.app.services

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StreamingForegroundServiceTest {
    @Test
    fun notificationShowsReceiverAndPlaybackState() {
        val status = notificationStatusText(
            castState = CastUiState(
                status = CastConnectionStatus.RECONNECTING,
                deviceName = "Living Room TV",
            ),
            playbackState = CastPlaybackUiState(status = CastPlaybackStatus.PAUSED),
        )

        assertEquals("Reconnecting to Living Room TV · Paused", status)
        assertEquals("Pause", notificationActionLabel(CastPlaybackStatus.PLAYING))
        assertEquals("Play", notificationActionLabel(CastPlaybackStatus.PAUSED))
    }

    @Test
    fun suspendedSessionIsRetainedButEndedSessionStopsService() {
        assertFalse(
            shouldStopForEndedCastSession(
                status = CastConnectionStatus.RECONNECTING,
                sessionWasActive = true,
            ),
        )
        assertFalse(
            shouldStopForEndedCastSession(
                status = CastConnectionStatus.NOT_CONNECTED,
                sessionWasActive = false,
            ),
        )
        assertTrue(
            shouldStopForEndedCastSession(
                status = CastConnectionStatus.NOT_CONNECTED,
                sessionWasActive = true,
            ),
        )
    }
}
