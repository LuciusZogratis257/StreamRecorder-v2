package com.personal.streamrecorder

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

object ManifestParser {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun detectFormatFromUrl(url: String): StreamFormat {
        val lower = url.lowercase()
        return when {
            lower.contains(".mpd") || lower.contains("format=mpd") -> StreamFormat.DASH
            lower.contains(".flv") || lower.contains("pull-flv") -> StreamFormat.FLV
            lower.contains(".m3u8") || lower.contains("format=hls") || lower.contains("/hls/") -> StreamFormat.HLS
            else -> StreamFormat.HTTP
        }
    }

    suspend fun fetchAndParse(baseItem: StreamQuality): List<StreamQuality> = withContext(Dispatchers.IO) {
        if (baseItem.format == StreamFormat.FLV || baseItem.format == StreamFormat.HTTP) {
            return@withContext listOf(baseItem)
        }
        try {
            val reqBuilder = Request.Builder().url(baseItem.url)
            baseItem.headers.forEach { (k, v) ->
                if (v.isNotBlank()) reqBuilder.header(k, v)
            }
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext listOf(baseItem)
                val body = resp.body?.string().orEmpty()
                val finalUrl = resp.request.url.toString()
                if (body.isBlank()) return@withContext listOf(baseItem)

                val parsed = when {
                    baseItem.format == StreamFormat.DASH || body.contains("<MPD") ->
                        parseDash(body, finalUrl, baseItem)
                    body.contains("#EXT-X-STREAM-INF") ->
                        parseHlsMaster(body, finalUrl, baseItem)
                    else -> listOf(baseItem.copy(url = finalUrl))
                }
                if (parsed.isEmpty()) listOf(baseItem.copy(url = finalUrl)) else parsed
            }
        } catch (_: Exception) {
            listOf(baseItem)
        }
    }

    fun parseHlsMaster(
        content: String,
        masterUrl: String,
        baseItem: StreamQuality
    ): List<StreamQuality> {
        val results = mutableListOf<StreamQuality>()
        val lines = content.lines().map { it.trim() }
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val attrs = line.substringAfter(":")
                val res = Regex("""RESOLUTION=(\d+x\d+)""").find(attrs)?.groupValues?.get(1).orEmpty()
                val bw = Regex("""(?<![A-Z-])BANDWIDTH=(\d+)""").find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val avgBw = Regex("""AVERAGE-BANDWIDTH=(\d+)""").find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val effectiveBw = if (avgBw > 0L) avgBw else bw
                val fps = Regex("""FRAME-RATE=([0-9.]+)""").find(attrs)?.groupValues?.get(1)?.toDoubleOrNull()?.roundToInt() ?: 0
                val codecs = Regex("""CODECS="([^"]+)"""").find(attrs)?.groupValues?.get(1).orEmpty()

                var nextIdx = i + 1
                while (nextIdx < lines.size && (lines[nextIdx].isBlank() || lines[nextIdx].startsWith("#"))) {
                    nextIdx++
                }
                if (nextIdx < lines.size) {
                    val streamUrl = resolveUrl(masterUrl, lines[nextIdx])
                    val height = res.substringAfter("x", "").toIntOrNull() ?: 0
                    val label = when {
                        height > 0 && fps >= 45 -> "${height}p${fps}"
                        height > 0 -> "${height}p"
                        else -> "HLS ${effectiveBw / 1000}k"
                    }
                    results.add(
                        baseItem.copy(
                            id = "${streamUrl.hashCode()}_$label",
                            url = streamUrl,
                            label = label,
                            resolution = res,
                            bitrateKbps = (effectiveBw / 1000L).toInt(),
                            fps = fps,
                            format = StreamFormat.HLS,
                            source = StreamSource.MANIFEST,
                            codecs = codecs
                        )
                    )
                }
                i = nextIdx
            } else if (line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=AUDIO") && line.contains("URI=")) {
                val audioUri = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.get(1)
                val name = Regex("""NAME="([^"]+)"""").find(line)?.groupValues?.get(1) ?: "Audio Only"
                if (!audioUri.isNullOrBlank()) {
                    val resolved = resolveUrl(masterUrl, audioUri)
                    results.add(
                        baseItem.copy(
                            id = "${resolved.hashCode()}_audio",
                            url = resolved,
                            label = if (name.contains("audio", true)) name else "Audio Only ($name)",
                            resolution = "Audio",
                            format = StreamFormat.HLS,
                            source = StreamSource.MANIFEST
                        )
                    )
                }
            }
            i++
        }
        return results
            .distinctBy { it.url }
            .sortedWith(
                compareByDescending<StreamQuality> { it.resolution != "Audio" }
                    .thenByDescending { it.resolution.substringAfter("x", "0").toIntOrNull() ?: 0 }
                    .thenByDescending { it.fps }
                    .thenByDescending { it.bitrateKbps }
            )
    }

    private fun parseDash(
        content: String,
        mpdUrl: String,
        baseItem: StreamQuality
    ): List<StreamQuality> {
        val results = mutableListOf<StreamQuality>()
        val repRegex = Regex("""<Representation\b([^>]+)>""", RegexOption.IGNORE_CASE)
        repRegex.findAll(content).forEach { match ->
            val attrs = match.groupValues[1]
            val id = Regex("""\bid="([^"]+)"""").find(attrs)?.groupValues?.get(1).orEmpty()
            val width = Regex("""\bwidth="(\d+)"""").find(attrs)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val height = Regex("""\bheight="(\d+)"""").find(attrs)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val bw = Regex("""\bbandwidth="(\d+)"""").find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val fpsRaw = Regex("""\bframeRate="([0-9./]+)"""").find(attrs)?.groupValues?.get(1).orEmpty()
            val fps = if (fpsRaw.contains("/")) {
                val p = fpsRaw.split("/")
                val num = p[0].toDoubleOrNull() ?: 0.0
                val den = p.getOrNull(1)?.toDoubleOrNull() ?: 1.0
                if (den > 0) (num / den).roundToInt() else 0
            } else {
                fpsRaw.toDoubleOrNull()?.roundToInt() ?: 0
            }
            val mime = Regex("""\bmimeType="([^"]+)"""").find(attrs)?.groupValues?.get(1).orEmpty()
            val codecs = Regex("""\bcodecs="([^"]+)"""").find(attrs)?.groupValues?.get(1).orEmpty()

            val isAudio = mime.startsWith("audio") || (width == 0 && height == 0 && bw in 1..400_000)
            val label = when {
                height > 0 && fps >= 45 -> "${height}p${fps}"
                height > 0 -> "${height}p"
                isAudio -> "Audio Only"
                else -> "DASH $id"
            }
            results.add(
                baseItem.copy(
                    id = "${mpdUrl.hashCode()}_${id}_$label",
                    url = mpdUrl,
                    label = label,
                    resolution = if (width > 0 && height > 0) "${width}x${height}" else if (isAudio) "Audio" else "",
                    bitrateKbps = (bw / 1000L).toInt(),
                    fps = fps,
                    format = StreamFormat.DASH,
                    source = StreamSource.MANIFEST,
                    formatId = id,
                    codecs = codecs
                )
            )
        }
        return results
            .distinctBy { "${it.label}_${it.bitrateKbps}_${it.formatId}" }
            .sortedWith(
                compareByDescending<StreamQuality> { it.resolution != "Audio" }
                    .thenByDescending { it.resolution.substringAfter("x", "0").toIntOrNull() ?: 0 }
                    .thenByDescending { it.fps }
                    .thenByDescending { it.bitrateKbps }
            )
    }

    fun resolveUrl(baseUrl: String, relativeOrAbsolute: String): String {
        return try {
            if (relativeOrAbsolute.startsWith("http://") || relativeOrAbsolute.startsWith("https://")) {
                relativeOrAbsolute
            } else {
                URI(baseUrl).resolve(relativeOrAbsolute).toString()
            }
        } catch (_: Exception) {
            relativeOrAbsolute
        }
    }

    fun parseHlsMediaSegments(content: String, playlistUrl: String): Pair<String?, List<String>> {
        var initUri: String? = null
        val segments = mutableListOf<String>()
        content.lines().forEach { raw ->
            val line = raw.trim()
            if (line.startsWith("#EXT-X-MAP:")) {
                val u = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.get(1)
                if (!u.isNullOrBlank()) initUri = resolveUrl(playlistUrl, u)
            } else if (line.isNotBlank() && !line.startsWith("#")) {
                segments.add(resolveUrl(playlistUrl, line))
            }
        }
        return initUri to segments
    }
                              }
