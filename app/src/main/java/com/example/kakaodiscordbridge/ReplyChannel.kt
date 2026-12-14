package com.example.kakaodiscordbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import android.os.SystemClock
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
import java.util.concurrent.TimeUnit

/**
 * 홈서버 → 갤럭시 명령 통로 (카톡/문자 답장, 상태창 다시 보내기, 알림 지우기)
 *
 * - 앱이 켜져 있는 동안 홈서버에 "할 일 있어?"를 계속 물어 두고 기다림 (GET /notify/api/device/poll, 최대 25초).
 *   카톡이 오는 것과 상관없이 항상 연결되어 있음
 * - reply: 카톡 알림의 답장 기능으로 보내고 결과 보고 (POST /notify/api/device/result)
 * - snapshot: 지금 알림창 전체를 홈서버로 다시 보냄 (홈서버 상태창 새로고침 버튼)
 * - dismiss: 홈서버에서 읽은 방의 알림을 갤럭시 알림창에서 지움
 * - presence: 홈서버가 확정한 귀가/외출을 갤럭시 알림 "[ST] 귀가"/"[ST] 외출"로 띄움 (갤럭시 루틴이 이 알림을 보고
 *   SmartThings 루틴 실행). 띄우면 홈서버에 받았다고 알림 (POST /notify/api/device/presence-ack)
 * - 연결할 때마다 배터리(%, 충전 중)를 함께 보냄
 * - 연결할 때마다 무선 디버깅 상태(켜짐, 권한, 와이파이 IP, 포트)도 함께 보냄
 * - adbwifi: 홈서버 원격 화면의 [연결]/[해제]로 무선 디버깅 켜기/끄기 (AdbWifiKeeper)
 * - 연결될 때마다 홈서버 알림 전송이 재시도 대기 중인지 확인해서 바로 보내게 함
 * - 답장 기능을 가진 알림 키 목록이 바뀌면 홈서버에 알림 (POST /notify/api/device/caps)
 * - 앱이 켜질 때 시작 시각, 갤럭시 재부팅 직후인지, 지난번 오류로 꺼졌다면 그 내용 보고 (POST /notify/api/device/hello)
 * - 연결이 안 되면 5초 → 10초 → ... 최대 60초 간격으로 다시 시도
 */
class ReplyChannel(
    private val context: Context,
    private val config: BridgeConfig,
    /** 답장 실행: (알림 키 목록, 내용) → 실패 이유 (성공이면 null) */
    private val onReply: (List<String>, String) -> String?,
    /** 답장 기능을 가진 알림 키 목록 [(키, 받은 시각)] */
    private val capsProvider: () -> List<Pair<String, Long>>,
    /** 알림창 전체를 홈서버로 다시 보내기 */
    private val onSnapshot: () -> Unit,
    /** 알림 지우기: [(알림 키, 이 시각까지 온 것만)] → 지운 개수 */
    private val onDismiss: (List<Pair<String, Long>>) -> Int,
    /** 연결(poll) 성공할 때마다 */
    private val onConnected: () -> Unit,
) {
    companion object {
        private const val TAG = "KDBridge-Reply"
        private const val WAIT_SEC = 25
        private const val CRASH_FILE = "last_crash.txt"
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val PRESENCE_CHANNEL = "presence"
        private const val PRESENCE_NOTIF_ID = 7001
        private const val KICKED = "kicked"   // pollOnce: 충전 상태 때문에 일부러 끊음
        private const val VPN_OFF_CHECK_SEC = 300L   // VPN이 꺼져 있을 때 만약을 위해 확인하는 간격

        /** 앱이 오류로 꺼질 때 내용을 파일로 남김 (다음에 켜질 때 홈서버로 보냄) */
        fun installCrashRecorder(context: Context) {
            val file = File(context.filesDir, CRASH_FILE)
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, e ->
                try {
                    file.writeText("${e}\n${e.stackTrace.take(15).joinToString("\n") { "  at $it" }}")
                } catch (_: Exception) {
                }
                previous?.uncaughtException(thread, e)
            }
        }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout((WAIT_SEC + 15).toLong(), TimeUnit.SECONDS)   // 홈서버가 최대 25초 기다렸다 응답
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val adbWifi = AdbWifiKeeper(context, config)               // 무선 디버깅 켜기/끄기

    private val worker = Executors.newSingleThreadExecutor()          // 기다리기(poll) 전용
    private val sender = Executors.newSingleThreadScheduledExecutor()  // 결과/목록/시작 보고
    @Volatile private var running = false
    @Volatile private var helloSent = false
    @Volatile private var currentCall: okhttp3.Call? = null   // 지금 기다리는 중인 poll
    @Volatile private var kicked = false                     // 일부러 끊은 poll (실패로 치지 않음)
    private val napLock = java.lang.Object()                  // 재시도 대기 (VPN이 켜지면 바로 깨움)
    @Volatile private var netWake = false

    // Tailscale(VPN)이 연결되면 재시도 대기를 끊고 바로 연결 (꺼져 있는 동안 대기가 60초까지 늘어나 있어서)
    private val vpnCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            synchronized(napLock) {
                netWake = true
                napLock.notifyAll()
            }
            Log.d(TAG, "VPN 연결됨 - 홈서버에 바로 다시 연결")
        }
    }

    // 충전기를 꽂거나 빼면: 2초 뒤(안드로이드 충전 상태가 바뀐 뒤) 기다리던 poll을 끊고 바로 새로 물어
    // 최신 배터리/충전 상태를 보냄. 원래는 다음 poll(최대 25초 뒤)에야 보내져 Server 화면 반영이 늦었음
    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            try {
                sender.schedule({ kickPoll() }, 2, TimeUnit.SECONDS)
            } catch (_: Exception) {
            }
        }
    }
    private var capsTask: java.util.concurrent.ScheduledFuture<*>? = null

    @Volatile
    var lastResult: String = "아직 연결 안 함"
        private set

    fun start() {
        if (running) return
        running = true
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            }
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(powerReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else context.registerReceiver(powerReceiver, filter)
        } catch (e: Exception) {
            Log.w(TAG, "충전 연결 감지 등록 실패: $e")
        }
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)   // 기본 요청은 VPN을 빼므로 지움
                .build()
            cm.registerNetworkCallback(req, vpnCallback)
        } catch (e: Exception) {
            Log.w(TAG, "VPN 연결 감지 등록 실패: $e")
        }
        worker.execute { loop() }
    }

    private fun kickPoll() {
        val c = currentCall ?: return
        kicked = true
        c.cancel()
        Log.d(TAG, "충전 상태 바뀜 - 배터리 정보 바로 보냄")
    }

    fun shutdown() {
        running = false
        try { context.unregisterReceiver(powerReceiver) } catch (_: Exception) { }
        try {
            (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(vpnCallback)
        } catch (_: Exception) { }
        synchronized(napLock) { napLock.notifyAll() }
        adbWifi.shutdown()
        worker.shutdownNow()
        sender.shutdownNow()
    }

    /** 답장 기능 목록이 바뀌었을 때: 2초 모아서 한 번 보냄 */
    fun capsChanged() {
        sender.execute {
            capsTask?.cancel(false)
            capsTask = sender.schedule({ sendCaps() }, 2, TimeUnit.SECONDS)
        }
    }

    // ======================== 기다리기 ========================

    private fun loop() {
        var backoff = 0L
        while (running) {
            if (!config.homeEnabled) {
                sleep(30)
                continue
            }
            try {
                adbWifi.tick()
            } catch (e: Exception) {
                Log.w(TAG, "무선 디버깅 확인 오류: $e")
            }
            if (!helloSent) {
                helloSent = sendHello()
                if (helloSent) sendCaps()
            }
            val err = pollOnce()
            if (err == KICKED) continue   // 충전 상태 때문에 일부러 끊음: 바로 다시 물음
            if (err == null) {
                backoff = 0
                lastResult = "연결됨"
                try {
                    onConnected()
                } catch (e: Exception) {
                    Log.e(TAG, "연결 후 처리 오류: $e")
                }
            } else if (!vpnOn()) {
                // Tailscale(VPN)이 꺼져 있으면 홈서버에 닿을 수 없으니 재시도하지 않고 VPN이 켜지기만 기다림 (만약을 위해 5분마다 한 번)
                backoff = 0
                lastResult = "Tailscale 꺼짐 (켜지면 바로 연결)"
                Log.w(TAG, "$lastResult: $err")
                helloSent = false
                nap(VPN_OFF_CHECK_SEC)
            } else {
                // VPN은 켜져 있는데 실패: 홈서버 재시작, 인터넷 끊김 등 → 5초부터 60초까지 늘려 가며 재시도
                backoff = if (backoff == 0L) 5 else minOf(backoff * 2, 60)
                lastResult = "연결 실패: $err (${backoff}초 뒤 재시도)"
                Log.w(TAG, lastResult)
                helloSent = false   // 다시 연결되면 시작 보고와 목록부터
                if (nap(backoff)) backoff = 0   // VPN이 켜져서 일찍 깸: 대기 시간도 처음부터
            }
        }
    }

    /** 성공이면 null, 실패면 원인 */
    private fun pollOnce(): String? {
        val base = baseUrl() ?: return "홈서버 주소가 비어 있습니다"
        return try {
            val req = Request.Builder()
                .url("$base/notify/api/device/poll?device=${HomeServerClient.DEVICE}&wait=$WAIT_SEC${batteryQuery()}${adbWifiQuery()}")
                .get().build()
            val call = client.newCall(req)
            currentCall = call
            call.execute().use { resp ->
                if (!resp.isSuccessful) return "HTTP ${resp.code}"
                val cmds = JSONObject(resp.body?.string() ?: "{}").optJSONArray("commands") ?: JSONArray()
                for (i in 0 until cmds.length()) handle(cmds.getJSONObject(i))
                null
            }
        } catch (e: Exception) {
            if (kicked) KICKED else "${e.javaClass.simpleName}: ${e.message ?: ""}"
        } finally {
            currentCall = null
            kicked = false
        }
    }

    /** "&battery=85&charging=1" (읽지 못하면 빈 문자열) */
    private fun batteryQuery(): String = try {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (pct in 0..100) "&battery=$pct&charging=${if (bm.isCharging) 1 else 0}" else ""
    } catch (_: Exception) {
        ""
    }

    /** 무선 디버깅 상태 (읽지 못하면 빈 문자열) */
    private fun adbWifiQuery(): String = try {
        adbWifi.query()
    } catch (_: Exception) {
        ""
    }

    private fun handle(cmd: JSONObject) {
        if (cmd.optString("type") == "presence") {
            val id = cmd.optLong("id")
            val state = cmd.optString("state")
            if (state != "home" && state != "away") return
            val shown = try {
                showPresence(state, cmd.optLong("at"))
            } catch (e: Exception) {
                Log.e(TAG, "귀가/외출 알림 오류: $e")
                false
            }
            // 띄웠을 때만 받았다고 알림 (못 띄우면 홈서버가 60초 뒤 다시 보냄)
            if (shown) sender.execute { post("/notify/api/device/presence-ack", JSONObject().put("id", id)) }
            return
        }
        if (cmd.optString("type") == "dismiss") {
            val arr = cmd.optJSONArray("items") ?: JSONArray()
            val items = (0 until arr.length()).map { arr.getJSONObject(it) }.map { it.optString("key") to it.optLong("until") }
            val n = try {
                onDismiss(items)
            } catch (e: Exception) {
                Log.e(TAG, "알림 지우기 오류: $e")
                0
            }
            Log.d(TAG, "알림 지우기 요청 ${items.size}개, 지움 ${n}개")
            return
        }
        if (cmd.optString("type") == "adbwifi") {
            try {
                adbWifi.command(cmd.optBoolean("on"))
            } catch (e: Exception) {
                Log.e(TAG, "무선 디버깅 명령 오류: $e")
            }
            return
        }
        if (cmd.optString("type") == "snapshot") {
            Log.d(TAG, "상태창 다시 보내기 요청")
            try {
                onSnapshot()
            } catch (e: Exception) {
                Log.e(TAG, "상태창 다시 보내기 오류: $e")
            }
            return
        }
        if (cmd.optString("type") != "reply") return
        val id = cmd.optLong("id")
        val keysJson = cmd.optJSONArray("keys") ?: JSONArray()
        val keys = (0 until keysJson.length()).map { keysJson.getString(it) }
        val text = cmd.optString("text")
        val err = try {
            onReply(keys, text)
        } catch (e: Exception) {
            "오류: $e"
        }
        Log.d(TAG, "답장 #$id ${if (err == null) "성공" else "실패: $err"}")
        sender.execute {
            post("/notify/api/device/result", JSONObject().put("id", id).put("ok", err == null).put("error", err ?: ""))
        }
        capsChanged()   // 실패해서 못 쓰게 된 답장 기능이 있으면 목록 갱신
    }

    /** "[ST] 귀가"/"[ST] 외출" 알림 띄우기. 알림 권한이 꺼져 있으면 false */
    private fun showPresence(state: String, at: Long): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.areNotificationsEnabled()) {
            Log.w(TAG, "알림 권한이 꺼져 있어 귀가/외출 알림을 띄우지 못함")
            return false
        }
        nm.createNotificationChannel(
            NotificationChannel(PRESENCE_CHANNEL, "귀가/외출 (루틴용)", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "홈서버가 판정한 귀가/외출. 갤럭시 루틴이 이 알림을 보고 SmartThings 루틴을 실행합니다" }
        )
        val title = if (state == "home") "[ST] 귀가" else "[ST] 외출"
        val time = SimpleDateFormat("HH:mm", Locale.KOREA).format(Date(if (at > 0) at else System.currentTimeMillis()))
        val n = Notification.Builder(context, PRESENCE_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText("홈서버 판정 $time")
            .setAutoCancel(true)
            .setTimeoutAfter(10 * 60 * 1000L)   // 10분 뒤 알림창에서 저절로 사라짐
            .build()
        nm.notify(PRESENCE_NOTIF_ID, n)        // 같은 번호라 귀가/외출이 서로 바꿔 씀
        Log.d(TAG, "귀가/외출 알림: $title")
        return true
    }

    // ======================== 보고 ========================

    private fun sendHello(): Boolean {
        val crashFile = File(context.filesDir, CRASH_FILE)
        val crash = try { if (crashFile.exists()) crashFile.readText() else "" } catch (_: Exception) { "" }
        // 갤럭시가 켜진 시각이 지난번과 다르면 재부팅 직후
        val bootAt = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        val prefs = context.getSharedPreferences("bridge_runtime", Context.MODE_PRIVATE)
        val lastBoot = prefs.getLong("boot_at", 0)
        val boot = Math.abs(bootAt - lastBoot) > 60_000
        // 기종: 모델 코드(SM-S926N 등)와 휴대폰에 저장된 기기 이름(삼성: 설정 > 휴대전화 정보의 이름)
        val deviceName = try { Settings.Global.getString(context.contentResolver, "device_name") ?: "" } catch (_: Exception) { "" }
        val body = JSONObject()
            .put("device", HomeServerClient.DEVICE)
            .put("started_at", startedAt)
            .put("boot", boot)
            .put("crash", crash)
            .put("model", Build.MODEL ?: "")
            .put("device_name", deviceName)
            .put("boot_at", bootAt)   // 휴대폰이 켜진 시각: 홈서버가 "재부팅 뒤 3분 안에 시작"이면 재부팅으로 표시
        val err = post("/notify/api/device/hello", body)
        if (err == null) {
            prefs.edit().putLong("boot_at", bootAt).apply()
            if (crash.isNotEmpty()) crashFile.delete()
        }
        return err == null
    }

    private val startedAt = System.currentTimeMillis()

    private fun sendCaps() {
        val items = JSONArray()
        try {
            for ((key, since) in capsProvider()) items.put(JSONObject().put("key", key).put("since", since))
        } catch (e: Exception) {
            Log.e(TAG, "답장 기능 목록 오류: $e")
            return
        }
        post("/notify/api/device/caps", JSONObject().put("device", HomeServerClient.DEVICE).put("items", items))
    }

    /** 성공이면 null, 실패면 원인 */
    private fun post(path: String, body: JSONObject): String? {
        val base = baseUrl() ?: return "홈서버 주소가 비어 있습니다"
        return try {
            val req = Request.Builder().url(base + path).post(body.toString().toRequestBody(JSON_TYPE)).build()
            client.newCall(req).execute().use { resp -> if (resp.isSuccessful) null else "HTTP ${resp.code}" }
        } catch (e: Exception) {
            "${e.javaClass.simpleName}: ${e.message ?: ""}"
        }
    }

    private fun baseUrl(): String? = config.homeServerUrl.trim().trimEnd('/').ifEmpty { null }

    /** 지금 VPN(Tailscale)이 연결되어 있는지 (확인 못 하면 켜져 있다고 봄: 재시도는 계속) */
    private fun vpnOn(): Boolean = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    } catch (_: Exception) {
        true
    }

    /** 재시도 대기. VPN이 연결되면 일찍 깨고 true */
    private fun nap(sec: Long): Boolean {
        synchronized(napLock) {
            // 실패한 연결 시도 중에 VPN이 켜졌어도 놓치지 않게 여기서는 지우지 않음 (깬 뒤에 지움)
            val end = System.currentTimeMillis() + sec * 1000
            while (running && !netWake) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                try {
                    napLock.wait(left)
                } catch (_: InterruptedException) {
                    running = false
                }
            }
            val woke = netWake
            netWake = false
            return woke
        }
    }

    private fun sleep(sec: Long) {
        try {
            Thread.sleep(sec * 1000)
        } catch (_: InterruptedException) {
            running = false
        }
    }
}
