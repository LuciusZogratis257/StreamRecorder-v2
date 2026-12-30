package com.personal.streamrecorder

import android.content.Context
import android.util.Base64
import com.chaquo.python.PyException
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.zip.Inflater

object SuperLiveResolver {

    private const val PREFS_NAME = "sl_guid"

    class HttpException(
        val code: Int,
        val body: String,
        val path: String = "",
        val host: String = "",
        val apiCode: String? = null
    ) : Exception(buildErrorMessage(code, body, path, host, apiCode))

    private fun buildErrorMessage(
        code: Int,
        body: String,
        path: String,
        host: String,
        apiCode: String?
    ): String {
        val where = if (host.isNotBlank() || path.isNotBlank()) " ($host$path)" else ""
        val apiTag = if (!apiCode.isNullOrBlank()) " [code=$apiCode]" else ""
        val hint = if (code == 400 && apiCode == "3") {
            " — argumento/GUID inválido o rechazado por SuperLive"
        } else {
            ""
        }
        return "HTTP $code$where$apiTag$hint: $body"
    }

    /**
     * Borra el GUID guardado (SharedPreferences y .guid.json de Python)
     * para forzar un nuevo registro de dispositivo.
     */
    fun clearGuid(ctx: Context, host: String? = null) {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (host.isNullOrBlank()) {
            prefs.edit().clear().apply()
            File(ctx.cacheDir, ".guid.json").delete()
        } else {
            prefs.edit().remove(normalizeHost(host)).apply()
            val f = File(ctx.cacheDir, ".guid.json")
            if (f.exists()) {
                try {
                    val json = JSONObject(f.readText())
                    json.remove(normalizeHost(host))
                    f.writeText(json.toString())
                } catch (_: Exception) {
                    f.delete()
                }
            }
        }
    }

    /**
     * Normaliza el host de una URL de SuperLive (minúsculas, sin www., puerto ni query).
     */
    fun extractHost(url: String): String {
        val trimmed = url.trim()
        val withoutScheme = if (trimmed.contains("://")) trimmed.substringAfter("://") else trimmed
        val rawHost = withoutScheme
            .substringBefore("/")
            .substringBefore("?")
            .substringBefore("#")
            .substringBefore(":")
        return normalizeHost(rawHost)
    }

    private fun normalizeHost(rawHost: String): String {
        val h = rawHost.trim().lowercase(Locale.ROOT).removePrefix("www.")
        return if (h == "livespr.com") "superlive.chat" else h
    }

    /**
     * Debe llamarse desde Dispatchers.IO.
     * Usa sl.py vía Chaquopy (mismo stack HTTP/TLS que Termux que sí funciona).
     */
    fun resolve(url: String, ctx: Context, forceFreshGuid: Boolean = false): JSONObject {
        val m = Regex("/livestream/(\\d+)").find(url)
            ?: throw IllegalArgumentException("URL inválida: falta /livestream/<id>")
        val lid = m.groupValues[1]

        val host = extractHost(url)
        if (!SuperLiveConfig.API.containsKey(host)) {
            throw IllegalArgumentException("Dominio no soportado: $host")
        }

        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(ctx))
        }

        val guidFile = File(ctx.cacheDir, ".guid.json")
        if (forceFreshGuid) {
            guidFile.delete()
        } else if (guidFile.exists()) {
            // Si solo se pidió renovar este host, lo quitamos del JSON
            try {
                val json = JSONObject(guidFile.readText())
                if (json.has(host)) {
                    json.remove(host)
                    guidFile.writeText(json.toString())
                }
            } catch (_: Exception) {
                guidFile.delete()
            }
        }

        return try {
            val py = Python.getInstance()
            val sl = py.getModule("sl")
            val pathlib = py.getModule("pathlib")

            // Asegura que sl.py use un archivo escribible en Android
            val pyPath = pathlib.callAttr("Path", guidFile.absolutePath)
            sl.put("GUID_FILE", pyPath)

            val resPy = sl.callAttr("resolve", url)
            val jsonStr = py.getModule("json").callAttr("dumps", resPy).toString()
            val out = JSONObject(jsonStr)

            // Mantiene campos de compatibilidad con la versión Kotlin anterior
            if (!out.has("host")) out.put("host", host)
            if (!out.has("livestreamId")) out.put("livestreamId", lid)

            out
        } catch (e: PyException) {
            val raw = e.message ?: "Error resolviendo en sl.py"
            throw IllegalStateException(raw, e)
        }
    }

    // =====================================================================
    // Implementación Kotlin original mantenida como respaldo / compatibilidad
    // =====================================================================

    private fun resolveForHost(
        host: String,
        lid: String,
        prefs: android.content.SharedPreferences
    ): JSONObject {
        val base = SuperLiveConfig.API[host]
            ?: throw IllegalArgumentException("Dominio no soportado: $host")

        fun retrieve(guid: String): JSONObject {
            val cp = JSONObject().apply {
                put("os_type", "web")
                put("app_build", SuperLiveConfig.APP_BUILD)
                put("app", "superlive")
                put("build_code", SuperLiveConfig.BUILD_CODE)
                put("app_language", "es")
                put("device_language", "es")
                put("device_preferred_languages", JSONArray(listOf("es-US")))
                put("source_url", "https://$host/es/livestream/$lid")
                put("session_source_url", "https://$host/es/discover")
                put("referrer", "")
                put("incognito", false)
                put("rtc_id", SuperLiveConfig.RTC_ID)
                put("web_type", 1)
                put("display_density", "3")
                put("display_resolution_width", 360)
                put("display_resolution_height", 780)
            }
            val body = JSONObject().apply {
                put("client_params", cp)
                put("livestream_id", lid)
            }
            return post(base, host, "/api/web/livestream/retrieve", body, guid)
        }

        val cachedGuid = prefs.getString(host, null)?.takeIf { it.isNotBlank() }
        var res: JSONObject

        if (cachedGuid == null) {
            val freshGuid = registerGuid(base, host)
            res = retrieve(freshGuid)
            prefs.edit().putString(host, freshGuid).apply()
        } else {
            try {
                res = retrieve(cachedGuid)
            } catch (e: HttpException) {
                if (shouldRetryWithFreshGuid(e)) {
                    prefs.edit().remove(host).apply()
                    val freshGuid = registerGuid(base, host)
                    res = retrieve(freshGuid)
                    prefs.edit().putString(host, freshGuid).apply()
                } else {
                    throw e
                }
            }
        }

        val sd = res.optJSONObject("stream_details")
            ?: throw IllegalStateException("Sin stream_details en respuesta ($host)")
        val token = sd.optString("agora_channel_token")
        if (token.isEmpty() || sd.optInt("type") != 1 || !sd.optBoolean("is_accepted")) {
            throw IllegalStateException("Live no público o terminado")
        }

        return JSONObject().apply {
            put("appId", extractAppId(token))
            put("channel", sd.getString("channel_id"))
            put("token", token)
            put("uid", sd.getLong("agora_id"))
            put("mirrored", sd.optBoolean("is_mirrored", false))
            put("host", host)
            put("livestreamId", lid)
        }
    }

    private fun shouldRetryWithFreshGuid(e: HttpException): Boolean {
        return e.code == 400 || e.code == 401 || e.code == 403
    }

    private fun parseApiErrorCode(body: String): String? {
        if (body.isBlank()) return null
        return try {
            val json = JSONObject(body)
            when {
                json.has("code") -> json.opt("code")?.toString()?.takeIf { it.isNotBlank() }
                json.has("error") -> {
                    val err = json.optJSONObject("error")
                    if (err != null && err.has("code")) {
                        err.opt("code")?.toString()?.takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun registerGuid(base: String, host: String): String {
        val reg = post(
            base = base,
            host = host,
            path = "/api/web/device/register",
            body = JSONObject(),
            deviceId = UUID.randomUUID().toString().replace("-", "")
        )
        val g = reg.optString("guid").trim()
        if (g.isEmpty()) throw IllegalStateException("device/register sin guid ($host): $reg")
        return g
    }

    private fun post(
        base: String,
        host: String,
        path: String,
        body: JSONObject,
        deviceId: String
    ): JSONObject {
        val conn = URL(base + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.doOutput = true

            conn.setRequestProperty("content-type", "application/json")
            conn.setRequestProperty("accept", "application/json")
            conn.setRequestProperty("origin", "https://$host")
            conn.setRequestProperty("referer", "https://$host/")
            conn.setRequestProperty(
                "sec-ch-ua",
                "\"Brave\";v=\"159\", \"Not/A)Brand\";v=\"8\", \"Chromium\";v=\"159\""
            )
            conn.setRequestProperty("sec-ch-ua-mobile", "?1")
            conn.setRequestProperty("sec-ch-ua-platform", "\"Android\"")
            val secFetchSite = if (base.contains(host)) "same-site" else "cross-site"
            conn.setRequestProperty("sec-fetch-site", secFetchSite)
            conn.setRequestProperty("sec-fetch-mode", "cors")
            conn.setRequestProperty("sec-fetch-dest", "empty")
            conn.setRequestProperty("user-agent", SuperLiveConfig.UA)
            conn.setRequestProperty("accept-language", "es-US,es;q=0.5")
            conn.setRequestProperty("device-id", deviceId)

            val payload = body.toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(payload) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                throw HttpException(
                    code = code,
                    body = text,
                    path = path,
                    host = host,
                    apiCode = parseApiErrorCode(text)
                )
            }
            if (text.isBlank()) {
                throw HttpException(code, "Respuesta vacía", path = path, host = host)
            }

            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun extractAppId(tok: String): String {
        if (tok.length <= 3) throw IllegalStateException("Token corto")
        val b64 = tok.substring(3).trim()
        val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
        val decoded = Base64.decode(padded, Base64.NO_WRAP)
        val inflater = Inflater()
        try {
            inflater.setInput(decoded)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                }
                out.write(buf, 0, n)
            }
            val d = out.toByteArray()
            if (d.size < 6) throw IllegalStateException("Token decompress demasiado corto")

            val bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
            val headerLen = bb.getShort(0).toInt() and 0xFFFF
            val p = 2 + headerLen
            if (p + 2 > d.size) throw IllegalStateException("Offset inválido en token")

            val n = bb.getShort(p).toInt() and 0xFFFF
            if (p + 2 + n > d.size) throw IllegalStateException("Longitud inválida en token")

            return String(d, p + 2, n)
        } finally {
            inflater.end()
        }
    }
}
