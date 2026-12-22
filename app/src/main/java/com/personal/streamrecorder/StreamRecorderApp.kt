package com.personal.streamrecorder

import android.app.Application
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform

class StreamRecorderApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        try {
            if (!Python.isStarted()) {
                Python.start(AndroidPlatform(this))
            }
        } catch (e: Throwable) {
            e.printStackTrace()
        }
    }

    companion object {
        lateinit var instance: StreamRecorderApp
            private set
    }
}
