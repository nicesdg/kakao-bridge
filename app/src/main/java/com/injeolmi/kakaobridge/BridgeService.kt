package com.injeolmi.kakaobridge
import android.app.*
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat

class BridgeService : Service() {
    companion object { const val EXTRA_REQUIRE_TAILNET = "requireTailnet" }
    private var server: BridgeServer? = null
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
            notify("Kakao Bridge running on ${tailnetIp ?: "all interfaces (override)"}:8765")
            server = BridgeServer(this, tailnetIp).apply { start() }
        }
        return START_STICKY
    }
    private fun notify(text: String) {
        val channel = NotificationChannel("bridge", "Kakao Bridge", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val notif = NotificationCompat.Builder(this, "bridge").setContentTitle(text).setSmallIcon(android.R.drawable.ic_dialog_info).build()
        startForeground(1, notif)
    }
    override fun onDestroy() { server?.stop(); server = null; super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
}
