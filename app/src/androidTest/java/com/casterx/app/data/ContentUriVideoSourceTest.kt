package com.casterx.app.data

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.casterx.app.domain.SelectedVideo
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ContentUriVideoSourceTest {
    @Test
    fun seekableFileUriServesDirectRanges() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val content = ByteArray(2_048) { (it % 233).toByte() }
        val file = File.createTempFile("casterx-seekable-", ".mp4", context.cacheDir)
        FileOutputStream(file).use { it.write(content) }
        val cacheFilesBefore = cacheFiles(context.cacheDir)
        val video = SelectedVideo(
            uri = Uri.fromFile(file),
            displayName = file.name,
            sizeBytes = content.size.toLong(),
            mimeType = "video/mp4",
            durationMillis = null,
        )
        val source = ContentUriVideoSource(context.contentResolver, context.cacheDir, video)

        try {
            assertEquals(content.size.toLong(), source.contentLength())
            source.openRange(512).use { input ->
                val range = ByteArray(256)
                readFully(input, range)
                assertArrayEquals(content.copyOfRange(512, 768), range)
            }
        } finally {
            source.close()
            file.delete()
        }

        assertEquals(cacheFilesBefore, cacheFiles(context.cacheDir))
    }

    @Test
    fun nonSeekableProviderUsesDiskCacheForRanges() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val uri = Uri.parse("content://com.casterx.app.pipevideos/lecture.mp4")
        val video = SelectedVideo(
            uri = uri,
            displayName = "lecture.mp4",
            sizeBytes = PipeVideoProvider.TEST_CONTENT.size.toLong(),
            mimeType = "video/mp4",
            durationMillis = null,
        )
        val cacheFilesBefore = cacheFiles(context.cacheDir)
        val source = ContentUriVideoSource(context.contentResolver, context.cacheDir, video)

        try {
            assertEquals(PipeVideoProvider.TEST_CONTENT.size.toLong(), source.contentLength())
            source.openRange(1_024).use { input ->
                val range = ByteArray(512)
                var offset = 0
                while (offset < range.size) {
                    val read = input.read(range, offset, range.size - offset)
                    assertTrue(read > 0)
                    offset += read
                }
                assertArrayEquals(
                    PipeVideoProvider.TEST_CONTENT.copyOfRange(1_024, 1_536),
                    range,
                )
            }
            assertTrue(cacheFiles(context.cacheDir).size > cacheFilesBefore.size)
        } finally {
            source.close()
        }

        assertEquals(cacheFilesBefore, cacheFiles(context.cacheDir))
    }

    private fun cacheFiles(directory: File): Set<String> =
        directory.listFiles()
            .orEmpty()
            .filter { it.name.startsWith("casterx-video-") && it.name.endsWith(".cache") }
            .map { it.name }
            .toSet()

    private fun readFully(input: java.io.InputStream, destination: ByteArray) {
        var offset = 0
        while (offset < destination.size) {
            val read = input.read(destination, offset, destination.size - offset)
            if (read < 0) throw IOException("The source range ended early.")
            offset += read
        }
    }
}
