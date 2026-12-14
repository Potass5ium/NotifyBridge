package com.example.kakaodiscordbridge

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import android.app.Activity

class MainActivity : Activity() {

    private lateinit var config: BridgeConfig
    private var adbStatus: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 귀가/외출 알림("[ST] 귀가")을 띄우려면 안드로이드 13부터 알림 권한이 필요
        // 무선 디버깅 포트를 찾으려면(mDNS) 안드로이드 17부터 근처 기기(로컬 네트워크) 권한이 필요
        val ask = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ask.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (!AdbWifiKeeper.hasLocalNetworkPermission(this)) ask.add(AdbWifiKeeper.PERM_LOCAL_NETWORK)
        if (ask.isNotEmpty()) requestPermissions(ask.toTypedArray(), 1)

        config = BridgeConfig(this)

        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }

        val titleText = TextView(this).apply {
            text = "NotifyBridge 설정"
            textSize = 22f
            setPadding(0, 0, 0, 32)
        }
        layout.addView(titleText)

        // ── 홈서버 알림 전송 ──
        val etHomeUrl = addField(layout, "홈서버 주소 (Tailscale)", config.homeServerUrl)

        val homeStatus = TextView(this).apply {
            text = NotificationListener.instance?.homeStatus() ?: "홈서버: 알림 접근 권한이 켜지면 시작됩니다"
            textSize = 14f
            setPadding(0, 8, 0, 8)
        }

        val btnHomeToggle = Button(this)
        fun refreshHomeToggle() {
            btnHomeToggle.text = if (config.homeEnabled) "홈서버 전송: 켜짐 (누르면 끄기)" else "홈서버 전송: 꺼짐 (누르면 켜기)"
        }
        refreshHomeToggle()
        btnHomeToggle.setOnClickListener {
            config.homeEnabled = !config.homeEnabled
            refreshHomeToggle()
            if (config.homeEnabled) NotificationListener.instance?.resyncHome()
        }
        layout.addView(btnHomeToggle)

        val btnHomeTest = Button(this).apply {
            text = "홈서버 연결 시험"
            setOnClickListener {
                config.homeServerUrl = etHomeUrl.text.toString().trim()
                val listener = NotificationListener.instance
                if (listener == null) {
                    homeStatus.text = "실패: 알림 접근 권한을 먼저 켜주세요"
                    return@setOnClickListener
                }
                homeStatus.text = "시험 중..."
                listener.testHome { result ->
                    runOnUiThread { homeStatus.text = result }
                }
            }
        }
        layout.addView(btnHomeTest)
        layout.addView(homeStatus)

        // ── 홈서버에서 무선 디버깅 켜기 허용 (서버 PC 화면 연결용) ──
        val btnAdbToggle = Button(this)
        fun refreshAdbToggle() {
            btnAdbToggle.text = if (config.adbWifiKeep) "홈서버에서 무선 디버깅 켜기: 허용 (누르면 막기)" else "홈서버에서 무선 디버깅 켜기: 막음 (누르면 허용)"
        }
        refreshAdbToggle()
        btnAdbToggle.setOnClickListener {
            config.adbWifiKeep = !config.adbWifiKeep
            refreshAdbToggle()
            adbStatus?.text = AdbWifiKeeper.statusText(this)
        }
        layout.addView(btnAdbToggle)
        adbStatus = TextView(this).apply {
            text = AdbWifiKeeper.statusText(this@MainActivity)
            textSize = 14f
            setPadding(0, 8, 0, 8)
        }
        layout.addView(adbStatus)

        val btnSave = Button(this).apply {
            text = "저장"
            setOnClickListener {
                config.homeServerUrl = etHomeUrl.text.toString().trim()
                NotificationListener.instance?.resyncHome()
                Toast.makeText(this@MainActivity, "저장 완료", Toast.LENGTH_SHORT).show()
            }
        }
        layout.addView(btnSave)

        val btnPermission = Button(this).apply {
            text = "알림 접근 권한 설정"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        }
        layout.addView(btnPermission)
        val btnOverlay = Button(this).apply {
            text = "다른 앱 위에 표시 권한"
            setOnClickListener {
                val intent = Intent(
                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
        }
        layout.addView(btnOverlay)

        val btnNotification = Button(this).apply {
            text = "알림 권한 설정"
            setOnClickListener {
                val intent = Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                intent.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)
                startActivity(intent)
            }
        }
        layout.addView(btnNotification)
        val statusText = TextView(this).apply {
            text = "알림 전송 (일시 중지 / 다시 시작)"
            textSize = 16f
            setPadding(0, 32, 0, 0)
        }
        layout.addView(statusText)

        val btnStart = Button(this).apply {
            text = "사용 시작"
            setOnClickListener {
                NotificationListener.instance?.startService()
                Toast.makeText(this@MainActivity, "서비스 시작됨", Toast.LENGTH_SHORT).show()
            }
        }
        layout.addView(btnStart)

        val btnStop = Button(this).apply {
            text = "사용 종료"
            setOnClickListener {
                NotificationListener.instance?.stopService()
                Toast.makeText(this@MainActivity, "서비스 종료됨", Toast.LENGTH_SHORT).show()
            }
        }
        layout.addView(btnStop)

        val scrollView = android.widget.ScrollView(this)
        scrollView.addView(layout)
        setContentView(scrollView)
    }

    override fun onResume() {
        super.onResume()
        // 재부팅 뒤 알림 읽기가 안 붙어 있으면(홈서버 연결도 멈춤) 앱을 연 김에 다시 붙이기 요청
        if (NotificationListener.instance == null) BootReceiver.rebind(this)
        adbStatus?.text = AdbWifiKeeper.statusText(this)
    }

    private fun addField(layout: android.widget.LinearLayout, label: String, value: String): EditText {
        val tv = TextView(this).apply {
            text = label
            textSize = 14f
            setPadding(0, 16, 0, 4)
        }
        layout.addView(tv)

        val et = EditText(this).apply {
            setText(value)
            isSingleLine = true
        }
        layout.addView(et)

        return et
    }
}