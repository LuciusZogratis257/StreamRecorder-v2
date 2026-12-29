package com.personal.streamrecorder

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object StorageHelper {
    private const val PREFS_NAME = "streamrecorder_prefs"
    private const val KEY_URL_HISTORY = "url_history"
    private const val KEY_REC_HISTORY = "rec_history"
    private const val KEY_SETTINGS = "settings"

    fun sanitizeName(raw: String, fallback: String = "stream"): String {
        val cleaned = raw
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .replace(Regex("_+"), "_")
            .trim('_')
            .take(40)
        return cleaned.ifBlank { fallback }
    }

    fun buildBaseFileName(channel: String, quality: String): String {
        val safeChannel = sanitizeName(channel, "live")
        val safeQuality = sanitizeName(quality, "best")
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return "${safeChannel}_${ts}_${safeQuality}"
    }

    fun inferChannelFromUrl(url: String): String {
        return try {
            val uri = Uri.parse(url)
            val host = uri.host?.removePrefix("www.")?.removePrefix("m.") ?: "live"
            val seg = uri.pathSegments.firstOrNull { it.isNotBlank() && it != "live" && it != "watch" }
            val channel = when {
                host.contains("tiktok") -> uri.pathSegments.firstOrNull { it.startsWith("@") }?.removePrefix("@") ?: seg
                host.contains("x.com") || host.contains("twitter.com") -> seg
                host.contains("twitch.tv") || host.contains("kick.com") -> seg
                else -> seg ?: host.substringBefore('.')
            }
            sanitizeName(channel ?: host.substringBefore('.'), "live")
        } catch (_: Exception) {
            "live"
        }
    }

    fun getTempDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, "active_recordings").apply { mkdirs() }
    }

    fun extractRealFrameThumbnail(context: Context, videoFile: File, baseName: String): String {
        if (!videoFile.exists() || videoFile.length() < 1024L) return ""
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(videoFile.absolutePath)
            val raw = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: return ""
            val maxW = 480
            val bmp = if (raw.width > maxW && raw.height > 0) {
                val targetH = (raw.height * (maxW.toFloat() / raw.width)).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(raw, maxW, targetH, true).also {
                    if (it !== raw) raw.recycle()
                }
            } else {
                raw
            }
            val dir = File(context.filesDir, "thumbs").apply { mkdirs() }
            val out = File(dir, "${sanitizeName(baseName)}.jpg")
            FileOutputStream(out).use { fos ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 82, fos)
            }
            bmp.recycle()
            if (out.exists() && out.length() > 0L) out.absolutePath else ""
        } catch (_: Exception) {
            ""
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    fun saveToDownloads(context: Context, sourceFile: File, finalFileName: String): String {
        if (!sourceFile.exists() || sourceFile.length() == 0L) {
            throw IllegalStateException("Archivo temporal vacio o inexistente")
        }
        val mime = when {
            finalFileName.endsWith(".mp4", true) -> "video/mp4"
            finalFileName.endsWith(".flv", true) -> "video/x-flv"
            finalFileName.endsWith(".ts", true) -> "video/mp2t"
            else -> "application/octet-stream"
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, finalFileName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/StreamRecorder")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("No se pudo crear archivo en Download/StreamRecorder")
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
            } ?: throw IllegalStateException("No se pudo abrir flujo de salida en MediaStore")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri.toString()
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "StreamRecorder"
            ).apply { mkdirs() }
            val dest = File(dir, finalFileName)
            sourceFile.copyTo(dest, overwrite = true)
            Uri.fromFile(dest).toString()
        }
    }

    private fun normalizeCookieDomain(host: String): String {
        val h = host.lowercase().trimStart('.')
        return when {
            h.startsWith("www.") -> ".${h.removePrefix("www.")}"
            h.startsWith("m.") -> ".${h.removePrefix("m.")}"
            h.startsWith("vm.") && h.contains("tiktok.com") -> ".tiktok.com"
            else -> ".$h"
        }
    }

    private fun readMergedCookies(url: String): String {
        val cm = CookieManager.getInstance()
        val parts = LinkedHashMap<String, String>()
        val candidates = mutableListOf(url)
        try {
            val uri = Uri.parse(url)
            val host = uri.host.orEmpty().lowercase()
            val scheme = uri.scheme?.ifBlank { "https" } ?: "https"
            val rootHost = host.removePrefix("www.").removePrefix("m.")
            if (rootHost.isNotBlank() && rootHost != host) {
                candidates.add("$scheme://$rootHost/")
            }
            if (host.contains("tiktok.com")) {
                candidates.add("https://www.tiktok.com/")
                candidates.add("https://tiktok.com/")
            }
        } catch (_: Exception) {
        }
        for (c in candidates.distinct()) {
            val raw = try { cm.getCookie(c).orEmpty() } catch (_: Exception) { "" }
            raw.split(";").forEach { part ->
                val idx = part.indexOf('=')
                if (idx > 0) {
                    val name = part.substring(0, idx).trim()
                    val value = part.substring(idx + 1).trim()
                    if (name.isNotEmpty()) parts[name] = value
                }
            }
        }
        return parts.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun writeNetscapeCookies(context: Context, url: String, sessionTag: String = "default"): String {
        return try {
            val cookieStr = readMergedCookies(url)
            if (cookieStr.isBlank()) return ""
            val host = Uri.parse(url).host.orEmpty()
            if (host.isBlank()) return ""
            val domain = normalizeCookieDomain(host)
            val expires = (System.currentTimeMillis() / 1000L) + 86400L * 30L
            val safeTag = sanitizeName(sessionTag, "default")
            val file = File(context.cacheDir, "webview_cookies_$safeTag.txt")
            val sb = StringBuilder("# Netscape HTTP Cookie File\n")
            cookieStr.split(";").forEach { part ->
                val idx = part.indexOf('=')
                if (idx > 0) {
                    val name = part.substring(0, idx).trim()
                    val value = part.substring(idx + 1).trim()
                    sb.append("$domain\tTRUE\t/\tTRUE\t$expires\t$name\t$value\n")
                }
            }
            file.writeText(sb.toString())
            file.absolutePath
        } catch (_: Exception) {
            ""
        }
    }

    fun getCookiesMap(url: String): Map<String, String> {
        return try {
            val raw = readMergedCookies(url)
            if (raw.isBlank()) return emptyMap()
            buildMap {
                raw.split(";").forEach { part ->
                    val idx = part.indexOf('=')
                    if (idx > 0) put(part.substring(0, idx).trim(), part.substring(idx + 1).trim())
                }
            }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    fun loadUrlHistory(context: Context): List<UrlHistoryItem> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_URL_HISTORY, "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                UrlHistoryItem(
                    url = o.optString("url"),
                    title = o.optString("title"),
                    timestamp = o.optLong("timestamp"),
                    streamsCount = o.optInt("streamsCount")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addUrlHistory(context: Context, item: UrlHistoryItem) {
        val current = loadUrlHistory(context).filterNot { it.url == item.url }.toMutableList()
        current.add(0, item)
        val arr = JSONArray()
        current.take(100).forEach {
            arr.put(JSONObject().apply {
                put("url", it.url)
                put("title", it.title)
                put("timestamp", it.timestamp)
                put("streamsCount", it.streamsCount)
            })
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_URL_HISTORY, arr.toString()).apply()
    }

    fun loadRecordingHistory(context: Context): List<RecordingHistoryItem> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_REC_HISTORY, "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                RecordingHistoryItem(
                    fileName = o.optString("fileName"),
                    savedUri = o.optString("savedUri"),
                    sourceUrl = o.optString("sourceUrl"),
                    channel = o.optString("channel"),
                    quality = o.optString("quality"),
                    sizeBytes = o.optLong("sizeBytes"),
                    durationSec = o.optLong("durationSec"),
                    engine = o.optString("engine"),
                    timestamp = o.optLong("timestamp"),
                    isFallbackRaw = o.optBoolean("isFallbackRaw", false),
                    isCorrupted = o.optBoolean("isCorrupted", false),
                    corruptedReason = o.optString("corruptedReason", ""),
                    thumbnailPath = o.optString("thumbnailPath", "")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addRecordingHistory(context: Context, item: RecordingHistoryItem) {
        val current = loadRecordingHistory(context).toMutableList()
        current.add(0, item)
        val arr = JSONArray()
        current.take(150).forEach {
            arr.put(JSONObject().apply {
                put("fileName", it.fileName)
                put("savedUri", it.savedUri)
                put("sourceUrl", it.sourceUrl)
                put("channel", it.channel)
                put("quality", it.quality)
                put("sizeBytes", it.sizeBytes)
                put("durationSec", it.durationSec)
                put("engine", it.engine)
                put("timestamp", it.timestamp)
                put("isFallbackRaw", it.isFallbackRaw)
                put("isCorrupted", it.isCorrupted)
                put("corruptedReason", it.corruptedReason)
                put("thumbnailPath", it.thumbnailPath)
            })
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_REC_HISTORY, arr.toString()).apply()
    }

    fun loadSettings(context: Context): AppSettings {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SETTINGS, null) ?: return AppSettings()
        return try {
            val o = JSONObject(raw)
            AppSettings(
                defaultExtractEngine = ExtractEngine.entries.firstOrNull {
                    it.name == o.optString("extract")
                } ?: ExtractEngine.AUTO,
                defaultRecordEngine = RecordEngine.entries.firstOrNull {
                    it.name == o.optString("record")
                } ?: RecordEngine.AUTO,
                defaultStartMode = StartMode.entries.firstOrNull {
                    it.name == o.optString("startMode")
                } ?: StartMode.LIVE_NOW,
                remuxToMp4 = o.optBoolean("remux", true),
                maxRetries = o.optInt("retries", 10).coerceIn(1, 30)
            )
        } catch (_: Exception) {
            AppSettings()
        }
    }

    fun saveSettings(context: Context, settings: AppSettings) {
        val o = JSONObject().apply {
            put("extract", settings.defaultExtractEngine.name)
            put("record", settings.defaultRecordEngine.name)
            put("startMode", settings.defaultStartMode.name)
            put("remux", settings.remuxToMp4)
            put("retries", settings.maxRetries)
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_SETTINGS, o.toString()).apply()
    }

    fun formatBytes(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }

    fun formatDuration(totalSec: Long): String {
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }
}
