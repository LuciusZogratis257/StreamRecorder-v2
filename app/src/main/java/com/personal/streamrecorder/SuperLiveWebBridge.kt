package com.personal.streamrecorder

import android.content.Context
import android.media.MediaScannerConnection
import android.util.Base64
import android.webkit.JavascriptInterface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SuperLiveWebBridge(
    private val ctx: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onVideoReady(uid: Long)
        fun onStatus(message: String) {}
        fun onRecordingStarted()
        fun onRecordingSaved(path: String)
        fun onError(message: String)
    }

    @JavascriptInterface
    fun onVideoReady(uid: Long) = listener.onVideoReady(uid)

    @JavascriptInterface
    fun onStatus(message: String) = listener.onStatus(message)

    @JavascriptInterface
    fun onRecordingStarted() = listener.onRecordingStarted()

    @JavascriptInterface
    fun onError(message: String) = listener.onError(message)

    @JavascriptInterface
    fun saveWebm(base64: String, name: String): String {
        return try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            val dir = ctx.getExternalFilesDir("superlive")
                ?: File(ctx.filesDir, "superlive")
            if (!dir.exists()) dir.mkdirs()

            val safeName = if (name.endsWith(".webm")) name else "$name.webm"
            val out = File(dir, safeName)
            out.writeBytes(bytes)

            MediaScannerConnection.scanFile(
                ctx,
                arrayOf(out.absolutePath),
                arrayOf("video/webm"),
                null
            )
            listener.onRecordingSaved(out.absolutePath)
            out.absolutePath
        } catch (e: Exception) {
            listener.onError("Error guardando webm: ${e.message}")
            ""
        }
    }
}
