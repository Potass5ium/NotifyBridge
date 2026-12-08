package com.example.kakaodiscordbridge

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.app.Person
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * 갤럭시 알림을 홈서버로 보내는 서비스.
 * (예전 디스코드 전송/답장/알림창 미러링은 제거함. 카톡/문자 답장 버튼 저장은 홈서버 답장 기능용으로 남김)
 */
class NotificationListener : NotificationListenerService() {

    companion object {
        private const val TAG = "KDBridge"
        private const val KAKAO_PACKAGE = "com.kakao.talk"
        /** 답장 기능을 저장하는 앱: 카톡, 삼성 메시지, 구글 메시지 */
        private val REPLY_PACKAGES = setOf(KAKAO_PACKAGE, "com.samsung.android.messaging", "com.google.android.apps.messaging")
        var instance: NotificationListener? = null
    }

    private var isServiceActive = true

    // 카톡/문자 알림의 답장 기능 (알림 키 → (답장 기능, 받은 시각)). 알림이 사라져도 들고 있음
    // 갤럭시 재부팅이나 이 앱이 다시 시작되면 사라짐 (그때 알림창에 남아 있던 카톡은 복구)
    private val replyActions = ConcurrentHashMap<String, Pair<Notification.Action, Long>>()
    private val MAX_REPLY_ACTIONS = 300

    // 홈서버 → 갤럭시 명령 통로 (카톡/문자 답장, 알림 지우기)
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
            onSnapshot = { home?.requestSnapshot() },
            onDismiss = { items -> dismissByKeys(items) },
            onConnected = { home?.flushIfWaiting() }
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
    private fun toHomeEvent(sbn: StatusBarNotification, type: String, withMedia: Boolean = false): JSONObject? {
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

        // 새 카톡 알림이면 사진/이모티콘과 프로필 사진(바뀌었을 때만)을 함께 보냄
        // (묶음 요약 알림, 통화 같은 진행 중 알림은 서버가 저장하지 않으므로 제외)
        val isMessage = withMedia && pkg == KAKAO_PACKAGE &&
            (n.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_ONGOING_EVENT)) == 0
        val media = if (isMessage) kakaoMedia(sbn, text) else null
        val avatar = if (isMessage) kakaoAvatar(sbn, "${if (isGroup) chatId else ""}|$title") else null
        // 카톡 마지막 메시지 자체의 보낸 시각. 메시지를 수정하면 알림이 다시 올라오는데, 이 시각으로 원래 메시지를 찾음
        val msgTime = if (pkg == KAKAO_PACKAGE) (lastMessage(extras)?.getLong("time", 0L) ?: 0L) else 0L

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
            .put("msg_time", msgTime)
            .apply {
                if (media != null) put("media", media)
                if (avatar != null) put("avatar", avatar)
            }
    }

    // ======================== 카톡 사진/이모티콘, 프로필 사진 ========================
    // 카톡 알림(대화형)의 마지막 메시지에 사진/이모티콘 파일 주소가 들어 있고, 이 앱도 읽을 수 있음 (2026-12-04 확인).
    // 새로 온 알림일 때만 파일을 읽어 base64로 함께 보냄 (상태창 전체 보내기 때는 안 보냄)

    private val MAX_MEDIA_BYTES = 5 * 1024 * 1024
    // 프로필 사진은 바뀌었을 때만 보냄: (방 + 보낸 사람) → 마지막으로 보낸 그림의 해시
    private val avatarSent = ConcurrentHashMap<String, Int>()

    @Suppress("DEPRECATION")
    private fun lastMessage(extras: Bundle): Bundle? =
        extras.getParcelableArray("android.messages")?.lastOrNull() as? Bundle

    /** content:// 파일 읽기 (너무 크거나 못 읽으면 null) */
    private fun readUri(uri: Uri): ByteArray? {
        return try {
            contentResolver.openInputStream(uri)?.use { inp ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_MEDIA_BYTES) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } catch (e: Exception) {
            Log.w(TAG, "카톡 그림 읽기 실패: $e")
            null
        }
    }

    /** 사진/이모티콘: {"kind": "photo"|"emoticon", "data": base64} */
    @Suppress("DEPRECATION")
    private fun kakaoMedia(sbn: StatusBarNotification, text: String): JSONObject? {
        val msg = lastMessage(sbn.notification.extras) ?: return null
        val type = msg.getCharSequence("type")?.toString() ?: return null
        if (!type.startsWith("image/")) return null
        if (msg.getCharSequence("text")?.toString() != text) return null   // 이 알림의 메시지가 맞는지
        val uri = msg.get("uri") as? Uri ?: return null
        val bytes = readUri(uri) ?: return null
        val kind = if (uri.toString().contains("emoticon")) "emoticon" else "photo"
        return JSONObject().put("kind", kind).put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
    }

    /** 보낸 사람 프로필 사진 (지난번과 같으면 null) */
    @Suppress("DEPRECATION")
    private fun kakaoAvatar(sbn: StatusBarNotification, owner: String): JSONObject? {
        return try {
            val n = sbn.notification
            var icon: Icon? = null
            if (Build.VERSION.SDK_INT >= 28) {
                icon = (lastMessage(n.extras)?.getParcelable("sender_person") as? Person)?.icon
            }
            if (icon == null) icon = n.getLargeIcon()
            val drawable = icon?.loadDrawable(this) ?: return null
            val bmp = if (drawable is BitmapDrawable && drawable.bitmap != null) drawable.bitmap else {
                val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: 135
                val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: 135
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                    val c = Canvas(it)
                    drawable.setBounds(0, 0, w, h)
                    drawable.draw(c)
                }
            }
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            val bytes = out.toByteArray()
            val hash = bytes.contentHashCode()
            if (avatarSent[owner] == hash) return null
            avatarSent[owner] = hash
            JSONObject().put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
        } catch (e: Exception) {
            Log.w(TAG, "프로필 사진 읽기 실패: $e")
            null
        }
    }

    private fun forwardToHome(sbn: StatusBarNotification, type: String) {
        try {
            toHomeEvent(sbn, type, withMedia = type == "posted")?.let { home?.enqueue(it) }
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
        if (sbn.packageName in REPLY_PACKAGES) saveReplyAction(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (!isServiceActive) return
        forwardToHome(sbn, "removed")
    }

    // ======================== 카톡/문자 답장 버튼 저장 ========================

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

    /** 서비스가 다시 연결됐을 때 알림창에 남아 있는 카톡/문자 알림에서 답장 버튼 복구 */
    private fun restoreReplyActions() {
        try {
            for (sbn in activeNotifications) {
                if (sbn.packageName in REPLY_PACKAGES) saveReplyAction(sbn)
            }
        } catch (e: Exception) {
            Log.e(TAG, "답장 버튼 복구 오류: $e")
        }
    }

    // ======================== 카톡/문자 답장 ========================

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
        return if (expired) "답장 기능이 만료되었습니다 (이 방에 메시지가 다시 와야 합니다)"
               else "답장 기능이 없습니다 (갤럭시 재시작 등으로 사라짐, 이 방에 메시지가 다시 와야 합니다)"
    }

    // ======================== 알림 지우기 ========================

    /**
     * 홈서버에서 읽은 방의 알림을 갤럭시 알림창에서 지움.
     * items: [(알림 키, 이 시각까지 온 것만)]. 그 뒤에 새로 온 알림, 진행 중 알림(통화 중 등)은 남김.
     * 그 묶음(카톡 등)에 남은 알림이 없으면 묶음 요약 알림도 지움. 답장 기능은 그대로 들고 있음. 반환: 지운 개수
     */
    fun dismissByKeys(items: List<Pair<String, Long>>): Int {
        val want = items.toMap()
        val active: Array<StatusBarNotification> = try { activeNotifications ?: emptyArray() } catch (e: Exception) { emptyArray() }
        val gone = HashSet<String>()
        for (sbn in active) {
            val until = want[sbn.key] ?: continue
            if (sbn.isOngoing || sbn.postTime > until) continue
            cancelNotification(sbn.key)
            gone.add(sbn.key)
        }
        if (gone.isEmpty()) return 0
        // 묶음 요약만 남는 경우 정리
        val touched = active.filter { it.key in gone }.map { it.groupKey }.toSet()
        for (sbn in active) {
            if (sbn.groupKey !in touched || sbn.key in gone) continue
            if ((sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0) continue
            val left = active.any { it.groupKey == sbn.groupKey && it.key != sbn.key && it.key !in gone }
            if (!left) cancelNotification(sbn.key)
        }
        return gone.size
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
