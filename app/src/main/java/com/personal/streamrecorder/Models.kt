package com.personal.streamrecorder

enum class StreamFormat(val ext: String) {
    HLS("ts"),
    DASH("mp4"),
    FLV("flv"),
    HTTP("ts")
}

enum class StartMode(val label: String, val logValue: String) {
    FROM_START("Desde el inicio del live", "inicio"),
    LIVE_NOW("Desde ahora (en vivo)", "en vivo")
}

enum class ExtractEngine(val label: String) {
    AUTO("Auto (WebView→SL→yt-dlp)"),
    WEBVIEW("WebView"),
    STREAMLINK("Streamlink"),
    YT_DLP("yt-dlp")
}

enum class RecordEngine(val label: String) {
    AUTO("Auto"),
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
    val channelHint: String = "",
    val domain: String = "",
    val isLive: Boolean = false,
    val roomId: String = "",
    val expectedUser: String = "",
    val resolvedUser: String = "",
    val hasVideo: Boolean = true,
    val hasAudio: Boolean = true,
    val isPlayingOnPage: Boolean = false,
    val screenAreaPx: Long = 0L,
    val durationHintSec: Double = -1.0,
    val score: Int = 0,
    val validationReason: String = "",
    val mediaSequenceDelta: Long = 0L,
    val newSegmentsCount: Int = 0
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

data class DiscardedCandidate(
    val baseKey: String,
    val url: String,
    val domain: String,
    val reason: String,
    val timestamp: Long = System.currentTimeMillis()
)

data class FfprobeCheckResult(
    val ok: Boolean,
    val versionLine: String = "",
    val errorDetail: String = "",
    val path: String = ""
)

data class ProbeResult(
    val available: Boolean,
    val ok: Boolean,
    val durationSec: Double = 0.0,
    val hasVideo: Boolean = false,
    val hasAudio: Boolean = false,
    val videoCodec: String = "",
    val audioCodec: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val reason: String = ""
)

data class TikTokResolveResult(
    val ok: Boolean,
    val inputUrl: String,
    val expectedUser: String = "",
    val resolvedUser: String = "",
    val title: String = "",
    val isLive: Boolean = false,
    val roomId: String = "",
    val m3u8Url: String = "",
    val qualityLabel: String = "",
    val resolution: String = "",
    val bitrateKbps: Int = 0,
    val headers: Map<String, String> = emptyMap(),
    val rejectReason: String = "",
    val status: String = "UNVERIFIED", // VERIFIED | UNVERIFIED | OFFLINE | REDIRECT_MISMATCH
    val rawResponse: String = "",
    val steps: List<String> = emptyList()
)

data class RecordingUiState(
    val sessionId: String = "default",
    val sourceUrl: String = "",
    val isRecording: Boolean = false,
    val isPaused: Boolean = false,
    val isRemuxing: Boolean = false,
    val isCorrupted: Boolean = false,
    val corruptedReason: String = "",
    val statusText: String = "Inactivo",
    val channelName: String = "",
    val qualityLabel: String = "",
    val activeEngine: String = "",
    val startModeLabel: String = "",
    val outputFileName: String = "",
    val expectedUser: String = "",
    val resolvedUser: String = "",
    val roomId: String = "",
    val streamTitle: String = "",
    val thumbnailPath: String = "",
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
    val isFallbackRaw: Boolean = false,
    val isCorrupted: Boolean = false,
    val corruptedReason: String = "",
    val thumbnailPath: String = ""
)

data class AppSettings(
    val defaultExtractEngine: ExtractEngine = ExtractEngine.AUTO,
    val defaultRecordEngine: RecordEngine = RecordEngine.AUTO,
    val defaultStartMode: StartMode = StartMode.LIVE_NOW,
    val remuxToMp4: Boolean = true,
    val maxRetries: Int = 10
)

data class ToolAvailability(
    val ffmpeg: Boolean = false,
    val ffprobe: Boolean = false,
    val ffprobeVersion: String = "",
    val ffprobeError: String = "",
    val ytDlp: Boolean = false,
    val streamlink: Boolean = false,
    val ytDlpVersion: String = "",
    val streamlinkVersion: String = ""
)
