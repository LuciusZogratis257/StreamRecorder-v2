package com.personal.streamrecorder

import android.net.Uri
import android.webkit.CookieManager
import android.webkit.JavascriptInterface

object StreamSniffer {
    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    fun isStreamUrl(rawUrl: String): Boolean {
        val u = rawUrl.lowercase()
        if (u.endsWith(".ts") || u.endsWith(".m4s") || u.endsWith(".aac") || u.endsWith(".vtt") || u.endsWith(".jpg") || u.endsWith(".png")) {
            return false
        }
        return u.contains(".m3u8") ||
            u.contains(".mpd") ||
            u.contains(".flv") ||
            u.contains("pull-flv") ||
            u.contains("hls_pull") ||
            u.contains("chunklist") ||
            u.contains("/manifest/hls") ||
            u.contains("application/vnd.apple.mpegurl")
    }

    fun buildHeaders(pageUrl: String, extraHeaders: Map<String, String> = emptyMap()): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["User-Agent"] = DESKTOP_USER_AGENT
        if (pageUrl.isNotBlank()) {
            map["Referer"] = pageUrl
            try {
                val uri = Uri.parse(pageUrl)
                if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) {
                    map["Origin"] = "${uri.scheme}://${uri.host}"
                }
            } catch (_: Exception) {
            }
            val cookie = try {
                CookieManager.getInstance().getCookie(pageUrl).orEmpty()
            } catch (_: Exception) {
                ""
            }
            if (cookie.isNotBlank()) map["Cookie"] = cookie
        }
        extraHeaders.forEach { (k, v) ->
            if (v.isNotBlank()) map[k] = v
        }
        return map
    }

    fun unescapeCandidateUrl(raw: String): String {
        return raw
            .replace("\\u0026", "&")
            .replace("\\u002F", "/")
            .replace("\\u002f", "/")
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .trim('"', '\'', '\\', ' ', ',', ';')
    }

    val INJECTED_SNIFFER_JS: String = """
        (function() {
            if (window.__srSnifferInstalled) {
                if (window.__srScanPage) window.__srScanPage();
                return;
            }
            window.__srSnifferInstalled = true;
            var seen = new Set();

            function report(url, source) {
                if (!url || typeof url !== 'string') return;
                var clean = url
                    .replace(/\\u0026/g, '&')
                    .replace(/\\u002[Ff]/g, '/')
                    .replace(/\\\//g, '/')
                    .replace(/&amp;/g, '&')
                    .trim();
                if (!/^https?:\/\//i.test(clean)) return;
                var lower = clean.toLowerCase();
                if (lower.endsWith('.ts') || lower.endsWith('.m4s') || lower.endsWith('.jpg') || lower.endsWith('.png') || lower.endsWith('.js') || lower.endsWith('.css')) return;
                if (seen.has(clean)) return;
                if (lower.indexOf('.m3u8') !== -1 || lower.indexOf('.mpd') !== -1 || lower.indexOf('.flv') !== -1 ||
                    lower.indexOf('pull-flv') !== -1 || lower.indexOf('hls_pull') !== -1 || lower.indexOf('chunklist') !== -1) {
                    seen.add(clean);
                    try {
                        window.AndroidSniffer.onStreamFound(clean, source, document.title || '');
                    } catch (e) {}
                }
            }

            // Hook fetch()
            var origFetch = window.fetch;
            if (origFetch) {
                window.fetch = function() {
                    try {
                        var arg = arguments[0];
                        var url = (typeof arg === 'string') ? arg : (arg && arg.url ? arg.url : '');
                        report(url, 'FETCH');
                    } catch (e) {}
                    return origFetch.apply(this, arguments).then(function(resp) {
                        try {
                            if (resp && resp.url) report(resp.url, 'FETCH');
                            var ct = resp.headers && resp.headers.get('content-type') || '';
                            if (ct.indexOf('json') !== -1 || ct.indexOf('mpegurl') !== -1 || ct.indexOf('dash') !== -1) {
                                resp.clone().text().then(function(t) { scanText(t, 'FETCH_BODY'); }).catch(function(){});
                            }
                        } catch (e) {}
                        return resp;
                    });
                };
            }

            // Hook XMLHttpRequest
            var origOpen = XMLHttpRequest.prototype.open;
            XMLHttpRequest.prototype.open = function(method, url) {
                try { report(String(url), 'XHR'); } catch (e) {}
                this.addEventListener('load', function() {
                    try {
                        if (this.responseURL) report(this.responseURL, 'XHR');
                        if (typeof this.responseText === 'string' && this.responseText.length < 2000000) {
                            scanText(this.responseText, 'XHR_BODY');
                        }
                    } catch (e) {}
                });
                return origOpen.apply(this, arguments);
            };

            function scanText(text, tag) {
                if (!text || text.length < 10) return;
                // Normalize double-escaped JSON (TikTok stream_data, Next.js, SIGI_STATE)
                var norm = text
                    .replace(/\\u0026/g, '&')
                    .replace(/\\u002[Ff]/g, '/')
                    .replace(/\\\\\//g, '/')
                    .replace(/\\\//g, '/')
                    .replace(/\\"/g, '"');
                var re = /https?:\/\/[^\s"'<>\\]+(?:\.m3u8|\.mpd|\.flv|pull-flv|hls_pull_url|chunklist)[^\s"'<>\\]*/gi;
                var m;
                var count = 0;
                while ((m = re.exec(norm)) !== null && count < 40) {
                    report(m[0], tag);
                    count++;
                }
            }

            function scanPage() {
                try {
                    // 1. Videos & sources
                    document.querySelectorAll('video, source').forEach(function(el) {
                        if (el.currentSrc) report(el.currentSrc, 'VIDEO_TAG');
                        if (el.src) report(el.src, 'VIDEO_TAG');
                    });

                    // 2. Known JSON script containers (TikTok, YouTube, Next.js, Twitch, Kick)
                    var ids = [
                        '__UNIVERSAL_DATA_FOR_REHYDRATION__',
                        'SIGI_STATE',
                        '__NEXT_DATA__',
                        'RENDER_DATA'
                    ];
                    ids.forEach(function(id) {
                        var el = document.getElementById(id);
                        if (el && el.textContent) scanText(el.textContent, 'JSON_' + id);
                    });

                    // 3. Scan inline scripts for stream URLs
                    var scripts = document.querySelectorAll('script:not([src])');
                    for (var i = 0; i < scripts.length; i++) {
                        var txt = scripts[i].textContent || '';
                        if (txt.indexOf('m3u8') !== -1 || txt.indexOf('.mpd') !== -1 || txt.indexOf('.flv') !== -1 ||
                            txt.indexOf('flv_pull_url') !== -1 || txt.indexOf('hls_pull_url') !== -1 || txt.indexOf('playbackUrl') !== -1) {
                            scanText(txt, 'SCRIPT_JSON');
                        }
                    }

                    // 4. Performance entries (catches resources loaded before hook)
                    if (performance && performance.getEntriesByType) {
                        performance.getEntriesByType('resource').forEach(function(e) {
                            if (e && e.name) report(e.name, 'PERF');
                        });
                    }
                } catch (e) {}
            }

            window.__srScanPage = scanPage;
            scanPage();
            setInterval(scanPage, 4000);
        })();
    """.trimIndent()

    class JsBridge(
        private val onFound: (url: String, sourceTag: String, title: String) -> Unit
    ) {
        @JavascriptInterface
        fun onStreamFound(url: String, sourceTag: String, title: String) {
            val clean = unescapeCandidateUrl(url)
            if (clean.startsWith("http")) {
                onFound(clean, sourceTag, title)
            }
        }
    }
}
