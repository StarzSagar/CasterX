package com.casterx.app.data

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.FileNotFoundException
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VideoRepositoryTest {
    @Test
    fun missingDocumentIsReportedAsInaccessible() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = VideoRepository(context, context.contentResolver)
        val missingUri = Uri.parse("content://com.casterx.missing/video.mp4")

        assertThrows(FileNotFoundException::class.java) {
            repository.loadVideo(missingUri)
        }
    }
}
