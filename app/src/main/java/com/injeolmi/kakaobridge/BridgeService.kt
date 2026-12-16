package com.injeolmi.kakaobridge
import android.app.*
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat

class BridgeService : Service() {
    companion object {
        const val EXTRA_REQUIRE_TAILNET = "requireTailnet"
        const val HTTP_PORT = 8765
        const val HTTPS_PORT = 8443
    }
    private var server: BridgeServer? = null
    private var httpsServer: BridgeServer? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requireTailnet = intent?.getBooleanExtra(EXTRA_REQUIRE_TAILNET, true) ?: true
        val tailnetIp = Tailnet.findTailscaleIp()
        if (requireTailnet && tailnetIp == null) {
            // Refuse to start: never expose the bridge on Wi-Fi/LTE interfaces by default.
            notify("Kakao Bridge 시작 거부: Tailscale IP(100.x) 없음")
            stopSelf()
            return START_NOT_STICKY
        }
        if (server == null) {
            // A previous process may still hold the port after a reinstall.
            // Report that instead of crashing the whole app on start.
            try {
                server = BridgeServer(this, tailnetIp, HTTP_PORT).apply { start() }
            } catch (e: Exception) {
                server = null
                notify("Kakao Bridge 시작 실패: 포트 $HTTP_PORT 사용 중일 수 있어요. 앱을 완전히 종료한 뒤 다시 시작해 주세요.")
                stopSelf()
                return START_NOT_STICKY
            }
            // HTTPS only when a publicly-trusted cert was imported (see CertStore).
            // An HTTPS failure must not take the working HTTP listener down.
            try {
                val ssl = CertStore.sslServerSocketFactory(this)
                if (ssl != null) {
                    httpsServer = BridgeServer(this, tailnetIp, HTTPS_PORT, ssl).apply { start() }
                }
            } catch (e: Exception) {
                httpsServer = null
            }
            val where = tailnetIp ?: "all interfaces (override)"
            notify("Kakao Bridge running on $where:$HTTP_PORT" + if (httpsServer != null) " + https:$HTTPS_PORT" else "")
        }
        return START_STICKY
    }
    private fun notify(text: String) {
        val channel = NotificationChannel("bridge", "Kakao Bridge", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val notif = NotificationCompat.Builder(this, "bridge").setContentTitle(text).setSmallIcon(android.R.drawable.ic_dialog_info).build()
        startForeground(1, notif)
    }
    override fun onDestroy() { server?.stop(); server = null; httpsServer?.stop(); httpsServer = null; super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
}
