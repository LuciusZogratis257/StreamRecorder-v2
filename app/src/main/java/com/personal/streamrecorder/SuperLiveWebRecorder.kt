package com.personal.streamrecorder

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.net.http.SslError
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class SuperLiveWebRecorder(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val bridgeListener: SuperLiveWebBridge.Listener
) {
    private var webView: WebView? = null
    private var bridge: SuperLiveWebBridge? = null
    private var loadJob: Job? = null
    private var pendingInitJson: String? = null
    private var initDispatched: Boolean = false

    @Volatile
    private var released: Boolean = false

    @SuppressLint("SetJavaScriptEnabled")
    fun attach(container: FrameLayout) {
        val wv = WebView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                    if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        Log.e(
                            TAG,
                            "JS error: ${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})"
                        )
                    }
                    return super.onConsoleMessage(consoleMessage)
                }
            }

            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String?) {
                    super.onPageFinished(view, url)
                    dispatchInitIfReady(view)
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    val target = request.url?.toString().orEmpty()
                    if (request.isForMainFrame && target.startsWith("http://", ignoreCase = true)) {
                        bridgeListener.onError("Se bloqueó redirección insegura a HTTP: $target")
                        return true
                    }
                    return false
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError
                ) {
                    super.onReceivedError(view, request, error)
                    val reqUrl = request.url?.toString().orEmpty()
                    val isAgoraSdk = reqUrl.contains("agora", ignoreCase = true)
                    if (request.isForMainFrame || isAgoraSdk) {
                        val reason = error.description?.toString().orEmpty().ifBlank { "Error de red" }
                        val prefix = if (isAgoraSdk) "Error cargando SDK de Agora" else "Error en WebView"
                        bridgeListener.onError("$prefix: $reason")
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    errorResponse: WebResourceResponse
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    val reqUrl = request.url?.toString().orEmpty()
                    if (reqUrl.contains("agora", ignoreCase = true)) {
                        bridgeListener.onError(
                            "HTTP ${errorResponse.statusCode} cargando SDK de Agora"
                        )
                    }
                }

                override fun onReceivedSslError(
                    view: WebView,
                    handler: SslErrorHandler,
                    error: SslError
                ) {
                    handler.cancel()
                    bridgeListener.onError("Error SSL en WebView: ${error.primaryError}")
                }
            }
        }

        val br = SuperLiveWebBridge(ctx, bridgeListener)
        wv.addJavascriptInterface(br, "AndroidBridge")

        container.removeAllViews()
        container.addView(wv)

        webView = wv
        bridge = br
    }

    private fun dispatchInitIfReady(view: WebView) {
        if (released || initDispatched) return
        val json = pendingInitJson ?: return
        initDispatched = true
        val safeJson = json
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
        view.evaluateJavascript(
            "if (typeof window.initAndJoin === 'function') { window.initAndJoin($safeJson); } else { AndroidBridge.onError('No se inicializó el script del reproductor'); }",
            null
        )
    }

    fun loadLive(url: String, baseContainer: FrameLayout, forceFreshGuid: Boolean = false) {
        released = false
        loadJob?.cancel()
        pendingInitJson = null
        initDispatched = false

        loadJob = scope.launch {
            try {
                bridgeListener.onStatus(
                    if (forceFreshGuid) {
                        "SuperLive: renovando GUID y resolviendo live..."
                    } else {
                        "SuperLive: resolviendo live..."
                    }
                )
                val info: JSONObject = withContext(Dispatchers.IO) {
                    if (forceFreshGuid) {
                        SuperLiveResolver.clearGuid(ctx)
                    }
                    SuperLiveResolver.resolve(url, ctx, forceFreshGuid = forceFreshGuid)
                }
                if (!isActive || released) return@launch

                val resolvedHost = info.optString("host").takeIf {
                    it.isNotBlank() && SuperLiveConfig.API.containsKey(it)
                } ?: "superlivechat.tv"
                val baseUrl = "https://$resolvedHost/"

                withContext(Dispatchers.Main) {
                    if (!isActive || released) return@withContext
                    bridgeListener.onStatus("SuperLive: cargando reproductor Agora...")
                    pendingInitJson = info.toString()
                    initDispatched = false
                    attach(baseContainer)
                    val wv = webView ?: return@withContext
                    wv.loadDataWithBaseURL(
                        baseUrl,
                        buildHtml(),
                        "text/html",
                        "utf-8",
                        null
                    )
                    // Respaldo por si onPageFinished tarda demasiado en reportarse.
                    wv.postDelayed({
                        if (!released && webView === wv) {
                            dispatchInitIfReady(wv)
                        }
                    }, 1000)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (!released) {
                    bridgeListener.onError(e.message ?: "Error resolviendo live")
                }
            }
        }
    }

    fun startRecording() {
        webView?.evaluateJavascript("window.startRec && window.startRec()", null)
    }

    fun stopRecording() {
        webView?.evaluateJavascript("window.stopRec && window.stopRec()", null)
    }

    fun stopLive() {
        webView?.evaluateJavascript("window.stopLive && window.stopLive()", null)
    }

    fun release() {
        released = true
        loadJob?.cancel()
        loadJob = null
        pendingInitJson = null
        initDispatched = false

        val wv = webView
        webView = null
        bridge = null

        if (wv != null) {
            try {
                wv.evaluateJavascript("window.stopLive && window.stopLive()", null)
            } catch (_: Exception) {
            }
            try {
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.removeJavascriptInterface("AndroidBridge")
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.removeAllViews()
                wv.destroy()
            } catch (_: Exception) {
            }
        }
    }

    private fun buildHtml(): String = """
<!doctype html>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<script>window.__agoraLoadError = false;</script>
<script src="${SuperLiveConfig.AGORA_SDK_URL}" onerror="window.__agoraLoadError = true;"></script>
<style>
html,body{margin:0;background:#000;height:100%;overflow:hidden}
#v{width:100%;height:100%;background:#000}
#v video{object-fit:contain!important}
</style>
<div id="v"></div>
<script>
let client=null, vt=null, at=null, mr=null, parts=[];
let activeVideoUid=null, activeAudioUid=null;
let subscribedVideo=new Set(), subscribedAudio=new Set();
let initTimer=null, waitingVideoTimer=null, initAttempts=0, joinStarted=false;
const MAX_SDK_ATTEMPTS = 40;

function clearTimers() {
  if (initTimer) { clearTimeout(initTimer); initTimer = null; }
  if (waitingVideoTimer) { clearTimeout(waitingVideoTimer); waitingVideoTimer = null; }
}

function reportStatus(msg) {
  try {
    if (window.AndroidBridge && typeof AndroidBridge.onStatus === 'function') {
      AndroidBridge.onStatus(msg);
    }
  } catch (e) {}
}

function reportError(msg) {
  try {
    if (window.AndroidBridge && typeof AndroidBridge.onError === 'function') {
      AndroidBridge.onError(msg);
    }
  } catch (e) {}
}

async function subscribeUser(user, mediaType) {
  if (!client || !user) return;
  const uid = String(user.uid);

  if (mediaType === 'video') {
    if (subscribedVideo.has(uid) && user.videoTrack) return;
    subscribedVideo.add(uid);
    try {
      await client.subscribe(user, 'video');
      if (user.videoTrack) {
        const container = document.getElementById('v');
        if (container) container.innerHTML = '';
        user.videoTrack.play('v');
        vt = user.videoTrack;
        activeVideoUid = uid;
        if (waitingVideoTimer) { clearTimeout(waitingVideoTimer); waitingVideoTimer = null; }
        AndroidBridge.onVideoReady(Number(user.uid));
      } else {
        subscribedVideo.delete(uid);
      }
    } catch (e) {
      subscribedVideo.delete(uid);
      reportError('Agora video subscribe: ' + (e.message || String(e)));
    }
  }

  if (mediaType === 'audio') {
    if (subscribedAudio.has(uid) && user.audioTrack) return;
    subscribedAudio.add(uid);
    try {
      await client.subscribe(user, 'audio');
      if (user.audioTrack) {
        user.audioTrack.play();
        at = user.audioTrack;
        activeAudioUid = uid;
      } else {
        subscribedAudio.delete(uid);
      }
    } catch (e) {
      subscribedAudio.delete(uid);
      reportError('Agora audio subscribe: ' + (e.message || String(e)));
    }
  }
}

window.initAndJoin = async function(r) {
  if (window.__agoraLoadError) {
    clearTimers();
    reportError('No se pudo cargar el SDK de Agora desde CDN');
    return;
  }
  if (!window.AgoraRTC) {
    initAttempts++;
    if (initAttempts >= MAX_SDK_ATTEMPTS) {
      clearTimers();
      reportError('Timeout esperando SDK de Agora (CDN lento o bloqueado)');
      return;
    }
    if (initAttempts === 1 || initAttempts === 10) {
      reportStatus('SuperLive: descargando SDK de Agora...');
    }
    initTimer = setTimeout(() => window.initAndJoin(r), 500);
    return;
  }
  if (joinStarted) return;
  joinStarted = true;
  clearTimers();
  initAttempts = 0;

  try {
    if (client) {
      try { await client.leave(); } catch(e) {}
      client = null;
    }
    vt = null; at = null;
    activeVideoUid = null; activeAudioUid = null;
    subscribedVideo.clear();
    subscribedAudio.clear();

    const container = document.getElementById('v');
    if (container) {
      container.innerHTML = '';
      container.style.transform = r.mirrored ? 'scaleX(-1)' : '';
    }

    reportStatus('SuperLive: conectando a Agora...');
    client = AgoraRTC.createClient({ mode: 'live', codec: 'av1' });
    await client.setClientRole('audience');

    client.on('user-published', async (u, t) => {
      await subscribeUser(u, t);
    });

    client.on('user-unpublished', (u, t) => {
      const uid = String(u.uid);
      if (t === 'video') {
        subscribedVideo.delete(uid);
        if (activeVideoUid === uid) {
          vt = null;
          activeVideoUid = null;
        }
      }
      if (t === 'audio') {
        subscribedAudio.delete(uid);
        if (activeAudioUid === uid) {
          at = null;
          activeAudioUid = null;
        }
      }
    });

    client.on('user-left', (u) => {
      const uid = String(u.uid);
      subscribedVideo.delete(uid);
      subscribedAudio.delete(uid);
      if (activeVideoUid === uid) {
        vt = null;
        activeVideoUid = null;
        reportStatus('SuperLive: el host salió del directo');
      }
      if (activeAudioUid === uid) {
        at = null;
        activeAudioUid = null;
      }
    });

    client.on('connection-state-change', (curState, _revState, reason) => {
      if (curState === 'DISCONNECTED' && reason) {
        reportStatus('SuperLive: desconectado (' + reason + ')');
      }
    });

    await client.join(r.appId, r.channel, r.token, r.uid);
    reportStatus('SuperLive: esperando video del host...');

    // Suscribirse a streams que ya estaban publicados antes de hacer join.
    const existingUsers = Array.from(client.remoteUsers || []);
    for (const user of existingUsers) {
      if (user.hasVideo) {
        await subscribeUser(user, 'video');
      }
      if (user.hasAudio) {
        await subscribeUser(user, 'audio');
      }
    }

    if (!vt) {
      waitingVideoTimer = setTimeout(() => {
        if (!vt) {
          reportStatus('SuperLive: conectado, sin video publicado aún...');
        }
      }, 15000);
    }
  } catch (e) {
    joinStarted = false;
    reportError('Agora: ' + (e.message || String(e)));
  }
};

window.startRec = function() {
  if (mr) return;
  const tracks = [];
  if (vt) tracks.push(vt.getMediaStreamTrack());
  if (at) tracks.push(at.getMediaStreamTrack());
  if (!tracks.length) {
    reportError('Nada que grabar aún');
    return;
  }

  const mime = MediaRecorder.isTypeSupported('video/webm;codecs=vp8,opus')
    ? 'video/webm;codecs=vp8,opus'
    : 'video/webm';

  parts = [];
  mr = new MediaRecorder(new MediaStream(tracks), { mimeType: mime });

  mr.ondataavailable = e => {
    if (e.data && e.data.size) parts.push(e.data);
  };

  mr.onerror = e => {
    reportError('MediaRecorder: ' + (e.error ? e.error.name : 'unknown'));
  };

  mr.onstop = () => {
    const blob = new Blob(parts, { type: 'video/webm' });
    const reader = new FileReader();
    reader.onloadend = () => {
      const b64 = (reader.result || '').split(',')[1] || '';
      AndroidBridge.saveWebm(b64, 'live-' + Date.now() + '.webm');
      mr = null;
      parts = [];
    };
    reader.readAsDataURL(blob);
  };

  mr.start(1000);
  AndroidBridge.onRecordingStarted();
};

window.stopRec = function() {
  if (mr && mr.state !== 'inactive') mr.stop();
};

window.stopLive = async function() {
  clearTimers();
  joinStarted = false;
  initAttempts = 0;
  try { window.stopRec(); } catch(e) {}
  if (client) {
    try { await client.leave(); } catch(e) {}
    client = null;
  }
  subscribedVideo.clear();
  subscribedAudio.clear();
  vt = null; at = null;
  activeVideoUid = null; activeAudioUid = null;
};
</script>
""".trimIndent()

    companion object {
        private const val TAG = "SuperLiveWebRecorder"
    }
}
