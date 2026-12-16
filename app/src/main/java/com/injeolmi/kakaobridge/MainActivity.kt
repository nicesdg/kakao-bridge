package com.injeolmi.kakaobridge
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import java.security.SecureRandom
import android.util.Base64

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 48, 48, 48) }
        layout.addView(TextView(this).apply { text = "Kakao Bridge (공기계 전용)\n1) 알림 접근 권한 허용\n2) 토큰 생성/저장\n3) Tailscale 연결 후 서버 시작\n메인 폰 설치 금지"; textSize = 16f })
        layout.addView(Button(this).apply { text = "알림 접근 권한 열기"; setOnClickListener { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } })
        val tokenView = TextView(this)
        layout.addView(Button(this).apply { text = "토큰 새로 생성·저장"; setOnClickListener {
            val bytes = ByteArray(32); SecureRandom().nextBytes(bytes)
            val token = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP)
            TokenStore.save(this@MainActivity, token)
            tokenView.text = "토큰(한 번만 표시): $token"
        } })
        layout.addView(tokenView)
        val requireTailnet = Switch(this).apply { text = "Tailscale IP 없으면 시작 거부 (권장)"; isChecked = true }
        layout.addView(requireTailnet)
        layout.addView(Button(this).apply { text = "서버 시작"; setOnClickListener {
            if (requireTailnet.isChecked && Tailnet.findTailscaleIp() == null) {
                Toast.makeText(this@MainActivity, "Tailscale IP(100.x)가 없어 시작을 거부했어요. Tailscale 연결을 확인하세요.", Toast.LENGTH_LONG).show()
            } else {
                startForegroundService(Intent(this@MainActivity, BridgeService::class.java)
                    .putExtra(BridgeService.EXTRA_REQUIRE_TAILNET, requireTailnet.isChecked))
            }
        } })
        layout.addView(Button(this).apply { text = "서버 중지"; setOnClickListener { stopService(Intent(this@MainActivity, BridgeService::class.java)) } })
        val kill = Switch(this).apply { text = "Kill Switch (즉시 중단)"; isChecked = BridgeState.killSwitch.get()
            setOnCheckedChangeListener { _, checked ->
                BridgeState.killSwitch.set(checked)
                if (checked) { BridgeState.clearAll(); stopService(Intent(this@MainActivity, BridgeService::class.java)) }
                else { AuthGuard.reset() } // manual recovery from auth lock
            } }
        layout.addView(kill)
        setContentView(ScrollView(this).apply { addView(layout) })
    }
}
