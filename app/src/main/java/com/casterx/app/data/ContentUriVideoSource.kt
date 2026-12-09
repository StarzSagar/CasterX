package com.casterx.app.data

import android.content.ContentResolver
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.casterx.app.domain.SelectedVideo
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID

class ContentUriVideoSource(
    private val contentResolver: ContentResolver,
    private val cacheDirectory: File,
    private val video: SelectedVideo,
) : VideoByteSource {
    private var knownLength = video.sizeBytes
    private var supportsSeeking: Boolean? = null
    private var cachedFile: File? = null
    private var closed = false

    @Synchronized
    override fun contentLength(): Long {
        checkOpen()
        cachedFile?.let { return it.length() }
        if (supportsSeeking == true) {
            val descriptor = try {
                openAssetDescriptor()
            } catch (_: IOException) {
                supportsSeeking = false
                return ensureCached().length()
            }
            try {
                Os.lseek(
                    descriptor.fileDescriptor,
                    descriptor.startOffset,
                    OsConstants.SEEK_SET,
                )
                return knownLength
                    ?: throw IOException("The video length could not be determined.")
            } catch (_: ErrnoException) {
                supportsSeeking = false
            } finally {
                descriptor.close()
            }
        }
        if (supportsSeeking == false) return ensureCached().length()

        val descriptor = try {
            openAssetDescriptor()
        } catch (_: IOException) {
            supportsSeeking = false
            return ensureCached().length()
        }
        try {
            val length = descriptorLength(descriptor)
            if (length != null) {
                if (supportsSeeking == null) supportsSeeking = true
                knownLength = length
                return length
            }
        } catch (_: ErrnoException) {
            supportsSeeking = false
        } finally {
            descriptor.close()
        }

        return ensureCached().length()
    }

    @Synchronized
    override fun openRange(start: Long): InputStream {
        checkOpen()
        val length = contentLength()
        require(start in 0..length) { "Range offset is outside the video." }
        cachedFile?.let { return openCachedRange(it, start) }

        if (supportsSeeking != false) {
            val descriptor = try {
                openAssetDescriptor()
            } catch (_: IOException) {
                supportsSeeking = false
                return openCachedRange(ensureCached(), start)
            }
            try {
                Os.lseek(
                    descriptor.fileDescriptor,
                    descriptor.startOffset + start,
                    OsConstants.SEEK_SET,
                )
                supportsSeeking = true
                return DescriptorInputStream(descriptor)
            } catch (_: ErrnoException) {
                descriptor.close()
                supportsSeeking = false
            } catch (exception: IOException) {
                descriptor.close()
                throw exception
            }
        }

        return openCachedRange(ensureCached(), start)
    }

    @Synchronized
    override fun close() {
        closed = true
        val file = cachedFile
        cachedFile = null
        if (file != null && file.exists() && !file.delete()) {
            Log.w(TAG, "Unable to delete temporary video cache ${file.name}")
        }
    }

    private fun descriptorLength(descriptor: android.content.res.AssetFileDescriptor): Long? {
        Os.lseek(
            descriptor.fileDescriptor,
            descriptor.startOffset,
            OsConstants.SEEK_SET,
        )
        val declaredLength = descriptor.length
        if (declaredLength >= 0L) return declaredLength

        val descriptorSize = Os.fstat(descriptor.fileDescriptor).st_size
        if (descriptorSize > descriptor.startOffset) {
            return descriptorSize - descriptor.startOffset
        }
        return knownLength
    }

    private fun openAssetDescriptor(): android.content.res.AssetFileDescriptor =
        try {
            contentResolver.openAssetFileDescriptor(video.uri, "r")
                ?: throw FileNotFoundException("The selected video is no longer available.")
        } catch (exception: UnsupportedOperationException) {
            throw FileNotFoundException("The provider does not expose a seekable descriptor.").apply {
                initCause(exception)
            }
        }

    private fun ensureCached(): File {
        cachedFile?.let { return it }
        checkOpen()
        if (!cacheDirectory.exists() && !cacheDirectory.mkdirs()) {
            throw IOException("Unable to create the temporary video cache.")
        }

        val temporaryFile = File(cacheDirectory, "casterx-video-${UUID.randomUUID()}.cache")
        try {
            val input = contentResolver.openInputStream(video.uri)
                ?: throw FileNotFoundException("The selected video is no longer available.")
            input.use { source ->
                FileOutputStream(temporaryFile).use { destination ->
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        if (read == 0) {
                            val singleByte = source.read()
                            if (singleByte < 0) break
                            destination.write(singleByte)
                            continue
                        }
                        destination.write(buffer, 0, read)
                    }
                }
            }
            cachedFile = temporaryFile
            knownLength = temporaryFile.length()
            return temporaryFile
        } catch (exception: IOException) {
            temporaryFile.delete()
            throw exception
        } catch (exception: IllegalArgumentException) {
            temporaryFile.delete()
            throw exception
        } catch (exception: IllegalStateException) {
            temporaryFile.delete()
            throw exception
        } catch (exception: UnsupportedOperationException) {
            temporaryFile.delete()
            throw exception
        } catch (exception: SecurityException) {
            temporaryFile.delete()
            throw exception
        }
    }

    private fun openCachedRange(file: File, start: Long): InputStream {
        val input = FileInputStream(file)
        try {
            input.channel.position(start)
            return input
        } catch (exception: IOException) {
            input.close()
            throw exception
        }
    }

    private fun checkOpen() {
        check(!closed) { "The video source is closed." }
    }

    private class DescriptorInputStream(
        descriptor: android.content.res.AssetFileDescriptor,
    ) : FilterInputStream(
        ParcelFileDescriptor.AutoCloseInputStream(descriptor.parcelFileDescriptor),
    )

    private companion object {
        const val TAG = "ContentUriVideoSource"
        const val COPY_BUFFER_SIZE = 64 * 1024
    }
}
