package com.personal.streamrecorder

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

object BinaryTools {
    fun ffmpegFile(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")

    fun nM3u8dlReFile(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libn_m3u8dl_re.so")

    fun isFfmpegAvailable(context: Context): Boolean {
        val f = ffmpegFile(context)
        return f.exists() && f.length() > 1024L && f.canExecute()
    }

    fun isNm3u8dlReAvailable(context: Context): Boolean {
        val f = nM3u8dlReFile(context)
        return f.exists() && f.length() > 1024L && f.canExecute()
    }

    fun remuxToMp4WithFfmpeg(
        context: Context,
        inputFile: File,
        outputFile: File,
        onLog: (String) -> Unit
    ): Boolean {
        if (!isFfmpegAvailable(context)) return false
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
                val finished = proc.waitFor(10, TimeUnit.MINUTES)
                if (!finished) {
                    proc.destroyForcibly()
                    onLog("FFmpeg remux timeout")
                    continue
                }
                if (proc.exitValue() == 0 && outputFile.exists() && outputFile.length() > 1024L) {
                    onLog("FFmpeg remux completado (${StorageHelper.formatBytes(outputFile.length())})")
                    return true
                } else {
                    onLog("FFmpeg intento ${idx + 1} fallo (code=${proc.exitValue()}): ${tail.lastOrNull().orEmpty()}")
                }
            } catch (e: Exception) {
                onLog("FFmpeg error: ${e.message}")
            }
        }
        if (outputFile.exists()) outputFile.delete()
        return false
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
        if (!ua.isNullOrBlank()) {
            cmd.addAll(listOf("-user_agent", ua))
        }
        if (headersStr.isNotBlank()) {
            cmd.addAll(listOf("-headers", headersStr))
        }
        cmd.addAll(
            listOf(
                "-reconnect", "1",
                "-reconnect_streamed", "1",
                "-reconnect_delay_max", "5",
                "-rw_timeout", "20000000",
                "-fflags", "+genpts+discardcorrupt",
                "-i", stream.url,
                "-c", "copy"
            )
        )
        if (stream.format == StreamFormat.FLV) {
            cmd.addAll(listOf("-f", "flv"))
        } else {
            cmd.addAll(listOf("-f", "mpegts"))
        }
        cmd.add(outputFile.absolutePath)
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
            if (v.isNotBlank()) {
                cmd.addAll(listOf("-H", "$k: $v"))
            }
        }
        if (stream.formatId.isNotBlank() && stream.format == StreamFormat.DASH) {
            cmd.addAll(listOf("-sv", "id=${stream.formatId}", "-sa", "best"))
        } else {
            cmd.add("--auto-select")
        }
        return cmd
    }
}
