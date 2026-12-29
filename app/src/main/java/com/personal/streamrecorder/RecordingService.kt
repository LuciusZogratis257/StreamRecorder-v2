package com.personal.streamrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RecordingService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var recordJob: Job? = null
    private var activeProcess: Process? = null
    private val isPaused = AtomicBoolean(false)
    private val isCancelled = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var currentEngine: RecordEngine = RecordEngine.NATIVE_OKHTTP

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() { super.onCreate(); createChannel() }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val req = pendingRequest ?: return START_NOT_STICKY
                pendingRequest = null
                startRecording(req)
            }
            ACTION_PAUSE -> {
                isPaused.set(true); PythonBridge.setPaused(this, true)
                _state.update { it.copy(isPaused = true, statusText = "Pausado") }
                appendLog("Grabación pausada"); updateNotification()
            }
            ACTION_RESUME -> {
                isPaused.set(false); PythonBridge.setPaused(this, false)
                _state.update { it.copy(isPaused = false, statusText = "Grabando") }
                appendLog("Grabación reanudada"); updateNotification()
            }
            ACTION_STOP -> stopActiveRecording()
        }
        return START_NOT_STICKY
    }

    private fun startRecording(req: StartRequest) {
        if (_state.value.isRecording) {
            appendLog("Ya hay una grabación activa")
            return
        }
        val pageUrl = req.stream.pageUrl.ifBlank { req.stream.url }
        val isTikTok = pageUrl.contains("tiktok.com", ignoreCase = true)
            if (isTikTok) {
            val exp = req.stream.expectedUser.trim().lowercase()
            val res = req.stream.resolvedUser.trim().lowercase()
            val fromWebView = req.stream.source != StreamSource.YT_DLP &&
                (req.stream.format == StreamFormat.HLS || req.stream.format == StreamFormat.FLV)
            val realRedirect = res.isNotBlank() && exp.isNotBlank() && res != exp

            if (realRedirect) {
                val err = "TikTok redirigió a otro live (@$res ≠ @$exp)"
                _state.value = RecordingUiState(
                    statusText = "Abortado", lastError = err,
                    expectedUser = exp, resolvedUser = res,
                    roomId = req.stream.roomId, streamTitle = req.stream.titleHint,
                    logs = listOf("[1/5] Entrada: $pageUrl", "ERROR: $err")
                )
                stopSelf()
                return
            }
            if (!req.stream.isLive && !req.forceAllowUnverified && !fromWebView) {
                val err = "No pude verificar si @$exp está en vivo (usa WebView o 'Grabar de todas formas')"
                _state.value = RecordingUiState(
                    statusText = "Sin verificar", lastError = err,
                    expectedUser = exp, resolvedUser = res,
                    roomId = req.stream.roomId, streamTitle = req.stream.titleHint,
                    logs = listOf("[1/5] Entrada: $pageUrl", "ERROR: $err")
                )
                stopSelf()
                return
            }
        }

        isPaused.set(false); isCancelled.set(false)
        currentEngine = resolveEngine(req.engine, req.stream)

        val channel = req.stream.resolvedUser.ifBlank {
            req.stream.channelHint.ifBlank { StorageHelper.inferChannelFromUrl(pageUrl) }
        }
        val baseName = StorageHelper.buildBaseFileName(channel, req.stream.label)
        val rawExt = if (req.stream.format == StreamFormat.FLV) "flv" else "ts"
        val targetDisplay = if (req.remuxToMp4) "$baseName.mp4" else "$baseName.$rawExt"

        val modeShort = if (req.startMode == StartMode.FROM_START) "desde el inicio" else "desde ahora"
        val stamp = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.US).format(java.util.Date())
        val engineLabel = if (currentEngine == RecordEngine.YT_DLP && BinaryTools.isFfmpegAvailable(this)) {
            "yt-dlp + FFmpeg"
        } else {
            currentEngine.label
        }
        val targetLabel = if (isTikTok) {
            "@${req.stream.resolvedUser.ifBlank { req.stream.expectedUser.ifBlank { channel } }}"
        } else {
            pageUrl.removePrefix("https://").removePrefix("http://").removePrefix("www.").take(50)
        }
        val header = "=== $stamp | $engineLabel | $modeShort | $targetLabel ==="

        val initLogs = mutableListOf(
            header,
            "[1/5] Entrada: $pageUrl",
            "[2/5] Datos: esperado=@${req.stream.expectedUser.ifBlank { "-" }} resuelto=@${req.stream.resolvedUser.ifBlank { channel }} room_id=${req.stream.roomId.ifBlank { "-" }} is_live=${req.stream.isLive}",
            "[3/5] Modo=${req.startMode.logValue} • Motor=$engineLabel"
        )
        if (isTikTok && (!req.stream.isLive || req.forceAllowUnverified)) {
            initLogs.add("AVISO: grabación iniciada sin verificación completa de yt-dlp (WebView / override)")
        }
            

        _state.value = RecordingUiState(
            isRecording = true,
            statusText = "Iniciando...",
            channelName = channel,
            qualityLabel = req.stream.displayQuality,
            activeEngine = currentEngine.label,
            startModeLabel = req.startMode.label,
            outputFileName = targetDisplay,
            expectedUser = req.stream.expectedUser,
            resolvedUser = req.stream.resolvedUser.ifBlank { channel },
            roomId = req.stream.roomId,
            streamTitle = req.stream.titleHint,
            maxRetries = req.maxRetries,
            logs = initLogs
        )

        startForegroundCompat(buildNotification())
        acquireLocks()
                recordJob = serviceScope.launch {
            val tempDir = StorageHelper.getTempDir(this@RecordingService)
            val tempRaw = File(tempDir, "$baseName.$rawExt")
            val tempMp4 = File(tempDir, "$baseName.mp4")
            var recordedFile: File = tempRaw
            val startedMs = System.currentTimeMillis()
            var lastFfmpegExit = -1
            var lastStderrLine = ""

            try {
                _state.update { it.copy(statusText = "Grabando (${currentEngine.label} • ${req.startMode.logValue})") }
                updateNotification()

                when (currentEngine) {
                    RecordEngine.FFMPEG -> {
                        var attempt = 0
                        while (!isCancelled.get() && attempt < req.maxRetries) {
                            attempt++
                            val cmd = BinaryTools.buildFfmpegRecordCommand(this@RecordingService, req.stream, tempRaw, req.startMode)
                            if (attempt == 1) {
                                appendLog("[FFMPEG CMD] ${BinaryTools.formatCommandForLog(cmd)}")
                            } else {
                                appendLog("[FFMPEG] Reintento $attempt/${req.maxRetries}...")
                            }
                            _state.update {
                                it.copy(
                                    retriesCount = attempt - 1,
                                    statusText = if (attempt == 1) "Grabando (FFmpeg → .$rawExt)" else "Reintento FFmpeg $attempt/${req.maxRetries}"
                                )
                            }
                            updateNotification()

                            val res = runExternalProcess(cmd, tempRaw, startedMs, tag = "FFMPEG")
                            lastFfmpegExit = res.exitCode
                            lastStderrLine = res.lastLine
                            val sizeNow = if (tempRaw.exists()) tempRaw.length() else 0L
                            appendLog("[FFMPEG] exitCode=${res.exitCode} • tamaño=${StorageHelper.formatBytes(sizeNow)}")

                            if (isCancelled.get()) break
                            if (res.exitCode == 0 && sizeNow > 1024L) break

                            _state.update { it.copy(retriesCount = attempt) }
                            updateNotification()

                            if (sizeNow > 1024L) {
                                appendLog("[FFMPEG] Se cortó con ${StorageHelper.formatBytes(sizeNow)} guardados; conservando .$rawExt")
                                break
                            }
                            if (attempt < req.maxRetries) {
                                val waitMs = (1500L * attempt).coerceAtMost(8000L)
                                appendLog("[FFMPEG] Error o 0 B (code=${res.exitCode}). Esperando ${waitMs / 1000}s...")
                                var slept = 0L
                                while (slept < waitMs && !isCancelled.get()) {
                                    delay(250L)
                                    slept += 250L
                                }
                            }
                        }
                        recordedFile = tempRaw
                    }
                    RecordEngine.STREAMLINK -> {
                        val res = PythonBridge.recordWithStreamlink(this@RecordingService, req.stream, tempRaw.absolutePath, pyListener())
                        appendLog("Streamlink fin: ok=${res.first} ${res.second}")
                        recordedFile = File(res.second).takeIf { it.exists() } ?: tempRaw
                    }
                    RecordEngine.YT_DLP -> {
                        val res = PythonBridge.recordWithYtDlp(this@RecordingService, req.stream, tempRaw.absolutePath, pyListener())
                        appendLog("yt-dlp fin: ok=${res.first} ${res.second}")
                        recordedFile = File(res.second).takeIf { it.exists() } ?: tempRaw
                    }
                    else -> {
                        val native = NativeRecorder(
                            maxRetries = req.maxRetries,
                            startMode = req.startMode,
                            isPaused = isPaused,
                            isCancelled = isCancelled,
                            onProgress = { b, sp, el, sg, rt ->
                                _state.update { it.copy(bytesDownloaded = b, speedBytesPerSec = sp, elapsedSeconds = el, segmentsCount = sg, retriesCount = rt) }
                                updateNotification()
                            },
                            onLog = { appendLog(it) }
                        )
                        if (req.stream.format == StreamFormat.HLS) native.recordHls(req.stream, tempRaw)
                        else native.recordDirectStream(req.stream, tempRaw)
                        recordedFile = tempRaw
                    }
                }

                if (!recordedFile.exists() || recordedFile.length() < 1024L) {
                    val detail = when {
                        currentEngine == RecordEngine.FFMPEG -> "FFmpeg dejó 0 B (exitCode=$lastFfmpegExit). Último stderr: $lastStderrLine"
                        lastStderrLine.isNotBlank() -> "0 B capturados. Último error: $lastStderrLine"
                        else -> "No se capturaron datos de video válidos"
                    }
                    throw IllegalStateException(detail)
                }

                var finalToSave = recordedFile
                var finalName = recordedFile.name
                var isFallbackRaw = false
                var isCorrupted = false
                var corruptedReason = ""

                if (req.remuxToMp4 && !recordedFile.name.endsWith(".mp4", true)) {
                    _state.update { it.copy(isRemuxing = true, statusText = "Remuxeando .$rawExt → .mp4...") }
                    updateNotification()
                    val (ffOk, ffMsg) = BinaryTools.remuxToMp4WithFfmpeg(this@RecordingService, recordedFile, tempMp4) { appendLog("[4/5] $it") }
                    val muxOk = if (ffOk) true else {
                        appendLog("[4/5] FFmpeg falló ($ffMsg); intentando MediaMuxer...")
                        MediaRemuxer.remuxToMp4(recordedFile, tempMp4) { appendLog("[4/5] $it") }
                    }
                    if (muxOk && tempMp4.exists() && tempMp4.length() > 1024L) {
                        finalToSave = tempMp4
                        finalName = "$baseName.mp4"
                        recordedFile.delete()
                    } else {
                        isFallbackRaw = true
                        isCorrupted = true
                        corruptedReason = "Falló conversión a MP4: $ffMsg (se conservó .${recordedFile.extension})"
                        finalName = "$baseName.${recordedFile.extension.ifBlank { rawExt }}"
                        appendLog("[4/5] DAÑADA/RAW: $corruptedReason")
                    }
                }

                val probe = BinaryTools.verifyWithFfprobe(this@RecordingService, finalToSave) { appendLog("[5/5] $it") }
                if (!probe.available || !probe.ok) {
                    isCorrupted = true
                    corruptedReason = if (corruptedReason.isBlank()) probe.reason else "$corruptedReason | ${probe.reason}"
                    appendLog("[5/5] Marcada como DAÑADA: $corruptedReason")
                }

                val thumbPath = StorageHelper.extractRealFrameThumbnail(this@RecordingService, finalToSave, baseName)
                val savedUri = StorageHelper.saveToDownloads(this@RecordingService, finalToSave, finalName)
                val finalSize = finalToSave.length()
                val durationSec = if (probe.durationSec > 0.5) probe.durationSec.toLong()
                else ((System.currentTimeMillis() - startedMs) / 1000L).coerceAtLeast(1L)

                StorageHelper.addRecordingHistory(
                    this@RecordingService,
                    RecordingHistoryItem(
                        fileName = finalName, savedUri = savedUri, sourceUrl = pageUrl,
                        channel = channel, quality = req.stream.label, sizeBytes = finalSize,
                        durationSec = durationSec, engine = currentEngine.label,
                        timestamp = System.currentTimeMillis(), isFallbackRaw = isFallbackRaw,
                        isCorrupted = isCorrupted, corruptedReason = corruptedReason, thumbnailPath = thumbPath
                    )
                )

                finalToSave.delete()
                _state.update {
                    it.copy(
                        isRecording = false, isPaused = false, isRemuxing = false,
                        isCorrupted = isCorrupted, corruptedReason = corruptedReason,
                        outputFileName = finalName, bytesDownloaded = finalSize,
                        elapsedSeconds = durationSec, speedBytesPerSec = 0L,
                        lastSavedUri = savedUri, thumbnailPath = thumbPath,
                        statusText = if (isCorrupted) "Dañada: $corruptedReason" else "Guardado y verificado ($finalName)"
                    )
                }
            } catch (e: Exception) {
                appendLog("ERROR: ${e.message}")
                _state.update {
                    it.copy(
                        isRecording = false, isPaused = false, isRemuxing = false,
                        isCorrupted = true, corruptedReason = e.message.orEmpty(),
                        statusText = "Error en grabación", lastError = e.message.orEmpty()
                    )
                }
            } finally {
                activeProcess = null
                releaseLocks()
                stopForeground(STOP_FOREGROUND_DETACH)
                updateDoneNotification()
                stopSelf()
            }
        }
    }
        private data class ProcessOutcome(val exitCode: Int, val lastLine: String)

    private fun runExternalProcess(
        cmd: List<String>,
        directFile: File,
        startedMs: Long,
        tag: String = "PROC"
    ): ProcessOutcome {
        var lastLine = ""
        val proc = try {
            ProcessBuilder(cmd).redirectErrorStream(true).start()
        } catch (e: Exception) {
            val msg = "No se pudo iniciar proceso: ${e.message}"
            appendLog("[$tag] $msg")
            return ProcessOutcome(-1, msg)
        }
        activeProcess = proc

        val monitor = serviceScope.launch {
            var lastBytes = 0L
            var lastTime = System.currentTimeMillis()
            while (!isCancelled.get() && proc.isAlive) {
                val bytes = if (directFile.exists()) directFile.length() else 0L
                val now = System.currentTimeMillis()
                val dt = ((now - lastTime) / 1000.0).coerceAtLeast(0.5)
                val speed = ((bytes - lastBytes).coerceAtLeast(0L) / dt).toLong()
                lastBytes = bytes; lastTime = now
                _state.update {
                    it.copy(
                        bytesDownloaded = bytes,
                        speedBytesPerSec = speed,
                        elapsedSeconds = ((now - startedMs) / 1000L).coerceAtLeast(0L)
                    )
                }
                updateNotification()
                delay(1000L)
            }
        }

        try {
            val reader = BufferedReader(InputStreamReader(proc.inputStream))
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val l = line!!.trim()
                if (l.isNotEmpty()) {
                    lastLine = l
                    appendLog("[$tag] ${l.take(450)}")
                }
            }
        } catch (e: Exception) {
            appendLog("[$tag] error leyendo stderr: ${e.message}")
        }

        val exitCode = try {
            if (!proc.waitFor(12, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                proc.waitFor(3, TimeUnit.SECONDS)
                -9
            } else {
                proc.exitValue()
            }
        } catch (_: InterruptedException) {
            proc.destroyForcibly()
            -2
        }
        monitor.cancel()
        return ProcessOutcome(exitCode, lastLine)
    }

    private fun pyListener() = object : PythonProgressListener {
        override fun onProgress(bytes: Long, speedBytesPerSec: Long, elapsedSec: Long, retries: Int) {
            _state.update { it.copy(bytesDownloaded = bytes, speedBytesPerSec = speedBytesPerSec, elapsedSeconds = elapsedSec, retriesCount = retries) }
            updateNotification()
        }
        override fun onLog(message: String) = appendLog(message)
    }

    private fun resolveEngine(requested: RecordEngine, stream: StreamQuality): RecordEngine {
        return when (requested) {
            RecordEngine.FFMPEG -> if (BinaryTools.isFfmpegAvailable(this)) requested else {
                appendLog("Aviso: FFmpeg no disponible; usando OkHttp Nativo")
                RecordEngine.NATIVE_OKHTTP
            }
            RecordEngine.AUTO -> when {
                stream.format == StreamFormat.FLV && BinaryTools.isFfmpegAvailable(this) -> RecordEngine.FFMPEG
                stream.source == StreamSource.STREAMLINK -> RecordEngine.STREAMLINK
                else -> RecordEngine.NATIVE_OKHTTP
            }
            else -> requested
        }
    }

    private fun stopActiveRecording() {
        isCancelled.set(true); isPaused.set(false)
        appendLog("Cerrando grabación de forma limpia...")
        _state.update { it.copy(statusText = "Cerrando...") }
        PythonBridge.requestStop(this)
        try { activeProcess?.destroy() } catch (_: Exception) {}
        updateNotification()
    }

    private fun appendLog(msg: String) {
        _state.update { s -> s.copy(logs = (s.logs + msg).takeLast(200)) }
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StreamRecorder::RecLock").apply {
                setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {}
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm.createWifiLock(mode, "StreamRecorder::WifiLock").apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        wakeLock = null; wifiLock = null
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "Grabaciones en vivo", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else startForeground(NOTIF_ID, notification)
    }

    private fun buildNotification(): Notification {
        val s = _state.value
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val toggle = PendingIntent.getService(this, 1, Intent(this, RecordingService::class.java).setAction(if (s.isPaused) ACTION_RESUME else ACTION_PAUSE), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 2, Intent(this, RecordingService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = "${StorageHelper.formatDuration(s.elapsedSeconds)} • ${StorageHelper.formatBytes(s.bytesDownloaded)} • ${StorageHelper.formatBytes(s.speedBytesPerSec)}/s"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("${s.statusText}: ${s.channelName}")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, if (s.isPaused) "Reanudar" else "Pausar", toggle)
            .addAction(0, "Detener", stop)
            .build()
    }

    private fun updateNotification() = getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())

    private fun updateDoneNotification() {
        val s = _state.value
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(s.statusText)
            .setContentText("${s.outputFileName} • ${StorageHelper.formatBytes(s.bytesDownloaded)}")
            .setAutoCancel(true).setContentIntent(open).build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)
    }

    override fun onDestroy() {
        isCancelled.set(true); PythonBridge.requestStop(this)
        try { activeProcess?.destroy() } catch (_: Exception) {}
        releaseLocks(); recordJob?.cancel(); serviceScope.cancel(); super.onDestroy()
    }

        data class StartRequest(
        val stream: StreamQuality,
        val engine: RecordEngine,
        val startMode: StartMode,
        val remuxToMp4: Boolean,
        val maxRetries: Int,
        val forceAllowUnverified: Boolean = false
    )

    companion object {
        private const val CHANNEL_ID = "stream_recorder_channel"
        private const val NOTIF_ID = 1001
        const val ACTION_START = "com.personal.streamrecorder.START"
        const val ACTION_PAUSE = "com.personal.streamrecorder.PAUSE"
        const val ACTION_RESUME = "com.personal.streamrecorder.RESUME"
        const val ACTION_STOP = "com.personal.streamrecorder.STOP"
        private val _state = MutableStateFlow(RecordingUiState())
        val state: StateFlow<RecordingUiState> = _state.asStateFlow()
        @Volatile private var pendingRequest: StartRequest? = null

        fun start(context: Context, req: StartRequest) {
            pendingRequest = req
            val i = Intent(context, RecordingService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i) else context.startService(i)
        }
        fun pause(context: Context) { context.startService(Intent(context, RecordingService::class.java).setAction(ACTION_PAUSE)) }
        fun resume(context: Context) { context.startService(Intent(context, RecordingService::class.java).setAction(ACTION_RESUME)) }
        fun stop(context: Context) { context.startService(Intent(context, RecordingService::class.java).setAction(ACTION_STOP)) }
        fun clearLogs() {
    _state.update { it.copy(logs = emptyList(), lastError = "") }
        }
    }
}

