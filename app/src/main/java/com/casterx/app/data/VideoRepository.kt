package com.casterx.app.data

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import com.casterx.app.domain.SelectedVideo
import java.io.FileNotFoundException

class VideoRepository(
    private val context: Context,
    private val contentResolver: ContentResolver,
) {
    init {
        context.cacheDir.listFiles()
            .orEmpty()
            .filter { it.name.startsWith("casterx-video-") && it.name.endsWith(".cache") }
            .forEach { file ->
                if (!file.delete()) {
                    Log.w(TAG, "Unable to delete stale video cache ${file.name}")
                }
            }
    }

    fun createStreamingSource(video: SelectedVideo): VideoByteSource =
        ContentUriVideoSource(
            contentResolver = contentResolver,
            cacheDirectory = context.cacheDir,
            video = video,
        )

    fun loadVideo(uri: Uri): SelectedVideo {
        val metadata = queryMetadata(uri)
        val displayName = metadata.displayName
            ?.takeIf(String::isNotBlank)
            ?: uri.lastPathSegment
                ?.substringAfterLast('/')
                ?.takeIf(String::isNotBlank)
            ?: "Selected video"
        val mimeType = resolveMimeType(uri, displayName)
        if (mimeType == null) {
            verifyReadable(uri)
            throw UnsupportedVideoTypeException(
                "The file type could not be identified. Please choose a video file.",
            )
        }

        if (!mimeType.startsWith("video/")) {
            throw UnsupportedVideoTypeException(
                "That file is not a video. Please choose a video file.",
            )
        }

        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        } catch (exception: SecurityException) {
            Log.w(TAG, "The document provider did not grant persistent access for $uri", exception)
        }

        verifyReadable(uri)

        return SelectedVideo(
            uri = uri,
            displayName = displayName,
            sizeBytes = metadata.sizeBytes,
            mimeType = mimeType,
            durationMillis = readDuration(uri),
        )
    }

    fun releasePersistedPermission(uri: Uri) {
        try {
            contentResolver.releasePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        } catch (exception: SecurityException) {
            Log.w(TAG, "Unable to release persisted document access for $uri", exception)
        }
    }

    private fun queryMetadata(uri: Uri): DocumentMetadata {
        val cursor = try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )
        } catch (exception: IllegalArgumentException) {
            Log.w(TAG, "The document provider does not support the requested metadata", exception)
            null
        } catch (exception: UnsupportedOperationException) {
            Log.w(TAG, "The document provider does not expose document metadata", exception)
            null
        } ?: return DocumentMetadata()

        return cursor.use {
            if (!it.moveToFirst()) {
                return@use DocumentMetadata()
            }

            val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = it.getColumnIndex(OpenableColumns.SIZE)
            val displayName = if (nameIndex >= 0 && !it.isNull(nameIndex)) {
                it.getString(nameIndex)
            } else {
                null
            }
            val sizeBytes = if (sizeIndex >= 0 && !it.isNull(sizeIndex)) {
                it.getLong(sizeIndex).takeIf { size -> size >= 0L }
            } else {
                null
            }
            DocumentMetadata(displayName, sizeBytes)
        }
    }

    private fun resolveMimeType(uri: Uri, displayName: String): String? {
        val providerType = try {
            contentResolver.getType(uri)
        } catch (exception: IllegalArgumentException) {
            Log.w(TAG, "The document provider could not report a MIME type", exception)
            null
        } catch (exception: UnsupportedOperationException) {
            Log.w(TAG, "The document provider does not report MIME types", exception)
            null
        }
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
            ?.takeIf(String::isNotBlank)

        if (providerType != null && providerType != GENERIC_MIME_TYPE) {
            return providerType
        }

        val extension = displayName
            .substringAfterLast('.', missingDelimiterValue = "")
            .lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
    }

    private fun verifyReadable(uri: Uri) {
        val stream = contentResolver.openInputStream(uri)
            ?: throw FileNotFoundException("The selected video could not be opened.")
        stream.use { }
    }

    private fun readDuration(uri: Uri): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.takeIf { duration -> duration >= 0L }
        } catch (exception: RuntimeException) {
            Log.w(TAG, "Unable to read duration for $uri", exception)
            null
        } finally {
            try {
                retriever.release()
            } catch (exception: RuntimeException) {
                Log.w(TAG, "Unable to release media metadata retriever for $uri", exception)
            }
        }
    }

    private data class DocumentMetadata(
        val displayName: String? = null,
        val sizeBytes: Long? = null,
    )

    private companion object {
        const val TAG = "VideoRepository"
        const val GENERIC_MIME_TYPE = "application/octet-stream"
    }
}

class UnsupportedVideoTypeException(message: String) : Exception(message)
