package com.personal.streamrecorder

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

    @SuppressLint("SetJavaScriptEnabled")
    fun attach(container: FrameLayout) {
        val wv = WebView(ctx).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
        }
        val br = SuperLiveWebBridge(ctx, bridgeListener)
        wv.addJavascriptInterface(br, "AndroidBridge")

        container.removeAllViews()
        container.addView(wv)

        webView = wv
        bridge = br
    }

    fun loadLive(url: String, baseContainer: FrameLayout) {
        scope.launch {
            try {
                val info: JSONObject = withContext(Dispatchers.IO) {
                    SuperLiveResolver.resolve(url, ctx)
                }
                withContext(Dispatchers.Main) {
                    attach(baseContainer)
                    webView?.loadDataWithBaseURL(
                        "https://superlivechat.tv/",
                        buildHtml(),
                        "text/html",
                        "utf-8",
                        null
                    )
                    webView?.postDelayed({
                        webView?.evaluateJavascript(
                            "window.initAndJoin(${info})",
                            null
                        )
                    }, 300)
                }
            } catch (e: Exception) {
                bridgeListener.onError(e.message ?: "Error resolviendo live")
            }
        }
    }

    fun startRecording() {
        webView?.evaluateJavascript("window.startRec()", null)
    }

    fun stopRecording() {
        webView?.evaluateJavascript("window.stopRec()", null)
    }

    fun stopLive() {
        webView?.evaluateJavascript("window.stopLive()", null)
    }

    fun release() {
        webView?.evaluateJavascript("window.stopLive()", null)
        webView?.removeAllViews()
        webView?.destroy()
        webView = null
        bridge = null
    }

    private fun buildHtml(): String = """
<!doctype html>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<script src="${SuperLiveConfig.AGORA_SDK_URL}"></script>
<style>
html,body{margin:0;background:#000;height:100%;overflow:hidden}
#v{width:100%;height:100%;background:#000}
</style>
<div id="v"></div>
<script>
let client=null, vt=null, at=null, mr=null, parts=[];

window.initAndJoin = async function(r) {
  if (!window.AgoraRTC) {
    setTimeout(() => window.initAndJoin(r), 200);
    return;
  }
  try {
    if (client) {
      try { await client.leave(); } catch(e) {}
      client = null;
      vt = null; at = null;
    }
    document.getElementById('v').innerHTML = '';
    document.getElementById('v').style.transform = r.mirrored ? 'scaleX(-1)' : '';

    client = AgoraRTC.createClient({ mode: 'live', codec: 'av1' });
    await client.setClientRole('audience');

    client.on('user-published', async (u, t) => {
      await client.subscribe(u, t);
      if (t === 'video') {
        u.videoTrack.play('v');
        vt = u.videoTrack;
        AndroidBridge.onVideoReady(Number(u.uid));
      }
      if (t === 'audio') {
        u.audioTrack.play();
        at = u.audioTrack;
      }
    });

    client.on('user-unpublished', (u, t) => {
      if (t === 'video') vt = null;
      if (t === 'audio') at = null;
    });

    await client.join(r.appId, r.channel, r.token, r.uid);
  } catch (e) {
    AndroidBridge.onError('Agora: ' + (e.message || String(e)));
  }
};

window.startRec = function() {
  if (mr) return;
  const tracks = [];
  if (vt) tracks.push(vt.getMediaStreamTrack());
  if (at) tracks.push(at.getMediaStreamTrack());
  if (!tracks.length) {
    AndroidBridge.onError('Nada que grabar aún');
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
    AndroidBridge.onError('MediaRecorder: ' + (e.error ? e.error.name : 'unknown'));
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
  try { window.stopRec(); } catch(e) {}
  if (client) {
    try { await client.leave(); } catch(e) {}
    client = null;
  }
  vt = null; at = null;
};
</script>
""".trimIndent()
}
