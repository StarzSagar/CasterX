package com.casterx.app.data

import java.io.Closeable
import java.io.InputStream

interface VideoByteSource : Closeable {
    fun contentLength(): Long

    fun openRange(start: Long): InputStream
}
