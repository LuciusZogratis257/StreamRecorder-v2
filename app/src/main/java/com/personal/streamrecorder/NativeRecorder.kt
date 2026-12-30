package com.personal.streamrecorder

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.LinkedHashSet
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class NativeRecorder(
    private val maxRetries: Int = 10,
    private val startMode: StartMode = StartMode.LIVE_NOW,
    private val isPaused: AtomicBoolean,
    private val isCancelled: AtomicBoolean,
    private val onProgress: (bytes: Long, speed: Long, elapsedSec: Long, segments: Int, retries: Int) -> Unit,
    private val onLog: (String) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun recordHls(stream: StreamQuality, outputFile: File, redirectDepth: Int = 0): Long {
        var pendingPlaylist: String? = null
        if (redirectDepth < 3) {
            val initialPlaylist = try {
                fetchStringWithRetry(stream.url, stream.headers)
            } catch (_: Exception) {
                ""
            }
            if (initialPlaylist.contains("#EXT-X-STREAM-INF")) {
                val best = ManifestParser.parseHlsMaster(initialPlaylist, stream.url, stream)
                    .firstOrNull { it.resolution != "Audio" }
                if (best != null && best.url != stream.url) {
                    onLog("[OKHTTP] Master playlist → mejor variante: ${best.displayQuality}")
                    return recordHls(best, outputFile, redirectDepth + 1)
                }
            } else if (initialPlaylist.isNotBlank()) {
                pendingPlaylist = initialPlaylist
            }
        }

        val seenSegments = LinkedHashSet<String>()
        var initDownloaded = false
        var firstPlaylistHandled = false
        var totalBytes = 0L
        var segmentsCount = 0
        var emptyPolls = 0
        var playlistRetries = 0
        val startMs = System.currentTimeMillis()
        var lastReportMs = startMs
        var lastBytes = 0L

        FileOutputStream(outputFile, false).use { fos ->
            while (!isCancelled.get()) {
                waitIfPaused()
                if (isCancelled.get()) break

                val playlistBody = pendingPlaylist?.also { pendingPlaylist = null } ?: try {
                    fetchStringWithRetry(stream.url, stream.headers)
                } catch (e: Exception) {
                    playlistRetries++
                    onLog("Playlist fallo ($playlistRetries/$maxRetries): ${e.message}")
                    onProgress(totalBytes, 0L, elapsed(startMs), segmentsCount, playlistRetries)
                    if (playlistRetries >= maxRetries) break
                    sleepBackoff(playlistRetries)
                    continue
                }
                playlistRetries = 0

                if (redirectDepth < 3 && playlistBody.contains("#EXT-X-STREAM-INF")) {
                    val best = ManifestParser.parseHlsMaster(playlistBody, stream.url, stream)
                        .firstOrNull { it.resolution != "Audio" }
                    if (best != null && best.url != stream.url) {
                        onLog("[OKHTTP] Redirigiendo master playlist a ${best.displayQuality}")
                        return recordHls(best, outputFile, redirectDepth + 1)
                    }
                }

                val mediaSeq = Regex("""#EXT-X-MEDIA-SEQUENCE:(\d+)""")
                    .find(playlistBody)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val (initUri, segments) = ManifestParser.parseHlsMediaSegments(playlistBody, stream.url)

                if (!firstPlaylistHandled) {
                    firstPlaylistHandled = true
                    if (startMode == StartMode.LIVE_NOW && segments.size > 3) {
                        val toSkip = segments.dropLast(3)
                        toSkip.forEach { seenSegments.add(it) }
                        onLog("[OKHTTP] Modo=en vivo: omitidos ${toSkip.size} seg iniciales, arrancando en últimos 3 (seq=$mediaSeq)")
                    } else {
                        onLog("[OKHTTP] Modo=${startMode.logValue}: descargando ${segments.size} seg disponibles (seq=$mediaSeq)")
                    }
                }

                if (!initUri.isNullOrBlank() && !initDownloaded) {
                    try {
                        val initBytes = fetchBytesWithRetry(initUri, stream.headers)
                        fos.write(initBytes)
                        totalBytes += initBytes.size
                        initDownloaded = true
                    } catch (e: Exception) {
                        onLog("Error init segment: ${e.message}")
                    }
                }

                var newCount = 0
                for (segUrl in segments) {
                    if (isCancelled.get()) break
                    waitIfPaused()
                    if (seenSegments.contains(segUrl)) continue

                    try {
                        val data = fetchBytesWithRetry(segUrl, stream.headers) { retry ->
                            onLog("Reintento segmento $retry/$maxRetries")
                            onProgress(totalBytes, 0L, elapsed(startMs), segmentsCount, retry)
                        }
                        fos.write(data)
                        fos.flush()
                        totalBytes += data.size
                        segmentsCount++
                        newCount++
                        seenSegments.add(segUrl)
                        if (seenSegments.size > 4000) {
                            seenSegments.remove(seenSegments.iterator().next())
                        }

                        val now = System.currentTimeMillis()
                        if (now - lastReportMs >= 700L) {
                            val dt = ((now - lastReportMs) / 1000.0).coerceAtLeast(0.05)
                            val speed = ((totalBytes - lastBytes) / dt).toLong()
                            onProgress(totalBytes, speed, elapsed(startMs), segmentsCount, 0)
                            lastReportMs = now
                            lastBytes = totalBytes
                        }
                    } catch (e: Exception) {
                        onLog("Segmento omitido tras $maxRetries reintentos: ${e.message}")
                    }
                }

                if (playlistBody.contains("#EXT-X-ENDLIST")) {
                    onLog("Playlist finalizada (EXT-X-ENDLIST)")
                    break
                }

                if (newCount == 0) {
                    emptyPolls++
                    if (emptyPolls >= 20) {
                        onLog("Sin nuevos segmentos tras varios intentos; finalizando")
                        break
                    }
                    Thread.sleep(1500L)
                } else {
                    emptyPolls = 0
                    Thread.sleep(800L)
                }
            }
        }
        return totalBytes
    }
        fun recordDirectStream(stream: StreamQuality, outputFile: File): Long {
        var totalBytes = 0L
        var retries = 0
        val startMs = System.currentTimeMillis()
        var lastReportMs = startMs
        var lastBytes = 0L
        val buf = ByteArray(64 * 1024)

        FileOutputStream(outputFile, false).use { fos ->
            while (!isCancelled.get()) {
                waitIfPaused()
                if (isCancelled.get()) break

                try {
                    val req = buildRequest(stream.url, stream.headers)
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                        val body = resp.body?.byteStream() ?: throw IllegalStateException("Body vacio")
                        retries = 0
                        while (!isCancelled.get()) {
                            waitIfPaused()
                            val n = body.read(buf)
                            if (n < 0) break
                            if (n > 0) {
                                fos.write(buf, 0, n)
                                totalBytes += n
                                val now = System.currentTimeMillis()
                                if (now - lastReportMs >= 700L) {
                                    val dt = ((now - lastReportMs) / 1000.0).coerceAtLeast(0.05)
                                    val speed = ((totalBytes - lastBytes) / dt).toLong()
                                    onProgress(totalBytes, speed, elapsed(startMs), 0, 0)
                                    lastReportMs = now
                                    lastBytes = totalBytes
                                }
                            }
                        }
                    }
                    if (totalBytes > 0L && retries == 0) {
                        onLog("Flujo directo cerrado por el servidor")
                        break
                    }
                } catch (e: Exception) {
                    retries++
                    onLog("Conexion perdida ($retries/$maxRetries): ${e.message}")
                    onProgress(totalBytes, 0L, elapsed(startMs), 0, retries)
                    if (retries >= maxRetries) break
                    sleepBackoff(retries)
                }
            }
            fos.flush()
        }
        return totalBytes
    }

    private fun buildRequest(url: String, headers: Map<String, String>): Request {
        val b = Request.Builder().url(url)
        headers.forEach { (k, v) -> if (v.isNotBlank()) b.header(k, v) }
        return b.build()
    }

    private fun fetchStringWithRetry(url: String, headers: Map<String, String>): String {
        var lastErr: Exception? = null
        repeat(3) { attempt ->
            try {
                client.newCall(buildRequest(url, headers)).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                    return resp.body?.string().orEmpty()
                }
            } catch (e: Exception) {
                lastErr = e
                Thread.sleep(600L * (attempt + 1))
            }
        }
        throw lastErr ?: IllegalStateException("Error descargando playlist")
    }

    private fun fetchBytesWithRetry(
        url: String,
        headers: Map<String, String>,
        onRetry: ((Int) -> Unit)? = null
    ): ByteArray {
        var lastErr: Exception? = null
        for (attempt in 1..maxRetries) {
            if (isCancelled.get()) throw InterruptedException("Cancelado")
            try {
                client.newCall(buildRequest(url, headers)).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                    return resp.body?.bytes() ?: throw IllegalStateException("Segmento vacio")
                }
            } catch (e: Exception) {
                lastErr = e
                onRetry?.invoke(attempt)
                sleepBackoff(attempt)
            }
        }
        throw lastErr ?: IllegalStateException("Fallo descarga de segmento")
    }

    private fun waitIfPaused() {
        while (isPaused.get() && !isCancelled.get()) Thread.sleep(250L)
    }

    private fun sleepBackoff(attempt: Int) {
        val delay = (1000L * attempt).coerceAtMost(8000L)
        var slept = 0L
        while (slept < delay && !isCancelled.get()) {
            Thread.sleep(200L)
            slept += 200L
        }
    }

    private fun elapsed(startMs: Long): Long = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(0L)
}
