package com.personal.streamrecorder

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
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
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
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
import kotlinx.coroutines.launch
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

class MainActivity : ComponentActivity() {
    private val sharedUrlState = mutableStateOf("")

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
                    onIncomingUrlConsumed = { sharedUrlState.value = "" }
                )
            }
        }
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
    onIncomingUrlConsumed: () -> Unit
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

    val detectedStreams = remember { mutableStateListOf<StreamQuality>() }
    val seenUrls = remember { mutableSetOf<String>() }
    var showQualitySheet by remember { mutableStateOf(false) }

    var urlHistory by remember { mutableStateOf(StorageHelper.loadUrlHistory(context)) }
    var recHistory by remember { mutableStateOf(StorageHelper.loadRecordingHistory(context)) }
    var tools by remember { mutableStateOf(ToolAvailability()) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var webViewVersion by remember { mutableIntStateOf(0) }

    val recState by RecordingService.state.collectAsState()

    // Check available native + Python tools
    LaunchedEffect(Unit) {
        val ff = BinaryTools.isFfmpegAvailable(context)
        val re = BinaryTools.isNm3u8dlReAvailable(context)
        val (ytVer, slVer) = PythonBridge.getVersions(context)
        tools = ToolAvailability(
            ffmpeg = ff,
            nM3u8dlRe = re,
            ytDlp = ytVer.isNotBlank(),
            streamlink = slVer.isNotBlank(),
            ytDlpVersion = ytVer,
            streamlinkVersion = slVer
        )
    }

    // Refresh recording history when recording finishes
    LaunchedEffect(recState.isRecording, recState.lastSavedUri) {
        if (!recState.isRecording) {
            recHistory = StorageHelper.loadRecordingHistory(context)
        }
    }

    // Recover WebView rendering after sleep/idle (evita pantalla azul)
    DisposableEffect(lifecycleOwner, webViewRef) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    webViewRef?.let { wv ->
                        wv.onResume()
                        wv.resumeTimers()
                        wv.invalidate()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun registerCandidate(rawUrl: String, source: StreamSource, headers: Map<String, String>, titleHint: String) {
        val clean = StreamSniffer.unescapeCandidateUrl(rawUrl)
        if (!clean.startsWith("http")) return
        if (!seenUrls.add(clean)) return

        scope.launch {
            val fmt = ManifestParser.detectFormatFromUrl(clean)
            val baseItem = StreamQuality(
                id = "${source.name}_${clean.hashCode()}",
                url = clean,
                pageUrl = activePageUrl.ifBlank { urlInput },
                label = when (fmt) {
                    StreamFormat.FLV -> "FLV Live"
                    StreamFormat.DASH -> "DASH"
                    StreamFormat.HLS -> "HLS"
                    else -> "Stream"
                },
                format = fmt,
                source = source,
                headers = headers,
                titleHint = titleHint.ifBlank { activePageTitle },
                channelHint = StorageHelper.inferChannelFromUrl(activePageUrl.ifBlank { urlInput })
            )
            val expanded = ManifestParser.fetchAndParse(baseItem)
            expanded.forEach { item ->
                if (detectedStreams.none { it.url == item.url && it.label == item.label && it.formatId == item.formatId }) {
                    detectedStreams.add(item)
                }
            }
            detectedStreams.sortWith(
                compareByDescending<StreamQuality> { it.resolution != "Audio" }
                    .thenByDescending { it.resolution.substringAfter("x", "0").toIntOrNull() ?: 0 }
                    .thenByDescending { it.fps }
                    .thenByDescending { it.bitrateKbps }
            )
            val page = activePageUrl.ifBlank { urlInput }
            if (page.startsWith("http")) {
                StorageHelper.addUrlHistory(
                    context,
                    UrlHistoryItem(page, activePageTitle.ifBlank { page }, System.currentTimeMillis(), detectedStreams.size)
                )
                urlHistory = StorageHelper.loadUrlHistory(context)
            }
        }
    }

    fun analyzeUrl(target: String, engine: ExtractEngine = selectedExtractEngine) {
        val normalized = if (target.startsWith("http://") || target.startsWith("https://")) {
            target.trim()
        } else {
            "https://${target.trim()}"
        }
        urlInput = normalized
        activePageUrl = normalized
        detectedStreams.clear()
        seenUrls.clear()
        selectedTab = 0
        isAnalyzing = true
        statusBanner = "Analizando con ${engine.label}..."

        // Always load in WebView so cookies/login work & JS sniffer runs
        if (engine == ExtractEngine.AUTO || engine == ExtractEngine.WEBVIEW) {
            webViewRef?.loadUrl(normalized)
        }

        scope.launch {
            val headers = StreamSniffer.buildHeaders(normalized)
            val extra = mutableListOf<StreamQuality>()
            if (engine == ExtractEngine.STREAMLINK || engine == ExtractEngine.AUTO) {
                val slStreams = PythonBridge.extractWithStreamlink(context, normalized, headers)
                extra.addAll(slStreams)
            }
            if (engine == ExtractEngine.YT_DLP || (engine == ExtractEngine.AUTO && extra.isEmpty())) {
                val ytStreams = PythonBridge.extractWithYtDlp(context, normalized, headers)
                extra.addAll(ytStreams)
            }
            extra.forEach { item ->
                if (detectedStreams.none { it.url == item.url && it.label == item.label && it.formatId == item.formatId }) {
                    detectedStreams.add(item)
                }
            }
            StorageHelper.addUrlHistory(
                context,
                UrlHistoryItem(normalized, activePageTitle.ifBlank { normalized }, System.currentTimeMillis(), detectedStreams.size)
            )
            urlHistory = StorageHelper.loadUrlHistory(context)
            isAnalyzing = false
            statusBanner = if (detectedStreams.isNotEmpty()) {
                "${detectedStreams.size} calidades listas"
            } else {
                "Esperando stream en WebView (inicia sesion o dale play si hace falta)"
            }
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
                            tint = if (recState.isRecording) ComposeColor(0xFFE53935) else ComposeColor.Unspecified
                        )
                    },
                    label = { Text("Grabando") }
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
            // Keep WebView mounted for login session persistence, avoiding blue-screen rebuilds
            Box(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Top URL Bar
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
                            placeholder = { Text("Pega URL de Twitch, Kick, TikTok, X, YouTube…") },
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(6.dp))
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

                    // Extract engine selector row
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ExtractEngine.entries.forEach { eng ->
                            FilterChip(
                                selected = selectedExtractEngine == eng,
                                onClick = { selectedExtractEngine = eng },
                                label = {
                                    Text(
                                        text = when (eng) {
                                            ExtractEngine.AUTO -> "Auto"
                                            else -> eng.label
                                        },
                                        fontSize = 11.sp
                                    )
                                }
                            )
                        }
                    }

                    if (statusBanner.isNotBlank()) {
                        Text(
                            text = statusBanner,
                            fontSize = 11.sp,
                            color = ComposeColor(0xFFB0B8C8),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
                        )
                    }

                    // WebView container with dark background (fixes idle blue surface)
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
                                            activePageUrl = u
                                            activePageTitle = t
                                            urlInput = u
                                        },
                                        onNetworkStream = { streamUrl, reqHeaders ->
                                            val hdrs = StreamSniffer.buildHeaders(activePageUrl.ifBlank { urlInput }, reqHeaders)
                                            registerCandidate(streamUrl, StreamSource.WEBVIEW, hdrs, activePageTitle)
                                        },
                                        onJsStream = { streamUrl, _, title ->
                                            val hdrs = StreamSniffer.buildHeaders(activePageUrl.ifBlank { urlInput })
                                            registerCandidate(streamUrl, StreamSource.JS_JSON, hdrs, title)
                                        },
                                        onRendererDied = {
                                            webViewVersion++
                                        }
                                    ).also { webViewRef = it }
                                },
                                update = { wv ->
                                    val targetVis = if (selectedTab == 0) View.VISIBLE else View.INVISIBLE
                                    if (wv.visibility != targetVis) {
                                        wv.visibility = targetVis
                                        if (selectedTab == 0) wv.invalidate()
                                    }
                                }
                            )
                        }

                        // Floating Record button right over the browser
                        if (selectedTab == 0 && detectedStreams.isNotEmpty()) {
                            ExtendedFloatingActionButton(
                                onClick = { showQualitySheet = true },
                                containerColor = ComposeColor(0xFFE53935),
                                contentColor = ComposeColor.White,
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(16.dp),
                                icon = { Icon(Icons.Default.FiberManualRecord, null) },
                                text = { Text("Grabar (${detectedStreams.size})", fontWeight = FontWeight.Bold) }
                            )
                        }
                    }
                }
            }
                        // Other tabs rendered as opaque dark overlays so WebView stays alive cleanly
            when (selectedTab) {
                1 -> RecordingTab(
                    state = recState,
                    tools = tools,
                    onPause = { RecordingService.pause(context) },
                    onResume = { RecordingService.resume(context) },
                    onStop = { RecordingService.stop(context) },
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
                        StorageHelper.saveSettings(context, updated)
                    }
                )
            }
        }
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
            ) {
                Text("Selecciona calidad y motor", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))

                Text("Motor de grabacion:", fontSize = 12.sp, color = ComposeColor(0xFFB0B8C8))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        RecordEngine.AUTO,
                        RecordEngine.N_M3U8DL_RE,
                        RecordEngine.FFMPEG,
                        RecordEngine.NATIVE_OKHTTP,
                        RecordEngine.STREAMLINK,
                        RecordEngine.YT_DLP
                    ).take(4).forEach { eng ->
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

                Spacer(Modifier.height(10.dp))
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(340.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(detectedStreams) { q ->
                        Card(
                            colors = CardDefaults.cardColors(containerColor = AppDarkColors.surfaceVariant),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showQualitySheet = false
                                    RecordingService.start(
                                        context,
                                        RecordingService.StartRequest(
                                            stream = q,
                                            engine = selectedRecordEngine,
                                            remuxToMp4 = settings.remuxToMp4,
                                            maxRetries = settings.maxRetries
                                        )
                                    )
                                    selectedTab = 1
                                }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(q.displayQuality, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                    Text(
                                        "${q.format.name} • Origen: ${q.source.label}" +
                                            if (q.codecs.isNotBlank()) " • ${q.codecs}" else "",
                                        fontSize = 11.sp,
                                        color = ComposeColor(0xFFB0B8C8),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Icon(Icons.Default.FiberManualRecord, null, tint = ComposeColor(0xFFE53935))
                            }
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
    ctx: android.content.Context,
    onPageChanged: (String, String) -> Unit,
    onNetworkStream: (String, Map<String, String>) -> Unit,
    onJsStream: (String, String, String) -> Unit,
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
        StreamSniffer.JsBridge { url, tag, title ->
            wv.post { onJsStream(url, tag, title) }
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
            }
            view?.evaluateJavascript(StreamSniffer.INJECTED_SNIFFER_JS, null)
        }

        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            if (!url.isNullOrBlank()) {
                onPageChanged(url, view?.title.orEmpty())
            }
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
    tools: ToolAvailability,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onOpenLast: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AppDarkColors.background)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Grabacion en vivo", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

        // Tools availability badges
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ToolBadge("FFmpeg", tools.ffmpeg)
            ToolBadge("N_m3u8DL", tools.nM3u8dlRe)
            ToolBadge("yt-dlp", tools.ytDlp)
            ToolBadge("Streamlink", tools.streamlink)
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = AppDarkColors.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    state.statusText,
                    fontWeight = FontWeight.Bold,
                    color = when {
                        state.isRecording && !state.isPaused -> ComposeColor(0xFF4CAF50)
                        state.isPaused -> ComposeColor(0xFFFFC107)
                        state.lastError.isNotBlank() -> ComposeColor(0xFFE53935)
                        else -> AppDarkColors.onSurface
                    }
                )
                if (state.outputFileName.isNotBlank()) {
                    Text(state.outputFileName, fontSize = 12.sp, color = ComposeColor(0xFFB0B8C8))
                }
                if (state.activeEngine.isNotBlank()) {
                    Text("Motor: ${state.activeEngine} • Calidad: ${state.qualityLabel}", fontSize = 12.sp)
                }

                Spacer(Modifier.height(4.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    MetricBox("Tiempo", StorageHelper.formatDuration(state.elapsedSeconds))
                    MetricBox("Tamano", StorageHelper.formatBytes(state.bytesDownloaded))
                    MetricBox("Velocidad", "${StorageHelper.formatBytes(state.speedBytesPerSec)}/s")
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    MetricBox("Segmentos", state.segmentsCount.toString())
                    MetricBox("Reintentos", "${state.retriesCount}/${state.maxRetries}")
                    MetricBox("Estado", if (state.isRemuxing) "Remux" else if (state.isRecording) "Activo" else "Listo")
                }

                Spacer(Modifier.height(6.dp))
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
                        Text("Abrir ultima grabacion")
                    }
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = ComposeColor(0xFF12141A)),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            LazyColumn(modifier = Modifier.padding(10.dp)) {
                items(state.logs) { line ->
                    Text(
                        line,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = ComposeColor(0xFFC5CDD9)
                    )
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
                                Text("${fmt.format(Date(item.timestamp))} • ${item.streamsCount} streams", fontSize = 10.sp, color = ComposeColor(0xFF7D8798))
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
            .padding(16.dp),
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
                Text("FFmpeg (libffmpeg.so): ${if (tools.ffmpeg) "Listo" else "No empaquetado (usa MediaMuxer)"}", fontSize = 12.sp)
                Text("N_m3u8DL-RE: ${if (tools.nM3u8dlRe) "Listo" else "No empaquetado (usa OkHttp/FFmpeg)"}", fontSize = 12.sp)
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
                        Text("FFmpeg → MediaMuxer → guarda original si falla", fontSize = 11.sp, color = ComposeColor(0xFF9AA4B2))
                    }
                    Switch(
                        checked = settings.remuxToMp4,
                        onCheckedChange = { onSettingsChange(settings.copy(remuxToMp4 = it)) }
                    )
                }

                Text("Motor extractor por defecto", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ExtractEngine.entries.forEach { eng ->
                        FilterChip(
                            selected = settings.defaultExtractEngine == eng,
                            onClick = { onSettingsChange(settings.copy(defaultExtractEngine = eng)) },
                            label = { Text(if (eng == ExtractEngine.AUTO) "Auto" else eng.label, fontSize = 10.sp) }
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

        Card(colors = CardDefaults.cardColors(containerColor = AppDarkColors.surface)) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text("Proximo paso: Vigilancia de canales", fontWeight = FontWeight.SemiBold)
                Text(
                    "Cuando esta version compile estable, agregamos WorkManager + lista de canales para detectar cuando inicien live y lanzar RecordingService automaticamente.",
                    fontSize = 12.sp,
                    color = ComposeColor(0xFF9AA4B2)
                )
            }
        }
    }
}

private fun openUri(context: android.content.Context, uriStr: String) {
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

private fun shareUri(context: android.content.Context, uriStr: String, name: String) {
    if (uriStr.isBlank()) return
    try {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "video/*"
            putExtra(Intent.EXTRA_STREAM, Uri.parse(uriStr))
            putExtra(Intent.EXTRA_TITLE, name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Compartir grabacion"))
    } catch (_: Exception) {
    }
}
