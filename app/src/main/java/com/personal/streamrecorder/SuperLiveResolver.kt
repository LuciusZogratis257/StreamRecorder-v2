package com.personal.streamrecorder

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.Inflater

object SuperLiveResolver {

    class HttpException(val code: Int, val body: String) :
        Exception("HTTP $code: $body")

    /**
     * Debe llamarse desde Dispatchers.IO.
     */
    fun resolve(url: String, ctx: Context): JSONObject {
        val m = Regex("/livestream/(\\d+)").find(url)
            ?: throw IllegalArgumentException("URL inválida: falta /livestream/<id>")
        val lid = m.groupValues[1]

        var host = url.substringAfter("://").substringBefore("/").removePrefix("www.")
        if (host == "livespr.com") host = "superlive.chat"

        val base = SuperLiveConfig.API[host]
            ?: throw IllegalArgumentException("Dominio no soportado: $host")

        val prefs = ctx.getSharedPreferences("sl_guid", Context.MODE_PRIVATE)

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

        var guid = prefs.getString(host, null)
        var res: JSONObject

        if (guid == null) {
            guid = registerGuid(base, host)
            prefs.edit().putString(host, guid).apply()
            res = retrieve(guid)
        } else {
            try {
                res = retrieve(guid)
            } catch (e: HttpException) {
                if (e.code == 401 || e.code == 403) {
                    guid = registerGuid(base, host)
                    prefs.edit().putString(host, guid).apply()
                    res = retrieve(guid)
                } else {
                    throw e
                }
            }
        }

        val sd = res.optJSONObject("stream_details")
            ?: throw IllegalStateException("Sin stream_details")
        val token = sd.optString("agora_channel_token")
        if (token.isEmpty() || sd.optInt("type") != 1 || !sd.optBoolean("is_accepted")) {
            throw IllegalStateException("Live no público o terminado")
        }

        return JSONObject().apply {
            put("appId", extractAppId(token))
            put("channel", sd.getString("channel_id"))
            put("token", token)
            put("uid", sd.getInt("agora_id"))
            put("mirrored", sd.optBoolean("is_mirrored", false))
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
        val g = reg.optString("guid")
        if (g.isEmpty()) throw IllegalStateException("device/register sin guid: $reg")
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
        conn.setRequestProperty("sec-fetch-mode", "cors")
        conn.setRequestProperty("sec-fetch-dest", "empty")
        conn.setRequestProperty("user-agent", SuperLiveConfig.UA)
        conn.setRequestProperty("accept-language", "es-US,es;q=0.5")
        conn.setRequestProperty("device-id", deviceId)

        conn.outputStream.use { it.write(body.toString().toByteArray()) }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) throw HttpException(code, text)

        return JSONObject(text)
    }

    private fun extractAppId(tok: String): String {
        if (tok.length <= 3) throw IllegalStateException("Token corto")
        val b64 = tok.substring(3)
        val decoded = Base64.decode(b64, Base64.NO_WRAP)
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
