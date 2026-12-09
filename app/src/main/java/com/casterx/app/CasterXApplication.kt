package com.casterx.app

import android.app.Application
import com.casterx.app.data.VideoRepository
import com.casterx.app.services.CastManager

class CasterXApplication : Application() {
    val castManager: CastManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CastManager(this)
    }

    val videoRepository: VideoRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        VideoRepository(this, contentResolver)
    }
}
