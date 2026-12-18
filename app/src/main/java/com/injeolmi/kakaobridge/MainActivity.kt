package com.injeolmi.kakaobridge
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.security.SecureRandom
import android.text.InputType
import android.util.Base64

class MainActivity : AppCompatActivity() {
    private lateinit var certView: TextView
    // PKCS#12 cert import for the HTTPS listener (see CertStore / README).
    private val pickCert = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        val bytes = try { contentResolver.openInputStream(uri)?.readBytes() } catch (e: Exception) { null }
        if (bytes == null) { Toast.makeText(this, "파일을 읽지 못했어요", Toast.LENGTH_LONG).show(); return@registerForActivityResult }
        val input = EditText(this).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; hint = "PKCS#12 비밀번호" }
        AlertDialog.Builder(this).setTitle("인증서 비밀번호").setView(input)
            .setPositiveButton("가져오기") { _, _ ->
                try {
                    val summary = CertStore.save(this, bytes, input.text.toString())
                    certView.text = "HTTPS 인증서 등록됨 (서버 재시작 시 8443 적용)\n$summary"
                } catch (e: Exception) {
                    Toast.makeText(this, "인증서 가져오기 실패: 비밀번호/형식 확인", Toast.LENGTH_LONG).show()
                }
            }.setNegativeButton("취소", null).show()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 48, 48, 48) }
        val modeLabel = if (BuildConfig.ENABLE_ACCESSIBILITY) "직접 제어 버전" else "알림 전용 버전 (접근성 없음)"
        layout.addView(TextView(this).apply { text = "Kakao Bridge $modeLabel (공기계 전용)\n1) 알림 접근 권한 허용\n2) 토큰 생성/저장\n3) Tailscale 연결 후 서버 시작\n메인 폰 설치 금지"; textSize = 16f })
        layout.addView(Button(this).apply { text = "알림 접근 권한 열기"; setOnClickListener { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } })
        if (BuildConfig.ENABLE_ACCESSIBILITY) {
            layout.addView(TextView(this).apply { text = "직접 제어: 접근성을 켜면 카톡 방 열기/전송, 당근·볼보·JaDE HR 화면 읽기/클릭/스크롤/텍스트 입력이 가능해요. 화이트리스트 앱만, 화면 내용은 요청 시에만 반환돼요. 사이드로드 앱은 설정 > 앱 > Kakao Bridge 직접제어 > 제한된 설정 허용이 먼저 필요할 수 있어요." })
            layout.addView(Button(this).apply { text = "접근성 설정 열기 (직접 제어)"; setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } })
        }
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
        val prefs = getSharedPreferences("bridge", MODE_PRIVATE)
        val replyableOnly = Switch(this).apply {
            text = "답장 가능한 개인·그룹만 받기 (채널 광고 제외)"
            isChecked = prefs.getBoolean("replyableOnly", true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("replyableOnly", checked).apply()
            }
        }
        layout.addView(replyableOnly)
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
        certView = TextView(this).apply {
            text = CertStore.summary(this@MainActivity)?.let { "HTTPS 인증서 등록됨\n$it" }
                ?: "HTTPS 인증서 없음 (HTTP 8765만 동작)"
        }
        layout.addView(Button(this).apply { text = "HTTPS 인증서 가져오기 (.p12)"; setOnClickListener { pickCert.launch("*/*") } })
        layout.addView(Button(this).apply { text = "HTTPS 인증서 삭제"; setOnClickListener {
            CertStore.clear(this@MainActivity); certView.text = "HTTPS 인증서 없음 (HTTP 8765만 동작)"
        } })
        layout.addView(certView)
        setContentView(ScrollView(this).apply { addView(layout) })
    }
}
