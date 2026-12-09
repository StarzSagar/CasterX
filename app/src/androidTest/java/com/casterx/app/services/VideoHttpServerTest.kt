package com.casterx.app.services

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.casterx.app.data.VideoByteSource
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VideoHttpServerTest {
    @Test
    fun servesGetHeadRangesAndStops() {
        val content = ByteArray(4_096) { (it % 251).toByte() }
        val source = ByteArrayVideoSource(content)
        val server = VideoHttpServer(
            source = source,
            mimeType = "video/mp4",
            bindAddress = InetAddress.getLoopbackAddress(),
            port = 0,
        )
        server.start()
        val serverAddress = server.bindAddress
        val serverPort = server.localPort

        try {
            val get = request(server, "GET")
            assertEquals(200, get.status)
            assertEquals("video/mp4", get.headers["content-type"])
            assertEquals(content.size.toString(), get.headers["content-length"])
            assertArrayEquals(content, get.body)

            val head = request(server, "HEAD")
            assertEquals(200, head.status)
            assertEquals(content.size.toString(), head.headers["content-length"])
            assertTrue(head.body.isEmpty())

            val first = request(server, "GET", "bytes=0-1023")
            assertEquals(206, first.status)
            assertEquals("bytes", first.headers["accept-ranges"])
            assertEquals("bytes 0-1023/4096", first.headers["content-range"])
            assertArrayEquals(content.copyOfRange(0, 1_024), first.body)

            val middle = request(server, "GET", "bytes=1024-")
            assertEquals(206, middle.status)
            assertArrayEquals(content.copyOfRange(1_024, content.size), middle.body)

            val suffix = request(server, "GET", "bytes=-1024")
            assertEquals(206, suffix.status)
            assertArrayEquals(content.copyOfRange(3_072, 4_096), suffix.body)

            val invalid = request(server, "GET", "bytes=4096-")
            assertEquals(416, invalid.status)
            assertEquals("bytes */4096", invalid.headers["content-range"])

            val hiddenPath = request(server, "GET", path = "/other")
            assertEquals(404, hiddenPath.status)

            source.revoke()
            assertEquals(404, request(server, "GET").status)
            val inaccessibleHead = request(server, "HEAD")
            assertEquals(404, inaccessibleHead.status)
            assertTrue(inaccessibleHead.body.isEmpty())
        } finally {
            server.stop()
        }

        assertTrue(source.isClosed())
        assertThrows(IOException::class.java) {
            Socket().use { it.connect(InetSocketAddress(serverAddress, serverPort), 1_000) }
        }
    }

    @Test
    fun streamsLargeFileInChunks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("casterx-http-large-", ".bin", context.cacheDir)
        val byteCount = 32L * 1024L * 1024L
        val source = FileVideoSource(file, byteCount)
        val server = VideoHttpServer(
            source = source,
            mimeType = "video/webm",
            bindAddress = InetAddress.getLoopbackAddress(),
            port = 0,
        )
        server.start()

        try {
            Socket().use { socket ->
                socket.soTimeout = 30_000
                socket.connect(InetSocketAddress(server.bindAddress, server.localPort))
                socket.getOutputStream().write(
                    "GET /video HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                        .toByteArray(StandardCharsets.US_ASCII),
                )
                val input = BufferedInputStream(socket.getInputStream())
                val response = readResponseHead(input)
                assertEquals(200, response.status)
                assertEquals("video/webm", response.headers["content-type"])
                assertEquals(byteCount.toString(), response.headers["content-length"])

                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (total < byteCount) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), byteCount - total).toInt())
                    assertTrue("Unexpected end of streamed video", read > 0)
                    for (index in 0 until read) {
                        if (((total + index) % 251).toByte() != buffer[index]) {
                            throw AssertionError("Streamed content differed at byte ${total + index}.")
                        }
                    }
                    total += read
                }
                assertEquals(byteCount, total)
            }
        } finally {
            server.stop()
        }

        assertFalse(file.exists())
    }

    private fun request(
        server: VideoHttpServer,
        method: String,
        range: String? = null,
        path: String = "/video",
    ): HttpResponse {
        Socket().use { socket ->
            socket.soTimeout = 5_000
            socket.connect(InetSocketAddress(server.bindAddress, server.localPort))
            val request = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: localhost\r\n")
                if (range != null) append("Range: $range\r\n")
                append("Connection: close\r\n\r\n")
            }
            socket.getOutputStream().write(request.toByteArray(StandardCharsets.US_ASCII))

            val input = BufferedInputStream(socket.getInputStream())
            val head = readResponseHead(input)
            val length = head.headers["content-length"]?.toInt() ?: 0
            val body = if (method == "HEAD" || length == 0) {
                ByteArray(0)
            } else {
                ByteArray(length).also { readFully(input, it) }
            }
            return HttpResponse(head.status, head.headers, body)
        }
    }

    private fun readResponseHead(input: InputStream): ResponseHead {
        val statusLine = readLine(input)
        val status = statusLine.split(' ')[1].toInt()
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input)
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            headers[line.substring(0, separator).lowercase()] =
                line.substring(separator + 1).trim()
        }
        return ResponseHead(status, headers)
    }

    private fun readLine(input: InputStream): String {
        val output = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value == '\n'.code) break
            if (value < 0) throw IOException("Unexpected end of HTTP response.")
            if (value != '\r'.code) output.write(value)
        }
        return output.toString(StandardCharsets.ISO_8859_1.name())
    }

    private fun readFully(input: InputStream, destination: ByteArray) {
        var offset = 0
        while (offset < destination.size) {
            val read = input.read(destination, offset, destination.size - offset)
            if (read < 0) throw IOException("Response body ended early.")
            offset += read
        }
    }

    private data class ResponseHead(
        val status: Int,
        val headers: Map<String, String>,
    )

    private data class HttpResponse(
        val status: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private class ByteArrayVideoSource(
        private val content: ByteArray,
    ) : VideoByteSource {
        private var closed = false
        private var accessible = true

        override fun contentLength(): Long {
            if (!accessible) throw IOException("The source is no longer available.")
            return content.size.toLong()
        }

        override fun openRange(start: Long): InputStream {
            if (!accessible) throw IOException("The source is no longer available.")
            return ByteArrayInputStream(content, start.toInt(), content.size - start.toInt())
        }

        override fun close() {
            closed = true
        }

        fun isClosed(): Boolean = closed

        fun revoke() {
            accessible = false
        }
    }

    private class FileVideoSource(
        private val file: File,
        private val length: Long,
    ) : VideoByteSource {
        init {
            FileOutputStream(file).use { output ->
                val buffer = ByteArray(64 * 1024)
                var written = 0L
                while (written < length) {
                    val count = minOf(buffer.size.toLong(), length - written).toInt()
                    for (index in 0 until count) {
                        buffer[index] = ((written + index) % 251).toByte()
                    }
                    output.write(buffer, 0, count)
                    written += count
                }
            }
        }

        override fun contentLength(): Long = file.length()

        override fun openRange(start: Long): InputStream {
            val input = FileInputStream(file)
            input.channel.position(start)
            return input
        }

        override fun close() {
            file.delete()
        }
    }
}
