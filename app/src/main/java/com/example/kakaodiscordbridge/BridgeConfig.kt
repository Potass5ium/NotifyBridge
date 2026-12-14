package com.example.kakaodiscordbridge

import android.content.Context

class BridgeConfig(context: Context) {

    companion object {
        private const val PREFS_NAME = "bridge_config"

        // 예전 디스코드 설정값 (봇 토큰 등). 앱에 남지 않도록 지움
        private val LEGACY_DISCORD_KEYS = listOf(
            "bot_token", "server_id", "category_id", "my_user_id",
            "log_channel_id", "settings_channel_id", "alert_channel_id",
            "night_start", "night_end", "night_mode",
            "polling_idle", "polling_active", "polling_slowdown",
        )
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // 갤럭시 Tailscale을 거쳐 접속 (Tailscale 계정 인증)
    var homeServerUrl: String
        get() = prefs.getString("home_server_url", "https://home.tail642556.ts.net") ?: ""
        set(value) = prefs.edit().putString("home_server_url", value).apply()

    var homeEnabled: Boolean
        get() = prefs.getBoolean("home_enabled", true)
        set(value) = prefs.edit().putBoolean("home_enabled", value).apply()

    /** 홈서버에서 갤럭시 무선 디버깅 켜기 허용 (원격 화면 [연결]). 저장 이름은 예전 "유지" 그대로. AdbWifiKeeper 참고 */
    var adbWifiKeep: Boolean
        get() = prefs.getBoolean("adb_wifi_keep", true)
        set(value) = prefs.edit().putBoolean("adb_wifi_keep", value).apply()

    /** 디스코드 기능 제거 후 남은 예전 설정(봇 토큰, 채널 목록, 보낸 메시지 기록) 삭제. 이미 지웠으면 아무것도 안 함 */
    fun clearLegacyDiscord(context: Context) {
        if (LEGACY_DISCORD_KEYS.none { prefs.contains(it) }) return
        prefs.edit().apply { LEGACY_DISCORD_KEYS.forEach { remove(it) } }.apply()
        context.getSharedPreferences("channel_map", Context.MODE_PRIVATE).edit().clear().apply()
        context.getSharedPreferences("sent_messages", Context.MODE_PRIVATE).edit().clear().apply()
    }
}
