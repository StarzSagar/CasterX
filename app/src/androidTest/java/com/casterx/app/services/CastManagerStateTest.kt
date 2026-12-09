package com.casterx.app.services

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CastManagerStateTest {
    @Test
    fun mapsSessionStartAndResumeToConnectionStates() {
        val initial = CastUiState(
            status = CastConnectionStatus.NOT_CONNECTED,
            isReady = true,
        )

        val connecting = reduceCastSessionState(
            initial,
            CastSessionEvent.STARTING,
            deviceName = "Living Room TV",
        )
        assertEquals(CastConnectionStatus.CONNECTING, connecting.status)
        assertEquals("Living Room TV", connecting.deviceName)

        val connected = reduceCastSessionState(
            connecting,
            CastSessionEvent.STARTED,
            deviceName = "Living Room TV",
        )
        assertEquals(CastConnectionStatus.CONNECTED, connected.status)
        assertEquals("Living Room TV", connected.deviceName)

        val reconnecting = reduceCastSessionState(
            connected,
            CastSessionEvent.SUSPENDED,
            deviceName = "Living Room TV",
        )
        assertEquals(CastConnectionStatus.RECONNECTING, reconnecting.status)

        val resumed = reduceCastSessionState(
            reconnecting,
            CastSessionEvent.RESUMED,
            deviceName = "Living Room TV",
        )
        assertEquals(CastConnectionStatus.CONNECTED, resumed.status)
        assertEquals("Living Room TV", resumed.deviceName)
    }

    @Test
    fun treatsSelectionCancellationAndSuccessfulEndAsNotConnected() {
        val connecting = CastUiState(
            status = CastConnectionStatus.CONNECTING,
            deviceName = "Living Room TV",
            isReady = true,
        )
        val cancelled = reduceCastSessionState(
            connecting,
            CastSessionEvent.START_FAILED,
        )
        assertEquals(CastConnectionStatus.NOT_CONNECTED, cancelled.status)
        assertNull(cancelled.message)
        assertNull(cancelled.deviceName)

        val ending = reduceCastSessionState(
            CastUiState(status = CastConnectionStatus.CONNECTED, isReady = true),
            CastSessionEvent.ENDING,
            deviceName = "Living Room TV",
        )
        assertEquals(CastConnectionStatus.DISCONNECTING, ending.status)

        val ended = reduceCastSessionState(ending, CastSessionEvent.ENDED)
        assertEquals(CastConnectionStatus.NOT_CONNECTED, ended.status)
    }

    @Test
    fun reportsStartAndResumeFailures() {
        val failedToStart = reduceCastSessionState(
            CastUiState(status = CastConnectionStatus.CONNECTING, isReady = true),
            CastSessionEvent.START_FAILED,
            deviceName = "Living Room TV",
            failureMessage = "Receiver launch failed.",
        )
        assertEquals(CastConnectionStatus.CONNECTION_FAILED, failedToStart.status)
        assertEquals("Receiver launch failed.", failedToStart.message)

        val failedToResume = reduceCastSessionState(
            CastUiState(status = CastConnectionStatus.RECONNECTING, isReady = true),
            CastSessionEvent.RESUME_FAILED,
            deviceName = "Living Room TV",
            failureMessage = "Reconnect failed.",
        )
        assertEquals(CastConnectionStatus.CONNECTION_FAILED, failedToResume.status)
        assertEquals("Reconnect failed.", failedToResume.message)
    }
}
