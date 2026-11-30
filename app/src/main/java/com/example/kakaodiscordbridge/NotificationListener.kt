package com.example.kakaodiscordbridge

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * 갤럭시 알림을 홈서버로 보내는 서비스.
 * (예전 디스코드 전송/답장/알림창 미러링은 제거함. 카톡 답장 버튼 저장은 홈서버 답장 기능용으로 남김)
 */
class NotificationListener : NotificationListenerService() {

    companion object {
        private const val TAG = "KDBridge"
        private const val KAKAO_PACKAGE = "com.kakao.talk"
        var instance: NotificationListener? = null
    }

    private var isServiceActive = true

    // 카톡 방별 답장 버튼 (알림에 붙어 오는 답장 기능). 홈서버 답장 기능에서 사용 예정
    private val replyActions = ConcurrentHashMap<String, Notification.Action>()

    // 홈서버 전송
    private var home: HomeServerClient? = null
    private val appNameCache = ConcurrentHashMap<String, String>()

    // ======================== 초기화 ========================

    override fun onCreate() {
        super.onCreate()
        instance = this
        BridgeConfig(this).clearLegacyDiscord(this)
        initHome()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        // 알림 접근이 연결되면 지금 알림창 전체를 홈서버에 맞춤
        home?.requestSnapshot()
        restoreReplyActions()
    }

    // ======================== 홈서버 ========================

    private fun initHome() {
        if (home != null) return
        home = HomeServerClient(this, BridgeConfig(this)).also { client ->
            client.setSnapshotProvider {
                activeNotifications.mapNotNull { toHomeEvent(it, "posted") }
            }
        }
    }

    private fun appLabel(pkg: String): String = appNameCache.getOrPut(pkg) {
        try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) {
            pkg.substringAfterLast(".")
        }
    }

    /** 홈서버로 보낼 알림 정보. 보내지 않을 알림(이 앱, 미디어 재생 등)은 null */
    private fun toHomeEvent(sbn: StatusBarNotification, type: String): JSONObject? {
        val pkg = sbn.packageName
        if (pkg == packageName) return null
        if (type == "removed") {
            return JSONObject().put("type", "removed").put("key", sbn.key).put("pkg", pkg)
        }

        val n = sbn.notification
        val extras = n.extras
        val template = extras.getString("android.template") ?: ""
        if (template.contains("MediaStyle")) return null

        val title = extras.getCharSequence("android.title")?.toString() ?: ""
        val shortText = extras.getCharSequence("android.text")?.toString() ?: ""
        // 카톡은 마지막 메시지(android.text)만, 다른 앱은 펼친 내용(bigText)이 있으면 그것을 사용
        val bigText = extras.getCharSequence("android.bigText")?.toString() ?: ""
        val text = if (pkg == KAKAO_PACKAGE || bigText.isEmpty()) shortText else bigText
        if (title.isEmpty() && text.isEmpty()) return null

        val isGroup = extras.getBoolean("android.isGroupConversation", false)
        var conversation = extras.getCharSequence("android.conversationTitle")?.toString() ?: ""
        if (conversation.isEmpty() && isGroup) {
            conversation = extras.getCharSequence("android.subText")?.toString() ?: ""
        }
        // 카톡 단체방 알림에는 방 이름이 없어서, 채팅방 ID(sbn.tag)로 방을 구분함 (디스코드 채널과 같은 방식)
        // 홈서버가 이 ID에 사용자가 정한 방 이름을 붙임. 화면/알림에는 보이지 않음
        val chatId = if (pkg == KAKAO_PACKAGE && isGroup) (sbn.tag ?: "") else ""

        return JSONObject()
            .put("type", "posted")
            .put("key", sbn.key)
            .put("pkg", pkg)
            .put("app", appLabel(pkg))
            .put("title", title)
            .put("text", text)
            .put("conversation", conversation)
            .put("group", isGroup)
            .put("chat_id", chatId)
            .put("category", n.category ?: "")
            .put("summary", (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0)
            .put("ongoing", (n.flags and Notification.FLAG_ONGOING_EVENT) != 0)
            .put("posted_at", sbn.postTime)
    }

    private fun forwardToHome(sbn: StatusBarNotification, type: String) {
        try {
            toHomeEvent(sbn, type)?.let { home?.enqueue(it) }
        } catch (e: Exception) {
            Log.e(TAG, "홈서버 전송 준비 오류: $e")
        }
    }

    /** 설정 화면 "연결 시험" */
    fun testHome(callback: (String) -> Unit) {
        initHome()
        home?.testConnection(callback) ?: callback("실패: 홈서버 전송이 준비되지 않았습니다")
    }

    /** 홈서버 전송을 다시 켰을 때: 상태창 전체부터 다시 맞춤 */
    fun resyncHome() {
        home?.requestSnapshot()
    }

    fun homeStatus(): String {
        val h = home ?: return "홈서버: 준비 안 됨"
        return "홈서버: ${h.lastResult}"
    }

    // ======================== 알림 처리 ========================

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!isServiceActive) return
        if (sbn.packageName == packageName) return
        forwardToHome(sbn, "posted")
        if (sbn.packageName == KAKAO_PACKAGE) saveReplyAction(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (!isServiceActive) return
        forwardToHome(sbn, "removed")
    }

    // ======================== 카톡 답장 버튼 저장 ========================

    /** 카톡 방 이름: 단체방은 채팅방 ID(sbn.tag), 개인방은 상대 이름 */
    private fun kakaoRoom(sbn: StatusBarNotification): String {
        val extras = sbn.notification.extras
        val isGroup = extras.getBoolean("android.isGroupConversation", false)
        val title = extras.getString("android.title") ?: ""
        val subText = extras.getCharSequence("android.subText")?.toString() ?: ""
        return if (isGroup) (sbn.tag ?: "") else if (subText.isNotEmpty()) subText else title
    }

    private fun saveReplyAction(sbn: StatusBarNotification) {
        val room = kakaoRoom(sbn)
        if (room.isEmpty()) return
        sbn.notification.actions?.forEach { action ->
            if (action.remoteInputs?.isNotEmpty() == true) replyActions[room] = action
        }
    }

    /** 서비스가 다시 연결됐을 때 알림창에 남아 있는 카톡 알림에서 답장 버튼 복구 */
    private fun restoreReplyActions() {
        try {
            for (sbn in activeNotifications) {
                if (sbn.packageName == KAKAO_PACKAGE) saveReplyAction(sbn)
            }
        } catch (e: Exception) {
            Log.e(TAG, "답장 버튼 복구 오류: $e")
        }
    }

    // ======================== 카톡 답장 ========================

    fun replyToKakao(room: String, message: String): Boolean {
        val action = replyActions[room] ?: return false
        return try {
            val remoteInput = action.remoteInputs?.firstOrNull() ?: return false
            val intent = Intent()
            val bundle = Bundle()
            bundle.putCharSequence(remoteInput.resultKey, message)
            RemoteInput.addResultsToIntent(action.remoteInputs, intent, bundle)
            action.actionIntent.send(this, 0, intent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "답장 오류: $room - $e")
            false
        }
    }

    // ======================== 서비스 제어 ========================

    fun startService() {
        isServiceActive = true
        home?.requestSnapshot()
    }

    fun stopService() {
        isServiceActive = false
    }

    override fun onDestroy() {
        super.onDestroy()
        home?.shutdown()
        home = null
        if (instance === this) instance = null
    }
}
