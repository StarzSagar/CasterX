package com.casterx.app.services

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.casterx.app.data.VideoRepository
import com.casterx.app.domain.SelectedVideo
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StreamingManagerTest {
    @Test
    fun startsOnWifiAddressServesSelectedUriAndStops() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val content = ByteArray(4_096) { (it % 239).toByte() }
        val file = File.createTempFile("casterx-manager-", ".mp4", context.cacheDir)
        FileOutputStream(file).use { it.write(content) }
        val video = SelectedVideo(
            uri = Uri.fromFile(file),
            displayName = "manager-test.mp4",
            sizeBytes = content.size.toLong(),
            mimeType = "video/mp4",
            durationMillis = null,
        )
        val manager = StreamingManager(
            context = context,
            videoRepository = VideoRepository(context, context.contentResolver),
            port = 0,
        )

        try {
            manager.start(video)
            val running = awaitState(manager) { it.status == StreamingStatus.RUNNING }
            assertEquals(StreamingStatus.RUNNING, running.status)
            assertEquals(video.displayName, running.videoName)
            val url = URL(running.url ?: throw AssertionError("Running state had no URL."))
            val address = InetAddress.getByName(url.host)
            assertFalse(address.isLoopbackAddress)
            assertTrue(url.port > 0)

            val response = request(address, url.port, "bytes=128-255")
            assertEquals(206, response.status)
            assertEquals("video/mp4", response.headers["content-type"])
            assertEquals("bytes 128-255/4096", response.headers["content-range"])
            assertArrayEquals(content.copyOfRange(128, 256), response.body)

            manager.stop()
            val stopped = awaitState(manager) { it.status == StreamingStatus.STOPPED }
            assertEquals(StreamingStatus.STOPPED, stopped.status)
            assertFalse(canConnect(address, url.port))
        } finally {
            manager.close()
            file.delete()
        }
    }

    @Test
    fun stopsOnWifiDisconnectAndRestartsAfterReconnect() {
        runShell("svc wifi enable")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val content = ByteArray(1_024) { it.toByte() }
        val file = File.createTempFile("casterx-wifi-", ".mp4", context.cacheDir)
        FileOutputStream(file).use { it.write(content) }
        val video = SelectedVideo(
            uri = Uri.fromFile(file),
            displayName = "wifi-test.mp4",
            sizeBytes = content.size.toLong(),
            mimeType = "video/mp4",
            durationMillis = null,
        )
        val manager = StreamingManager(
            context = context,
            videoRepository = VideoRepository(context, context.contentResolver),
            port = 0,
        )

        try {
            manager.start(video)
            assertEquals(
                StreamingStatus.RUNNING,
                awaitState(manager) { it.status == StreamingStatus.RUNNING }.status,
            )

            runShell("svc wifi disable")
            val disconnected = awaitState(manager) { it.status == StreamingStatus.ERROR }
            assertTrue(disconnected.error?.contains("Wi-Fi") == true)

            runShell("svc wifi enable")
            val reconnected = awaitState(manager) { it.status == StreamingStatus.RUNNING }
            assertEquals(StreamingStatus.RUNNING, reconnected.status)
        } finally {
            runShell("svc wifi enable")
            manager.close()
            file.delete()
        }
    }

    @Test
    fun reportsDeletedSelectedVideoAsServerError() {
        runShell("svc wifi enable")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val content = ByteArray(1_024) { (it % 239).toByte() }
        val file = File.createTempFile("casterx-deleted-", ".mp4", context.cacheDir)
        FileOutputStream(file).use { it.write(content) }
        val video = SelectedVideo(
            uri = Uri.fromFile(file),
            displayName = "deleted-test.mp4",
            sizeBytes = content.size.toLong(),
            mimeType = "video/mp4",
            durationMillis = null,
        )
        val manager = StreamingManager(
            context = context,
            videoRepository = VideoRepository(context, context.contentResolver),
            port = 0,
        )

        try {
            manager.start(video)
            val running = awaitState(manager) { it.status == StreamingStatus.RUNNING }
            val url = URL(running.url ?: throw AssertionError("Running state had no URL."))
            val address = InetAddress.getByName(url.host)
            assertTrue(file.delete())

            val response = request(address, url.port, "bytes=0-10")
            assertEquals(404, response.status)
            val failedState = awaitState(manager) { it.status == StreamingStatus.ERROR }
            assertTrue(failedState.error?.contains("no longer accessible") == true)
        } finally {
            manager.close()
            file.delete()
        }
    }

    private fun request(address: InetAddress, port: Int, range: String): HttpResponse =
        Socket().use { socket ->
            socket.soTimeout = 5_000
            socket.connect(InetSocketAddress(address, port), 2_000)
            socket.getOutputStream().write(
                "GET /video HTTP/1.1\r\nHost: test\r\nRange: $range\r\nConnection: close\r\n\r\n"
                    .toByteArray(StandardCharsets.US_ASCII),
            )
            val input = BufferedInputStream(socket.getInputStream())
            val status = readLine(input).split(' ')[1].toInt()
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(input)
                if (line.isEmpty()) break
                val separator = line.indexOf(':')
                headers[line.substring(0, separator).lowercase()] =
                    line.substring(separator + 1).trim()
            }
            val body = ByteArray(headers.getValue("content-length").toInt())
            var offset = 0
            while (offset < body.size) {
                val read = input.read(body, offset, body.size - offset)
                if (read < 0) throw IOException("The response ended before the requested range.")
                offset += read
            }
            HttpResponse(status, headers, body)
        }

    private fun readLine(input: BufferedInputStream): String {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val byte = input.read()
            if (byte < 0) throw IOException("Unexpected end of HTTP response.")
            if (byte == '\n'.code) break
            if (byte != '\r'.code) bytes.write(byte)
        }
        return bytes.toString(StandardCharsets.ISO_8859_1.name())
    }

    private fun canConnect(address: InetAddress, port: Int): Boolean =
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(address, port), 1_000)
            }
            true
        } catch (_: IOException) {
            false
        }

    private fun runShell(command: String) {
        val descriptor = InstrumentationRegistry.getInstrumentation()
            .uiAutomation
            .executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
            while (input.read() >= 0) Unit
        }
    }

    private fun awaitState(
        manager: StreamingManager,
        predicate: (StreamingUiState) -> Boolean,
    ): StreamingUiState {
        val deadline = android.os.SystemClock.uptimeMillis() + STATE_TIMEOUT_MILLIS
        while (android.os.SystemClock.uptimeMillis() < deadline) {
            val current = manager.state.value
            if (predicate(current)) return current
            Thread.sleep(50)
        }
        throw AssertionError("Timed out waiting for streaming state; current=${manager.state.value}")
    }

    private data class HttpResponse(
        val status: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private companion object {
        const val STATE_TIMEOUT_MILLIS = 15_000L
    }
}
