package com.personal.streamrecorder

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

object BinaryTools {
    @Volatile
    var cachedFfprobeCheck: FfprobeCheckResult? = null
        private set

    fun ffmpegFile(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")

    fun ffprobeFile(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libffprobe.so")

    fun isFfmpegAvailable(context: Context): Boolean {
        val f = ffmpegFile(context)
        return f.exists() && f.length() > 1024L && f.canExecute()
    }

    fun testFfprobeVersion(context: Context, force: Boolean = false): FfprobeCheckResult {
        if (!force) cachedFfprobeCheck?.let { return it }
        val f = ffprobeFile(context)
        if (!f.exists()) {
            return FfprobeCheckResult(
                ok = false,
                errorDetail = "No existe ${f.absolutePath} en nativeLibraryDir",
                path = f.absolutePath
            ).also { cachedFfprobeCheck = it }
        }
        if (!f.canExecute()) {
            return FfprobeCheckResult(
                ok = false,
                errorDetail = "Sin permiso de ejecución en ${f.absolutePath} (size=${f.length()})",
                path = f.absolutePath
            ).also { cachedFfprobeCheck = it }
        }
        return try {
            val proc = ProcessBuilder(f.absolutePath, "-version")
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().use { it.readText() }.trim()
            if (!proc.waitFor(15, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                FfprobeCheckResult(false, errorDetail = "Timeout ejecutando libffprobe.so -version", path = f.absolutePath)
            } else {
                val code = proc.exitValue()
                val firstLine = out.lineSequence().firstOrNull().orEmpty()
                if (code == 0 && firstLine.isNotBlank()) {
                    FfprobeCheckResult(true, versionLine = firstLine, path = f.absolutePath)
                } else {
                    FfprobeCheckResult(
                        ok = false,
                        errorDetail = "exitCode=$code salida=${out.ifBlank { "(vacía)" }.take(400)}",
                        path = f.absolutePath
                    )
                }
            }
        } catch (e: Exception) {
            FfprobeCheckResult(
                ok = false,
                errorDetail = "${e.javaClass.simpleName}: ${e.message}",
                path = f.absolutePath
            )
        }.also { cachedFfprobeCheck = it }
    }

    fun isFfprobeAvailable(context: Context): Boolean = testFfprobeVersion(context).ok

    fun formatCommandForLog(cmd: List<String>): String {
        return cmd.joinToString(" ") { arg ->
            val safe = LogSanitizer.mask(arg.replace("\r", "\\r").replace("\n", "\\n"))
            if (safe.contains(" ") || safe.contains(":")) "\"$safe\"" else safe
        }
    }

    fun buildNormalizedHeaders(stream: StreamQuality): Pair<String, String> {
        val byLower = LinkedHashMap<String, Pair<String, String>>()
        stream.headers.forEach { (k, v) ->
            val key = k.trim()
            val valClean = v.trim()
            if (key.isNotEmpty() && valClean.isNotEmpty()) {
                byLower[key.lowercase()] = key to valClean
            }
        }

        val ua = byLower.remove("user-agent")?.second ?: StreamSniffer.DESKTOP_USER_AGENT
        val refPage = stream.pageUrl.ifBlank { stream.url }
        val isKick = refPage.contains("kick.com", true) || stream.url.contains("kick.com", true)

        if (isKick) {
            byLower["referer"] = "Referer" to "https://kick.com/"
            byLower["origin"] = "Origin" to "https://kick.com"
        } else {
            if (!byLower.containsKey("referer") && refPage.startsWith("http")) {
                byLower["referer"] = "Referer" to refPage
            }
            if (!byLower.containsKey("origin")) {
                val baseRef = byLower["referer"]?.second ?: refPage
                try {
                    val uri = Uri.parse(baseRef)
                    if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) {
                        byLower["origin"] = "Origin" to "${uri.scheme}://${uri.host}"
                    }
                } catch (_: Exception) {
                }
            }
        }

        val headersBlock = byLower.values.joinToString("") { (k, v) -> "$k: $v\r\n" }
        return ua to headersBlock
    }
        fun verifyWithFfprobe(
        context: Context,
        file: File,
        onLog: (String) -> Unit
    ): ProbeResult {
        val check = testFfprobeVersion(context)
        if (!check.ok) {
            val err = "ffprobe falló al iniciar: ${check.errorDetail}"
            onLog(err)
            return ProbeResult(available = false, ok = false, reason = err)
        }
        return try {
            val cmd = listOf(
                ffprobeFile(context).absolutePath,
                "-v", "error",
                "-print_format", "json",
                "-show_format",
                "-show_streams",
                file.absolutePath
            )
            val proc = ProcessBuilder(cmd).redirectErrorStream(false).start()
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            val err = proc.errorStream.bufferedReader().use { it.readText() }
            if (!proc.waitFor(30, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                return ProbeResult(true, false, reason = "ffprobe timeout")
            }
            if (proc.exitValue() != 0 || out.isBlank()) {
                val msg = err.trim().ifBlank { "Exit ${proc.exitValue()}" }.take(300)
                onLog("ffprobe error: $msg")
                return ProbeResult(true, false, reason = "Archivo ilegible: $msg")
            }

            val root = JSONObject(out)
            val duration = root.optJSONObject("format")?.optString("duration")?.toDoubleOrNull() ?: 0.0
            val streams = root.optJSONArray("streams")
            var hasVideo = false
            var hasAudio = false
            var vCodec = ""
            var aCodec = ""
            var width = 0
            var height = 0
            if (streams != null) {
                for (i in 0 until streams.length()) {
                    val s = streams.getJSONObject(i)
                    when (s.optString("codec_type")) {
                        "video" -> {
                            hasVideo = true
                            vCodec = s.optString("codec_name")
                            width = s.optInt("width", 0)
                            height = s.optInt("height", 0)
                        }
                        "audio" -> {
                            hasAudio = true
                            aCodec = s.optString("codec_name")
                        }
                    }
                }
            }
            val reason = when {
                !hasVideo -> "Sin pista de video"
                !hasAudio -> "Sin pista de audio"
                duration <= 0.5 -> "Duración inválida (${duration}s)"
                else -> "OK"
            }
            val ok = hasVideo && hasAudio && duration > 0.5
            onLog("ffprobe: dur=${String.format("%.1f", duration)}s res=${width}x${height} video=$hasVideo($vCodec) audio=$hasAudio($aCodec) → $reason")
            ProbeResult(
                available = true,
                ok = ok,
                durationSec = duration,
                hasVideo = hasVideo,
                hasAudio = hasAudio,
                videoCodec = vCodec,
                audioCodec = aCodec,
                width = width,
                height = height,
                reason = reason
            )
        } catch (e: Exception) {
            val msg = "${e.javaClass.simpleName}: ${e.message}"
            onLog("ffprobe excepción: $msg")
            ProbeResult(true, false, reason = msg)
        }
    }

    fun remuxToMp4WithFfmpeg(
        context: Context,
        inputFile: File,
        outputFile: File,
        onLog: (String) -> Unit
    ): Pair<Boolean, String> {
        if (!isFfmpegAvailable(context)) return false to "FFmpeg no empaquetado"
        val ff = ffmpegFile(context).absolutePath

        val attempts = listOf(
            listOf(
                ff, "-nostdin", "-y", "-hide_banner", "-loglevel", "warning",
                "-fflags", "+genpts+discardcorrupt",
                "-i", inputFile.absolutePath,
                "-c", "copy",
                "-bsf:a", "aac_adtstoasc",
                "-movflags", "+faststart",
                outputFile.absolutePath
            ),
            listOf(
                ff, "-nostdin", "-y", "-hide_banner", "-loglevel", "warning",
                "-fflags", "+genpts+discardcorrupt",
                "-i", inputFile.absolutePath,
                "-c", "copy",
                "-movflags", "+faststart",
                outputFile.absolutePath
            )
        )

        var lastErr = "FFmpeg no pudo remuxear"
        for ((idx, cmd) in attempts.withIndex()) {
            try {
                if (outputFile.exists()) outputFile.delete()
                onLog("FFmpeg remux intento ${idx + 1}: ${formatCommandForLog(cmd)}")
                val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
                val reader = BufferedReader(InputStreamReader(proc.inputStream))
                val tail = ArrayDeque<String>()
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line!!.trim()
                    if (l.isNotEmpty()) {
                        onLog("FFMPEG-REMUX: ${l.take(400)}")
                        tail.addLast(l)
                        if (tail.size > 6) tail.removeFirst()
                    }
                }
                if (!proc.waitFor(10, TimeUnit.MINUTES)) {
                    proc.destroyForcibly()
                    lastErr = "FFmpeg remux timeout"
                    onLog(lastErr)
                    continue
                }
                val code = proc.exitValue()
                if (code == 0 && outputFile.exists() && outputFile.length() > 1024L) {
                    val msg = "FFmpeg remux OK (code=0, ${StorageHelper.formatBytes(outputFile.length())})"
                    onLog(msg)
                    return true to msg
                } else {
                    lastErr = "code=$code ${tail.lastOrNull().orEmpty()}"
                    onLog("FFmpeg intento ${idx + 1} falló: $lastErr")
                }
            } catch (e: Exception) {
                lastErr = e.message ?: "Error FFmpeg"
                onLog("FFmpeg error: $lastErr")
            }
        }
        if (outputFile.exists()) outputFile.delete()
        return false to lastErr
    }

    fun buildFfmpegRecordCommand(
        context: Context,
        stream: StreamQuality,
        outputFile: File,
        startMode: StartMode = StartMode.LIVE_NOW
    ): List<String> {
        val ff = ffmpegFile(context).absolutePath
        val (ua, headersStr) = buildNormalizedHeaders(stream)
        val cmd = mutableListOf(
            ff,
            "-nostdin",
            "-y",
            "-hide_banner",
            "-loglevel", "info",
            "-user_agent", ua
        )
        if (headersStr.isNotBlank()) {
            cmd.addAll(listOf("-headers", headersStr))
        }
        if (stream.format == StreamFormat.HLS) {
            cmd.addAll(
                listOf(
                    "-live_start_index",
                    if (startMode == StartMode.FROM_START) "0" else "-3"
                )
            )
        }
        cmd.addAll(
            listOf(
                "-reconnect", "1",
                "-reconnect_streamed", "1",
                "-reconnect_delay_max", "5",
                "-rw_timeout", "20000000",
                "-fflags", "+genpts+discardcorrupt",
                "-i", stream.url,
                "-c", "copy",
                "-f", if (stream.format == StreamFormat.FLV) "flv" else "mpegts",
                outputFile.absolutePath
            )
        )
        return cmd
    }
}
