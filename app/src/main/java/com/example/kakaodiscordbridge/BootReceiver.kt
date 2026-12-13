package com.example.kakaodiscordbridge

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.util.Log

/**
 * 갤럭시 재부팅 뒤 자가 점검.
 * - 바로, 그리고 30초 뒤: 와이파이에 연결되어 있으면 무선 디버깅 켜기 (AdbWifiKeeper, 권한이 있을 때만)
 * - 30초 뒤: 알림 읽기(NotificationListener)가 아직 안 붙었으면 다시 붙여 달라고 요청 (삼성은 재부팅 뒤 안 붙는 경우가 있음.
 *   붙지 않으면 홈서버 연결도 시작되지 않음). 이미 붙어 있으면 요청하지 않음 (요청하면 연결이 한 번 더 새로 시작됨)
 * - 90초 뒤: 아직 안 붙었으면 한 번 더 요청하고 "NotifyBridge를 열어 주세요" 알림,
 *   VPN(Tailscale)이 꺼져 있으면 "Tailscale을 켜 주세요" 알림. 둘 다 정상이면 아무것도 띄우지 않음
 */
class BootReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "KDBridge"
        private const val ACTION_CHECK = "com.example.kakaodiscordbridge.BOOT_CHECK"
        private const val ACTION_REBIND = "com.example.kakaodiscordbridge.BOOT_REBIND"
        private const val REBIND_DELAY_MS = 30_000L
        private const val CHECK_DELAY_MS = 90_000L
        private const val CHANNEL = "status_check"
        private const val NOTIF_ID = 7002
        private const val TAILSCALE_PACKAGE = "com.tailscale.ipn"

        /** 알림 읽기 다시 붙이기 요청 (이미 붙어 있으면 하지 않음. 권한이 꺼져 있으면 안드로이드가 무시함) */
        fun rebind(context: Context) {
            if (NotificationListener.instance != null) return
            try {
                NotificationListenerService.requestRebind(ComponentName(context, NotificationListener::class.java))
                Log.d(TAG, "알림 읽기 다시 붙이기 요청")
            } catch (e: Exception) {
                Log.w(TAG, "알림 읽기 다시 붙이기 요청 실패: ${e.message}")
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                Log.d(TAG, "부팅 완료 - 30초 뒤 알림 읽기 확인, 90초 뒤 점검 예약")
                AdbWifiKeeper.enableOnce(context)
                schedule(context, ACTION_REBIND, 1, REBIND_DELAY_MS)
                schedule(context, ACTION_CHECK, 0, CHECK_DELAY_MS)
            }
            ACTION_REBIND -> {
                rebind(context)
                AdbWifiKeeper.enableOnce(context)   // 부팅 직후에는 와이파이가 아직 안 붙어 있을 수 있어서 한 번 더
            }
            ACTION_CHECK -> check(context)
        }
    }

    private fun schedule(context: Context, action: String, code: Int, delayMs: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getBroadcast(
            context, code, Intent(context, BootReceiver::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delayMs, pi)
    }

    private fun check(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        when {
            NotificationListener.instance == null -> {
                rebind(context)
                notify(context, nm, "NotifyBridge가 연결되지 않았습니다",
                    "눌러서 앱을 여세요. 홈서버 알림과 귀가/외출 전달이 멈춰 있습니다",
                    Intent(context, MainActivity::class.java))
            }
            !vpnOn(context) -> {
                val open = context.packageManager.getLaunchIntentForPackage(TAILSCALE_PACKAGE)
                notify(context, nm, "Tailscale이 꺼져 있습니다",
                    "눌러서 Tailscale을 켜세요. 홈서버와 연결되지 않습니다", open)
            }
            else -> {
                nm.cancel(NOTIF_ID)
                Log.d(TAG, "부팅 뒤 점검: 정상")
            }
        }
    }

    private fun vpnOn(context: Context): Boolean = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    } catch (e: Exception) {
        true   // 확인 못 하면 알리지 않음
    }

    private fun notify(context: Context, nm: NotificationManager, title: String, text: String, open: Intent?) {
        if (!nm.areNotificationsEnabled()) {
            Log.w(TAG, "알림 권한이 꺼져 있어 점검 알림을 띄우지 못함: $title")
            return
        }
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "상태 점검", NotificationManager.IMPORTANCE_HIGH)
                .apply { description = "재부팅 뒤 NotifyBridge나 Tailscale이 연결되지 않았을 때" }
        )
        val b = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
        if (open != null) {
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            b.setContentIntent(PendingIntent.getActivity(context, NOTIF_ID, open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        }
        nm.notify(NOTIF_ID, b.build())
        Log.w(TAG, "부팅 뒤 점검: $title")
    }
}
