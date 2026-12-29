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

        // Bloqueo estricto de seguridad para TikTok: nunca grabar sin coincidencia y is_live=true
        if (isTikTok) {
            val exp = req.stream.expectedUser.trim().lowercase()
            val res = req.stream.resolvedUser.trim().lowercase()
            if (!req.stream.isLive || exp.isBlank() || exp != res) {
                val err = "Ese usuario no está en vivo o TikTok redirigió a otro live"
                _state.value = RecordingUiState(
                    statusText = "Abortado",
                    lastError = err,
                    expectedUser = exp,
                    resolvedUser = res,
                    roomId = req.stream.roomId,
                    streamTitle = req.stream.titleHint,
                    logs = listOf("[1/5] Entrada: $pageUrl", "[2/5] ABORTADO: $err (esperado=@$exp, resuelto=@$res, is_live=${req.stream.isLive})")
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
        val rawExt = req.stream.format.ext
        val targetDisplay = if (req.remuxToMp4) "$baseName.mp4" else "$baseName.$rawExt"

        val initLogs = mutableListOf(
            "[1/5] Entrada: $pageUrl",
            "[2/5] Datos: esperado=@${req.stream.expectedUser.ifBlank { "-" }} resuelto=@${req.stream.resolvedUser.ifBlank { channel }} room_id=${req.stream.roomId.ifBlank { "-" }} título='${req.stream.titleHint}' is_live=${req.stream.isLive}",
            "[3/5] Motor=${currentEngine.label} → URL=${req.stream.url.take(120)}"
        )

        _state.value = RecordingUiState(
            isRecording = true,
            statusText = "Iniciando...",
            channelName = channel,
            qualityLabel = req.stream.displayQuality,
            activeEngine = currentEngine.label,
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

            try {
                _state.update { it.copy(statusText = "Grabando (${currentEngine.label})") }
                updateNotification()

                when (currentEngine) {
                    RecordEngine.N_M3U8DL_RE -> {
                        appendLog("[3/5] Entregando m3u8 validado a N_m3u8DL-RE")
                        val cmd = BinaryTools.buildNm3u8dlReCommand(this@RecordingService, req.stream, tempDir, baseName, req.maxRetries)
                        recordedFile = runExternalProcess(cmd, tempDir, baseName, startedMs) ?: tempRaw
                    }
                    RecordEngine.FFMPEG -> {
                        val cmd = BinaryTools.buildFfmpegRecordCommand(this@RecordingService, req.stream, tempRaw)
                        runExternalProcess(cmd, tempDir, baseName, startedMs, directFile = tempRaw)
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
                        appendLog("Aviso: usando respaldo OkHttp Nativo")
                        val native = NativeRecorder(
                            maxRetries = req.maxRetries, isPaused = isPaused, isCancelled = isCancelled,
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
                    throw IllegalStateException("No se capturaron datos de video válidos")
                }

                var finalToSave = recordedFile
                var finalName = recordedFile.name
                var isFallbackRaw = false
                var isCorrupted = false
                var corruptedReason = ""

                // [4/5] Remux real con FFmpeg (NUNCA renombrar .ts a .mp4)
                if (req.remuxToMp4 && !recordedFile.name.endsWith(".mp4", true)) {
                    _state.update { it.copy(isRemuxing = true, statusText = "Remuxeando con FFmpeg...") }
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

                // [5/5] Verificación real con ffprobe (duración, video y audio)
                val probe = BinaryTools.verifyWithFfprobe(this@RecordingService, finalToSave) { appendLog("[5/5] $it") }
                if (probe.available && !probe.ok) {
                    isCorrupted = true
                    corruptedReason = if (corruptedReason.isBlank()) probe.reason else "$corruptedReason | ${probe.reason}"
                    appendLog("[5/5] Marcada como DAÑADA: $corruptedReason")
                }

                // Miniatura desde el primer frame REAL del archivo guardado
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
                        statusText = when {
                            isCorrupted -> "Dañada: $corruptedReason"
                            isFallbackRaw -> "Guardado original ($finalName)"
                            else -> "Guardado y verificado ($finalName)"
                        }
                    )
                }
            } catch (e: Exception) {
                appendLog("ERROR: ${e.message}")
                _state.update {
                    it.copy(isRecording = false, isPaused = false, isRemuxing = false, isCorrupted = true, corruptedReason = e.message.orEmpty(), statusText = "Error en grabación", lastError = e.message.orEmpty())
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

    private fun pyListener() = object : PythonProgressListener {
        override fun onProgress(bytes: Long, speedBytesPerSec: Long, elapsedSec: Long, retries: Int) {
            _state.update { it.copy(bytesDownloaded = bytes, speedBytesPerSec = speedBytesPerSec, elapsedSeconds = elapsedSec, retriesCount = retries) }
            updateNotification()
        }
        override fun onLog(message: String) = appendLog(message)
    }

    private fun runExternalProcess(cmd: List<String>, saveDir: File, baseName: String, startedMs: Long, directFile: File? = null): File? {
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        activeProcess = proc
        val monitor = serviceScope.launch {
            var lastBytes = 0L
            var lastTime = System.currentTimeMillis()
            while (!isCancelled.get() && proc.isAlive) {
                val f = directFile ?: saveDir.listFiles()?.firstOrNull { it.isFile && it.name.startsWith(baseName) }
                val bytes = f?.length() ?: 0L
                val now = System.currentTimeMillis()
                val dt = ((now - lastTime) / 1000.0).coerceAtLeast(0.5)
                val speed = ((bytes - lastBytes).coerceAtLeast(0L) / dt).toLong()
                lastBytes = bytes; lastTime = now
                _state.update { it.copy(bytesDownloaded = bytes, speedBytesPerSec = speed, elapsedSeconds = ((now - startedMs) / 1000L).coerceAtLeast(0L)) }
                updateNotification()
                kotlinx.coroutines.delay(1000L)
            }
        }
        val reader = BufferedReader(InputStreamReader(proc.inputStream))
        var line: String?
        while (reader.readLine().also { line = it } != null) {
            val l = line!!.trim()
            if (l.isNotEmpty() && (l.contains("ERR", true) || l.contains("WARN", true) || l.contains("KB/s", true) || l.contains("MB/s", true))) {
                appendLog(l.take(140))
            }
        }
        if (!proc.waitFor(12, TimeUnit.SECONDS)) proc.destroyForcibly()
        monitor.cancel()
        return directFile ?: saveDir.listFiles()?.filter { it.isFile && it.name.startsWith(baseName) }?.maxByOrNull { it.length() }
    }

    private fun resolveEngine(requested: RecordEngine, stream: StreamQuality): RecordEngine {
        return when (requested) {
            RecordEngine.N_M3U8DL_RE -> if (BinaryTools.isNm3u8dlReAvailable(this)) requested else {
                appendLog("Aviso: N_m3u8DL-RE no empaquetado; usando respaldo")
                if (BinaryTools.isFfmpegAvailable(this)) RecordEngine.FFMPEG else RecordEngine.NATIVE_OKHTTP
            }
            RecordEngine.FFMPEG -> if (BinaryTools.isFfmpegAvailable(this)) requested else RecordEngine.NATIVE_OKHTTP
            RecordEngine.AUTO -> when {
                (stream.format == StreamFormat.HLS || stream.format == StreamFormat.DASH) && BinaryTools.isNm3u8dlReAvailable(this) -> RecordEngine.N_M3U8DL_RE
                BinaryTools.isFfmpegAvailable(this) -> RecordEngine.FFMPEG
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
        _state.update { s -> s.copy(logs = (s.logs + msg).takeLast(50)) }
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
            .setAutoCancel(true)
            .setContentIntent(open).build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)
    }
        override fun onDestroy() {
        isCancelled.set(true); PythonBridge.requestStop(this)
        try { activeProcess?.destroy() } catch (_: Exception) {}
        releaseLocks(); recordJob?.cancel(); serviceScope.cancel(); super.onDestroy()
    }

    data class StartRequest(val stream: StreamQuality, val engine: RecordEngine, val remuxToMp4: Boolean, val maxRetries: Int)

    companion object {
        private const val CHANNEL_ID = "stream_recorder_channel"
        private const val

                NOTIF_ID = 1001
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
    }
}
        
