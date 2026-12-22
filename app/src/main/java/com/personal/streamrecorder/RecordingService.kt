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

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val req = pendingRequest ?: return START_NOT_STICKY
                pendingRequest = null
                startRecording(req)
            }
            ACTION_PAUSE -> {
                isPaused.set(true)
                PythonBridge.setPaused(this, true)
                _state.update { it.copy(isPaused = true, statusText = "Pausado") }
                appendLog("Grabacion pausada")
                updateNotification()
            }
            ACTION_RESUME -> {
                isPaused.set(false)
                PythonBridge.setPaused(this, false)
                _state.update { it.copy(isPaused = false, statusText = "Grabando") }
                appendLog("Grabacion reanudada")
                updateNotification()
            }
            ACTION_STOP -> {
                stopActiveRecording()
            }
        }
        return START_NOT_STICKY
    }

    private fun startRecording(req: StartRequest) {
        if (_state.value.isRecording) {
            appendLog("Ya hay una grabacion activa")
            return
        }
        isPaused.set(false)
        isCancelled.set(false)
        currentEngine = resolveEngine(req.engine, req.stream)

        val channel = req.stream.channelHint.ifBlank {
            StorageHelper.inferChannelFromUrl(req.stream.pageUrl.ifBlank { req.stream.url })
        }
        val baseName = StorageHelper.buildBaseFileName(channel, req.stream.label)
        val rawExt = req.stream.format.ext
        val targetDisplay = if (req.remuxToMp4) "$baseName.mp4" else "$baseName.$rawExt"

        _state.value = RecordingUiState(
            isRecording = true,
            isPaused = false,
            statusText = "Iniciando...",
            channelName = channel,
            qualityLabel = req.stream.displayQuality,
            activeEngine = currentEngine.label,
            outputFileName = targetDisplay,
            maxRetries = req.maxRetries,
            logs = listOf("Motor seleccionado: ${currentEngine.label}", "Destino: Download/StreamRecorder/$targetDisplay")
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
                        val cmd = BinaryTools.buildNm3u8dlReCommand(
                            this@RecordingService, req.stream, tempDir, baseName, req.maxRetries
                        )
                        recordedFile = runExternalProcess(cmd, tempDir, baseName, startedMs) ?: tempRaw
                    }
                    RecordEngine.FFMPEG -> {
                        val cmd = BinaryTools.buildFfmpegRecordCommand(this@RecordingService, req.stream, tempRaw)
                        runExternalProcess(cmd, tempDir, baseName, startedMs, directFile = tempRaw)
                        recordedFile = tempRaw
                    }
                    RecordEngine.STREAMLINK -> {
                        val res = PythonBridge.recordWithStreamlink(
                            this@RecordingService,
                            req.stream,
                            tempRaw.absolutePath,
                            object : PythonProgressListener {
                                override fun onProgress(bytes: Long, speedBytesPerSec: Long, elapsedSec: Long, retries: Int) {
                                    _state.update {
                                        it.copy(
                                            bytesDownloaded = bytes,
                                            speedBytesPerSec = speedBytesPerSec,
                                            elapsedSeconds = elapsedSec,
                                            retriesCount = retries
                                        )
                                    }
                                    updateNotification()
                                }

                                override fun onLog(message: String) = appendLog(message)
                            }
                        )
                        appendLog("Streamlink fin: ok=${res.first} ${res.second}")
                        recordedFile = File(res.second).takeIf { it.exists() } ?: tempRaw
                    }
                    RecordEngine.YT_DLP -> {
                        val res = PythonBridge.recordWithYtDlp(
                            this@RecordingService,
                            req.stream,
                            tempRaw.absolutePath,
                            object : PythonProgressListener {
                                override fun onProgress(bytes: Long, speedBytesPerSec: Long, elapsedSec: Long, retries: Int) {
                                    _state.update {
                                        it.copy(
                                            bytesDownloaded = bytes,
                                            speedBytesPerSec = speedBytesPerSec,
                                            elapsedSeconds = elapsedSec,
                                            retriesCount = retries
                                        )
                                    }
                                    updateNotification()
                                }

                                override fun onLog(message: String) = appendLog(message)
                            }
                        )
                        appendLog("yt-dlp fin: ok=${res.first} ${res.second}")
                        recordedFile = File(res.second).takeIf { it.exists() } ?: tempRaw
                    }
                    else -> {
                        val native = NativeRecorder(
                            maxRetries = req.maxRetries,
                            isPaused = isPaused,
                            isCancelled = isCancelled,
                            onProgress = { bytes, speed, elapsedSec, segs, retries ->
                                _state.update {
                                    it.copy(
                                        bytesDownloaded = bytes,
                                        speedBytesPerSec = speed,
                                        elapsedSeconds = elapsedSec,
                                        segmentsCount = segs,
                                        retriesCount = retries
                                    )
                                }
                                updateNotification()
                            },
                            onLog = { appendLog(it) }
                        )
                        if (req.stream.format == StreamFormat.HLS) {
                            native.recordHls(req.stream, tempRaw)
                        } else {
                            native.recordDirectStream(req.stream, tempRaw)
                        }
                        recordedFile = tempRaw
                    }
                }

                if (!recordedFile.exists() || recordedFile.length() == 0L) {
                    throw IllegalStateException("No se capturaron datos de video")
                }

                var finalToSave = recordedFile
                var finalName = recordedFile.name
                var isFallbackRaw = false

                if (req.remuxToMp4 && !recordedFile.name.endsWith(".mp4", true)) {
                    _state.update { it.copy(isRemuxing = true, statusText = "Convirtiendo a MP4 sin recodificar...") }
                    updateNotification()

                    val okFfmpeg = BinaryTools.remuxToMp4WithFfmpeg(
                        this@RecordingService, recordedFile, tempMp4
                    ) { appendLog(it) }

                    val okRemux = if (okFfmpeg) true else {
                        appendLog("Probando respaldo MediaExtractor/MediaMuxer...")
                        MediaRemuxer.remuxToMp4(recordedFile, tempMp4) { appendLog(it) }
                    }

                    if (okRemux && tempMp4.exists() && tempMp4.length() > 1024L) {
                        finalToSave = tempMp4
                        finalName = "$baseName.mp4"
                        recordedFile.delete()
                    } else {
                        isFallbackRaw = true
                        finalName = "$baseName.${recordedFile.extension.ifBlank { rawExt }}"
                        appendLog("Conversion fallida: guardando original $finalName para no perder la grabacion")
                    }
                }

                val savedUri = StorageHelper.saveToDownloads(this@RecordingService, finalToSave, finalName)
                val finalSize = finalToSave.length()
                val durationSec = ((System.currentTimeMillis() - startedMs) / 1000L).coerceAtLeast(1L)

                StorageHelper.addRecordingHistory(
                    this@RecordingService,
                    RecordingHistoryItem(
                        fileName = finalName,
                        savedUri = savedUri,
                        sourceUrl = req.stream.pageUrl.ifBlank { req.stream.url },
                        channel = channel,
                        quality = req.stream.label,
                        sizeBytes = finalSize,
                        durationSec = durationSec,
                        engine = currentEngine.label,
                        timestamp = System.currentTimeMillis(),
                        isFallbackRaw = isFallbackRaw
                    )
                )

                finalToSave.delete()
                appendLog("Guardado: Download/StreamRecorder/$finalName (${StorageHelper.formatBytes(finalSize)})")
                _state.update {
                    it.copy(
                        isRecording = false,
                        isPaused = false,
                        isRemuxing = false,
                        outputFileName = finalName,
                        bytesDownloaded = finalSize,
                        elapsedSeconds = durationSec,
                        speedBytesPerSec = 0L,
                        lastSavedUri = savedUri,
                        statusText = if (isFallbackRaw) "Guardado original ($finalName)" else "Guardado OK ($finalName)"
                    )
                }
            } catch (e: Exception) {
                appendLog("ERROR: ${e.message}")
                _state.update {
                    it.copy(
                        isRecording = false,
                        isPaused = false,
                        isRemuxing = false,
                        statusText = "Error en grabacion",
                        lastError = e.message.orEmpty()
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

    private fun runExternalProcess(
        cmd: List<String>,
        saveDir: File,
        baseName: String,
        startedMs: Long,
        directFile: File? = null
    ): File? {
        appendLog("Ejecutando: ${cmd.firstOrNull()?.substringAfterLast('/')}")
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        activeProcess = proc

        val monitor = serviceScope.launch {
            var lastBytes = 0L
            var lastTime = System.currentTimeMillis()
            while (!isCancelled.get() && proc.isAlive) {
                val f = directFile ?: saveDir.listFiles()?.firstOrNull {
                    it.isFile && it.name.startsWith(baseName)
                }
                val bytes = f?.length() ?: 0L
                val now = System.currentTimeMillis()
                val dt = ((now - lastTime) / 1000.0).coerceAtLeast(0.5)
                val speed = ((bytes - lastBytes).coerceAtLeast(0L) / dt).toLong()
                lastBytes = bytes
                lastTime = now
                _state.update {
                    it.copy(
                        bytesDownloaded = bytes,
                        speedBytesPerSec = speed,
                        elapsedSeconds = ((now - startedMs) / 1000L).coerceAtLeast(0L)
                    )
                }
                updateNotification()
                kotlinx.coroutines.delay(1000L)
            }
        }

        val reader = BufferedReader(InputStreamReader(proc.inputStream))
        var line: String?
        while (reader.readLine().also { line = it } != null) {
            val l = line!!.trim()
            if (l.isNotEmpty() && (l.contains("ERR", true) || l.contains("WARN", true) || l.contains("KB/s", true) || l.contains("MB/s", true) || l.contains("Live", true))) {
                appendLog(l.take(140))
            }
        }

        try {
            proc.waitFor()
        } catch (_: InterruptedException) {
            proc.destroy()
        }
        monitor.cancel()

        return directFile ?: saveDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith(baseName) }
            ?.maxByOrNull { it.length() }
    }

    private fun resolveEngine(requested: RecordEngine, stream: StreamQuality): RecordEngine {
        return when (requested) {
            RecordEngine.N_M3U8DL_RE -> if (BinaryTools.isNm3u8dlReAvailable(this)) requested else RecordEngine.NATIVE_OKHTTP
            RecordEngine.FFMPEG -> if (BinaryTools.isFfmpegAvailable(this)) requested else RecordEngine.NATIVE_OKHTTP
            RecordEngine.STREAMLINK -> requested
            RecordEngine.YT_DLP -> requested
            RecordEngine.NATIVE_OKHTTP -> requested
            RecordEngine.AUTO -> when {
                stream.source == StreamSource.STREAMLINK -> RecordEngine.STREAMLINK
                stream.source == StreamSource.YT_DLP && stream.format == StreamFormat.DASH -> RecordEngine.YT_DLP
                (stream.format == StreamFormat.HLS || stream.format == StreamFormat.DASH) &&
                    BinaryTools.isNm3u8dlReAvailable(this) -> RecordEngine.N_M3U8DL_RE
                stream.format == StreamFormat.FLV && BinaryTools.isFfmpegAvailable(this) -> RecordEngine.FFMPEG
                else -> RecordEngine.NATIVE_OKHTTP
            }
        }
    }

    private fun stopActiveRecording() {
        isCancelled.set(true)
        isPaused.set(false)
        appendLog("Deteniendo grabacion y finalizando archivo...")
        _state.update { it.copy(statusText = "Deteniendo...") }
        PythonBridge.requestStop(this)
        try {
            activeProcess?.destroy()
        } catch (_: Exception) {
        }
        updateNotification()
    }

    private fun appendLog(msg: String) {
        _state.update { s ->
            val updated = (s.logs + msg).takeLast(40)
            s.copy(logs = updated)
        }
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StreamRecorder::RecLock").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "StreamRecorder::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        wifiLock = null
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Grabaciones en vivo",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Estado persistente de grabacion de streams"
        }
        nm.createNotificationChannel(ch)
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val s = _state.value
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val toggleActionIntent = PendingIntent.getService(
            this, 1,
            Intent(this, RecordingService::class.java).setAction(if (s.isPaused) ACTION_RESUME else ACTION_PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopActionIntent = PendingIntent.getService(
            this, 2,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = "${StorageHelper.formatDuration(s.elapsedSeconds)} • ${StorageHelper.formatBytes(s.bytesDownloaded)} • ${StorageHelper.formatBytes(s.speedBytesPerSec)}/s"
        return NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("${s.statusText}: ${s.channelName}")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                0,
                if (s.isPaused) "Reanudar" else "Pausar",
                toggleActionIntent
            )
            .addAction(0, "Detener", stopActionIntent)
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun updateDoneNotification() {
        val s = _state.value
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(s.statusText)
            .setContentText("${s.outputFileName} • ${StorageHelper.formatBytes(s.bytesDownloaded)}")
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)
    }

    override fun onDestroy() {
        isCancelled.set(true)
        PythonBridge.requestStop(this)
        try {
            activeProcess?.destroy()
        } catch (_: Exception) {
        }
        releaseLocks()
        recordJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    data class StartRequest(
        val stream: StreamQuality,
        val engine: RecordEngine,
        val remuxToMp4: Boolean,
        val maxRetries: Int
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

        @Volatile
        private var pendingRequest: StartRequest? = null

        fun start(context: Context, req: StartRequest) {
            pendingRequest = req
            val i = Intent(context, RecordingService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        fun pause(context: Context) {
            context.startService(Intent(context, RecordingService::class.java).setAction(ACTION_PAUSE))
        }

        fun resume(context: Context) {
            context.startService(Intent(context, RecordingService::class.java).setAction(ACTION_RESUME))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, RecordingService::class.java).setAction(ACTION_STOP))
        }
    }
}

     
