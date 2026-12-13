package com.example.kakaodiscordbridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.provider.Settings
import android.util.Log
import java.net.Inet4Address
import java.util.concurrent.Executors

/**
 * 갤럭시 무선 디버깅 유지 (서버 PC의 ws-scrcpy-web이 갤럭시 화면에 연결하는 통로)
 *
 * - 무선 디버깅이 꺼져 있으면 켬 (Settings.Global "adb_wifi_enabled" = 1).
 *   이 설정을 바꾸려면 PC에서 한 번 권한을 줘야 함 (재부팅해도 유지):
 *   adb shell pm grant com.example.kakaodiscordbridge android.permission.WRITE_SECURE_SETTINGS
 * - 와이파이에 연결되어 있을 때만 켬. 안드로이드가 "이 네트워크에서 무선 디버깅 허용?"을 물어서 켜지지 않으면
 *   (집이 아닌 와이파이 등) 10분 → 20분 → ... 최대 2시간 간격으로만 다시 시도 (확인 창을 계속 띄우지 않게).
 *   다른 와이파이로 바뀌면 처음부터
 * - 무선 디버깅 포트는 켤 때마다 바뀜 → 갤럭시 안에서 mDNS(_adb-tls-connect._tcp)로 자기 포트를 찾아
 *   홈서버에 알림 (ReplyChannel poll). 안드로이드 17부터 이 검색에 "근처 기기"(로컬 네트워크) 권한이 필요
 */
class AdbWifiKeeper(private val context: Context, private val config: BridgeConfig) {
    companion object {
        private const val TAG = "KDBridge-AdbWifi"
        private const val SETTING = "adb_wifi_enabled"
        private const val SERVICE_TYPE = "_adb-tls-connect._tcp"
        const val PERM_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
        private const val CHECK_GAP_MS = 20_000L           // 켜짐 확인 최소 간격
        private const val BACKOFF_START_MS = 10 * 60_000L  // 켜도 안 켜졌을 때 첫 대기
        private const val BACKOFF_MAX_MS = 2 * 60 * 60_000L

        fun hasSecurePermission(context: Context): Boolean =
            context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

        /** 로컬 네트워크(mDNS) 권한: 안드로이드 17 미만은 필요 없음 */
        fun hasLocalNetworkPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT < 37 || context.checkSelfPermission(PERM_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

        fun isEnabled(context: Context): Boolean = try {
            Settings.Global.getInt(context.contentResolver, SETTING, 0) == 1
        } catch (_: Exception) {
            false
        }

        /** 지금 연결된 와이파이의 IPv4 주소 목록 (와이파이가 아니면 빈 목록) */
        fun wifiIpv4(context: Context): List<String> = try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.allNetworks.flatMap { n ->
                val caps = cm.getNetworkCapabilities(n)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    cm.getLinkProperties(n)?.linkAddresses?.mapNotNull { la ->
                        (la.address as? Inet4Address)?.hostAddress
                    } ?: emptyList()
                } else emptyList()
            }.distinct()
        } catch (_: Exception) {
            emptyList()
        }

        /**
         * 부팅 직후용: 와이파이에 연결되어 있고 권한이 있으면 바로 켬 (포트 찾기와 재시도 간격은 ReplyChannel 쪽 tick이 맡음)
         */
        fun enableOnce(context: Context) {
            try {
                if (!BridgeConfig(context).adbWifiKeep) return
                if (!hasSecurePermission(context) || isEnabled(context)) return
                if (wifiIpv4(context).isEmpty()) return
                Settings.Global.putInt(context.contentResolver, SETTING, 1)
                Log.d(TAG, "부팅 뒤 무선 디버깅 켬")
            } catch (e: Exception) {
                Log.w(TAG, "부팅 뒤 무선 디버깅 켜기 실패: $e")
            }
        }

        /** 설정 화면에 보여 줄 한 줄 */
        fun statusText(context: Context): String {
            val perm = if (hasSecurePermission(context)) "권한 있음" else "권한 없음 (PC에서 pm grant 필요)"
            val lan = if (hasLocalNetworkPermission(context)) "" else ", 근처 기기 권한 없음"
            val on = if (isEnabled(context)) "켜짐" else "꺼짐"
            return "무선 디버깅 유지: $perm$lan, 지금 $on"
        }
    }

    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val resolver = Executors.newSingleThreadExecutor()
    private val lock = Any()

    @Volatile private var lastCheck = 0L
    @Volatile private var lastWrite = 0L
    @Volatile private var backoff = 0L
    @Volatile private var retryAt = 0L
    @Volatile private var lastWifiKey = ""
    @Volatile var port = 0
        private set
    @Volatile var ip = ""
        private set

    private var discovering = false
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    /** ReplyChannel이 poll 할 때마다 부름 (짧게 끝남). 필요하면 켜고, 포트 검색을 시작/중지 */
    fun tick() {
        if (!config.adbWifiKeep) {
            stopDiscovery()
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastCheck < CHECK_GAP_MS) return
        lastCheck = now
        try {
            val wifiIps = wifiIpv4(context)
            val wifiKey = wifiIps.sorted().joinToString(",")
            if (wifiKey != lastWifiKey) {
                // 다른 와이파이(또는 와이파이 끊김): 대기 초기화, 예전 포트 버림
                lastWifiKey = wifiKey
                backoff = 0
                retryAt = 0
                port = 0
                ip = wifiIps.firstOrNull() ?: ""
            }
            if (wifiIps.isEmpty()) {
                stopDiscovery()
                return
            }
            val on = isEnabled(context)
            if (on) {
                // 켜 둔 뒤 계속 켜져 있으면 성공: 대기 초기화
                if (lastWrite > 0 && now - lastWrite > 60_000) {
                    backoff = 0
                    lastWrite = 0
                }
                startDiscovery()
            } else {
                port = 0
                stopDiscovery()
                tryEnable(now)
            }
        } catch (e: Exception) {
            Log.w(TAG, "무선 디버깅 확인 오류: $e")
        }
    }

    private fun tryEnable(now: Long) {
        if (!hasSecurePermission(context)) return
        if (now < retryAt) return
        if (lastWrite > 0) {
            // 지난번에 켰는데 다시 꺼져 있음: 확인 창을 거절했거나 안드로이드가 끔 → 간격을 늘림
            backoff = if (backoff == 0L) BACKOFF_START_MS else minOf(backoff * 2, BACKOFF_MAX_MS)
            retryAt = now + backoff
            lastWrite = 0
            Log.w(TAG, "무선 디버깅이 켜지지 않음 - ${backoff / 60_000}분 뒤 다시 시도")
            return
        }
        try {
            Settings.Global.putInt(context.contentResolver, SETTING, 1)
            lastWrite = now
            Log.d(TAG, "무선 디버깅 켬")
        } catch (e: Exception) {
            Log.w(TAG, "무선 디버깅 켜기 실패: $e")
        }
    }

    /** poll 주소에 붙일 값: "&adbw=1&adbw_perm=1&adbw_lan=1&adbw_ip=192.168.0.24&adbw_port=37123" */
    fun query(): String {
        if (!config.adbWifiKeep) return "&adbw=off"
        val sb = StringBuilder()
        sb.append("&adbw=").append(if (isEnabled(context)) 1 else 0)
        sb.append("&adbw_perm=").append(if (hasSecurePermission(context)) 1 else 0)
        sb.append("&adbw_lan=").append(if (hasLocalNetworkPermission(context)) 1 else 0)
        if (ip.isNotEmpty()) sb.append("&adbw_ip=").append(ip)
        if (port > 0) sb.append("&adbw_port=").append(port)
        return sb.toString()
    }

    fun shutdown() {
        stopDiscovery()
        resolver.shutdownNow()
    }

    // ======================== 포트 찾기 (mDNS) ========================

    private fun startDiscovery() {
        if (!hasLocalNetworkPermission(context)) return
        synchronized(lock) {
            if (discovering) return
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {
                    Log.d(TAG, "무선 디버깅 포트 찾기 시작")
                }

                override fun onServiceFound(info: NsdServiceInfo) {
                    resolver.execute { resolve(info) }
                }

                override fun onServiceLost(info: NsdServiceInfo) {
                    // 포트가 바뀌면 새 포트가 다시 발견됨. 여기서는 기록만
                    Log.d(TAG, "무선 디버깅 서비스 사라짐: ${info.serviceName}")
                }

                override fun onDiscoveryStopped(serviceType: String) {}

                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Log.w(TAG, "포트 찾기 시작 실패: $errorCode")
                    synchronized(lock) {
                        discovering = false
                        discoveryListener = null
                    }
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
            try {
                nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
                discovering = true
                discoveryListener = listener
            } catch (e: Exception) {
                Log.w(TAG, "포트 찾기 시작 오류: $e")
            }
        }
    }

    private fun stopDiscovery() {
        synchronized(lock) {
            val l = discoveryListener ?: return
            try {
                nsd.stopServiceDiscovery(l)
            } catch (_: Exception) {
            }
            discoveryListener = null
            discovering = false
        }
    }

    /** 찾은 서비스의 주소가 이 갤럭시의 와이파이 IP이면 그 포트를 기록 (한 번에 하나씩 처리) */
    @Suppress("DEPRECATION")
    private fun resolve(info: NsdServiceInfo) {
        val done = java.util.concurrent.CountDownLatch(1)
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {
                Log.d(TAG, "주소 확인 실패 ${si.serviceName}: $errorCode")
                done.countDown()
            }

            override fun onServiceResolved(si: NsdServiceInfo) {
                try {
                    val mine = wifiIpv4(context)
                    val addrs = if (Build.VERSION.SDK_INT >= 34) si.hostAddresses.mapNotNull { it.hostAddress }
                    else listOfNotNull(si.host?.hostAddress)
                    val match = addrs.firstOrNull { it in mine }
                    if (match != null && si.port > 0) {
                        if (si.port != port || match != ip) Log.d(TAG, "무선 디버깅 포트: $match:${si.port}")
                        ip = match
                        port = si.port
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "주소 확인 처리 오류: $e")
                }
                done.countDown()
            }
        }
        try {
            nsd.resolveService(info, listener)
            done.await(10, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "주소 확인 오류: $e")
        }
    }
}
