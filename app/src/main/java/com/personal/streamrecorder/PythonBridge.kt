package com.personal.streamrecorder

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

interface PythonProgressListener {
    fun onProgress(bytes: Long, speedBytesPerSec: Long, elapsedSec: Long, retries: Int)
    fun onLog(message: String)
}

object PythonBridge {
    private fun ensureStarted(context: Context): Python {
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(context.applicationContext))
        }
        return Python.getInstance()
    }

    suspend fun getVersions(context: Context): Pair<String, String> = withContext(Dispatchers.IO) {
        return@withContext try {
            val py = ensureStarted(context)
            val raw = py.getModule("extractor_bridge").callAttr("get_versions").toString()
            val obj = JSONObject(raw)
            val yt = obj.optString("yt_dlp", "")
            val sl = obj.optString("streamlink", "")
            yt to sl
        } catch (_: Throwable) {
            "" to ""
        }
    }

    suspend fun extractWithYtDlp(
        context: Context,
        url: String,
        headers: Map<String, String>
    ): List<StreamQuality> = withContext(Dispatchers.IO) {
        return@withContext try {
            val py = ensureStarted(context)
            val cookieFile = StorageHelper.writeNetscapeCookies(context, url)
            val ffPath = if (BinaryTools.isFfmpegAvailable(context)) BinaryTools.ffmpegFile(context).absolutePath else ""
            val headersJson = JSONObject(headers).toString()
            val raw = py.getModule("extractor_bridge")
                .callAttr("extract_with_ytdlp", url, headersJson, cookieFile, ffPath)
                .toString()
            parseStreamsJson(raw, url, StreamSource.YT_DLP)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    suspend fun extractWithStreamlink(
        context: Context,
        url: String,
        headers: Map<String, String>
    ): List<StreamQuality> = withContext(Dispatchers.IO) {
        return@withContext try {
            val py = ensureStarted(context)
            val cookiesMap = StorageHelper.getCookiesMap(url)
            val ffPath = if (BinaryTools.isFfmpegAvailable(context)) BinaryTools.ffmpegFile(context).absolutePath else ""
            val raw = py.getModule("extractor_bridge")
                .callAttr(
                    "extract_with_streamlink",
                    url,
                    JSONObject(headers).toString(),
                    JSONObject(cookiesMap).toString(),
                    ffPath
                ).toString()
            parseStreamsJson(raw, url, StreamSource.STREAMLINK)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun recordWithStreamlink(
        context: Context,
        stream: StreamQuality,
        outputPath: String,
        listener: PythonProgressListener
    ): Pair<Boolean, String> {
        return try {
            val py = ensureStarted(context)
            val cookiesMap = StorageHelper.getCookiesMap(stream.pageUrl.ifBlank { stream.url })
            val ffPath = if (BinaryTools.isFfmpegAvailable(context)) BinaryTools.ffmpegFile(context).absolutePath else ""
            val raw = py.getModule("extractor_bridge")
                .callAttr(
                    "record_with_streamlink",
                    stream.pageUrl.ifBlank { stream.url },
                    stream.formatId.ifBlank { "best" },
                    outputPath,
                    JSONObject(stream.headers).toString(),
                    JSONObject(cookiesMap).toString(),
                    ffPath,
                    listener
                ).toString()
            val o = JSONObject(raw)
            o.optBoolean("ok", false) to (o.optString("path").ifBlank { o.optString("error") })
        } catch (t: Throwable) {
            false to (t.message ?: "Error en Streamlink")
        }
    }

    fun recordWithYtDlp(
        context: Context,
        stream: StreamQuality,
        outputPath: String,
        listener: PythonProgressListener
    ): Pair<Boolean, String> {
        return try {
            val py = ensureStarted(context)
            val targetUrl = if (stream.source == StreamSource.YT_DLP) stream.pageUrl.ifBlank { stream.url } else stream.url
            val cookieFile = StorageHelper.writeNetscapeCookies(context, stream.pageUrl.ifBlank { stream.url })
            val ffPath = if (BinaryTools.isFfmpegAvailable(context)) BinaryTools.ffmpegFile(context).absolutePath else ""
            val raw = py.getModule("extractor_bridge")
                .callAttr(
                    "record_with_ytdlp",
                    targetUrl,
                    stream.formatId.ifBlank { "best" },
                    outputPath,
                    JSONObject(stream.headers).toString(),
                    cookieFile,
                    ffPath,
                    listener
                ).toString()
            val o = JSONObject(raw)
            o.optBoolean("ok", false) to (o.optString("path").ifBlank { o.optString("error") })
        } catch (t: Throwable) {
            false to (t.message ?: "Error en yt-dlp")
        }
    }

    fun requestStop(context: Context) {
        try {
            ensureStarted(context).getModule("extractor_bridge").callAttr("request_stop")
        } catch (_: Throwable) {
        }
    }

    fun setPaused(context: Context, paused: Boolean) {
        try {
            ensureStarted(context).getModule("extractor_bridge").callAttr("set_paused", paused)
        } catch (_: Throwable) {
        }
    }

    private fun parseStreamsJson(raw: String, pageUrl: String, defaultSource: StreamSource): List<StreamQuality> {
        val obj = JSONObject(raw)
        if (!obj.optBoolean("ok", false)) return emptyList()
        val title = obj.optString("title", "")
        val channel = obj.optString("channel", "")
        val arr = obj.optJSONArray("streams") ?: return emptyList()
        val out = mutableListOf<StreamQuality>()
        for (i in 0 until arr.length()) {
            val s = arr.getJSONObject(i)
            val url = s.optString("url")
            if (url.isBlank()) continue
            val fmt = when (s.optString("format").uppercase()) {
                "DASH" -> StreamFormat.DASH
                "FLV" -> StreamFormat.FLV
                "HTTP" -> StreamFormat.HTTP
                else -> StreamFormat.HLS
            }
            val hdrMap = mutableMapOf<String, String>()
            val hdrObj = s.optJSONObject("headers")
            if (hdrObj != null) {
                hdrObj.keys().forEach { k -> hdrMap[k] = hdrObj.optString(k) }
            }
            out.add(
                StreamQuality(
                    id = "${defaultSource.name}_${s.optString("formatId")}_${url.hashCode()}",
                    url = url,
                    pageUrl = pageUrl,
                    label = s.optString("label", "Best"),
                    resolution = s.optString("resolution", ""),
                    bitrateKbps = s.optInt("bitrateKbps", 0),
                    fps = s.optInt("fps", 0),
                    format = fmt,
                    source = defaultSource,
                    formatId = s.optString("formatId", ""),
                    codecs = s.optString("codecs", ""),
                    headers = hdrMap,
                    titleHint = title,
                    channelHint = channel
                )
            )
        }
        return out
    }
}
