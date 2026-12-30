package com.personal.streamrecorder

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val AppDarkColors = darkColorScheme(
    primary = ComposeColor(0xFF4F8CFF),
    secondary = ComposeColor(0xFFE53935),
    background = ComposeColor(0xFF0F1115),
    surface = ComposeColor(0xFF1A1D24),
    surfaceVariant = ComposeColor(0xFF242833),
    onBackground = ComposeColor(0xFFEAECEF),
    onSurface = ComposeColor(0xFFEAECEF)
)

private data class PlatformTemplate(
    val name: String,
    val exploreUrl: String,
    val buildLiveUrl: (String) -> String
)

private val SUPPORTED_PLATFORMS = listOf(
    PlatformTemplate("TikTok", "https://www.tiktok.com/live") { u -> "https://www.tiktok.com/@${u.trimStart('@')}/live" },
    PlatformTemplate("Twitch", "https://www.twitch.tv/directory/all") { u -> "https://www.twitch.tv/${u.trimStart('@')}" },
    PlatformTemplate("Kick", "https://kick.com/browse") { u -> "https://kick.com/${u.trimStart('@')}" },
    PlatformTemplate("YouTube", "https://www.youtube.com/live") { u -> "https://www.youtube.com/@${u.trimStart('@')}/live" },
    PlatformTemplate("X (Twitter)", "https://x.com/explore") { u -> "https://x.com/${u.trimStart('@')}" },
    PlatformTemplate("Rumble", "https://rumble.com/browse/live") { u -> "https://rumble.com/c/${u.trimStart('@')}/live" },
    PlatformTemplate("Bigo Live", "https://www.bigo.tv/") { u -> "https://www.bigo.tv/${u.trimStart('@')}" },
    PlatformTemplate("Trovo", "https://trovo.live/browse") { u -> "https://trovo.live/s/${u.trimStart('@')}" },
    PlatformTemplate("Dailymotion", "https://www.dailymotion.com/live") { u -> "https://www.dailymotion.com/${u.trimStart('@')}" }
)

private fun looksLikePlainUsername(raw: String): Boolean {
    val t = raw.trim()
    if (t.isBlank()) return false
    if (t.startsWith("http://", true) || t.startsWith("https://", true)) return false
    if (t.contains(" ") || t.contains("/")) return false
    if (t.startsWith("@")) return t.length > 1
    return !t.contains(".")
}

private fun isSuperLiveUrl(url: String): Boolean {
    val lower = url.lowercase()
    val isDomain = lower.contains("superlivechat.tv") ||
        lower.contains("superlive.chat") ||
        lower.contains("livespr.com")
    return isDomain && Regex("""/livestream/\d+""").containsMatchIn(lower)
}

class MainActivity : ComponentActivity() {
    private val sharedUrlState = mutableStateOf("")
    private var superLiveRecorder: SuperLiveWebRecorder? = null
    private val superLiveVideoReady = mutableStateOf(false)
    private val superLiveRecording = mutableStateOf(false)
    private val superLiveStatus = mutableStateOf("")

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestAppPermissions()
        handleIncomingIntent(intent)

        setContent {
            MaterialTheme(colorScheme = AppDarkColors) {
                StreamRecorderMainScreen(
                    incomingUrl = sharedUrlState.value,
                    onIncomingUrlConsumed = { sharedUrlState.value = "" },
                    superLiveVideoReady = superLiveVideoReady.value,
                    superLiveRecording = superLiveRecording.value,
                    superLiveStatus = superLiveStatus.value,
                    onStartSuperLive = { url, container, forceFreshGuid -> startSuperLive(url, container, forceFreshGuid) },
                    onSuperLiveStartRec = { onGrabarClick() },
                    onSuperLiveStopRec = { onPararClick() },
                    onReleaseSuperLive = { releaseSuperLive() }
                )
            }
        }
    }

    private fun startSuperLive(url: String, container: FrameLayout, forceFreshGuid: Boolean = false) {
        superLiveRecorder?.release()
        superLiveVideoReady.value = false
        superLiveRecording.value = false
        superLiveStatus.value = if (forceFreshGuid) {
            "SuperLive: renovando GUID y resolviendo live..."
        } else {
            "SuperLive: resolviendo live..."
        }

        superLiveRecorder = SuperLiveWebRecorder(
            ctx = this,
            scope = lifecycleScope,
            bridgeListener = object : SuperLiveWebBridge.Listener {
                override fun onVideoReady(uid: Long) {
                    runOnUiThread {
                        superLiveVideoReady.value = true
                        superLiveStatus.value = "SuperLive listo (uid=$uid)"
                    }
                }

                override fun onStatus(message: String) {
                    runOnUiThread {
                        superLiveStatus.value = message
                    }
                }

                override fun onRecordingStarted() {
                    runOnUiThread {
                        superLiveRecording.value = true
                        superLiveStatus.value = "SuperLive: grabando WebM..."
                    }
                }

                override fun onRecordingSaved(path: String) {
                    runOnUiThread {
                        superLiveRecording.value = false
                        superLiveStatus.value = "SuperLive guardado: $path"
                        Toast.makeText(this@MainActivity, "SuperLive guardado: $path", Toast.LENGTH_LONG).show()
                    }
                }

                override fun onError(message: String) {
                    runOnUiThread {
                        superLiveVideoReady.value = false
                        superLiveRecording.value = false
                        superLiveStatus.value = "SuperLive error: $message"
                        Toast.makeText(this@MainActivity, "SuperLive error: $message", Toast.LENGTH_LONG).show()
                    }
                }
            }
        )

        superLiveRecorder?.loadLive(url, container, forceFreshGuid = forceFreshGuid)
    }

    private fun onGrabarClick() {
        superLiveRecorder?.startRecording()
    }

    private fun onPararClick() {
        superLiveRecorder?.stopRecording()
    }

    private fun releaseSuperLive() {
        superLiveRecorder?.release()
        superLiveRecorder = null
        superLiveVideoReady.value = false
        superLiveRecording.value = false
        superLiveStatus.value = ""
    }

    override fun onDestroy() {
        superLiveRecorder?.release()
        superLiveRecorder = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val urlMatch = Regex("""https?://\S+""").find(text)?.value
            if (!urlMatch.isNullOrBlank()) {
                sharedUrlState.value = urlMatch
            }
        }
    }

    private fun requestAppPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        if (perms.isNotEmpty()) permLauncher.launch(perms.toTypedArray())
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StreamRecorderMainScreen(
    incomingUrl: String,
    onIncomingUrlConsumed: () -> Unit,
    superLiveVideoReady: Boolean = false,
    superLiveRecording: Boolean = false,
    superLiveStatus: String = "",
    onStartSuperLive: (String, FrameLayout, Boolean) -> Unit = { _, _, _ -> },
    onSuperLiveStartRec: () -> Unit = {},
    onSuperLiveStopRec: () -> Unit = {},
    onReleaseSuperLive: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var selectedTab by remember { mutableIntStateOf(0) }
    var urlInput by remember { mutableStateOf("https://") }
    var activePageUrl by remember { mutableStateOf("") }
    var activePageTitle by remember { mutableStateOf("") }
    var isAnalyzing by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf("") }

    var settings by remember { mutableStateOf(StorageHelper.loadSettings(context)) }
    var selectedExtractEngine by remember { mutableStateOf(settings.defaultExtractEngine) }
    var selectedRecordEngine by remember { mutableStateOf(settings.defaultRecordEngine) }
    var selectedStartMode by remember { mutableStateOf(settings.defaultStartMode) }

    val validatedLive = remember { mutableStateOf<StreamQuality?>(null) }
    val validatedVariants = remember { mutableStateListOf<StreamQuality>() }
    val discardedCandidates = remember { mutableStateListOf<DiscardedCandidate>() }
    val detectorLogs = remember { mutableStateListOf<String>() }
    val seenBaseKeys = remember { mutableSetOf<String>() }
    var activePageBindingKey by remember { mutableStateOf("") }
    var pageGeneration by remember { mutableIntStateOf(0) }
    var lastVerifyBindingKey by remember { mutableStateOf("") }
    var showQualitySheet by remember { mutableStateOf(false) }
    var showDiscarded by remember { mutableStateOf(false) }
    var tikTokInfo by remember { mutableStateOf<TikTokResolveResult?>(null) }
    var lastTikTokRetriedUrl by remember { mutableStateOf("") }
    var pendingMismatchPrompt by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }

    var pendingUsernameForPlatform by remember { mutableStateOf<String?>(null) }
    var showExploreSheet by remember { mutableStateOf(false) }
    var showBatchDialog by remember { mutableStateOf(false) }
    var batchText by remember { mutableStateOf("") }
    var isBatchRunning by remember { mutableStateOf(false) }

    var urlHistory by remember { mutableStateOf(StorageHelper.loadUrlHistory(context)) }
    var recHistory by remember { mutableStateOf(StorageHelper.loadRecordingHistory(context)) }
    var tools by remember { mutableStateOf(ToolAvailability()) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var webViewVersion by remember { mutableIntStateOf(0) }
    var superLiveUrl by remember { mutableStateOf<String?>(null) }
    var superLiveContainer by remember { mutableStateOf<FrameLayout?>(null) }

    LaunchedEffect(superLiveUrl, superLiveContainer) {
        val url = superLiveUrl
        val container = superLiveContainer
        if (url != null && container != null) {
            onStartSuperLive(url, container, false)
        }
    }

    LaunchedEffect(superLiveStatus, superLiveUrl) {
        if (superLiveUrl != null && superLiveStatus.isNotBlank()) {
            statusBanner = superLiveStatus
        }
    }

    val recState by RecordingService.state.collectAsState()
    val recSessions by RecordingService.sessions.collectAsState()
    val activeRecCount = recSessions.count { it.isRecording }

    fun currentBrowserUa(): String? = webViewRef?.settings?.userAgentString?.takeIf { it.isNotBlank() }

    LaunchedEffect(Unit) {
        val ff = BinaryTools.isFfmpegAvailable(context)
        val fpCheck = withContext(Dispatchers.IO) {
            BinaryTools.testFfprobeVersion(context, force = true)
        }
        val (ytVer, slVer) = PythonBridge.getVersions(context)
        tools = ToolAvailability(
            ffmpeg = ff,
            ffprobe = fpCheck.ok,
            ffprobeVersion = fpCheck.versionLine,
            ffprobeError = fpCheck.errorDetail,
            ytDlp = ytVer.isNotBlank(),
            streamlink = slVer.isNotBlank(),
            ytDlpVersion = ytVer,
            streamlinkVersion = slVer
        )
    }

    LaunchedEffect(recState.isRecording, recState.lastSavedUri) {
        if (!recState.isRecording) {
            recHistory = StorageHelper.loadRecordingHistory(context)
        }
    }

    DisposableEffect(lifecycleOwner, webViewRef) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                webViewRef?.let { wv ->
                    wv.onResume()
                    wv.resumeTimers()
                    wv.invalidate()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun mergeVerifiedTikTokInfo(stream: StreamQuality, tt: TikTokResolveResult? = tikTokInfo): StreamQuality {
        val info = tt ?: return stream
        val sExp = stream.expectedUser.removePrefix("@").lowercase()
        val ttExp = info.expectedUser.removePrefix("@").lowercase()
        if (sExp.isNotBlank() && ttExp.isNotBlank() && sExp != ttExp) return stream
        val mergedLabel = when {
            info.qualityLabel.isNotBlank() && (
                stream.label.isBlank() ||
                    stream.label == "Best" ||
                    stream.label == "Validando…" ||
                    stream.label.startsWith("WebView ")
                ) -> info.qualityLabel
            else -> stream.label
        }
        return stream.copy(
            label = mergedLabel,
            resolution = stream.resolution.ifBlank { info.resolution },
            bitrateKbps = if (stream.bitrateKbps > 0) stream.bitrateKbps else info.bitrateKbps,
            roomId = stream.roomId.ifBlank { info.roomId },
            expectedUser = stream.expectedUser.ifBlank { info.expectedUser },
            resolvedUser = stream.resolvedUser.ifBlank { info.resolvedUser },
            titleHint = stream.titleHint.ifBlank { info.title },
            channelHint = stream.channelHint.ifBlank { info.resolvedUser.ifBlank { info.expectedUser } }
        )
    }

    fun userMismatchWarning(stream: StreamQuality, tt: TikTokResolveResult? = tikTokInfo): String? {
        val enriched = mergeVerifiedTikTokInfo(stream, tt)
        val exp = enriched.expectedUser.trim().removePrefix("@").lowercase()
        val res = enriched.resolvedUser.trim().removePrefix("@").lowercase()
        if (tt?.status == "REDIRECT_MISMATCH") {
            return tt.rejectReason.ifBlank {
                "El stream detectado (@${res.ifBlank { "?" }}) no coincide con el usuario esperado (@${exp.ifBlank { "?" }})."
            }
        }
        if (exp.isNotBlank() && res.isNotBlank() && exp != res) {
            return "El stream pertenece a @$res, pero estabas viendo @$exp."
        }
        return null
    }

    fun startRecordingRequest(
        stream: StreamQuality,
        engine: RecordEngine = selectedRecordEngine,
        forceAllowUnverified: Boolean = false,
        rawValidationLog: String = "",
        skipMismatchConfirm: Boolean = false
    ) {
        val enriched = mergeVerifiedTikTokInfo(stream)
        val mismatch = if (!skipMismatchConfirm) userMismatchWarning(enriched) else null
        if (mismatch != null) {
            pendingMismatchPrompt = mismatch to {
                startRecordingRequest(
                    stream = enriched,
                    engine = engine,
                    forceAllowUnverified = true,
                    rawValidationLog = rawValidationLog,
                    skipMismatchConfirm = true
                )
            }
            return
        }
        RecordingService.start(
            context,
            RecordingService.StartRequest(
                stream = enriched,
                engine = engine,
                startMode = selectedStartMode,
                remuxToMp4 = settings.remuxToMp4,
                maxRetries = settings.maxRetries,
                forceAllowUnverified = forceAllowUnverified,
                rawValidationLog = rawValidationLog
            )
        )
        selectedTab = 1
    }

    fun addDetectorLog(line: String) {
        detectorLogs.add(0, LogSanitizer.mask(line))
        if (detectorLogs.size > 60) detectorLogs.removeAt(detectorLogs.lastIndex)
    }

    fun clearDetectedStreamState(newBindingKey: String, reason: String? = null) {
        activePageBindingKey = newBindingKey
        pageGeneration++
        validatedLive.value = null
        validatedVariants.clear()
        discardedCandidates.clear()
        detectorLogs.clear()
        seenBaseKeys.clear()
        tikTokInfo = null
        lastTikTokRetriedUrl = ""
        lastVerifyBindingKey = ""
        if (!reason.isNullOrBlank()) {
            addDetectorLog(reason)
        }
    }

    fun registerCandidate(
        rawUrl: String,
        source: StreamSource,
        headers: Map<String, String>,
        titleHint: String,
        isPlaying: Boolean = false,
        vWidth: Int = 0,
        vHeight: Int = 0,
        areaPx: Long = 0L,
        durationSec: Double = -1.0,
        sourceTag: String = "",
        sourcePageHref: String = ""
    ) {
        if (showQualitySheet) return
        val clean = StreamSniffer.unescapeCandidateUrl(rawUrl)
        if (!clean.startsWith("http")) return

        val page = sourcePageHref.ifBlank { activePageUrl.ifBlank { urlInput } }
        val currentPage = activePageUrl.ifBlank { urlInput }
        val currentKey = StreamSniffer.pageBindingKey(currentPage)
        val candidateKey = StreamSniffer.pageBindingKey(page)
        val effectiveActiveKey = activePageBindingKey.ifBlank { currentKey }

        if (candidateKey.isNotBlank() && effectiveActiveKey.isNotBlank() && candidateKey != effectiveActiveKey) {
            return
        }

        val isTikTok = StreamSniffer.isTikTokUrl(currentPage) || StreamSniffer.isTikTokUrl(page)
        val expectedTikTokUser = if (isTikTok) StreamSniffer.extractTikTokUser(currentPage.ifBlank { page }) else ""
        val urlRoomId = StreamSniffer.extractRoomIdFromUrl(clean)
        val currentTt = tikTokInfo?.takeIf {
            val ttExp = it.expectedUser.removePrefix("@").lowercase()
            expectedTikTokUser.isBlank() || ttExp.isBlank() || ttExp == expectedTikTokUser
        }
        val activeRoomId = currentTt?.roomId.orEmpty()
        val domainHint = try { Uri.parse(clean).host.orEmpty() } catch (_: Exception) { "" }
        val keyBase = StreamSniffer.baseUrlKey(clean)

        if (isTikTok && StreamSniffer.isTikTokFeedUrl(currentPage)) {
            if (seenBaseKeys.add(keyBase)) {
                val msg = "Ignorado stream del feed TikTok (no corresponde a un /@usuario/live actual)"
                discardedCandidates.add(0, DiscardedCandidate(keyBase, clean, domainHint, msg))
                addDetectorLog("DESCARTADO [$domainHint]: $msg")
            }
            return
        }

        if (isTikTok && activeRoomId.isNotBlank() && urlRoomId.isNotBlank() && urlRoomId != activeRoomId) {
            if (seenBaseKeys.add(keyBase)) {
                val msg = "Ignorado stream de otro room_id ($urlRoomId ≠ $activeRoomId)"
                discardedCandidates.add(0, DiscardedCandidate(keyBase, clean, domainHint, msg))
                addDetectorLog("DESCARTADO [$domainHint]: $msg")
            }
            return
        }

        if (isTikTok && source == StreamSource.JS_JSON && StreamSniffer.isPassiveBodySource(sourceTag)) {
            val urlMatchesActiveRoom = activeRoomId.isNotBlank() && urlRoomId == activeRoomId
            val existingRealStream = validatedLive.value != null && validatedLive.value?.source != StreamSource.JS_JSON
            if (!urlMatchesActiveRoom && (existingRealStream || !isPlaying)) {
                if (seenBaseKeys.add(keyBase)) {
                    val msg = "Ignorado stream precargado ($sourceTag) sin coincidencia de room_id con /live actual"
                    discardedCandidates.add(0, DiscardedCandidate(keyBase, clean, domainHint, msg))
                    addDetectorLog("DESCARTADO [$domainHint]: $msg")
                }
                return
            }
        }

        if (!seenBaseKeys.add(keyBase)) return

        val candidateGen = pageGeneration
        val boundKey = effectiveActiveKey
        val candidate = StreamQuality(
            id = "${source.name}_${keyBase.hashCode()}",
            url = clean,
            pageUrl = currentPage.ifBlank { page },
            label = "Validando…",
            resolution = if (vWidth > 0 && vHeight > 0) "${vWidth}x${vHeight}" else "",
            format = ManifestParser.detectFormatFromUrl(clean),
            source = source,
            headers = headers,
            titleHint = titleHint.ifBlank { activePageTitle },
            channelHint = expectedTikTokUser.ifBlank { StorageHelper.inferChannelFromUrl(currentPage.ifBlank { page }) },
            domain = domainHint,
            roomId = urlRoomId.ifBlank { activeRoomId },
            expectedUser = expectedTikTokUser,
            resolvedUser = currentTt?.resolvedUser.orEmpty(),
            isPlayingOnPage = isPlaying,
            screenAreaPx = areaPx,
            durationHintSec = durationSec
        )

        scope.launch {
            when (val res = LiveValidator.validateCandidate(candidate)) {
                is ValidationOutcome.Discarded -> {
                    if (candidateGen != pageGeneration || (boundKey.isNotBlank() && activePageBindingKey != boundKey)) {
                        return@launch
                    }
                    val urlIsDirectStream = candidate.format == StreamFormat.FLV || candidate.format == StreamFormat.HLS
                    val hardNoise = StreamSniffer.rejectReasonForUrl(clean) != null
                    if (isTikTok && urlIsDirectStream && !hardNoise) {
                        val fallback = mergeVerifiedTikTokInfo(
                            candidate.copy(
                                label = if (candidate.format == StreamFormat.FLV) "WebView FLV" else "WebView HLS",
                                domain = domainHint,
                                isLive = false,
                                score = if (isPlaying) 60 else 30,
                                validationReason = "Aviso WebView: detectado pero sin validar (${res.item.reason})"
                            )
                        )
                        addDetectorLog("AVISO TikTok WebView [${fallback.domain}]: ${res.item.reason}")
                        if (validatedLive.value == null) {
                            validatedLive.value = fallback
                            validatedVariants.clear()
                            validatedVariants.add(fallback)
                            statusBanner = "Aviso: stream detectado en WebView (${fallback.domain})"
                        }
                    } else {
                        discardedCandidates.add(0, res.item)
                        addDetectorLog(res.logLine)
                    }
                }
                is ValidationOutcome.Validated -> {
                    if (candidateGen != pageGeneration || (boundKey.isNotBlank() && activePageBindingKey != boundKey)) {
                        return@launch
                    }
                    addDetectorLog(res.logLine)
                    val cur = validatedLive.value
                    val baseLive = if (isTikTok && expectedTikTokUser.isNotBlank()) {
                        res.live.copy(expectedUser = expectedTikTokUser)
                    } else res.live
                    val enrichedLive = mergeVerifiedTikTokInfo(baseLive)
                    if (cur == null || enrichedLive.score >= cur.score) {
                        validatedLive.value = enrichedLive
                        validatedVariants.clear()
                        validatedVariants.addAll(res.variants.map { v ->
                            val withExp = if (isTikTok && expectedTikTokUser.isNotBlank()) v.copy(expectedUser = expectedTikTokUser) else v
                            mergeVerifiedTikTokInfo(withExp)
                        })
                        statusBanner = if (isTikTok && tikTokInfo?.ok == false) {
                            "Aviso: no verificado por yt-dlp, pero WebView detectó stream activo"
                        } else {
                            "Live detectado: ${enrichedLive.displayQuality} (${enrichedLive.domain})"
                        }
                    } else {
                        discardedCandidates.add(
                            0,
                            DiscardedCandidate(keyBase, clean, enrichedLive.domain, "Menor puntaje (${enrichedLive.score} < ${cur.score})")
                        )
                    }
                    if (currentPage.startsWith("http")) {
                        StorageHelper.addUrlHistory(
                            context,
                            UrlHistoryItem(currentPage, activePageTitle.ifBlank { currentPage }, System.currentTimeMillis(), if (validatedLive.value != null) 1 else 0)
                        )
                        urlHistory = StorageHelper.loadUrlHistory(context)
                    }
                }
            }
        }
    }

    fun runTikTokVerify(normalized: String, isRetry: Boolean = false) {
        val verifyGen = pageGeneration
        val verifyKey = StreamSniffer.pageBindingKey(normalized)
        lastVerifyBindingKey = verifyKey
        scope.launch {
            val headers = StreamSniffer.buildHeaders(normalized, customUserAgent = currentBrowserUa())
            if (isRetry) {
                addDetectorLog("Reintentando room_id/is_live con cookies y User-Agent del WebView...")
            }
            val r = PythonBridge.resolveTikTokWithYtDlp(context, normalized, headers)
            if (verifyGen != pageGeneration || (verifyKey.isNotBlank() && activePageBindingKey != verifyKey)) {
                return@launch
            }
            tikTokInfo = r
            r.steps.forEach { addDetectorLog(it) }
            if (r.rawResponse.isNotBlank()) addDetectorLog("RAW TikTok: ${r.rawResponse.take(500)}")

            // Propagar siempre room_id/usuario/calidad verificados a un stream ya detectado por WebView
            val existingWebView = validatedLive.value
            if (existingWebView != null) {
                val updated = mergeVerifiedTikTokInfo(existingWebView, r)
                validatedLive.value = updated
                val updatedList = validatedVariants.map { mergeVerifiedTikTokInfo(it, r) }
                validatedVariants.clear()
                validatedVariants.addAll(updatedList)
            }

            if (r.ok && r.isLive && r.m3u8Url.isNotBlank()) {
                val fmt = ManifestParser.detectFormatFromUrl(r.m3u8Url)
                val preservedRes = r.resolution.ifBlank { existingWebView?.resolution.orEmpty() }
                val baseItem = StreamQuality(
                    id = "TT_${r.roomId}",
                    url = r.m3u8Url,
                    pageUrl = normalized,
                    label = r.qualityLabel,
                    resolution = preservedRes,
                    bitrateKbps = r.bitrateKbps,
                    format = if (fmt == StreamFormat.HTTP) StreamFormat.HLS else fmt,
                    source = StreamSource.YT_DLP,
                    headers = r.headers,
                    titleHint = r.title,
                    channelHint = r.resolvedUser,
                    domain = Uri.parse(r.m3u8Url).host.orEmpty(),
                    isLive = true,
                    roomId = r.roomId,
                    expectedUser = r.expectedUser,
                    resolvedUser = r.resolvedUser,
                    validationReason = "TikTok verificado: @${r.resolvedUser} room_id=${r.roomId}"
                )
                val expanded = if (baseItem.format == StreamFormat.HLS) {
                    val parsed = ManifestParser.fetchAndParse(baseItem)
                    if (verifyGen != pageGeneration || (verifyKey.isNotBlank() && activePageBindingKey != verifyKey)) {
                        return@launch
                    }
                    val videoOnly = parsed.filter { it.resolution != "Audio" }.ifEmpty { parsed }
                    videoOnly.map { v ->
                        val vDomain = try { Uri.parse(v.url).host.orEmpty() } catch (_: Exception) { "" }
                        v.copy(
                            source = StreamSource.YT_DLP,
                            domain = vDomain.ifBlank { baseItem.domain },
                            isLive = true,
                            roomId = r.roomId,
                            expectedUser = r.expectedUser,
                            resolvedUser = r.resolvedUser,
                            titleHint = r.title,
                            channelHint = r.resolvedUser,
                            resolution = v.resolution.ifBlank { preservedRes },
                            bitrateKbps = if (v.bitrateKbps > 0) v.bitrateKbps else r.bitrateKbps,
                            validationReason = baseItem.validationReason
                        )
                    }
                } else {
                    listOf(baseItem)
                }
                val bestItem = expanded.firstOrNull() ?: baseItem
                if (expanded.size > 1 || (bestItem.resolution != baseItem.resolution && bestItem.resolution.isNotBlank())) {
                    addDetectorLog("HLS master TikTok: ${expanded.size} variante(s) → mejor ${bestItem.displayQuality}")
                }
                validatedLive.value = bestItem
                validatedVariants.clear()
                validatedVariants.addAll(expanded.ifEmpty { listOf(bestItem) })
                statusBanner = "Live detectado: @${r.resolvedUser} • ${bestItem.displayQuality}"
            } else if (validatedLive.value != null) {
                val rid = r.roomId.ifBlank { "-" }
                statusBanner = "Aviso: no verificado por yt-dlp (room_id=$rid), pero WebView detectó stream activo"
            } else if (r.status == "UNVERIFIED") {
                statusBanner = "No pude verificar con yt-dlp; sigue reproduciendo o pulsa 'Grabar de todas formas'"
            } else {
                statusBanner = r.rejectReason.ifBlank { "No pude verificar el live" }
            }
            isAnalyzing = false
        }
    }

    fun analyzeUrl(target: String, engine: ExtractEngine = selectedExtractEngine) {
        val rawTrimmed = target.trim()
        if (looksLikePlainUsername(rawTrimmed)) {
            pendingUsernameForPlatform = rawTrimmed.trimStart('@')
            return
        }
        val normalized = if (rawTrimmed.startsWith("http://", true) || rawTrimmed.startsWith("https://", true)) {
            rawTrimmed
        } else {
            "https://$rawTrimmed"
        }
        urlInput = normalized
        activePageUrl = normalized
        clearDetectedStreamState(StreamSniffer.pageBindingKey(normalized))
        selectedTab = 0

        if (isSuperLiveUrl(normalized)) {
            isAnalyzing = false
            superLiveUrl = normalized
            statusBanner = "SuperLive: resolviendo live..."
            return
        } else if (superLiveUrl != null) {
            superLiveUrl = null
            superLiveContainer = null
            onReleaseSuperLive()
        }

        isAnalyzing = true

        if (normalized.contains("tiktok.com", true)) {
            statusBanner = "Cargando TikTok en WebView y verificando con yt-dlp..."
            webViewRef?.loadUrl(normalized)
            runTikTokVerify(normalized, isRetry = false)
            return
        }

        statusBanner = "Analizando con ${if (engine == ExtractEngine.AUTO) "WebView + yt-dlp" else engine.label}..."
        if (engine == ExtractEngine.AUTO || engine == ExtractEngine.WEBVIEW) {
            webViewRef?.loadUrl(normalized)
        }
        scope.launch {
            val headers = StreamSniffer.buildHeaders(normalized, customUserAgent = currentBrowserUa())
            if (engine == ExtractEngine.STREAMLINK) {
                val sl = PythonBridge.extractWithStreamlink(context, normalized, headers)
                if (sl.isNotEmpty()) {
                    validatedLive.value = sl.first()
                    validatedVariants.clear()
                    validatedVariants.addAll(sl)
                    statusBanner = "Streamlink detectó ${sl.size} calidades"
                } else {
                    statusBanner = "Streamlink no encontró streams"
                }
            } else if (engine == ExtractEngine.YT_DLP || engine == ExtractEngine.AUTO) {
                val yt = PythonBridge.extractWithYtDlp(context, normalized, headers)
                if (yt.isNotEmpty()) {
                    val cur = validatedLive.value
                    if (cur == null || engine == ExtractEngine.YT_DLP) {
                        validatedLive.value = yt.first()
                        validatedVariants.clear()
                        validatedVariants.addAll(yt)
                        statusBanner = "yt-dlp detectó ${yt.size} calidades (${yt.first().displayQuality})"
                    } else {
                        detectorLogs.add("yt-dlp también encontró ${yt.size} calidades")
                    }
                } else if (engine == ExtractEngine.YT_DLP) {
                    statusBanner = "yt-dlp no encontró streams en esta URL"
                }
            }
            StorageHelper.addUrlHistory(
                context,
                UrlHistoryItem(normalized, activePageTitle.ifBlank { normalized }, System.currentTimeMillis(), if (validatedLive.value != null) 1 else 0)
            )
            urlHistory = StorageHelper.loadUrlHistory(context)
            isAnalyzing = false
        }
    }

    fun startBatchUrls(rawLines: String) {
        val entries = rawLines.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .map { line ->
                when {
                    line.startsWith("http://", true) || line.startsWith("https://", true) -> line
                    line.startsWith("@") -> "https://www.tiktok.com/$line/live"
                    !line.contains(".") -> "https://www.tiktok.com/@$line/live"
                    else -> "https://$line"
                }
            }
            .distinct()
        if (entries.isEmpty()) return

        isBatchRunning = true
        showBatchDialog = false
        selectedTab = 1
        Toast.makeText(context, "Iniciando ${entries.size} grabaciones...", Toast.LENGTH_SHORT).show()

        scope.launch {
            val ua = currentBrowserUa()
            var startedCount = 0
            for (u in entries) {
                val headers = StreamSniffer.buildHeaders(u, customUserAgent = ua)
                val stream = if (u.contains("tiktok.com", true)) {
                    val r = PythonBridge.resolveTikTokWithYtDlp(context, u, headers)
                    if (r.ok && r.isLive && r.m3u8Url.isNotBlank()) {
                        StreamQuality(
                            id = "TT_${r.roomId}",
                            url = r.m3u8Url,
                            pageUrl = u,
                            label = r.qualityLabel,
                            resolution = r.resolution,
                            bitrateKbps = r.bitrateKbps,
                            format = ManifestParser.detectFormatFromUrl(r.m3u8Url).let { if (it == StreamFormat.HTTP) StreamFormat.HLS else it },
                            source = StreamSource.YT_DLP,
                            headers = r.headers,
                            titleHint = r.title,
                            channelHint = r.resolvedUser,
                            isLive = true,
                            roomId = r.roomId,
                            expectedUser = r.expectedUser,
                            resolvedUser = r.resolvedUser
                        )
                    } else {
                        StreamQuality(
                            id = "TT_BATCH_${u.hashCode()}",
                            url = u,
                            pageUrl = u,
                            label = "Best",
                            format = StreamFormat.HLS,
                            source = StreamSource.YT_DLP,
                            headers = headers,
                            channelHint = StreamSniffer.extractTikTokUser(u),
                            expectedUser = StreamSniffer.extractTikTokUser(u),
                            resolvedUser = r.resolvedUser,
                            isLive = false
                        )
                    }
                } else {
                    val found = PythonBridge.extractWithYtDlp(context, u, headers)
                    found.firstOrNull() ?: StreamQuality(
                        id = "YT_BATCH_${u.hashCode()}",
                        url = u,
                        pageUrl = u,
                        label = "Best",
                        format = StreamFormat.HLS,
                        source = StreamSource.YT_DLP,
                        headers = headers,
                        channelHint = StorageHelper.inferChannelFromUrl(u),
                        isLive = true
                    )
                }
                RecordingService.start(
                    context,
                    RecordingService.StartRequest(
                        stream = stream,
                        engine = selectedRecordEngine,
                        startMode = selectedStartMode,
                        remuxToMp4 = settings.remuxToMp4,
                        maxRetries = settings.maxRetries,
                        forceAllowUnverified = true
                    )
                )
                startedCount++
            }
            isBatchRunning = false
            Toast.makeText(context, "$startedCount grabaciones enviadas a cola", Toast.LENGTH_SHORT).show()
        }
    }

    LaunchedEffect(incomingUrl) {
        if (incomingUrl.isNotBlank()) {
            analyzeUrl(incomingUrl)
            onIncomingUrlConsumed()
        }
    }

    Scaffold(
        containerColor = AppDarkColors.background,
        bottomBar = {
            NavigationBar(containerColor = AppDarkColors.surface) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.Public, null) },
                    label = { Text("Navegador") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = {
                        Icon(
                            Icons.Default.FiberManualRecord,
                            null,
                            tint = if (activeRecCount > 0 || recState.isRecording) ComposeColor(0xFFE53935) else ComposeColor.Unspecified
                        )
                    },
                    label = { Text(if (activeRecCount > 1) "Grabando ($activeRecCount)" else "Grabando") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = {
                        urlHistory = StorageHelper.loadUrlHistory(context)
                        recHistory = StorageHelper.loadRecordingHistory(context)
                        selectedTab = 2
                    },
                    icon = { Icon(Icons.Default.History, null) },
                    label = { Text("Historial") }
                )
                NavigationBarItem(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.Default.Settings, null) },
                    label = { Text("Ajustes") }
                )
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(AppDarkColors.background)
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = urlInput,
                            onValueChange = { urlInput = it },
                            singleLine = true,
                            placeholder = { Text("Pega enlace o @usuario…") },
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(4.dp))
                        IconButton(onClick = { analyzeUrl(urlInput) }) {
                            if (isAnalyzing) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Default.Search, contentDescription = "Analizar")
                            }
                        }
                        IconButton(onClick = { webViewRef?.evaluateJavascript(StreamSniffer.INJECTED_SNIFFER_JS, null) }) {
                            Icon(Icons.Default.Refresh, contentDescription = "Re-escanear")
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AssistChip(
                            onClick = { showExploreSheet = true },
                            leadingIcon = { Icon(Icons.Default.Explore, null, modifier = Modifier.size(16.dp)) },
                            label = { Text("Explorar", fontSize = 11.sp) }
                        )
                        AssistChip(
                            onClick = { showBatchDialog = true },
                            leadingIcon = { Icon(Icons.Default.PlaylistAdd, null, modifier = Modifier.size(16.dp)) },
                            label = { Text("+ Varias", fontSize = 11.sp) }
                        )
                        ExtractEngine.entries.forEach { eng ->
                            FilterChip(
                                selected = selectedExtractEngine == eng,
                                onClick = { selectedExtractEngine = eng },
                                label = {
                                    Text(
                                        text = if (eng == ExtractEngine.AUTO) "Auto" else eng.label,
                                        fontSize = 11.sp
                                    )
                                }
                            )
                        }
                    }

                    if (statusBanner.isNotBlank()) {
                        val isError = statusBanner.startsWith("SuperLive error:")
                        val isWarn = statusBanner.startsWith("Aviso") || statusBanner.startsWith("No pude")
                        Text(
                            text = statusBanner,
                            fontSize = 11.sp,
                            color = when {
                                isError -> ComposeColor(0xFFFF6B6B)
                                isWarn -> ComposeColor(0xFFFFD54F)
                                else -> ComposeColor(0xFFB0B8C8)
                            },
                            maxLines = if (isError) 3 else 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
                        )
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .background(ComposeColor(0xFF121212))
                    ) {
                        key(webViewVersion) {
                            AndroidView(
                                modifier = Modifier.fillMaxSize(),
                                factory = { ctx ->
                                    createConfiguredWebView(
                                        ctx = ctx,
                                        onPageChanged = { u, t ->
                                            val newKey = StreamSniffer.pageBindingKey(u)
                                            val prevKey = activePageBindingKey
                                            val navigated = newKey.isNotBlank() && prevKey.isNotBlank() && newKey != prevKey
                                            activePageUrl = u
                                            activePageTitle = t
                                            urlInput = u
                                            if (navigated) {
                                                clearDetectedStreamState(
                                                    newBindingKey = newKey,
                                                    reason = "Navegación detectada ($prevKey → $newKey): stream anterior limpiado"
                                                )
                                                statusBanner = if (StreamSniffer.isTikTokLivePageUrl(u)) {
                                                    val nextUser = StreamSniffer.extractTikTokUser(u)
                                                    "Nuevo live: @$nextUser — verificando..."
                                                } else if (StreamSniffer.isTikTokFeedUrl(u)) {
                                                    "Feed de TikTok: abre un /@usuario/live para capturar"
                                                } else {
                                                    ""
                                                }
                                                if (StreamSniffer.isTikTokLivePageUrl(u) && lastVerifyBindingKey != newKey) {
                                                    runTikTokVerify(u, isRetry = false)
                                                }
                                            } else if (prevKey.isBlank() && newKey.isNotBlank()) {
                                                activePageBindingKey = newKey
                                            }
                                        },
                                        onPageLoaded = { loadedUrl ->
                                            if (StreamSniffer.isTikTokLivePageUrl(loadedUrl) &&
                                                tikTokInfo != null &&
                                                tikTokInfo?.ok == false &&
                                                lastTikTokRetriedUrl != loadedUrl
                                            ) {
                                                lastTikTokRetriedUrl = loadedUrl
                                                runTikTokVerify(loadedUrl, isRetry = true)
                                            }
                                        },
                                        onNetworkStream = { streamUrl, reqHeaders ->
                                            val hdrs = StreamSniffer.buildHeaders(
                                                activePageUrl.ifBlank { urlInput },
                                                reqHeaders,
                                                customUserAgent = currentBrowserUa()
                                            )
                                            registerCandidate(
                                                rawUrl = streamUrl,
                                                source = StreamSource.WEBVIEW,
                                                headers = hdrs,
                                                titleHint = activePageTitle,
                                                sourceTag = "NETWORK",
                                                sourcePageHref = activePageUrl.ifBlank { urlInput }
                                            )
                                        },
                                        onJsStream = { streamUrl, sourceTag, title, isPlaying, w, h, area, dur, pageHref ->
                                            val hdrs = StreamSniffer.buildHeaders(
                                                pageHref.ifBlank { activePageUrl.ifBlank { urlInput } },
                                                customUserAgent = currentBrowserUa()
                                            )
                                            registerCandidate(
                                                rawUrl = streamUrl,
                                                source = StreamSource.JS_JSON,
                                                headers = hdrs,
                                                titleHint = title,
                                                isPlaying = isPlaying,
                                                vWidth = w,
                                                vHeight = h,
                                                areaPx = area,
                                                durationSec = dur,
                                                sourceTag = sourceTag,
                                                sourcePageHref = pageHref
                                            )
                                        },
                                        onRendererDied = {
                                            webViewVersion++
                                        }
                                    ).also { webViewRef = it }
                                },
                                update = { wv ->
                                    val targetVis = if (selectedTab == 0 && superLiveUrl == null) View.VISIBLE else View.INVISIBLE
                                    if (wv.visibility != targetVis) {
                                        wv.visibility = targetVis
                                        if (targetVis == View.VISIBLE) wv.invalidate()
                                    }
                                }
                            )
                        }

                        if (superLiveUrl != null && selectedTab == 0) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(ComposeColor.Black)
                            ) {
                                AndroidView(
                                    modifier = Modifier.fillMaxSize(),
                                    factory = { ctx ->
                                        FrameLayout(ctx).also { fl ->
                                            superLiveContainer = fl
                                        }
                                    }
                                )
                                Row(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .fillMaxWidth()
                                        .background(ComposeColor(0xCC12141A))
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Button(
                                        onClick = { onSuperLiveStartRec() },
                                        enabled = superLiveVideoReady && !superLiveRecording,
                                        colors = ButtonDefaults.buttonColors(containerColor = ComposeColor(0xFFE53935)),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Default.FiberManualRecord, null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(if (superLiveRecording) "Grabando..." else "Grabar", fontWeight = FontWeight.Bold)
                                    }
                                    Button(
                                        onClick = { onSuperLiveStopRec() },
                                        enabled = superLiveRecording,
                                        colors = ButtonDefaults.buttonColors(containerColor = ComposeColor(0xFF424756)),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Default.Stop, null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Parar", fontWeight = FontWeight.Bold)
                                    }
                                    IconButton(
                                        onClick = {
                                            val url = superLiveUrl
                                            val container = superLiveContainer
                                            if (url != null && container != null) {
                                                onStartSuperLive(url, container, true)
                                            }
                                        },
                                        enabled = !superLiveRecording
                                    ) {
                                        Icon(
                                            Icons.Default.Refresh,
                                            contentDescription = "Reintentar con nuevo GUID"
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            superLiveUrl = null
                                            superLiveContainer = null
                                            onReleaseSuperLive()
                                            statusBanner = ""
                                        }
                                    ) {
                                        Text("Cerrar")
                                    }
                                }
                            }
                        }

                        if (selectedTab == 0 && superLiveUrl == null && (validatedLive.value != null || discardedCandidates.isNotEmpty() || tikTokInfo != null)) {
                            val fabHasLive = validatedLive.value != null
                            val ttWarn = tikTokInfo != null && tikTokInfo?.ok == false
                            val fabColor = when {
                                fabHasLive && ttWarn -> ComposeColor(0xFFF9A825)
                                fabHasLive -> ComposeColor(0xFFE53935)
                                ttWarn -> ComposeColor(0xFF7A5F1A)
                                else -> ComposeColor(0xFF424756)
                            }
                            ExtendedFloatingActionButton(
                                onClick = { showQualitySheet = true },
                                containerColor = fabColor,
                                contentColor = if (fabHasLive && ttWarn) ComposeColor.Black else ComposeColor.White,
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(16.dp),
                                icon = { Icon(Icons.Default.FiberManualRecord, null) },
                                text = {
                                    Text(
                                        when {
                                            fabHasLive && ttWarn -> "Live (aviso)"
                                            fabHasLive -> "Live detectado"
                                            tikTokInfo != null -> "Revisar aviso"
                                            else -> "Aún sin live (${discardedCandidates.size} desc.)"
                                        },
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            )
                        }
                    }
                }
            }

            when (selectedTab) {
                1 -> RecordingTab(
                    state = recState,
                    sessions = recSessions,
                    tools = tools,
                    onSelectSession = { RecordingService.selectSession(it) },
                    onAddBatch = { showBatchDialog = true },
                    onPause = { RecordingService.pause(context, recState.sessionId) },
                    onResume = { RecordingService.resume(context, recState.sessionId) },
                    onStop = { RecordingService.stop(context, recState.sessionId) },
                    onClearLogs = { RecordingService.clearLogs(recState.sessionId) },
                    onCopyLogs = {
                        val text = LogSanitizer.mask(recState.logs.joinToString("\n"))
                        if (text.isNotBlank()) {
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("StreamRecorder log", text))
                            Toast.makeText(context, "Log copiado", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "No hay log para copiar", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onOpenLast = { openUri(context, recState.lastSavedUri) }
                )
                2 -> HistoryTab(
                    urlHistory = urlHistory,
                    recHistory = recHistory,
                    onReanalyze = { u -> analyzeUrl(u) },
                    onOpenRecording = { uri -> openUri(context, uri) },
                    onShareRecording = { uri, name -> shareUri(context, uri, name) }
                )
                3 -> SettingsTab(
                    settings = settings,
                    tools = tools,
                    onSettingsChange = { updated ->
                        settings = updated
                        selectedExtractEngine = updated.defaultExtractEngine
                        selectedRecordEngine = updated.defaultRecordEngine
                        selectedStartMode = updated.defaultStartMode
                        StorageHelper.saveSettings(context, updated)
                    }
                )
            }
        }
    }

    pendingMismatchPrompt?.let { (warnMsg, onProceed) ->
        AlertDialog(
            onDismissRequest = { pendingMismatchPrompt = null },
            title = { Text("Usuario no coincide") },
            text = {
                Text(
                    "$warnMsg\n\n¿Seguro que quieres grabar este stream de todas formas?",
                    fontSize = 13.sp,
                    color = ComposeColor(0xFFEAECEF)
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingMismatchPrompt = null
                        onProceed()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ComposeColor(0xFFF9A825),
                        contentColor = ComposeColor.Black
                    )
                ) {
                    Text("Grabar de todas formas", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingMismatchPrompt = null }) {
                    Text("Cancelar")
                }
            }
        )
    }

    pendingUsernameForPlatform?.let { uname ->
        AlertDialog(
            onDismissRequest = { pendingUsernameForPlatform = null },
            title = { Text("¿Qué plataforma es @$uname?") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("Elige la plataforma para abrir su en vivo:", fontSize = 12.sp, color = ComposeColor(0xFFB0B8C8))
                    SUPPORTED_PLATFORMS.forEach { p ->
                        OutlinedButton(
                            onClick = {
                                pendingUsernameForPlatform = null
                                analyzeUrl(p.buildLiveUrl(uname))
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(p.name)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pendingUsernameForPlatform = null }) {
                    Text("Cancelar")
                }
            }
        )
    }

    if (showExploreSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showExploreSheet = false },
            sheetState = sheetState,
            containerColor = AppDarkColors.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Explorar en vivos", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("Abre el directorio de directos o pega un enlace compatible con yt-dlp:", fontSize = 12.sp, color = ComposeColor(0xFFB0B8C8))
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(320.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(SUPPORTED_PLATFORMS) { p ->
                        Card(
                            colors = CardDefaults.cardColors(containerColor = AppDarkColors.surfaceVariant),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showExploreSheet = false
                                    selectedTab = 0
                                    if (superLiveUrl != null) {
                                        superLiveUrl = null
                                        superLiveContainer = null
                                        onReleaseSuperLive()
                                    }
                                    urlInput = p.exploreUrl
                                    activePageUrl = p.exploreUrl
                                    clearDetectedStreamState(StreamSniffer.pageBindingKey(p.exploreUrl))
                                    statusBanner = if (StreamSniffer.isTikTokFeedUrl(p.exploreUrl)) {
                                        "Feed de TikTok: abre un /@usuario/live para capturar"
                                    } else {
                                        ""
                                    }
                                    webViewRef?.loadUrl(p.exploreUrl)
                                }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.Public, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(p.name, fontWeight = FontWeight.SemiBold)
                                    Text(p.exploreUrl, fontSize = 11.sp, color = ComposeColor(0xFF9AA4B2), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    if (showBatchDialog) {
        AlertDialog(
            onDismissRequest = { if (!isBatchRunning) showBatchDialog = false },
            title = { Text("Añadir varias grabaciones") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Pega una URL o @usuario por línea (TikTok, Twitch, Kick, YouTube y sitios de yt-dlp):",
                        fontSize = 12.sp,
                        color = ComposeColor(0xFFB0B8C8)
                    )
                    OutlinedTextField(
                        value = batchText,
                        onValueChange = { batchText = it },
                        minLines = 5,
                        maxLines = 10,
                        placeholder = { Text("https://www.twitch.tv/canal\nhttps://www.tiktok.com/@user/live\nhttps://kick.com/canal") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { startBatchUrls(batchText) },
                    enabled = batchText.isNotBlank() && !isBatchRunning
                ) {
                    Text("Grabar todas")
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatchDialog = false }) {
                    Text("Cancelar")
                }
            }
        )
    }

    if (showQualitySheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showQualitySheet = false },
            sheetState = sheetState,
            containerColor = AppDarkColors.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text("Resultado de validación", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))

                Text("Motor de grabación:", fontSize = 12.sp, color = ComposeColor(0xFFB0B8C8))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(RecordEngine.AUTO, RecordEngine.NATIVE_OKHTTP, RecordEngine.FFMPEG).forEach { eng ->
                        FilterChip(
                            selected = selectedRecordEngine == eng,
                            onClick = { selectedRecordEngine = eng },
                            label = { Text(eng.label, fontSize = 10.sp) }
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(RecordEngine.STREAMLINK, RecordEngine.YT_DLP).forEach { eng ->
                        FilterChip(
                            selected = selectedRecordEngine == eng,
                            onClick = { selectedRecordEngine = eng },
                            label = { Text(eng.label, fontSize = 10.sp) }
                        )
                    }
                }

                Text("Inicio de grabación:", fontSize = 12.sp, color = ComposeColor(0xFFB0B8C8))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StartMode.entries.forEach { m ->
                        FilterChip(
                            selected = selectedStartMode == m,
                            onClick = { selectedStartMode = m },
                            label = { Text(m.label, fontSize = 10.sp) }
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))

                tikTokInfo?.let { tt ->
                    val hasWebViewStream = validatedLive.value != null
                    val isHardBlock = tt.status == "OFFLINE" && !hasWebViewStream
                    val cardBg = when {
                        tt.ok -> ComposeColor(0xFF1A2E25)
                        isHardBlock -> ComposeColor(0xFF3A1E24)
                        else -> ComposeColor(0xFF3E3214) // aviso amarillo
                    }
                    val accent = when {
                        tt.ok -> ComposeColor(0xFF81C784)
                        isHardBlock -> ComposeColor(0xFFFF8A80)
                        else -> ComposeColor(0xFFFFD54F)
                    }
                    Card(colors = CardDefaults.cardColors(containerColor = cardBg), modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                when {
                                    tt.ok -> "TikTok verificado"
                                    hasWebViewStream -> "Aviso: validación fallida, pero WebView detectó stream"
                                    tt.status == "OFFLINE" -> "Usuario offline"
                                    tt.status == "REDIRECT_MISMATCH" -> "TikTok redirigió a otro live"
                                    else -> "No pude verificar el live"
                                },
                                fontWeight = FontWeight.Bold,
                                color = accent
                            )
                            Text("Esperado: @${tt.expectedUser} • Resuelto: @${tt.resolvedUser.ifBlank { "?" }}", fontSize = 11.sp)
                            Text("room_id: ${tt.roomId.ifBlank { "-" }} • is_live=${tt.isLive} • Calidad: ${tt.qualityLabel.ifBlank { "-" }}", fontSize = 11.sp)
                            if (!tt.ok) {
                                Text(tt.rejectReason.ifBlank { "Respuesta vacía de yt-dlp" }, fontSize = 11.sp, color = accent)
                                if (tt.rawResponse.isNotBlank()) {
                                    Text(
                                        "RAW: ${LogSanitizer.mask(tt.rawResponse.take(220))}",
                                        fontSize = 9.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = ComposeColor(0xFFC5CDD9),
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (!tt.ok && (hasWebViewStream || tt.status != "REDIRECT_MISMATCH")) {
                                Spacer(Modifier.height(4.dp))
                                Button(
                                    onClick = {
                                        showQualitySheet = false
                                        val overrideStream = validatedLive.value?.let { mergeVerifiedTikTokInfo(it, tt) } ?: StreamQuality(
                                            id = "TT_FORCE_${tt.roomId.ifBlank { tt.expectedUser }}",
                                            url = tt.inputUrl,
                                            pageUrl = tt.inputUrl,
                                            label = tt.qualityLabel.ifBlank { "Best" },
                                            resolution = tt.resolution,
                                            bitrateKbps = tt.bitrateKbps,
                                            format = StreamFormat.HLS,
                                            source = StreamSource.YT_DLP,
                                            headers = StreamSniffer.buildHeaders(tt.inputUrl, customUserAgent = currentBrowserUa()),
                                            titleHint = tt.title,
                                            channelHint = tt.resolvedUser.ifBlank { tt.expectedUser },
                                            roomId = tt.roomId,
                                            expectedUser = tt.expectedUser,
                                            resolvedUser = tt.resolvedUser,
                                            isLive = tt.isLive
                                        )
                                        val eng = if (validatedLive.value != null) selectedRecordEngine else RecordEngine.YT_DLP
                                        startRecordingRequest(
                                            stream = overrideStream,
                                            engine = eng,
                                            forceAllowUnverified = true,
                                            rawValidationLog = tt.rawResponse
                                        )
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = ComposeColor(0xFFF9A825), contentColor = ComposeColor.Black),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Grabar de todas formas", fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }

                val mainLiveRaw = validatedLive.value
                if (mainLiveRaw == null) {
                    Text(
                        "Aún no se detectó el live, sigue reproduciendo",
                        color = ComposeColor(0xFFB0B8C8),
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                } else {
                    val mainLive = mergeVerifiedTikTokInfo(mainLiveRaw)
                    val forceMain = tikTokInfo != null && tikTokInfo?.ok == false
                    val engineDecision = RecordingService.previewEngineDecision(selectedRecordEngine, mainLive, tools.ffmpeg)
                    val mismatchWarn = userMismatchWarning(mainLive)
                    val displayUser = mainLive.resolvedUser
                        .ifBlank { mainLive.expectedUser }
                        .ifBlank { mainLive.channelHint }
                        .removePrefix("@")
                        .ifBlank { "-" }
                    val displayExpected = mainLive.expectedUser.removePrefix("@")
                    val displayRoomId = mainLive.roomId.ifBlank { "-" }
                    val displayRes = mainLive.resolution.ifBlank { "No detectada" }
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = if (mismatchWarn != null) ComposeColor(0xFF4A251B) else AppDarkColors.surfaceVariant
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showQualitySheet = false
                                startRecordingRequest(
                                    stream = mainLive,
                                    engine = selectedRecordEngine,
                                    forceAllowUnverified = forceMain,
                                    rawValidationLog = if (forceMain) tikTokInfo?.rawResponse.orEmpty() else ""
                                )
                            }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("Live detectado — ${mainLive.displayQuality}", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                Text(
                                    "Usuario: @$displayUser" +
                                        if (displayExpected.isNotBlank() && !displayExpected.equals(displayUser, ignoreCase = true)) {
                                            " (esperado: @$displayExpected)"
                                        } else "",
                                    fontSize = 11.sp,
                                    color = if (mismatchWarn != null) ComposeColor(0xFFFFAB91) else AppDarkColors.onSurface
                                )
                                Text(
                                    "room_id: $displayRoomId • Resolución: $displayRes",
                                    fontSize = 11.sp,
                                    color = ComposeColor(0xFFD0D7E2)
                                )
                                Text(
                                    "Motor: ${RecordingService.engineDisplayLabel(engineDecision.engine)} • ${mainLive.format.name} • ${mainLive.source.label}",
                                    fontSize = 11.sp,
                                    color = if (forceMain) ComposeColor(0xFFFFD54F) else ComposeColor(0xFF81C784)
                                )
                                Text(
                                    "Motivo: ${engineDecision.reason}",
                                    fontSize = 10.sp,
                                    color = ComposeColor(0xFFB0B8C8)
                                )
                                Text(
                                    "Host: ${mainLive.domain.ifBlank { "-" }}",
                                    fontSize = 10.sp,
                                    color = ComposeColor(0xFF9AA4B2)
                                )
                                if (mismatchWarn != null) {
                                    Text(
                                        "⚠ $mismatchWarn",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = ComposeColor(0xFFFFD54F)
                                    )
                                }
                                if (mainLive.validationReason.isNotBlank()) {
                                    Text(mainLive.validationReason, fontSize = 10.sp, color = ComposeColor(0xFFB0B8C8))
                                }
                            }
                            Icon(Icons.Default.FiberManualRecord, null, tint = ComposeColor(0xFFE53935))
                        }
                    }

                    if (validatedVariants.size > 1) {
                        Spacer(Modifier.height(8.dp))
                        Text("Otras calidades (${validatedVariants.size}):", fontSize = 12.sp, color = ComposeColor(0xFFB0B8C8))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            validatedVariants.take(8).forEach { rawVariant ->
                                val variant = mergeVerifiedTikTokInfo(rawVariant)
                                OutlinedButton(
                                    onClick = {
                                        showQualitySheet = false
                                        startRecordingRequest(
                                            stream = variant,
                                            engine = selectedRecordEngine,
                                            forceAllowUnverified = forceMain
                                        )
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("${variant.displayQuality} (${variant.format.name})", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                Text(
                    "${if (showDiscarded) "▼" else "▶"} Descartados / Log de detección (${discardedCandidates.size})",
                    fontSize = 12.sp,
                    color = ComposeColor(0xFF9AA4B2),
                    modifier = Modifier
                        .clickable { showDiscarded = !showDiscarded }
                        .padding(vertical = 6.dp)
                )
                if (showDiscarded) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(discardedCandidates) { d ->
                            Text("[${d.domain}] ${d.reason}", fontSize = 10.sp, color = ComposeColor(0xFF9AA4B2))
                        }
                        items(detectorLogs.take(25)) { l ->
                            Text(l, fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = ComposeColor(0xFF7D8798))
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createConfiguredWebView(
    ctx: Context,
    onPageChanged: (String, String) -> Unit,
    onPageLoaded: (String) -> Unit,
    onNetworkStream: (String, Map<String, String>) -> Unit,
    onJsStream: (String, String, String, Boolean, Int, Int, Long, Double, String) -> Unit,
    onRendererDied: () -> Unit
): WebView {
    val wv = WebView(ctx)
    wv.layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
    )
    wv.setBackgroundColor(Color.parseColor("#121212"))
    wv.setLayerType(View.LAYER_TYPE_HARDWARE, null)

    val cookieManager = CookieManager.getInstance()
    cookieManager.setAcceptCookie(true)
    cookieManager.setAcceptThirdPartyCookies(wv, true)

    wv.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        databaseEnabled = true
        mediaPlaybackRequiresUserGesture = false
        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        useWideViewPort = true
        loadWithOverviewMode = true
        builtInZoomControls = true
        displayZoomControls = false
        userAgentString = StreamSniffer.DESKTOP_USER_AGENT
        cacheMode = WebSettings.LOAD_DEFAULT
    }

    wv.addJavascriptInterface(
        StreamSniffer.JsBridge { url, tag, title, playing, w, h, area, dur, pageHref ->
            wv.post { onJsStream(url, tag, title, playing, w, h, area, dur, pageHref) }
        },
        "AndroidSniffer"
    )

    wv.webChromeClient = object : WebChromeClient() {
        override fun onReceivedTitle(view: WebView?, title: String?) {
            val u = view?.url.orEmpty()
            if (u.isNotBlank()) onPageChanged(u, title.orEmpty())
        }
    }

    wv.webViewClient = object : WebViewClient() {
        override fun onPageFinished(view: WebView?, url: String?) {
            if (!url.isNullOrBlank()) {
                onPageChanged(url, view?.title.orEmpty())
                onPageLoaded(url)
            }
            view?.evaluateJavascript(StreamSniffer.INJECTED_SNIFFER_JS, null)
        }

        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            if (!url.isNullOrBlank()) onPageChanged(url, view?.title.orEmpty())
            view?.evaluateJavascript(StreamSniffer.INJECTED_SNIFFER_JS, null)
        }

        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?
        ): WebResourceResponse? {
            val reqUrl = request?.url?.toString().orEmpty()
            if (StreamSniffer.isStreamUrl(reqUrl)) {
                val headers = request?.requestHeaders ?: emptyMap()
                wv.post { onNetworkStream(reqUrl, headers) }
            }
            return super.shouldInterceptRequest(view, request)
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            try {
                (view?.parent as? ViewGroup)?.removeView(view)
                view?.destroy()
            } catch (_: Exception) {
            }
            onRendererDied()
            return true
        }
    }

    return wv
}

@Composable
private fun RecordingTab(
    state: RecordingUiState,
    sessions: List<RecordingUiState>,
    tools: ToolAvailability,
    onSelectSession: (String) -> Unit,
    onAddBatch: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onClearLogs: () -> Unit,
    onCopyLogs: () -> Unit,
    onOpenLast: () -> Unit
) {
    val logListState = rememberLazyListState()
    val errorNotInTail = state.lastError.isNotBlank() &&
        (state.logs.lastOrNull()?.contains(state.lastError) != true)
    val totalLogItems = state.logs.size + if (errorNotInTail) 1 else 0

    LaunchedEffect(state.sessionId, totalLogItems) {
        if (totalLogItems > 0) {
            logListState.animateScrollToItem(totalLogItems - 1)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AppDarkColors.background)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Grabación en vivo", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            AssistChip(
                onClick = onAddBatch,
                leadingIcon = { Icon(Icons.Default.Add, null, modifier = Modifier.size(16.dp)) },
                label = { Text("Añadir varias", fontSize = 11.sp) }
            )
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ToolBadge("FFmpeg", tools.ffmpeg)
            ToolBadge("ffprobe", tools.ffprobe)
            ToolBadge("yt-dlp", tools.ytDlp)
            ToolBadge("Streamlink", tools.streamlink)
        }

        if (sessions.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                sessions.forEach { s ->
                    val prefix = when {
                        s.isRecording && !s.isPaused -> "● "
                        s.isPaused -> "❚❚ "
                        s.lastError.isNotBlank() -> "✗ "
                        else -> "✓ "
                    }
                    FilterChip(
                        selected = s.sessionId == state.sessionId,
                        onClick = { onSelectSession(s.sessionId) },
                        label = {
                            Text(
                                "$prefix${s.channelName.ifBlank { s.sessionId.take(6) }}",
                                fontSize = 11.sp,
                                maxLines = 1
                            )
                        }
                    )
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = AppDarkColors.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    state.statusText,
                    fontWeight = FontWeight.Bold,
                    color = when {
                        state.isCorrupted -> ComposeColor(0xFFEF5350)
                        state.isRecording && !state.isPaused -> ComposeColor(0xFF4CAF50)
                        state.isPaused -> ComposeColor(0xFFFFC107)
                        state.lastError.isNotBlank() -> ComposeColor(0xFFE53935)
                        else -> AppDarkColors.onSurface
                    }
                )
                if (state.expectedUser.isNotBlank() || state.roomId.isNotBlank()) {
                    Text(
                        "Esperado: @${state.expectedUser} • Resuelto: @${state.resolvedUser} • room_id=${state.roomId.ifBlank { "-" }}",
                        fontSize = 11.sp,
                        color = ComposeColor(0xFFB0B8C8)
                    )
                }
                if (state.outputFileName.isNotBlank()) {
                    Text(state.outputFileName, fontSize = 12.sp, color = ComposeColor(0xFFB0B8C8))
                }
                if (state.activeEngine.isNotBlank()) {
                    Text(
                        "Motor: ${state.activeEngine} • ${state.startModeLabel.ifBlank { "-" }} • Calidad: ${state.qualityLabel}",
                        fontSize = 11.sp
                    )
                }

                Spacer(Modifier.height(2.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    MetricBox("Tiempo", StorageHelper.formatDuration(state.elapsedSeconds))
                    MetricBox("Tamaño", StorageHelper.formatBytes(state.bytesDownloaded))
                    MetricBox("Velocidad", "${StorageHelper.formatBytes(state.speedBytesPerSec)}/s")
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    MetricBox("Segmentos", state.segmentsCount.toString())
                    MetricBox("Reintentos", "${state.retriesCount}/${state.maxRetries}")
                    MetricBox("Estado", if (state.isRemuxing) "Remux" else if (state.isRecording) "Activo" else "Listo")
                }

                Spacer(Modifier.height(4.dp))
                if (state.isRecording) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { if (state.isPaused) onResume() else onPause() },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(if (state.isPaused) Icons.Default.PlayArrow else Icons.Default.Pause, null)
                            Spacer(Modifier.width(4.dp))
                            Text(if (state.isPaused) "Reanudar" else "Pausar")
                        }
                        Button(
                            onClick = onStop,
                            colors = ButtonDefaults.buttonColors(containerColor = ComposeColor(0xFFE53935)),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Stop, null)
                            Spacer(Modifier.width(4.dp))
                            Text("Detener")
                        }
                    }
                } else if (state.lastSavedUri.isNotBlank()) {
                    Button(onClick = onOpenLast, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.PlayArrow, null)
                        Spacer(Modifier.width(6.dp))
                        Text("Abrir última grabación")
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "Log de esta grabación (${totalLogItems})",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = ComposeColor(0xFFB0B8C8)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = onCopyLogs,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Copiar log", fontSize = 11.sp)
                }
                OutlinedButton(
                    onClick = onClearLogs,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Icon(Icons.Default.DeleteSweep, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Limpiar", fontSize = 11.sp)
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = ComposeColor(0xFF12141A)),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            if (totalLogItems == 0) {
                Box(modifier = Modifier.fillMaxSize().padding(12.dp), contentAlignment = Alignment.Center) {
                    Text("Sin registros en esta grabación", fontSize = 12.sp, color = ComposeColor(0xFF6B7382))
                }
            } else {
                LazyColumn(
                    state = logListState,
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(state.logs) { line ->
                        val isError = line.startsWith("ERROR:", true) || line.contains("DAÑADA", true) || line.startsWith("ABORTADO", true)
                        val isWarn = line.startsWith("AVISO", true) || line.contains("UNVERIFIED", true)
                        val isHeader = line.startsWith("=== ") && line.endsWith(" ===")
                        Text(
                            line,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = if (isError || isHeader) FontWeight.Bold else FontWeight.Normal,
                            color = when {
                                isError -> ComposeColor(0xFFFF5252)
                                isWarn -> ComposeColor(0xFFFFD54F)
                                isHeader -> ComposeColor(0xFF64B5F6)
                                else -> ComposeColor(0xFFC5CDD9)
                            }
                        )
                    }
                    if (errorNotInTail) {
                        item {
                            Text(
                                "ERROR: ${state.lastError}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = ComposeColor(0xFFFF5252)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolBadge(name: String, ok: Boolean) {
    val bg = if (ok) ComposeColor(0xFF1E3A2F) else ComposeColor(0xFF3A1E24)
    val fg = if (ok) ComposeColor(0xFF66BB6A) else ComposeColor(0xFFEF5350)
    Box(
        modifier = Modifier
            .background(bg, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Text("$name ${if (ok) "✓" else "✗"}", fontSize = 10.sp, color = fg, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun MetricBox(label: String, value: String) {
    Column(horizontalAlignment = Alignment.Start) {
        Text(label, fontSize = 10.sp, color = ComposeColor(0xFF8C96A8))
        Text(value, fontWeight = FontWeight.Bold, fontSize = 14.sp)
    }
}

@Composable
private fun HistoryTab(
    urlHistory: List<UrlHistoryItem>,
    recHistory: List<RecordingHistoryItem>,
    onReanalyze: (String) -> Unit,
    onOpenRecording: (String) -> Unit,
    onShareRecording: (String, String) -> Unit
) {
    var mode by remember { mutableIntStateOf(0) }
    val fmt = remember { SimpleDateFormat("dd/MM HH:mm", Locale.US) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AppDarkColors.background)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Historial", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = mode == 0,
                onClick = { mode = 0 },
                label = { Text("URLs analizadas (${urlHistory.size})") }
            )
            FilterChip(
                selected = mode == 1,
                onClick = { mode = 1 },
                label = { Text("Grabaciones (${recHistory.size})") }
            )
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (mode == 0) {
                items(urlHistory) { item ->
                    Card(colors = CardDefaults.cardColors(containerColor = AppDarkColors.surface)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                                Text(item.url, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 11.sp, color = ComposeColor(0xFF9AA4B2))
                                Text("${fmt.format(Date(item.timestamp))} • ${item.streamsCount} live", fontSize = 10.sp, color = ComposeColor(0xFF7D8798))
                            }
                            IconButton(onClick = { onReanalyze(item.url) }) {
                                Icon(Icons.Default.Refresh, contentDescription = "Re-analizar")
                            }
                        }
                    }
                }
            } else {
                items(recHistory) { rec ->
                    Card(colors = CardDefaults.cardColors(containerColor = AppDarkColors.surface)) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (rec.thumbnailPath.isNotBlank()) {
                                val bmp = remember(rec.thumbnailPath) { BitmapFactory.decodeFile(rec.thumbnailPath) }
                                if (bmp != null) {
                                    Image(
                                        bitmap = bmp.asImageBitmap(),
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(140.dp)
                                            .background(ComposeColor.Black)
                                    )
                                    Spacer(Modifier.height(4.dp))
                                }
                            }
                            if (rec.isCorrupted) {
                                Text(
                                    "DAÑADA: ${rec.corruptedReason}",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = ComposeColor(0xFFEF5350)
                                )
                            }
                            Text(rec.fileName, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "${StorageHelper.formatBytes(rec.sizeBytes)} • ${StorageHelper.formatDuration(rec.durationSec)} • ${rec.engine}" +
                                    if (rec.isFallbackRaw) " • Original sin remux" else "",
                                fontSize = 11.sp,
                                color = ComposeColor(0xFF9AA4B2)
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { onOpenRecording(rec.savedUri) }) {
                                    Icon(Icons.Default.PlayArrow, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Abrir")
                                }
                                OutlinedButton(onClick = { onShareRecording(rec.savedUri, rec.fileName) }) {
                                    Icon(Icons.Default.Share, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Compartir")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsTab(
    settings: AppSettings,
    tools: ToolAvailability,
    onSettingsChange: (AppSettings) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AppDarkColors.background)
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Ajustes y motores", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

        Card(colors = CardDefaults.cardColors(containerColor = AppDarkColors.surface)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Build, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Estado de herramientas", fontWeight = FontWeight.SemiBold)
                }
                Text("FFmpeg (libffmpeg.so): ${if (tools.ffmpeg) "Listo" else "No disponible"}", fontSize = 12.sp)
                Text(
                    "ffprobe: ${if (tools.ffprobe) "Listo (${tools.ffprobeVersion})" else "ERROR: ${tools.ffprobeError}"}",
                    fontSize = 12.sp,
                    color = if (tools.ffprobe) ComposeColor(0xFF81C784) else ComposeColor(0xFFFF8A80)
                )
                Text("yt-dlp (Chaquopy): ${if (tools.ytDlp) tools.ytDlpVersion else "No disponible"}", fontSize = 12.sp)
                Text("Streamlink (Chaquopy): ${if (tools.streamlink) tools.streamlinkVersion else "No disponible"}", fontSize = 12.sp)
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = AppDarkColors.surface)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Convertir a MP4 sin recodificar", fontWeight = FontWeight.SemiBold)
                        Text("FFmpeg → MediaMuxer → marca dañada si falla", fontSize = 11.sp, color = ComposeColor(0xFF9AA4B2))
                    }
                    Switch(
                        checked = settings.remuxToMp4,
                        onCheckedChange = { onSettingsChange(settings.copy(remuxToMp4 = it)) }
                    )
                }

                Text("Motor extractor por defecto", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ExtractEngine.entries.forEach { eng ->
                        FilterChip(
                            selected = settings.defaultExtractEngine == eng,
                            onClick = { onSettingsChange(settings.copy(defaultExtractEngine = eng)) },
                            label = { Text(if (eng == ExtractEngine.AUTO) "Auto" else eng.label, fontSize = 10.sp) }
                        )
                    }
                }

                Text("Inicio de grabación por defecto", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StartMode.entries.forEach { m ->
                        FilterChip(
                            selected = settings.defaultStartMode == m,
                            onClick = { onSettingsChange(settings.copy(defaultStartMode = m)) },
                            label = { Text(m.label, fontSize = 10.sp) }
                        )
                    }
                }

                Text("Reintentos si cae internet: ${settings.maxRetries}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(5, 10, 15, 20).forEach { r ->
                        FilterChip(
                            selected = settings.maxRetries == r,
                            onClick = { onSettingsChange(settings.copy(maxRetries = r)) },
                            label = { Text("$r") }
                        )
                    }
                }
            }
        }
    }
}

private fun openUri(context: Context, uriStr: String) {
    if (uriStr.isBlank()) return
    try {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(uriStr), "video/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Reproducir con"))
    } catch (_: Exception) {
    }
}

private fun shareUri(context: Context, uriStr: String, name: String) {
    if (uriStr.isBlank()) return
    try {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "video/*"
            putExtra(Intent.EXTRA_STREAM, Uri.parse(uriStr))
            putExtra(Intent.EXTRA_TITLE, name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Compartir grabación"))
    } catch (_: Exception) {
    }
}
