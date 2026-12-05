package com.example.kakaodiscordbridge

import android.content.Context
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 홈서버 알림 전송 (디스코드와 별개로 동작)
 *
 * 갤럭시 알림 → (Tailscale) → 홈서버 POST /notify/api/events → 웹 푸시 → 아이폰/애플워치
 *
 * - 보낼 알림을 파일 큐(homeserver_queue.json)에 쌓고, 최대 200개씩 묶어서 전송
 * - 실패(Tailscale 끊김 등)하면 큐에 남겨두고 30초 → 1분 → 2분 → 4분 → 최대 5분 간격으로 재시도
 * - 처음 연결할 때와 실패 후 다시 연결될 때는 상태창 전체(snapshot)를 먼저 보냄
 * - 큐와 전송은 전용 스레드 하나에서만 처리 (순서 보장, 동시 접근 없음)
 */
class HomeServerClient(context: Context, private val config: BridgeConfig) {

    companion object {
        private const val TAG = "KDBridge-Home"
        private const val QUEUE_FILE = "homeserver_queue.json"
        private const val MAX_QUEUE = 1000      // 오래 끊겨도 이 이상은 오래된 것부터 버림
        private const val BATCH = 200           // 서버는 한 번에 500개까지 받음
        private const val MAX_RETRY_SEC = 300L
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        const val DEVICE = "galaxy"
    }

    private val queueFile = File(context.filesDir, QUEUE_FILE)

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val queue = ArrayList<JSONObject>()
    private var retryDelaySec = 0L
    private var retryTask: ScheduledFuture<*>? = null
    private var needSnapshot = true
    private var snapshotProvider: (() -> List<JSONObject>)? = null

    /** 설정 화면에 보여줄 마지막 전송 결과 */
    @Volatile
    var lastResult: String = "아직 전송 안 함"
        private set

    init {
        executor.execute { loadQueue() }
    }

    /** 상태창 전체 목록을 만드는 함수 (NotificationListener가 등록) */
    fun setSnapshotProvider(provider: () -> List<JSONObject>) {
        snapshotProvider = provider
    }

    /** 알림 하나를 큐에 넣고 바로 전송 시도 */
    fun enqueue(event: JSONObject) {
        if (!config.homeEnabled) return
        executor.execute {
            queue.add(event)
            while (queue.size > MAX_QUEUE) queue.removeAt(0)
            saveQueue()
            flushNow()
        }
    }

    /** 상태창 전체를 다시 보내도록 예약 (서비스 연결/시작 때) */
    fun requestSnapshot() {
        if (!config.homeEnabled) return
        executor.execute {
            needSnapshot = true
            flushNow()
        }
    }

    /** 설정 화면 "연결 시험": 상태창 전체를 보내보고 결과를 콜백으로 알려줌 (백그라운드 스레드에서 호출됨) */
    fun testConnection(callback: (String) -> Unit) {
        executor.execute {
            val err = sendSnapshot()
            if (err == null) {
                needSnapshot = false
                lastResult = "성공 ${now()} (연결 시험)"
                callback("성공: 홈서버 연결 정상 (대기 중인 알림 ${queue.size}개)")
                flushNow()
            } else {
                callback("실패: $err")
            }
        }
    }

    fun queueSize(): Int = queue.size

    /** 전송이 실패해서 재시도를 기다리는 중이면 바로 다시 보냄 (답장 통로가 다시 연결됐을 때 호출) */
    fun flushIfWaiting() {
        if (!config.homeEnabled) return
        executor.execute {
            if (retryTask != null) {
                Log.d(TAG, "홈서버 다시 연결됨: 밀린 알림 바로 전송")
                flushNow()
            }
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    // ======================== 전송 (전용 스레드에서만 호출) ========================

    private fun flushNow() {
        retryTask?.cancel(false)
        retryTask = null
        if (!config.homeEnabled) return
        try {
            if (needSnapshot) {
                val err = sendSnapshot()
                if (err != null) {
                    scheduleRetry(err)
                    return
                }
                needSnapshot = false
            }
            while (queue.isNotEmpty()) {
                val batch = queue.take(BATCH)
                val body = JSONObject()
                    .put("device", DEVICE)
                    .put("events", JSONArray(batch))
                val err = post("/notify/api/events", body)
                if (err != null) {
                    scheduleRetry(err)
                    return
                }
                repeat(batch.size) { queue.removeAt(0) }
                saveQueue()
            }
            retryDelaySec = 0
            lastResult = "성공 ${now()}"
        } catch (e: Exception) {
            scheduleRetry(e.toString())
        }
    }

    private fun scheduleRetry(err: String) {
        retryDelaySec = if (retryDelaySec == 0L) 30L else minOf(retryDelaySec * 2, MAX_RETRY_SEC)
        needSnapshot = true   // 끊긴 사이에 상태창이 바뀌었을 수 있으므로 다시 맞춤
        lastResult = "실패 ${now()}: $err (대기 ${queue.size}개, ${retryDelaySec}초 뒤 재시도)"
        Log.w(TAG, lastResult)
        retryTask = executor.schedule({ flushNow() }, retryDelaySec, TimeUnit.SECONDS)
    }

    /** 성공이면 null, 실패면 원인 */
    private fun sendSnapshot(): String? {
        val provider = snapshotProvider ?: return null
        val list = try {
            provider()
        } catch (e: Exception) {
            return "상태창 읽기 실패: $e"
        }
        val body = JSONObject()
            .put("device", DEVICE)
            .put("active", JSONArray(list))
        return post("/notify/api/snapshot", body)
    }

    /** 성공이면 null, 실패면 원인 */
    private fun post(path: String, body: JSONObject): String? {
        val base = config.homeServerUrl.trim().trimEnd('/')
        if (base.isEmpty()) return "홈서버 주소가 비어 있습니다"
        return try {
            val request = Request.Builder()
                .url(base + path)
                .post(body.toString().toRequestBody(JSON_TYPE))
                .build()
            client.newCall(request).execute().use { resp ->
                if (resp.isSuccessful) null
                else "HTTP ${resp.code}: ${resp.body?.string()?.take(200) ?: ""}"
            }
        } catch (e: Exception) {
            "${e.javaClass.simpleName}: ${e.message ?: ""}"
        }
    }

    // ======================== 큐 파일 ========================

    private fun loadQueue() {
        try {
            if (!queueFile.exists()) return
            val arr = JSONArray(queueFile.readText())
            for (i in 0 until arr.length()) queue.add(arr.getJSONObject(i))
            Log.d(TAG, "대기 중인 알림 ${queue.size}개 불러옴")
        } catch (e: Exception) {
            Log.e(TAG, "큐 파일 읽기 실패: $e")
        }
    }

    private fun saveQueue() {
        try {
            val tmp = File(queueFile.parentFile, "$QUEUE_FILE.tmp")
            tmp.writeText(JSONArray(queue).toString())
            if (!tmp.renameTo(queueFile)) {
                queueFile.delete()
                tmp.renameTo(queueFile)
            }
        } catch (e: Exception) {
            Log.e(TAG, "큐 파일 저장 실패: $e")
        }
    }

    private fun now(): String = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date())
}
