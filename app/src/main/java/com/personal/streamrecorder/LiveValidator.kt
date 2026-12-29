package com.personal.streamrecorder

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

sealed class ValidationOutcome {
    data class Validated(val live: StreamQuality, val variants: List<StreamQuality>, val logLine: String) : ValidationOutcome()
    data class Discarded(val item: DiscardedCandidate, val logLine: String) : ValidationOutcome()
}

object LiveValidator {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private const val SEQUENCE_WAIT_MS = 9_000L

    suspend fun validateCandidate(candidate: StreamQuality): ValidationOutcome = withContext(Dispatchers.IO) {
        val domain = try { Uri.parse(candidate.url).host.orEmpty() } catch (_: Exception) { "" }
        val baseKey = StreamSniffer.baseUrlKey(candidate.url)

        fun discard(reason: String): ValidationOutcome.Discarded {
            return ValidationOutcome.Discarded(
                DiscardedCandidate(baseKey = baseKey, url = candidate.url, domain = domain, reason = reason),
                logLine = "DESCARTADO [$domain]: $reason"
            )
        }

        // 1. Filtro rápido de URL (anuncios, miniaturas, previas, segmentos .ts/.m4s)
        StreamSniffer.rejectReasonForUrl(candidate.url)?.let { return@withContext discard(it) }

        if (candidate.durationHintSec > 0.0 && candidate.durationHintSec < 300.0) {
            return@withContext discard("Duración finita detectada (${candidate.durationHintSec.toInt()}s, posible anuncio/previa)")
        }

        // FLV directo (no tiene m3u8): puntuar por tamaño/reproducción
        if (candidate.format == StreamFormat.FLV) {
            val score = computeScore(candidate.copy(domain = domain), seqAdvanced = true, hasAudio = true, hasVideo = true)
            val ok = candidate.copy(domain = domain, isLive = true, score = score, validationReason = "FLV live directo (sin ENDLIST)")
            return@withContext ValidationOutcome.Validated(ok, listOf(ok), "LIVE [$domain]: FLV directo • score=$score")
        }

        // 2. Descargar manifest inicial
        val firstBody = fetchText(candidate.url, candidate.headers)
            ?: return@withContext discard("No respondió el manifest")

        // 3. Si es master playlist HLS, verificar audio/video y elegir la calidad más alta
        var mediaUrl = candidate.url
        var mediaBody = firstBody
        var variants = listOf(candidate.copy(domain = domain))
        var hasVideo = true
        var hasAudio = true

        if (firstBody.contains("#EXT-X-STREAM-INF")) {
            val parsed = ManifestParser.fetchAndParse(candidate.copy(domain = domain))
                .filter { it.resolution != "Audio" }
                .distinctBy { StreamSniffer.baseUrlKey(it.url) }
            if (parsed.isEmpty()) return@withContext discard("Master playlist sin variantes de video")

            val highest = parsed.first()
            val maxHeight = highest.resolution.substringAfter("x", "0").toIntOrNull() ?: 0
            if (maxHeight in 1..240) {
                return@withContext discard("Calidad máxima demasiado baja (${highest.resolution}, posible previa)")
            }
            val masterHasExtAudio = firstBody.contains("#EXT-X-MEDIA:") && firstBody.contains("TYPE=AUDIO")
            val codecsHasAudio = highest.codecs.lowercase().let { it.contains("mp4a") || it.contains("opus") || it.contains("ac-3") || it.isBlank() }
            hasAudio = masterHasExtAudio || codecsHasAudio
            if (!hasAudio) return@withContext discard("Stream sin pista de audio")

            mediaUrl = highest.url
            mediaBody = fetchText(mediaUrl, candidate.headers)
                ?: return@withContext discard("No abrió variante ${highest.label}")
            variants = parsed.map { it.copy(domain = domain, isLive = true, hasAudio = true, hasVideo = true) }
        } else if (firstBody.contains("<MPD")) {
            val parsed = ManifestParser.fetchAndParse(candidate.copy(domain = domain))
            val hasV = parsed.any { it.resolution != "Audio" }
            val hasA = parsed.any { it.resolution == "Audio" } || firstBody.contains("audio", ignoreCase = true)
            if (!hasV || !hasA) return@withContext discard("DASH incompleto (video=$hasV audio=$hasA)")
            val best = parsed.firstOrNull() ?: return@withContext discard("DASH sin calidades")
            val score = computeScore(best.copy(domain = domain, isPlayingOnPage = candidate.isPlayingOnPage, screenAreaPx = candidate.screenAreaPx), true, hasV, hasA)
            val chosen = best.copy(domain = domain, isLive = true, hasVideo = hasV, hasAudio = hasA, score = score, validationReason = "DASH con video+audio")
            return@withContext ValidationOutcome.Validated(chosen, parsed.map { it.copy(domain = domain, isLive = true) }, "LIVE [$domain]: DASH ${chosen.displayQuality} • score=$score")
        }

        // 4. Descartar VOD / bucle / anuncio finalizado
        if (mediaBody.contains("#EXT-X-ENDLIST")) {
            return@withContext discard("Trae EXT-X-ENDLIST (no es live)")
        }
        if (mediaBody.contains("#EXT-X-PLAYLIST-TYPE:VOD", ignoreCase = true)) {
            return@withContext discard("Playlist tipo VOD (duración finita)")
        }

        val snap1 = parseHlsSnapshot(mediaBody, mediaUrl)
        if (snap1.segments.isEmpty()) {
            return@withContext discard("Playlist vacía sin segmentos")
        }

        // 5. Esperar 9 segundos y validar que EXT-X-MEDIA-SEQUENCE avance y salgan segmentos nuevos
        delay(SEQUENCE_WAIT_MS)
        val secondBody = fetchText(mediaUrl, candidate.headers)
            ?: return@withContext discard("Falló segunda lectura de control (9s)")
        if (secondBody.contains("#EXT-X-ENDLIST")) {
            return@withContext discard("Se cerró con EXT-X-ENDLIST durante validación")
        }

        val snap2 = parseHlsSnapshot(secondBody, mediaUrl)
        val seqDelta = snap2.mediaSequence - snap1.mediaSequence
        val newSegs = snap2.segments.count { it !in snap1.segments }
        if (seqDelta <= 0L && newSegs <= 0) {
            return@withContext discard("En 9s no avanzó EXT-X-MEDIA-SEQUENCE ni aparecieron segmentos nuevos")
        }

        val top = variants.first().copy(
            domain = domain,
            isLive = true,
            hasVideo = hasVideo,
            hasAudio = hasAudio,
            isPlayingOnPage = candidate.isPlayingOnPage,
            screenAreaPx = candidate.screenAreaPx,
            durationHintSec = candidate.durationHintSec,
            mediaSequenceDelta = seqDelta,
            newSegmentsCount = newSegs
        )
        val score = computeScore(top, seqAdvanced = true, hasVideo = hasVideo, hasAudio = hasAudio)
        val reason = "Sin ENDLIST, +$newSegs seg en 9s (seq +$seqDelta), video+audio"
        val winner = top.copy(score = score, validationReason = reason)
        return@withContext ValidationOutcome.Validated(
            live = winner,
            variants = variants.map { it.copy(score = score, isLive = true, validationReason = reason) },
            logLine = "LIVE [$domain]: ${winner.displayQuality} • score=$score • $reason"
        )
    }

    private fun computeScore(s: StreamQuality, seqAdvanced: Boolean, hasVideo: Boolean, hasAudio: Boolean): Int {
        var score = 0
        if (s.isPlayingOnPage) score += 40
        score += when {
            s.screenAreaPx >= 200_000L -> 25
            s.screenAreaPx >= 60_000L -> 15
            s.screenAreaPx > 0L -> 8
            else -> 0
        }
        val h = s.resolution.substringAfter("x", "0").toIntOrNull() ?: 0
        score += when {
            h >= 1080 -> 20
            h >= 720 -> 15
            h >= 480 -> 10
            h >= 360 -> 5
            else -> 0
        }
        if (s.bitrateKbps >= 2500) score += 5 else if (s.bitrateKbps >= 1000) score += 3
        if (s.durationHintSec < 0.0) score += 10
        if (seqAdvanced && hasVideo && hasAudio) score += 10
        return score
    }

    private data class HlsSnapshot(val mediaSequence: Long, val segments: Set<String>)

    private fun parseHlsSnapshot(body: String, playlistUrl: String): HlsSnapshot {
        var seq = 0L
        val segs = LinkedHashSet<String>()
        body.lines().forEach { raw ->
            val l = raw.trim()
            if (l.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                seq = l.substringAfter(':').trim().toLongOrNull() ?: 0L
            } else if (l.isNotBlank() && !l.startsWith("#")) {
                segs.add(StreamSniffer.baseUrlKey(ManifestParser.resolveUrl(playlistUrl, l)))
            }
        }
        return HlsSnapshot(seq, segs)
    }

    private fun fetchText(url: String, headers: Map<String, String>): String? {
        return try {
            val b = Request.Builder().url(url)
            headers.forEach { (k, v) -> if (v.isNotBlank()) b.header(k, v) }
            client.newCall(b.build()).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }
}
