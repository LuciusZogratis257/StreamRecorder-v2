package com.personal.streamrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RecordingService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeSessions = ConcurrentHashMap<String, SessionRuntime>()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private class SessionRuntime(
        val id: String,
        val isPaused: AtomicBoolean = AtomicBoolean(false),
        val isCancelled: AtomicBoolean = AtomicBoolean(false),
        @Volatile var activeProcess: Process? = null,
        @Volatile var recordJob: Job? = null,
        @Volatile var currentEngine: RecordEngine = RecordEngine.NATIVE_OKHTTP
    )

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val targetId = intent?.getStringExtra(EXTRA_SESSION_ID) ?: _selectedSessionId.value
        when (intent?.action) {
            ACTION_START -> {
                var startedAny = false
                while (true) {
                    val req = pendingQueue.poll() ?: break
                    startRecording(req)
                    startedAny = true
                }
                if (!startedAny && activeSessions.isEmpty()) {
                    stopSelfIfIdle()
                }
            }
            ACTION_PAUSE -> {
                val rt = activeSessions[targetId] ?: return START_NOT_STICKY
                rt.isPaused.set(true)
                PythonBridge.setPaused(this, true, rt.id)
                updateSession(rt.id) { it.copy(isPaused = true, statusText = "Pausado") }
                appendLog(rt.id, "Grabación pausada")
                updateNotification()
            }
            ACTION_RESUME -> {
                val rt = activeSessions[targetId] ?: return START_NOT_STICKY
                rt.isPaused.set(false)
                PythonBridge.setPaused(this, false, rt.id)
                updateSession(rt.id) { it.copy(isPaused = false, statusText = "Grabando") }
                appendLog(rt.id, "Grabación reanudada")
                updateNotification()
            }
            ACTION_STOP -> stopSession(targetId)
            ACTION_STOP_ALL -> {
                activeSessions.keys.toList().forEach { stopSession(it) }
            }
        }
        return START_NOT_STICKY
    }

    private fun startRecording(req: StartRequest) {
        val pageUrl = req.stream.pageUrl.ifBlank { req.stream.url }
        val isTikTok = pageUrl.contains("tiktok.com", ignoreCase = true)
        val sessionId = "rec_${UUID.randomUUID().toString().take(8)}"
        val engineDecision = resolveEngineDecision(req.engine, req.stream)
        var currentEngine = engineDecision.engine

        val channelRaw = req.stream.resolvedUser.ifBlank {
            req.stream.channelHint.ifBlank { StorageHelper.inferChannelFromUrl(pageUrl) }
        }.removePrefix("@")
        val modeShort = if (req.startMode == StartMode.FROM_START) "desde el inicio" else "desde ahora"
        val stamp = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date())
        var engineLabel = engineDisplayLabel(currentEngine)
        val targetLabel = if (isTikTok) {
            val u = req.stream.resolvedUser.ifBlank { req.stream.expectedUser.ifBlank { channelRaw } }.removePrefix("@")
            "@${u.ifBlank { "usuario" }}"
        } else {
            pageUrl.removePrefix("https://").removePrefix("http://").removePrefix("www.").take(50)
        }
        val header = "=== $stamp | $engineLabel | $modeShort | $targetLabel ==="

        val streamHost = req.stream.domain.ifBlank {
            try { Uri.parse(req.stream.url).host.orEmpty() } catch (_: Exception) { "" }
        }.ifBlank { "-" }
        val streamType = when (req.stream.format) {
            StreamFormat.FLV -> "flv"
            StreamFormat.HLS -> "hls"
            StreamFormat.DASH -> "dash"
            StreamFormat.HTTP -> "http"
        }

        if (isTikTok) {
            val exp = req.stream.expectedUser.trim().removePrefix("@").lowercase()
            val res = req.stream.resolvedUser.trim().removePrefix("@").lowercase()
            val fromWebView = req.stream.source != StreamSource.YT_DLP &&
                (req.stream.format == StreamFormat.HLS || req.stream.format == StreamFormat.FLV)
            val realRedirect = res.isNotBlank() && exp.isNotBlank() && res != exp

            if (realRedirect && !fromWebView && !req.forceAllowUnverified) {
                val err = "TikTok redirigió a otro live (@$res ≠ @$exp)"
                val failLogs = buildList {
                    add(header)
                    add("[1/5] Página actual: $pageUrl")
                    add("[2/5] Datos: esperado=@${exp.ifBlank { "-" }} resuelto=@${res.ifBlank { "-" }} room_id=${req.stream.roomId.ifBlank { "-" }} host=$streamHost tipo=$streamType")
                    add("[3/5] Motor=$engineLabel • Motivo=${engineDecision.reason}")
                    if (req.rawValidationLog.isNotBlank()) add("AVISO RAW: ${req.rawValidationLog.take(500)}")
                    add("ERROR: $err")
                }.map { LogSanitizer.mask(it) }
                putSessionState(
                    RecordingUiState(
                        sessionId = sessionId,
                        sourceUrl = pageUrl,
                        statusText = "Abortado",
                        channelName = channelRaw,
                        activeEngine = engineLabel,
                        startModeLabel = req.startMode.label,
                        lastError = err,
                        expectedUser = exp,
                        resolvedUser = res,
                        roomId = req.stream.roomId,
                        streamTitle = req.stream.titleHint,
                        logs = failLogs
                    ),
                    selectIt = true
                )
                stopSelfIfIdle()
                return
            }
            if (!req.stream.isLive && !req.forceAllowUnverified && !fromWebView) {
                val err = "No pude verificar si @$exp está en vivo (usa WebView o 'Grabar de todas formas')"
                val failLogs = buildList {
                    add(header)
                    add("[1/5] Página actual: $pageUrl")
                    add("[2/5] Datos: esperado=@${exp.ifBlank { "-" }} resuelto=@${res.ifBlank { "-" }} room_id=${req.stream.roomId.ifBlank { "-" }} host=$streamHost tipo=$streamType")
                    add("[3/5] Motor=$engineLabel • Motivo=${engineDecision.reason}")
                    if (req.rawValidationLog.isNotBlank()) add("AVISO RAW: ${req.rawValidationLog.take(500)}")
                    add("ERROR: $err")
                }.map { LogSanitizer.mask(it) }
                putSessionState(
                    RecordingUiState(
                        sessionId = sessionId,
                        sourceUrl = pageUrl,
                        statusText = "Sin verificar",
                        channelName = channelRaw,
                        activeEngine = engineLabel,
                        startModeLabel = req.startMode.label,
                        lastError = err,
                        expectedUser = exp,
                        resolvedUser = res,
                        roomId = req.stream.roomId,
                        streamTitle = req.stream.titleHint,
                        logs = failLogs
                    ),
                    selectIt = true
                )
                stopSelfIfIdle()
                return
            }
        }

        val rt = SessionRuntime(id = sessionId, currentEngine = currentEngine)
        activeSessions[sessionId] = rt

        val baseName = StorageHelper.buildBaseFileName(channelRaw, req.stream.label)
        val rawExt = if (req.stream.format == StreamFormat.FLV) "flv" else "ts"
        val targetDisplay = if (req.remuxToMp4) "$baseName.mp4" else "$baseName.$rawExt"

        val initLogs = mutableListOf(
            header,
            "[1/5] Página actual: $pageUrl",
            "[2/5] Datos: esperado=@${req.stream.expectedUser.removePrefix("@").ifBlank { "-" }} resuelto=@${req.stream.resolvedUser.removePrefix("@").ifBlank { channelRaw }} room_id=${req.stream.roomId.ifBlank { "-" }} is_live=${req.stream.isLive} res=${req.stream.resolution.ifBlank { "-" }} calidad=${req.stream.displayQuality}",
            "[3/5] Stream: host=$streamHost • tipo=$streamType • fuente=${req.stream.source.label}",
            "[3/5] Modo=${req.startMode.logValue} • Motor=$engineLabel • Motivo=${engineDecision.reason}"
        )
        if (req.engine == RecordEngine.FFMPEG && currentEngine != RecordEngine.FFMPEG) {
            initLogs.add("AVISO: FFmpeg no disponible; usando ${currentEngine.label}")
        }
        if (isTikTok && (!req.stream.isLive || req.forceAllowUnverified)) {
            initLogs.add("AVISO: grabación iniciada sin verificación completa de yt-dlp (WebView / override)")
        }
        if (req.rawValidationLog.isNotBlank()) {
            initLogs.add("AVISO RAW: ${req.rawValidationLog.take(500)}")
        }
        val maskedInitLogs = initLogs.map { LogSanitizer.mask(it) }

        val initialState = RecordingUiState(
            sessionId = sessionId,
            sourceUrl = pageUrl,
            isRecording = true,
            statusText = "Iniciando...",
            channelName = channelRaw,
            qualityLabel = req.stream.displayQuality,
            activeEngine = engineLabel,
            startModeLabel = req.startMode.label,
            outputFileName = targetDisplay,
            expectedUser = req.stream.expectedUser.removePrefix("@"),
            resolvedUser = req.stream.resolvedUser.removePrefix("@").ifBlank { channelRaw },
            roomId = req.stream.roomId,
            streamTitle = req.stream.titleHint,
            maxRetries = req.maxRetries,
            lastError = "",
            logs = maskedInitLogs
        )
        putSessionState(initialState, selectIt = true)

        startForegroundCompat(buildNotification())
        acquireLocks()

        rt.recordJob = serviceScope.launch {
            val tempDir = StorageHelper.getTempDir(this@RecordingService)
            val tempRaw = File(tempDir, "$baseName.$rawExt")
            val tempMp4 = File(tempDir, "$baseName.mp4")
            var recordedFile: File = tempRaw
            val startedMs = System.currentTimeMillis()
            var lastFfmpegExit = -1
            var lastStderrLine = ""
            var lastEngineError = ""

            try {
                updateSession(sessionId) {
                    it.copy(statusText = "Grabando ($engineLabel • ${req.startMode.logValue})")
                }
                updateNotification()

                fun runNativeRecorder() {
                    val native = NativeRecorder(
                        maxRetries = req.maxRetries,
                        startMode = req.startMode,
                        isPaused = rt.isPaused,
                        isCancelled = rt.isCancelled,
                        onProgress = { b, sp, el, sg, retries ->
                            updateSession(sessionId) {
                                it.copy(bytesDownloaded = b, speedBytesPerSec = sp, elapsedSeconds = el, segmentsCount = sg, retriesCount = retries)
                            }
                            updateNotification()
                        },
                        onLog = { appendLog(sessionId, it) }
                    )
                    if (req.stream.format == StreamFormat.HLS) native.recordHls(req.stream, tempRaw)
                    else native.recordDirectStream(req.stream, tempRaw)
                }

                var fallbackToNative = false
                var fallbackSourceLabel = ""
                var fallbackTriggerDetail = ""

                when (currentEngine) {
                    RecordEngine.FFMPEG -> {
                        var attempt = 0
                        while (!rt.isCancelled.get() && attempt < req.maxRetries) {
                            attempt++
                            val cmd = BinaryTools.buildFfmpegRecordCommand(this@RecordingService, req.stream, tempRaw, req.startMode)
                            if (attempt == 1) {
                                appendLog(sessionId, "[FFMPEG CMD] ${BinaryTools.formatCommandForLog(cmd)}")
                            } else {
                                appendLog(sessionId, "[FFMPEG] Reintento $attempt/${req.maxRetries}...")
                            }
                            updateSession(sessionId) {
                                it.copy(
                                    retriesCount = attempt - 1,
                                    statusText = if (attempt == 1) "Grabando (FFmpeg → .$rawExt)" else "Reintento FFmpeg $attempt/${req.maxRetries}"
                                )
                            }
                            updateNotification()

                            val res = runExternalProcess(rt, cmd, tempRaw, startedMs, tag = "FFMPEG")
                            lastFfmpegExit = res.exitCode
                            lastStderrLine = res.lastLine
                            val sizeNow = if (tempRaw.exists()) tempRaw.length() else 0L
                            appendLog(sessionId, "[FFMPEG] exitCode=${res.exitCode} • tamaño=${StorageHelper.formatBytes(sizeNow)}")

                            if (rt.isCancelled.get()) break
                            if (res.exitCode == 0 && sizeNow > 1024L) break

                            if (res.protocolNotFound || isFfmpegProtocolOrExit8Error(res.lastLine, res.exitCode)) {
                                fallbackToNative = true
                                fallbackSourceLabel = "FFmpeg"
                                fallbackTriggerDetail = if (res.exitCode == 8) "exitCode=8" else "Protocol not found"
                                break
                            }

                            updateSession(sessionId) { it.copy(retriesCount = attempt) }
                            updateNotification()

                            if (sizeNow > 1024L) {
                                appendLog(sessionId, "[FFMPEG] Se cortó con ${StorageHelper.formatBytes(sizeNow)} guardados; conservando .$rawExt")
                                break
                            }
                            if (attempt < req.maxRetries) {
                                val waitMs = (1500L * attempt).coerceAtMost(8000L)
                                appendLog(sessionId, "[FFMPEG] Error o 0 B (code=${res.exitCode}). Esperando ${waitMs / 1000}s...")
                                var slept = 0L
                                while (slept < waitMs && !rt.isCancelled.get()) {
                                    delay(250L)
                                    slept += 250L
                                }
                            }
                        }
                        recordedFile = tempRaw
                    }
                    RecordEngine.STREAMLINK -> {
                        val res = PythonBridge.recordWithStreamlink(this@RecordingService, req.stream, tempRaw.absolutePath, pyListener(sessionId), sessionId)
                        if (!res.first) lastEngineError = res.second
                        appendLog(sessionId, "Streamlink fin: ok=${res.first} ${res.second}")
                        if (!res.first && !rt.isCancelled.get() && isFfmpegProtocolOrExit8Error(res.second)) {
                            fallbackToNative = true
                            fallbackSourceLabel = "Streamlink"
                            fallbackTriggerDetail = res.second.take(180)
                        } else {
                            recordedFile = File(res.second).takeIf { res.first && it.exists() } ?: tempRaw
                        }
                    }
                    RecordEngine.YT_DLP -> {
                        val res = PythonBridge.recordWithYtDlp(this@RecordingService, req.stream, tempRaw.absolutePath, pyListener(sessionId), sessionId)
                        if (!res.first) lastEngineError = res.second
                        appendLog(sessionId, "yt-dlp fin: ok=${res.first} ${res.second}")
                        if (!res.first && !rt.isCancelled.get() && isFfmpegProtocolOrExit8Error(res.second)) {
                            fallbackToNative = true
                            fallbackSourceLabel = engineLabel
                            fallbackTriggerDetail = res.second.take(180)
                        } else {
                            recordedFile = File(res.second).takeIf { res.first && it.exists() } ?: tempRaw
                        }
                    }
                    else -> {
                        runNativeRecorder()
                        recordedFile = tempRaw
                    }
                }

                if (fallbackToNative && !rt.isCancelled.get()) {
                    appendLog(
                        sessionId,
                        "AVISO: $fallbackSourceLabel devolvió '$fallbackTriggerDetail' (FFmpeg sin soporte HTTPS); sin reintentos, fallback inmediato a OkHttp Nativo"
                    )
                    lastEngineError = ""
                    currentEngine = RecordEngine.NATIVE_OKHTTP
                    rt.currentEngine = RecordEngine.NATIVE_OKHTTP
                    engineLabel = engineDisplayLabel(RecordEngine.NATIVE_OKHTTP)
                    if (tempRaw.exists() && tempRaw.length() < 1024L) tempRaw.delete()
                    File("${tempRaw.absolutePath}.part").takeIf { it.exists() }?.delete()
                    updateSession(sessionId) {
                        it.copy(
                            activeEngine = engineLabel,
                            retriesCount = 0,
                            statusText = "Grabando ($engineLabel • fallback)"
                        )
                    }
                    updateNotification()
                    runNativeRecorder()
                    recordedFile = tempRaw
                }

                if (!recordedFile.exists() || recordedFile.length() < 1024L) {
                    val detail = when {
                        lastEngineError.isNotBlank() -> lastEngineError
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
                    updateSession(sessionId) { it.copy(isRemuxing = true, statusText = "Remuxeando .$rawExt → .mp4...") }
                    updateNotification()
                    val (ffOk, ffMsg) = BinaryTools.remuxToMp4WithFfmpeg(this@RecordingService, recordedFile, tempMp4) {
                        appendLog(sessionId, "[4/5] $it")
                    }
                    val muxOk = if (ffOk) true else {
                        appendLog(sessionId, "[4/5] FFmpeg falló ($ffMsg); intentando MediaMuxer...")
                        MediaRemuxer.remuxToMp4(recordedFile, tempMp4) { appendLog(sessionId, "[4/5] $it") }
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
                        appendLog(sessionId, "[4/5] DAÑADA/RAW: $corruptedReason")
                    }
                }

                val probe = BinaryTools.verifyWithFfprobe(this@RecordingService, finalToSave) {
                    appendLog(sessionId, "[5/5] $it")
                }
                if (!probe.available || !probe.ok) {
                    isCorrupted = true
                    corruptedReason = if (corruptedReason.isBlank()) probe.reason else "$corruptedReason | ${probe.reason}"
                    appendLog(sessionId, "[5/5] Marcada como DAÑADA: $corruptedReason")
                }

                val thumbPath = StorageHelper.extractRealFrameThumbnail(this@RecordingService, finalToSave, baseName)
                val savedUri = StorageHelper.saveToDownloads(this@RecordingService, finalToSave, finalName)
                val finalSize = finalToSave.length()
                val durationSec = if (probe.durationSec > 0.5) probe.durationSec.toLong()
                else ((System.currentTimeMillis() - startedMs) / 1000L).coerceAtLeast(1L)

                StorageHelper.addRecordingHistory(
                    this@RecordingService,
                    RecordingHistoryItem(
                        fileName = finalName,
                        savedUri = savedUri,
                        sourceUrl = pageUrl,
                        channel = channelRaw,
                        quality = req.stream.label,
                        sizeBytes = finalSize,
                        durationSec = durationSec,
                        engine = engineLabel,
                        timestamp = System.currentTimeMillis(),
                        isFallbackRaw = isFallbackRaw,
                        isCorrupted = isCorrupted,
                        corruptedReason = corruptedReason,
                        thumbnailPath = thumbPath
                    )
                )

                finalToSave.delete()
                val doneStatus = if (isCorrupted) "Dañada: $corruptedReason" else "Guardado y verificado ($finalName)"
                updateSession(sessionId) {
                    it.copy(
                        isRecording = false,
                        isPaused = false,
                        isRemuxing = false,
                        isCorrupted = isCorrupted,
                        corruptedReason = corruptedReason,
                        outputFileName = finalName,
                        bytesDownloaded = finalSize,
                        elapsedSeconds = durationSec,
                        speedBytesPerSec = 0L,
                        lastSavedUri = savedUri,
                        thumbnailPath = thumbPath,
                        statusText = doneStatus
                    )
                }
                updateDoneNotification(doneStatus, finalName, finalSize)
            } catch (e: Exception) {
                val errMsg = LogSanitizer.mask(e.message?.ifBlank { e.javaClass.simpleName } ?: "Error desconocido")
                appendLog(sessionId, "ERROR: $errMsg")
                updateSession(sessionId) {
                    it.copy(
                        isRecording = false,
                        isPaused = false,
                        isRemuxing = false,
                        isCorrupted = true,
                        corruptedReason = errMsg,
                        statusText = "Error en grabación",
                        lastError = errMsg
                    )
                }
                updateDoneNotification("Error en grabación", targetDisplay, 0L)
            } finally {
                rt.activeProcess = null
                activeSessions.remove(sessionId)
                stopSelfIfIdle()
            }
        }
    }

    private data class ProcessOutcome(
        val exitCode: Int,
        val lastLine: String,
        val protocolNotFound: Boolean = false
    )

    private fun runExternalProcess(
        rt: SessionRuntime,
        cmd: List<String>,
        directFile: File,
        startedMs: Long,
        tag: String = "PROC"
    ): ProcessOutcome {
        var lastLine = ""
        var protocolNotFound = false
        val proc = try {
            ProcessBuilder(cmd).redirectErrorStream(true).start()
        } catch (e: Exception) {
            val msg = "No se pudo iniciar proceso: ${e.message}"
            appendLog(rt.id, "[$tag] $msg")
            return ProcessOutcome(-1, msg)
        }
        rt.activeProcess = proc

        val monitor = serviceScope.launch {
            var lastBytes = 0L
            var lastTime = System.currentTimeMillis()
            while (!rt.isCancelled.get() && proc.isAlive) {
                val bytes = if (directFile.exists()) directFile.length() else 0L
                val now = System.currentTimeMillis()
                val dt = ((now - lastTime) / 1000.0).coerceAtLeast(0.5)
                val speed = ((bytes - lastBytes).coerceAtLeast(0L) / dt).toLong()
                lastBytes = bytes
                lastTime = now
                updateSession(rt.id) {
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
                    if (
                        l.contains("Protocol not found", ignoreCase = true) ||
                        l.contains("https or dtls protocol not found", ignoreCase = true)
                    ) {
                        protocolNotFound = true
                    }
                    appendLog(rt.id, "[$tag] ${l.take(450)}")
                }
            }
        } catch (e: Exception) {
            appendLog(rt.id, "[$tag] error leyendo stderr: ${e.message}")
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
        return ProcessOutcome(exitCode, lastLine, protocolNotFound)
    }

    private fun pyListener(sessionId: String) = object : PythonProgressListener {
        override fun onProgress(bytes: Long, speedBytesPerSec: Long, elapsedSec: Long, retries: Int) {
            updateSession(sessionId) {
                it.copy(bytesDownloaded = bytes, speedBytesPerSec = speedBytesPerSec, elapsedSeconds = elapsedSec, retriesCount = retries)
            }
            updateNotification()
        }

        override fun onLog(message: String) = appendLog(sessionId, message)
    }

    private fun resolveEngineDecision(requested: RecordEngine, stream: StreamQuality): EngineDecision {
        return previewEngineDecision(requested, stream, BinaryTools.isFfmpegAvailable(this))
    }

    private fun stopSession(sessionId: String) {
        val rt = activeSessions[sessionId] ?: return
        rt.isCancelled.set(true)
        rt.isPaused.set(false)
        appendLog(sessionId, "Cerrando grabación de forma limpia...")
        updateSession(sessionId) { it.copy(statusText = "Cerrando...") }
        PythonBridge.requestStop(this, sessionId)
        try {
            rt.activeProcess?.destroy()
        } catch (_: Exception) {
        }
        updateNotification()
    }

    private fun stopSelfIfIdle() {
        if (activeSessions.isEmpty()) {
            releaseLocks()
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf()
        } else {
            updateNotification()
        }
    }

    private fun acquireLocks() {
        try {
            if (wakeLock?.isHeld != true) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StreamRecorder::RecLock").apply {
                    setReferenceCounted(false)
                    acquire(6 * 60 * 60 * 1000L)
                }
            }
        } catch (_: Exception) {
        }
        try {
            if (wifiLock?.isHeld != true) {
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
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "Grabaciones en vivo", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val activeList = _sessions.value.filter { it.isRecording }
        val s = activeList.firstOrNull { it.sessionId == _selectedSessionId.value } ?: activeList.firstOrNull() ?: _state.value
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val toggle = PendingIntent.getService(
            this, 1,
            Intent(this, RecordingService::class.java)
                .setAction(if (s.isPaused) ACTION_RESUME else ACTION_PAUSE)
                .putExtra(EXTRA_SESSION_ID, s.sessionId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 2,
            Intent(this, RecordingService::class.java)
                .setAction(if (activeList.size > 1) ACTION_STOP_ALL else ACTION_STOP)
                .putExtra(EXTRA_SESSION_ID, s.sessionId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val title = if (activeList.size > 1) {
            "Grabando (${activeList.size} activos)"
        } else {
            "${s.statusText}: ${s.channelName}"
        }
        val text = if (activeList.size > 1) {
            activeList.joinToString(" • ") { "${it.channelName} (${StorageHelper.formatBytes(it.bytesDownloaded)})" }
        } else {
            "${StorageHelper.formatDuration(s.elapsedSeconds)} • ${StorageHelper.formatBytes(s.bytesDownloaded)} • ${StorageHelper.formatBytes(s.speedBytesPerSec)}/s"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, if (s.isPaused) "Reanudar" else "Pausar", toggle)
            .addAction(0, if (activeList.size > 1) "Detener todas" else "Detener", stop)
            .build()
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    private fun updateDoneNotification(title: String, fileName: String, sizeBytes: Long) {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText("$fileName • ${StorageHelper.formatBytes(sizeBytes)}")
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID + 1, n)
    }

    override fun onDestroy() {
        activeSessions.values.forEach {
            it.isCancelled.set(true)
            try { it.activeProcess?.destroy() } catch (_: Exception) {}
        }
        PythonBridge.requestStop(this, "__ALL__")
        releaseLocks()
        serviceScope.cancel()
        super.onDestroy()
    }

    data class StartRequest(
        val stream: StreamQuality,
        val engine: RecordEngine,
        val startMode: StartMode,
        val remuxToMp4: Boolean,
        val maxRetries: Int,
        val forceAllowUnverified: Boolean = false,
        val rawValidationLog: String = ""
    )

    data class EngineDecision(
        val engine: RecordEngine,
        val reason: String
    )

    companion object {
        private const val CHANNEL_ID = "stream_recorder_channel"
        private const val NOTIF_ID = 1001
        const val ACTION_START = "com.personal.streamrecorder.START"
        const val ACTION_PAUSE = "com.personal.streamrecorder.PAUSE"
        const val ACTION_RESUME = "com.personal.streamrecorder.RESUME"
        const val ACTION_STOP = "com.personal.streamrecorder.STOP"
        const val ACTION_STOP_ALL = "com.personal.streamrecorder.STOP_ALL"
        const val EXTRA_SESSION_ID = "session_id"

        fun engineDisplayLabel(engine: RecordEngine): String = when (engine) {
            RecordEngine.YT_DLP -> "yt-dlp (nativo)"
            else -> engine.label
        }

        fun isFfmpegProtocolOrExit8Error(message: String, exitCode: Int = -1): Boolean {
            if (exitCode == 8) return true
            val low = message.lowercase()
            return low.contains("protocol not found") ||
                low.contains("https or dtls protocol not found") ||
                low.contains("ffmpeg exited with code 8") ||
                low.contains("ffmpeg exited with status 8") ||
                low.contains("exit code 8") ||
                low.contains("exit status 8") ||
                low.contains("returncode 8")
        }

        fun previewEngineDecision(
            requested: RecordEngine,
            stream: StreamQuality,
            ffmpegAvailable: Boolean
        ): EngineDecision {
            val urlLower = stream.url.lowercase()
            val pageLower = stream.pageUrl.lowercase()
            val isTikTok = pageLower.contains("tiktok.com") ||
                urlLower.contains("tiktok.com") ||
                urlLower.contains("tiktokcdn")
            val isHttps = urlLower.startsWith("https://")
            val isDirectStream = StreamSniffer.isStreamUrl(stream.url)
            val isPageOnlyUrl = !isDirectStream && (
                StreamSniffer.isTikTokUrl(stream.url) ||
                    (stream.pageUrl.isNotBlank() && StreamSniffer.baseUrlKey(stream.url) == StreamSniffer.baseUrlKey(stream.pageUrl))
                )

            return when (requested) {
                RecordEngine.FFMPEG -> if (ffmpegAvailable) {
                    EngineDecision(RecordEngine.FFMPEG, "seleccionado manualmente por usuario (solo HTTP sin TLS; fallback automático si falla)")
                } else {
                    EngineDecision(RecordEngine.NATIVE_OKHTTP, "FFmpeg no disponible; usando descargador nativo")
                }
                RecordEngine.AUTO -> when {
                    // La capacidad real del motor manda sobre stream.source: para TikTok/HTTPS nunca "yt-dlp + FFmpeg" ni FFmpeg directo
                    isTikTok && isPageOnlyUrl ->
                        EngineDecision(RecordEngine.YT_DLP, "Auto: página TikTok sin URL directa, usando yt-dlp nativo (sin FFmpeg)")
                    isTikTok && isHttps && stream.format == StreamFormat.HLS ->
                        EngineDecision(RecordEngine.NATIVE_OKHTTP, "Auto: HLS TikTok, FFmpeg sin HTTPS, usando descargador nativo")
                    isTikTok && isHttps ->
                        EngineDecision(RecordEngine.NATIVE_OKHTTP, "Auto: TikTok HTTPS, FFmpeg sin HTTPS, usando descargador nativo")
                    isTikTok ->
                        EngineDecision(RecordEngine.NATIVE_OKHTTP, "Auto: stream TikTok, usando descargador nativo (FFmpeg solo local)")
                    isHttps && isDirectStream && stream.format == StreamFormat.HLS ->
                        EngineDecision(RecordEngine.NATIVE_OKHTTP, "Auto: HLS HTTPS, FFmpeg sin HTTPS, usando descargador nativo")
                    isHttps && isDirectStream ->
                        EngineDecision(RecordEngine.NATIVE_OKHTTP, "Auto: stream HTTPS, FFmpeg sin HTTPS, usando descargador nativo")
                    stream.source == StreamSource.STREAMLINK ->
                        EngineDecision(RecordEngine.STREAMLINK, "Auto: fuente Streamlink (sin FFmpeg)")
                    stream.source == StreamSource.YT_DLP ->
                        EngineDecision(RecordEngine.YT_DLP, "Auto: fuente yt-dlp (descargador nativo, sin FFmpeg)")
                    else ->
                        EngineDecision(RecordEngine.NATIVE_OKHTTP, "Auto: descargador nativo (FFmpeg solo local)")
                }
                else -> EngineDecision(requested, "seleccionado manualmente por usuario")
            }
        }

        private val _state = MutableStateFlow(RecordingUiState())
        val state: StateFlow<RecordingUiState> = _state.asStateFlow()

        private val _sessions = MutableStateFlow<List<RecordingUiState>>(emptyList())
        val sessions: StateFlow<List<RecordingUiState>> = _sessions.asStateFlow()

        private val _selectedSessionId = MutableStateFlow("default")
        val selectedSessionId: StateFlow<String> = _selectedSessionId.asStateFlow()

        private val pendingQueue = ConcurrentLinkedQueue<StartRequest>()

        private fun putSessionState(newState: RecordingUiState, selectIt: Boolean) {
            _sessions.update { list ->
                val idx = list.indexOfFirst { it.sessionId == newState.sessionId }
                if (idx >= 0) list.toMutableList().apply { set(idx, newState) }
                else (list + newState).takeLast(12)
            }
            if (selectIt || _selectedSessionId.value == newState.sessionId) {
                _selectedSessionId.value = newState.sessionId
                _state.value = newState
            }
        }

        private fun updateSession(sessionId: String, transform: (RecordingUiState) -> RecordingUiState) {
            var updated: RecordingUiState? = null
            _sessions.update { list ->
                list.map {
                    if (it.sessionId == sessionId) {
                        transform(it).also { u -> updated = u }
                    } else it
                }
            }
            val u = updated
            if (u != null && _selectedSessionId.value == sessionId) {
                _state.value = u
            }
        }

        private fun appendLog(sessionId: String, msg: String) {
            val safe = LogSanitizer.mask(msg)
            updateSession(sessionId) { s ->
                s.copy(logs = (s.logs + safe).takeLast(250))
            }
        }

        fun selectSession(sessionId: String) {
            val found = _sessions.value.firstOrNull { it.sessionId == sessionId } ?: return
            _selectedSessionId.value = sessionId
            _state.value = found
        }

        fun start(context: Context, req: StartRequest) {
            pendingQueue.add(req)
            val i = Intent(context, RecordingService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i)
            else context.startService(i)
        }

        fun pause(context: Context, sessionId: String? = null) {
            val sid = sessionId ?: _selectedSessionId.value
            context.startService(
                Intent(context, RecordingService::class.java)
                    .setAction(ACTION_PAUSE)
                    .putExtra(EXTRA_SESSION_ID, sid)
            )
        }

        fun resume(context: Context, sessionId: String? = null) {
            val sid = sessionId ?: _selectedSessionId.value
            context.startService(
                Intent(context, RecordingService::class.java)
                    .setAction(ACTION_RESUME)
                    .putExtra(EXTRA_SESSION_ID, sid)
            )
        }

        fun stop(context: Context, sessionId: String? = null) {
            val sid = sessionId ?: _selectedSessionId.value
            context.startService(
                Intent(context, RecordingService::class.java)
                    .setAction(ACTION_STOP)
                    .putExtra(EXTRA_SESSION_ID, sid)
            )
        }

        fun clearLogs(sessionId: String? = null) {
            val sid = sessionId ?: _selectedSessionId.value
            if (_sessions.value.any { it.sessionId == sid }) {
                updateSession(sid) { it.copy(logs = emptyList(), lastError = "") }
            } else {
                _state.update { it.copy(logs = emptyList(), lastError = "") }
            }
        }
    }
}
