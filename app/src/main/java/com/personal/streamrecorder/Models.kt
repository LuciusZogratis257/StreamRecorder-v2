package com.personal.streamrecorder

enum class StreamFormat(val ext: String) {
    HLS("ts"),
    DASH("mp4"),
    FLV("flv"),
    HTTP("ts")
}

enum class ExtractEngine(val label: String) {
    AUTO("Auto (WebView→SL→yt-dlp)"),
    WEBVIEW("WebView"),
    STREAMLINK("Streamlink"),
    YT_DLP("yt-dlp")
}

enum class RecordEngine(val label: String) {
    AUTO("Auto"),
    N_M3U8DL_RE("N_m3u8DL-RE"),
    FFMPEG("FFmpeg"),
    NATIVE_OKHTTP("OkHttp Nativo"),
    STREAMLINK("Streamlink"),
    YT_DLP("yt-dlp")
}

enum class StreamSource(val label: String) {
    WEBVIEW("WebView"),
    JS_JSON("JSON/JS"),
    MANIFEST("Manifest"),
    STREAMLINK("Streamlink"),
    YT_DLP("yt-dlp")
}

data class StreamQuality(
    val id: String,
    val url: String,
    val pageUrl: String,
    val label: String,
    val resolution: String = "",
    val bitrateKbps: Int = 0,
    val fps: Int = 0,
    val format: StreamFormat = StreamFormat.HLS,
    val source: StreamSource = StreamSource.WEBVIEW,
    val formatId: String = "",
    val codecs: String = "",
    val headers: Map<String, String> = emptyMap(),
    val titleHint: String = "",
    val channelHint: String = ""
) {
    val displayQuality: String
        get() {
            val parts = mutableListOf<String>()
            parts.add(label.ifBlank { format.name })
            if (resolution.isNotBlank() && !label.contains(resolution, ignoreCase = true)) {
                parts.add(resolution)
            }
            if (bitrateKbps > 0) {
                parts.add(
                    if (bitrateKbps >= 1000) String.format("%.1f Mbps", bitrateKbps / 1000.0)
                    else "$bitrateKbps kbps"
                )
            }
            return parts.joinToString(" • ")
        }
}

data class RecordingUiState(
    val isRecording: Boolean = false,
    val isPaused: Boolean = false,
    val isRemuxing: Boolean = false,
    val statusText: String = "Inactivo",
    val channelName: String = "",
    val qualityLabel: String = "",
    val activeEngine: String = "",
    val outputFileName: String = "",
    val bytesDownloaded: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val elapsedSeconds: Long = 0L,
    val segmentsCount: Int = 0,
    val retriesCount: Int = 0,
    val maxRetries: Int = 10,
    val lastSavedUri: String = "",
    val lastError: String = "",
    val logs: List<String> = emptyList()
)

data class UrlHistoryItem(
    val url: String,
    val title: String,
    val timestamp: Long,
    val streamsCount: Int
)

data class RecordingHistoryItem(
    val fileName: String,
    val savedUri: String,
    val sourceUrl: String,
    val channel: String,
    val quality: String,
    val sizeBytes: Long,
    val durationSec: Long,
    val engine: String,
    val timestamp: Long,
    val isFallbackRaw: Boolean = false
)

data class AppSettings(
    val defaultExtractEngine: ExtractEngine = ExtractEngine.AUTO,
    val defaultRecordEngine: RecordEngine = RecordEngine.AUTO,
    val remuxToMp4: Boolean = true,
    val maxRetries: Int = 10
)

data class ToolAvailability(
    val ffmpeg: Boolean = false,
    val nM3u8dlRe: Boolean = false,
    val ytDlp: Boolean = false,
    val streamlink: Boolean = false,
    val ytDlpVersion: String = "",
    val streamlinkVersion: String = ""
)
