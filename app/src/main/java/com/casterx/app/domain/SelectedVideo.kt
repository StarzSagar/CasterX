package com.casterx.app.domain

import android.net.Uri

data class SelectedVideo(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long?,
    val mimeType: String,
    val durationMillis: Long?,
)
