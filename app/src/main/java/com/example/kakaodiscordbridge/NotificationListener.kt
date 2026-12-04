package com.example.kakaodiscordbridge

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import org.json.JSONArray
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

    // 카톡 알림의 답장 기능 (알림 키 → (답장 기능, 받은 시각)). 알림이 사라져도 들고 있음
    // 갤럭시 재부팅이나 이 앱이 다시 시작되면 사라짐 (그때 알림창에 남아 있던 카톡은 복구)
    private val replyActions = ConcurrentHashMap<String, Pair<Notification.Action, Long>>()
    private val MAX_REPLY_ACTIONS = 300

    // 홈서버 → 갤럭시 명령 통로 (카톡 답장)
    private var replyChannel: ReplyChannel? = null

    // 홈서버 전송
    private var home: HomeServerClient? = null
    private val appNameCache = ConcurrentHashMap<String, String>()

    // ======================== 초기화 ========================

    override fun onCreate() {
        super.onCreate()
        instance = this
        ReplyChannel.installCrashRecorder(this)
        BridgeConfig(this).clearLegacyDiscord(this)
        initHome()
        replyChannel = ReplyChannel(this, BridgeConfig(this),
            onReply = { keys, text -> replyByKeys(keys, text) },
            capsProvider = { replyActions.map { (k, v) -> k to v.second } },
            onSnapshot = { home?.requestSnapshot() }
        ).also { it.start() }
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

        val probe = if (pkg == KAKAO_PACKAGE && PROBE_WORDS.any { text.contains(it) }) kakaoProbe(sbn) else null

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
            .apply { if (probe != null) put("probe", probe) }
    }

    // ======================== 카톡 사진 알림 확인 (임시) ========================
    // 사진/이모티콘/동영상 카톡 알림 안에 그림이 들어 있는지, 이 앱이 읽을 수 있는지 홈서버 로그로 보냄.
    // 확인이 끝나면 지우거나 사진 기능으로 바꿈

    private val PROBE_WORDS = listOf("사진", "이모티콘", "동영상", "파일")

    private fun describe(v: Any?): String = when (v) {
        null -> "null"
        is Bitmap -> "Bitmap ${v.width}x${v.height}"
        is Icon -> "Icon ${v.toString().take(80)}"
        is Uri -> "Uri $v"
        is CharSequence -> "글자 ${v.length}자"
        is Bundle -> "Bundle(${v.keySet().joinToString(",")})"
        is Array<*> -> "${v.javaClass.componentType?.simpleName}[${v.size}]"
        else -> v.javaClass.simpleName
    }

    /** content:// 주소를 이 앱이 열 수 있는지: "읽기 가능 1234바이트" 또는 실패 이유 */
    private fun tryRead(uri: Uri): String = try {
        contentResolver.openAssetFileDescriptor(uri, "r")?.use { "읽기 가능 ${it.length}바이트" } ?: "열기 결과 없음"
    } catch (e: Exception) {
        "읽기 불가 ${e.javaClass.simpleName}"
    }

    @Suppress("DEPRECATION")
    private fun kakaoProbe(sbn: StatusBarNotification): JSONObject {
        val n = sbn.notification
        val extras = n.extras
        val out = JSONObject()
        try {
            val keys = JSONObject()
            for (k in extras.keySet()) keys.put(k, describe(extras.get(k)))
            out.put("extras", keys)
            out.put("largeIcon", describe(n.getLargeIcon()))
            (extras.get("android.picture") as? Bitmap)?.let { out.put("picture", "${it.width}x${it.height}") }
            // 대화형 알림의 메시지별 정보 (사진이면 type=image/..., uri=content://...)
            val msgs = JSONArray()
            extras.getParcelableArray("android.messages")?.forEach { p ->
                val b = p as? Bundle ?: return@forEach
                val m = JSONObject()
                for (k in b.keySet()) m.put(k, describe(b.get(k)))
                (b.get("uri") as? Uri)?.let { m.put("uri_read", tryRead(it)) }
                msgs.put(m)
            }
            out.put("messages", msgs)
        } catch (e: Exception) {
            out.put("error", e.toString())
        }
        return out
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
        return "홈서버: ${h.lastResult}\n답장 통로: ${replyChannel?.lastResult ?: "준비 안 됨"} (답장 가능한 알림 ${replyActions.size}개)"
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

    private fun saveReplyAction(sbn: StatusBarNotification) {
        val action = sbn.notification.actions?.firstOrNull { it.remoteInputs?.isNotEmpty() == true } ?: return
        replyActions[sbn.key] = action to System.currentTimeMillis()
        // 너무 많아지면 오래된 것부터 버림
        if (replyActions.size > MAX_REPLY_ACTIONS) {
            replyActions.entries.sortedBy { it.value.second }.take(replyActions.size - MAX_REPLY_ACTIONS)
                .forEach { replyActions.remove(it.key) }
        }
        replyChannel?.capsChanged()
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

    /**
     * 홈서버에서 온 답장 보내기. keys: 그 방의 알림 키들 (최근 것부터).
     * 성공이면 null, 실패면 이유
     */
    fun replyByKeys(keys: List<String>, message: String): String? {
        var expired = false
        for (key in keys) {
            val action = replyActions[key]?.first ?: continue
            try {
                val remoteInputs = action.remoteInputs ?: continue
                val remoteInput = remoteInputs.firstOrNull() ?: continue
                val intent = Intent()
                val bundle = Bundle()
                bundle.putCharSequence(remoteInput.resultKey, message)
                RemoteInput.addResultsToIntent(remoteInputs, intent, bundle)
                action.actionIntent.send(this, 0, intent)
                return null
            } catch (e: android.app.PendingIntent.CanceledException) {
                // 카톡이 이 답장 기능을 무효로 만듦 (카톡 업데이트, 강제 종료 등)
                replyActions.remove(key)
                expired = true
                Log.w(TAG, "답장 기능 만료: $key")
            } catch (e: Exception) {
                Log.e(TAG, "답장 오류: $key - $e")
                return "답장 오류: ${e.javaClass.simpleName}"
            }
        }
        replyChannel?.capsChanged()
        return if (expired) "카톡 답장 기능이 만료되었습니다 (이 방에 카톡이 다시 와야 합니다)"
               else "답장 기능이 없습니다 (갤럭시 재시작 등으로 사라짐, 이 방에 카톡이 다시 와야 합니다)"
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
        replyChannel?.shutdown()
        replyChannel = null
        if (instance === this) instance = null
    }
}
