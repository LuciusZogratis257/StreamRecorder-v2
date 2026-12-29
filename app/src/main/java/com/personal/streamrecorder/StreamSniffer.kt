package com.personal.streamrecorder

import android.net.Uri
import android.webkit.CookieManager
import android.webkit.JavascriptInterface

object StreamSniffer {
    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val noiseWords = listOf("/ad/", "/ads/", "ad_", "_ad", "preview", "thumb", "banner", "promo", "poster", "avatar", "sprite", "teaser")

    fun baseUrlKey(rawUrl: String): String {
        return try {
            val u = Uri.parse(rawUrl)
            val scheme = u.scheme?.lowercase().orEmpty()
            val host = u.host?.lowercase().orEmpty()
            val path = u.path.orEmpty().trimEnd('/')
            "$scheme://$host$path"
        } catch (_: Exception) {
            rawUrl.substringBefore('?').substringBefore('#').lowercase()
        }
    }

    fun rejectReasonForUrl(rawUrl: String): String? {
        val lower = rawUrl.lowercase()
        val pathOnly = lower.substringBefore('?').substringBefore('#')
        if (pathOnly.endsWith(".ts") || pathOnly.endsWith(".m4s") || pathOnly.endsWith(".aac") || pathOnly.endsWith(".cmfv") || pathOnly.endsWith(".cmfa")) {
            return "Segmento crudo (.ts/.m4s)"
        }
        if (pathOnly.endsWith(".jpg") || pathOnly.endsWith(".jpeg") || pathOnly.endsWith(".png") || pathOnly.endsWith(".webp") || pathOnly.endsWith(".gif") || pathOnly.endsWith(".vtt")) {
            return "Imagen o subtítulo"
        }
        val matched = noiseWords.firstOrNull { pathOnly.contains(it) }
        if (matched != null) {
            return "URL descartada (contiene '$matched')"
        }
        return null
    }

    fun isStreamUrl(rawUrl: String): Boolean {
        if (rejectReasonForUrl(rawUrl) != null) return false
        val u = rawUrl.lowercase()
        return u.contains(".m3u8") ||
            u.contains(".mpd") ||
            u.contains(".flv") ||
            u.contains("pull-flv") ||
            u.contains("hls_pull") ||
            u.contains("chunklist") ||
            u.contains("/manifest/hls")
    }

    fun extractTikTokUser(url: String): String {
        val m = Regex("""tiktok\.com/@([^/?#]+)""", RegexOption.IGNORE_CASE).find(url)
        return m?.groupValues?.get(1)?.trim()?.lstripAt()?.lowercase().orEmpty()
    }

    private fun String.lstripAt(): String = trimStart('@')

    fun buildHeaders(
        pageUrl: String,
        extraHeaders: Map<String, String> = emptyMap(),
        customUserAgent: String? = null
    ): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["User-Agent"] = customUserAgent?.takeIf { it.isNotBlank() } ?: DESKTOP_USER_AGENT
        if (pageUrl.isNotBlank()) {
            map["Referer"] = pageUrl
            try {
                val uri = Uri.parse(pageUrl)
                if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) {
                    map["Origin"] = "${uri.scheme}://${uri.host}"
                }
            } catch (_: Exception) {
            }
            val cookiesMap = StorageHelper.getCookiesMap(pageUrl)
            if (cookiesMap.isNotEmpty()) {
                map["Cookie"] = cookiesMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
            }
        }
        extraHeaders.forEach { (k, v) -> if (v.isNotBlank()) map[k] = v }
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
            var seenKeys = new Set();

            function videoMetrics() {
                var best = { playing: false, w: 0, h: 0, area: 0, dur: -1 };
                try {
                    document.querySelectorAll('video').forEach(function(v) {
                        var rect = v.getBoundingClientRect();
                        var area = Math.round((rect.width || 0) * (rect.height || 0));
                        var playing = (!v.paused && !v.ended && v.readyState >= 2);
                        var d = v.duration;
                        var dur = (typeof d === 'number' && isFinite(d) && d > 0) ? d : -1;
                        if (area > best.area || (playing && !best.playing)) {
                            best = { playing: playing, w: v.videoWidth || 0, h: v.videoHeight || 0, area: area, dur: dur };
                        }
                    });
                } catch (e) {}
                return best;
            }

            function report(url, source) {
                if (!url || typeof url !== 'string') return;
                var clean = url.replace(/\\u0026/g, '&').replace(/\\u002[Ff]/g, '/').replace(/\\\//g, '/').replace(/&amp;/g, '&').trim();
                if (!/^https?:\/\//i.test(clean)) return;
                var pathOnly = clean.split('?')[0].split('#')[0].toLowerCase();
                if (/\.(ts|m4s|aac|jpg|jpeg|png|webp|gif|js|css|vtt)$/.test(pathOnly)) return;
                if (clean.toLowerCase().indexOf('.m3u8') === -1 &&
                    clean.toLowerCase().indexOf('.mpd') === -1 &&
                    clean.toLowerCase().indexOf('.flv') === -1 &&
                    clean.toLowerCase().indexOf('pull-flv') === -1 &&
                    clean.toLowerCase().indexOf('hls_pull') === -1) return;
                if (seenKeys.has(pathOnly)) return;
                seenKeys.add(pathOnly);
                var m = videoMetrics();
                try {
                    window.AndroidSniffer.onStreamFound(clean, source, document.title || '', m.playing, m.w, m.h, m.area, m.dur);
                } catch (e) {}
            }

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

            var origOpen = XMLHttpRequest.prototype.open;
            XMLHttpRequest.prototype.open = function(method, url) {
                try { report(String(url), 'XHR'); } catch (e) {}
                this.addEventListener('load', function() {
                    try {
                        if (this.responseURL) report(this.responseURL, 'XHR');
                        if (typeof this.responseText === 'string' && this.responseText.length < 1500000) {
                            scanText(this.responseText, 'XHR_BODY');
                        }
                    } catch (e) {}
                });
                return origOpen.apply(this, arguments);
            };

            function scanText(text, tag) {
                if (!text || text.length < 10) return;
                var norm = text.replace(/\\u0026/g, '&').replace(/\\u002[Ff]/g, '/').replace(/\\\\\//g, '/').replace(/\\\//g, '/').replace(/\\"/g, '"');
                var re = /https?:\/\/[^\s"'<>\\]+(?:\.m3u8|\.mpd|\.flv|pull-flv|hls_pull_url|chunklist)[^\s"'<>\\]*/gi;
                var m, count = 0;
                while ((m = re.exec(norm)) !== null && count < 25) {
                    report(m[0], tag);
                    count++;
                }
            }

            function scanPage() {
                try {
                    document.querySelectorAll('video, source').forEach(function(el) {
                        if (el.currentSrc) report(el.currentSrc, 'VIDEO_TAG');
                        if (el.src) report(el.src, 'VIDEO_TAG');
                    });
                    ['__UNIVERSAL_DATA_FOR_REHYDRATION__', 'SIGI_STATE', '__NEXT_DATA__', 'RENDER_DATA'].forEach(function(id) {
                        var el = document.getElementById(id);
                        if (el && el.textContent) scanText(el.textContent, 'JSON_' + id);
                    });
                    if (performance && performance.getEntriesByType) {
                        performance.getEntriesByType('resource').forEach(function(e) {
                            if (e && e.name) report(e.name, 'PERF');
                        });
                    }
                } catch (e) {}
            }

            window.__srScanPage = scanPage;
            scanPage();
            setInterval(scanPage, 4500);
        })();
    """.trimIndent()

    class JsBridge(
        private val onFound: (
            url: String,
            sourceTag: String,
            title: String,
            isPlaying: Boolean,
            width: Int,
            height: Int,
            areaPx: Long,
            durationSec: Double
        ) -> Unit
    ) {
        @JavascriptInterface
        fun onStreamFound(
            url: String,
            sourceTag: String,
            title: String,
            isPlaying: Boolean,
            width: Int,
            height: Int,
            areaPx: Double,
            durationSec: Double
        ) {
            val clean = unescapeCandidateUrl(url)
            if (clean.startsWith("http")) {
                onFound(clean, sourceTag, title, isPlaying, width, height, areaPx.toLong(), durationSec)
            }
        }
    }
}
