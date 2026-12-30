package com.voicebox.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Keeps the VoiceBox HTTP server alive in the background.
 * HyperOS kills background apps aggressively: keep this app's autostart
 * enabled, battery saver "no restrictions", and locked in recent tasks.
 */
class VoiceBoxService : Service() {

    override fun onCreate() {
        super.onCreate()
        VoiceBox.attach(this)

        // Phase-0 Vulkan probe (runs each service start, result -> files/vkprobe.txt)
        Thread {
            try {
                val r = VkProbe.run()
                android.util.Log.i("VkProbe", r)
                try { java.io.File(filesDir, "vkprobe.txt").writeText(r) } catch (_: Throwable) {}
            } catch (t: Throwable) {
                android.util.Log.e("VkProbe", "probe error: $t")
            }
        }.start()

        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "VoiceBox 语音服务",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("VoiceBox 正在运行")
            .setContentText("HTTP :${VoiceBox.PORT} — 本机 TTS/ASR 局域网桥接")
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }

    }

    /** token comes from files/voicebox.conf (TOKEN=...); intent extra is a fallback. */
    private fun readTokenFromConfig(): String {
        return try {
            val f = java.io.File(filesDir, "voicebox.conf")
            if (!f.isFile) return ""
            var t = ""
            f.forEachLine { raw ->
                val l = raw.trim()
                if (l.isNotEmpty() && !l.startsWith("#")) {
                    val i = l.indexOf('=')
                    if (i > 0) {
                        val k = l.substring(0, i).trim().uppercase()
                        if (k == "TOKEN" || k == "VOICEBOX_TOKEN") t = l.substring(i + 1).trim()
                    }
                }
            }
            t
        } catch (e: Exception) { "" }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        var token = readTokenFromConfig()
        if (token.isEmpty()) token = intent?.getStringExtra(EXTRA_TOKEN) ?: ""
        try {
            val url = VoiceBox.start(this, token)
            VoiceBox.log("service started: $url")
        } catch (e: Exception) {
            VoiceBox.log("service start FAILED: $e")
        }
        return START_STICKY
    }

    override fun onDestroy() {
        VoiceBox.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "voicebox"
        const val NOTIF_ID = 1
        const val EXTRA_TOKEN = "token"
    }
}
