package com.personal.streamrecorder

object SuperLiveConfig {
    const val APP_BUILD = "5.25.55"
    const val BUILD_CODE = "1588-2996016-prod"
    const val RTC_ID = "4821937560"

    const val UA =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Mobile Safari/537.36"

    val API = mapOf(
        "superlivechat.tv" to "https://api.superlivechat.tv",
        "superlive.chat" to "https://api.spl-live.com"
    )

    const val AGORA_SDK_URL =
        "https://cdn.jsdelivr.net/npm/agora-rtc-sdk-ng@4.23.0/AgoraRTC_N-production.js"
}
