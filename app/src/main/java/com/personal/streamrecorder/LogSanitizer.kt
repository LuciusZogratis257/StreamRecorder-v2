package com.personal.streamrecorder

object LogSanitizer {
    private val headerLineRegex = Regex(
        """(?i)\b(Cookie|Set-Cookie|Authorization|Proxy-Authorization|X-Csrf-Token|X-Secsdk-Csrf-Token)\s*:\s*(.*?)(?=\\r\\n|\r\n|\n|\r|$)"""
    )

    private val cookieHeaderPairRegex = Regex(
        """(?i)\b(msToken|ttwid|odin_tt|sessionid(?:_ss)?|sid_tt|sid_guard|uid_tt(?:_ss)?|passport_csrf_token|tt_csrf_token|tt_chain_token|csrf_session_id|access_token|auth_token|refresh_token|id_token|x-bogus|x-gnarly|_signature|signature|wsSecret|token)\s*=\s*([^;\s&"'\\]+)"""
    )

    private val jsonSecretRegex = Regex(
        """(?i)(["'](?:cookie|set-cookie|authorization|msToken|ttwid|odin_tt|sessionid(?:_ss)?|sid_tt|sid_guard|uid_tt(?:_ss)?|passport_csrf_token|tt_csrf_token|tt_chain_token|csrf_session_id|access_token|auth_token|refresh_token|id_token|token|signature|_signature|x-bogus|x-gnarly)["']\s*:\s*["'])([^"']*)(["'])"""
    )

    private val bearerRegex = Regex("""(?i)\b(Bearer)\s+[A-Za-z0-9\-._~+/]+=*""")

    fun mask(input: String): String {
        if (input.isBlank()) return input
        var out = input
        out = headerLineRegex.replace(out) { m -> "${m.groupValues[1]}: ***" }
        out = bearerRegex.replace(out) { m -> "${m.groupValues[1]} ***" }
        out = jsonSecretRegex.replace(out) { m -> "${m.groupValues[1]}***${m.groupValues[3]}" }
        out = cookieHeaderPairRegex.replace(out) { m -> "${m.groupValues[1]}=***" }
        return out
    }
}
