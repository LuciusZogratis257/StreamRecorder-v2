package com.personal.streamrecorder

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

object BinaryTools {
    fun ffmpegFile(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")

    fun ffprobeFile(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libffprobe.so")

    fun nM3u8dlReFile(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libn_m3u8dl_re.so")

    fun isFfmpegAvailable(context: Context): Boolean {
        val f = ffmpegFile(context)
        return f.exists() && f.length() > 1024L && f.canExecute()
    }

    fun isFfprobeAvailable(context: Context): Boolean {
        val f = ffprobeFile(context)
        return f.exists() && f.length() > 1024L && f.canExecute()
    }

    fun isNm3u8dlReAvailable(context: Context): Boolean {
        val f = nM3u8dlReFile(context)
        return f.exists() && f.length() > 1024L && f.canExecute()
    }

    fun verifyWithFfprobe(
        context: Context,
        file: File,
        onLog: (String) -> Unit
    ): ProbeResult {
        if (!isFfprobeAvailable(context)) {
            onLog("ffprobe no disponible en el APK; no se pudo verificar estructura")
            return ProbeResult(available = false, ok = false, reason = "ffprobe no empaquetado")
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
                val msg = err.trim().ifBlank { "Exit ${proc.exitValue()}" }.take(180)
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
            if (streams != null) {
                for (i in 0 until streams.length()) {
                    val s = streams.getJSONObject(i)
                    when (s.optString("codec_type")) {
                        "video" -> {
                            hasVideo = true
                            vCodec = s.optString("codec_name")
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
            onLog("ffprobe: dur=${String.format("%.1f", duration)}s video=$hasVideo($vCodec) audio=$hasAudio($aCodec) → $reason")
            ProbeResult(
                available = true,
                ok = ok,
                durationSec = duration,
                hasVideo = hasVideo,
                hasAudio = hasAudio,
                videoCodec = vCodec,
                audioCodec = aCodec,
                reason = reason
            )
        } catch (e: Exception) {
            onLog("ffprobe excepción: ${e.message}")
            ProbeResult(true, false, reason = "Excepción ffprobe: ${e.message}")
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
                ff, "-y", "-hide_banner", "-loglevel", "warning",
                "-fflags", "+genpts+discardcorrupt",
                "-i", inputFile.absolutePath,
                "-c", "copy",
                "-bsf:a", "aac_adtstoasc",
                "-movflags", "+faststart",
                outputFile.absolutePath
            ),
            listOf(
                ff, "-y", "-hide_banner", "-loglevel", "warning",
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
                onLog("FFmpeg remux intento ${idx + 1}...")
                val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
                val reader = BufferedReader(InputStreamReader(proc.inputStream))
                val tail = ArrayDeque<String>()
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line!!.trim()
                    if (l.isNotEmpty()) {
                        tail.addLast(l)
                        if (tail.size > 6) tail.removeFirst()
                    }
                }
                if (!proc.waitFor(10, TimeUnit.MINUTES)) {
                    proc.destroyForcibly()
                    lastErr = "FFmpeg timeout"
                    onLog(lastErr)
                    continue
                }
                if (proc.exitValue() == 0 && outputFile.exists() && outputFile.length() > 1024L) {
                    val msg = "FFmpeg remux OK (${StorageHelper.formatBytes(outputFile.length())})"
                    onLog(msg)
                    return true to msg
                } else {
                    lastErr = "code=${proc.exitValue()} ${tail.lastOrNull().orEmpty()}"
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
        outputFile: File
    ): List<String> {
        val ff = ffmpegFile(context).absolutePath
        val cmd = mutableListOf(ff, "-y", "-hide_banner", "-loglevel", "info")
        val headersStr = stream.headers.entries
            .filter { it.value.isNotBlank() && !it.key.equals("User-Agent", true) }
            .joinToString("") { "${it.key}: ${it.value}\r\n" }
        val ua = stream.headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
        if (!ua.isNullOrBlank()) cmd.addAll(listOf("-user_agent", ua))
        if (headersStr.isNotBlank()) cmd.addAll(listOf("-headers", headersStr))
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

    fun buildNm3u8dlReCommand(
        context: Context,
        stream: StreamQuality,
        saveDir: File,
        saveName: String,
        maxRetries: Int
    ): List<String> {
        val exe = nM3u8dlReFile(context).absolutePath
        val tmpDir = File(saveDir, "tmp_${saveName.take(20)}").apply { mkdirs() }
        val cmd = mutableListOf(
            exe,
            stream.url,
            "--save-dir", saveDir.absolutePath,
            "--tmp-dir", tmpDir.absolutePath,
            "--save-name", saveName,
            "--no-ansi-color",
            "--download-retry-count", maxRetries.toString(),
            "--live-real-time-merge",
            "--live-keep-segments", "false",
            "--live-wait-time", "3",
            "--live-take-count", "16",
            "--del-after-done",
            "--thread-count", "4"
        )
        if (isFfmpegAvailable(context)) {
            cmd.addAll(listOf("--ffmpeg-binary-path", ffmpegFile(context).absolutePath))
        }
        stream.headers.forEach { (k, v) ->
            if (v.isNotBlank()) cmd.addAll(listOf("-H", "$k: $v"))
        }
        if (stream.formatId.isNotBlank() && stream.format == StreamFormat.DASH) {
            cmd.addAll(listOf("-sv", "id=${stream.formatId}", "-sa", "best"))
        } else {
            cmd.add("--auto-select")
        }
        return cmd
    }
}
