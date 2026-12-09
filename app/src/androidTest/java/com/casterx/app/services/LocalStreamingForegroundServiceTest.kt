package com.casterx.app.services

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.casterx.app.MainActivity
import com.casterx.app.domain.SelectedVideo
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalStreamingForegroundServiceTest {
    @Test
    fun localServerStartsWithoutCastSessionAndStopsIndependently() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        val file = File.createTempFile("casterx-local-service-", ".mp4", context.cacheDir)
        FileOutputStream(file).use { it.write(ByteArray(1_024) { it.toByte() }) }
        val video = SelectedVideo(
            uri = Uri.fromFile(file),
            displayName = "local-service-test.mp4",
            sizeBytes = file.length(),
            mimeType = "video/mp4",
            durationMillis = null,
        )

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                grantNotificationPermission(instrumentation, context.packageName)
            }

            assertTrue(LocalStreamingForegroundService.start(context, video))
            val running = awaitState { it.status == StreamingStatus.RUNNING }
            val url = URL(running.url ?: throw AssertionError("Running state had no URL."))
            assertEquals(LocalStreamingForegroundService.LOCAL_STREAMING_PORT, url.port)
            assertEquals("/video", url.path)
            assertFalse(InetAddress.getByName(url.host).isLoopbackAddress)
            assertNotEquals(StreamingStatus.RUNNING, StreamingForegroundService.state.value.status)

            LocalStreamingForegroundService.stop(context)
            assertEquals(StreamingStatus.STOPPED, awaitState { it.status == StreamingStatus.STOPPED }.status)
            assertNotEquals(StreamingStatus.RUNNING, StreamingForegroundService.state.value.status)
        } finally {
            LocalStreamingForegroundService.stop(context)
            instrumentation.runOnMainSync { activity.finish() }
            file.delete()
        }
    }

    private fun grantNotificationPermission(
        instrumentation: android.app.Instrumentation,
        packageName: String,
    ) {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(
            "pm grant $packageName ${Manifest.permission.POST_NOTIFICATIONS}",
        )
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
            while (input.read() >= 0) Unit
        }
    }

    private fun awaitState(predicate: (StreamingUiState) -> Boolean): StreamingUiState {
        val deadline = android.os.SystemClock.uptimeMillis() + STATE_TIMEOUT_MILLIS
        while (android.os.SystemClock.uptimeMillis() < deadline) {
            val current = LocalStreamingForegroundService.state.value
            if (predicate(current)) return current
            Thread.sleep(50)
        }
        throw AssertionError(
            "Timed out waiting for local streaming state; current=${LocalStreamingForegroundService.state.value}",
        )
    }

    private companion object {
        const val STATE_TIMEOUT_MILLIS = 15_000L
    }
}
