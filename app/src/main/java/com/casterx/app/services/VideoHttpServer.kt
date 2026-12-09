package com.casterx.app.services

import android.util.Log
import com.casterx.app.data.VideoByteSource
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class VideoHttpServer(
    private val source: VideoByteSource,
    mimeType: String,
    val bindAddress: InetAddress,
    private val port: Int,
    private val onVideoUnavailable: () -> Unit = {},
) {
    private val stopped = AtomicBoolean(false)
    private val clients = ConcurrentHashMap<Socket, Boolean>()
    private val workers = ThreadPoolExecutor(
        MAX_WORKERS,
        MAX_WORKERS,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(MAX_QUEUED_CLIENTS),
        DaemonThreadFactory,
    )
    private val contentType = mimeType.takeIf(MIME_TYPE_PATTERN::matches)
        ?: DEFAULT_MIME_TYPE

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    val localPort: Int
        get() = serverSocket?.localPort
            ?: throw IllegalStateException("The HTTP server has not started.")

    fun start() {
        check(!stopped.get()) { "The HTTP server has already stopped." }
        check(serverSocket == null) { "The HTTP server is already running." }
        val socket = ServerSocket()
        try {
            source.contentLength()
            socket.reuseAddress = true
            socket.bind(java.net.InetSocketAddress(bindAddress, port), MAX_QUEUED_CLIENTS)
            serverSocket = socket
            acceptThread = Thread(::acceptClients, "CasterX-HTTP-Accept").apply {
                isDaemon = true
                start()
            }
        } catch (exception: IOException) {
            socket.close()
            stop()
            throw exception
        }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return

        try {
            serverSocket?.close()
        } catch (exception: IOException) {
            Log.w(TAG, "Unable to close the streaming server socket", exception)
        }
        clients.keys.toList().forEach { client ->
            try {
                client.close()
            } catch (exception: IOException) {
                Log.w(TAG, "Unable to close an active streaming connection", exception)
            }
        }
        workers.shutdownNow()
        try {
            workers.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try {
            source.close()
        } catch (exception: IOException) {
            Log.w(TAG, "Unable to close the video source", exception)
        }
        serverSocket = null
    }

    private fun acceptClients() {
        val listener = serverSocket ?: return
        while (!stopped.get()) {
            try {
                val client = listener.accept()
                client.soTimeout = SOCKET_READ_TIMEOUT_MILLIS
                clients[client] = true
                try {
                    workers.execute { handleClient(client) }
                } catch (_: RejectedExecutionException) {
                    clients.remove(client)
                    client.close()
                }
            } catch (exception: SocketException) {
                if (!stopped.get()) {
                    Log.w(TAG, "The streaming server stopped accepting connections", exception)
                }
                return
            } catch (exception: IOException) {
                if (!stopped.get()) {
                    Log.w(TAG, "Unable to accept a streaming connection", exception)
                }
            }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.use { socket ->
                val input = BufferedInputStream(socket.getInputStream())
                val output = BufferedOutputStream(socket.getOutputStream())
                val request = try {
                    readRequest(input)
                } catch (exception: BadRequestException) {
                    sendError(output, BAD_REQUEST, "Bad Request")
                    return
                } ?: return

                if (request.method != "GET" && request.method != "HEAD") {
                    sendError(
                        output,
                        METHOD_NOT_ALLOWED,
                        "Method Not Allowed",
                        extraHeaders = mapOf("Allow" to "GET, HEAD"),
                    )
                    return
                }
                if (request.target.substringBefore('?') != VIDEO_PATH) {
                    sendError(output, NOT_FOUND, "Not Found", headOnly = request.method == "HEAD")
                    return
                }

                val length = try {
                    source.contentLength()
                } catch (exception: IOException) {
                    Log.w(TAG, "The selected video is no longer accessible", exception)
                    sendError(
                        output,
                        NOT_FOUND,
                        "Video Not Found",
                        headOnly = request.method == "HEAD",
                    )
                    onVideoUnavailable()
                    return
                } catch (exception: SecurityException) {
                    Log.w(TAG, "Access to the selected video was revoked", exception)
                    sendError(
                        output,
                        NOT_FOUND,
                        "Video Not Found",
                        headOnly = request.method == "HEAD",
                    )
                    onVideoUnavailable()
                    return
                } catch (exception: IllegalArgumentException) {
                    Log.w(TAG, "The selected video URI could not be opened", exception)
                    sendError(
                        output,
                        NOT_FOUND,
                        "Video Not Found",
                        headOnly = request.method == "HEAD",
                    )
                    onVideoUnavailable()
                    return
                } catch (exception: UnsupportedOperationException) {
                    Log.w(TAG, "The provider cannot stream the selected video", exception)
                    sendError(
                        output,
                        NOT_FOUND,
                        "Video Not Found",
                        headOnly = request.method == "HEAD",
                    )
                    onVideoUnavailable()
                    return
                } catch (exception: IllegalStateException) {
                    sendError(
                        output,
                        NOT_FOUND,
                        "Video Not Found",
                        headOnly = request.method == "HEAD",
                    )
                    onVideoUnavailable()
                    return
                }

                val rangeHeader = request.headers["range"]
                val range = if (rangeHeader == null) {
                    null
                } else {
                    parseRange(rangeHeader, length)
                }
                if (rangeHeader != null && range == null) {
                    sendHeaders(
                        output = output,
                        status = RANGE_NOT_SATISFIABLE,
                        statusText = "Range Not Satisfiable",
                        contentLength = 0L,
                        extraHeaders = mapOf(
                            "Accept-Ranges" to "bytes",
                            "Content-Range" to "bytes */$length",
                        ),
                    )
                    return
                }

                val start = range?.start ?: 0L
                val responseLength = range?.length ?: length
                val body = if (request.method == "GET") {
                    try {
                        source.openRange(start)
                    } catch (exception: IOException) {
                        Log.w(TAG, "Unable to open the requested video range", exception)
                        sendError(
                            output,
                            NOT_FOUND,
                            "Video Not Found",
                            headOnly = request.method == "HEAD",
                        )
                        onVideoUnavailable()
                        return
                    } catch (exception: SecurityException) {
                        Log.w(TAG, "Access to the requested video range was revoked", exception)
                        sendError(
                            output,
                            NOT_FOUND,
                            "Video Not Found",
                            headOnly = request.method == "HEAD",
                        )
                        onVideoUnavailable()
                        return
                    } catch (exception: IllegalArgumentException) {
                        Log.w(TAG, "The requested video range is no longer available", exception)
                        sendError(output, NOT_FOUND, "Video Not Found")
                        onVideoUnavailable()
                        return
                    } catch (exception: IllegalStateException) {
                        sendError(output, NOT_FOUND, "Video Not Found")
                        onVideoUnavailable()
                        return
                    } catch (exception: UnsupportedOperationException) {
                        sendError(output, NOT_FOUND, "Video Not Found")
                        onVideoUnavailable()
                        return
                    }
                } else {
                    null
                }

                try {
                    val extraHeaders = buildMap {
                        put("Accept-Ranges", "bytes")
                        if (range != null) {
                            put(
                                "Content-Range",
                                "bytes ${range.start}-${range.endInclusive}/$length",
                            )
                        }
                    }
                    sendHeaders(
                        output = output,
                        status = if (range == null) OK else PARTIAL_CONTENT,
                        statusText = if (range == null) "OK" else "Partial Content",
                        contentLength = responseLength,
                        extraHeaders = extraHeaders,
                    )
                    if (body != null) {
                        body.use { copyExactly(it, output, responseLength) }
                        output.flush()
                    }
                } catch (exception: IOException) {
                    if (!stopped.get()) {
                        Log.w(TAG, "Streaming connection ended before the response completed", exception)
                    }
                }
            }
        } catch (exception: SocketTimeoutException) {
            Log.w(TAG, "Timed out while reading a streaming request", exception)
        } catch (exception: IOException) {
            if (!stopped.get()) {
                Log.w(TAG, "Unable to handle a streaming request", exception)
            }
        } finally {
            clients.remove(client)
        }
    }

    private fun readRequest(input: InputStream): HttpRequest? {
        val requestLine = readLine(input, MAX_REQUEST_LINE_BYTES) ?: return null
        val requestParts = requestLine.split(' ', limit = 3)
        if (requestParts.size != 3 ||
            requestParts[0].isBlank() ||
            requestParts[1].isBlank() ||
            requestParts[2] !in SUPPORTED_HTTP_VERSIONS
        ) {
            throw BadRequestException()
        }

        val headers = HashMap<String, String>()
        var totalBytes = requestLine.length
        while (true) {
            val line = readLine(input, MAX_HEADER_LINE_BYTES) ?: throw BadRequestException()
            totalBytes += line.length
            if (totalBytes > MAX_HEADER_BYTES) throw BadRequestException()
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            if (separator <= 0) throw BadRequestException()
            val name = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim()
            val previousValue = headers[name]
            headers[name] = if (previousValue == null) {
                value
            } else {
                "$previousValue,$value"
            }
        }
        return HttpRequest(requestParts[0].uppercase(), requestParts[1], headers)
    }

    private fun readLine(input: InputStream, maxBytes: Int): String? {
        val line = ByteArrayOutputStream()
        while (line.size() <= maxBytes) {
            val byte = input.read()
            if (byte < 0) {
                if (line.size() == 0) return null
                throw BadRequestException()
            }
            if (byte == '\n'.code) {
                val bytes = line.toByteArray()
                val length = if (bytes.lastOrNull() == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, length, StandardCharsets.ISO_8859_1)
            }
            line.write(byte)
        }
        throw BadRequestException()
    }

    private fun parseRange(header: String, resourceLength: Long): ByteRange? {
        if (resourceLength <= 0L || !header.startsWith("bytes=", ignoreCase = true)) return null
        val value = header.substringAfter('=')
        if (value.contains(',')) return null
        val dash = value.indexOf('-')
        if (dash < 0 || dash != value.lastIndexOf('-')) return null

        val first = value.substring(0, dash).trim()
        val last = value.substring(dash + 1).trim()
        if (first.isEmpty()) {
            val suffixLength = last.toLongOrNull()?.takeIf { it > 0L } ?: return null
            val start = (resourceLength - suffixLength).coerceAtLeast(0L)
            return ByteRange(start, resourceLength - 1L)
        }

        val start = first.toLongOrNull()?.takeIf { it >= 0L } ?: return null
        if (start >= resourceLength) return null
        val requestedEnd = if (last.isEmpty()) {
            resourceLength - 1L
        } else {
            last.toLongOrNull()?.takeIf { it >= start } ?: return null
        }
        return ByteRange(start, minOf(requestedEnd, resourceLength - 1L))
    }

    private fun sendError(
        output: BufferedOutputStream,
        status: Int,
        statusText: String,
        extraHeaders: Map<String, String> = emptyMap(),
        headOnly: Boolean = false,
    ) {
        val body = "$statusText\n".toByteArray(StandardCharsets.UTF_8)
        sendHeaders(
            output = output,
            status = status,
            statusText = statusText,
            contentLength = body.size.toLong(),
            contentType = ERROR_MIME_TYPE,
            extraHeaders = extraHeaders,
        )
        if (!headOnly) output.write(body)
        output.flush()
    }

    private fun sendHeaders(
        output: BufferedOutputStream,
        status: Int,
        statusText: String,
        contentLength: Long,
        contentType: String = this.contentType,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val headers = buildString {
            append("HTTP/1.1 ")
            append(status)
            append(' ')
            append(statusText)
            append("\r\n")
            append("Content-Type: ")
            append(contentType)
            append("\r\n")
            append("Content-Length: ")
            append(contentLength)
            append("\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            extraHeaders.forEach { (name, value) ->
                append(name)
                append(": ")
                append(value)
                append("\r\n")
            }
            append("\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.ISO_8859_1))
        output.flush()
    }

    private fun copyExactly(input: InputStream, output: BufferedOutputStream, byteCount: Long) {
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        var remaining = byteCount
        while (remaining > 0L) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) throw EOFException("The selected video ended before the requested range.")
            if (read == 0) {
                val singleByte = input.read()
                if (singleByte < 0) {
                    throw EOFException("The selected video ended before the requested range.")
                }
                output.write(singleByte)
                remaining--
                continue
            }
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    private data class HttpRequest(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
    )

    private data class ByteRange(
        val start: Long,
        val endInclusive: Long,
    ) {
        val length: Long
            get() = endInclusive - start + 1L
    }

    private class BadRequestException : Exception()

    private object DaemonThreadFactory : ThreadFactory {
        override fun newThread(runnable: Runnable): Thread =
            Thread(runnable, "CasterX-HTTP-Worker").apply { isDaemon = true }
    }

    private companion object {
        const val TAG = "VideoHttpServer"
        const val VIDEO_PATH = "/video"
        const val DEFAULT_MIME_TYPE = "application/octet-stream"
        const val ERROR_MIME_TYPE = "text/plain; charset=utf-8"
        const val OK = 200
        const val PARTIAL_CONTENT = 206
        const val BAD_REQUEST = 400
        const val NOT_FOUND = 404
        const val METHOD_NOT_ALLOWED = 405
        const val RANGE_NOT_SATISFIABLE = 416
        const val MAX_WORKERS = 4
        const val MAX_QUEUED_CLIENTS = 16
        const val SOCKET_READ_TIMEOUT_MILLIS = 15_000
        const val STOP_WAIT_SECONDS = 1L
        const val MAX_REQUEST_LINE_BYTES = 8 * 1024
        const val MAX_HEADER_LINE_BYTES = 8 * 1024
        const val MAX_HEADER_BYTES = 32 * 1024
        const val COPY_BUFFER_SIZE = 64 * 1024
        val SUPPORTED_HTTP_VERSIONS = setOf("HTTP/1.0", "HTTP/1.1")
        val MIME_TYPE_PATTERN = Regex("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+")
    }
}
