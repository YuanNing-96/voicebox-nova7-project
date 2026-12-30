package com.voicebox.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var tokenEdit: EditText
    private lateinit var toggleBtn: Button
    private var running = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusView = findViewById(R.id.statusView)
        logView = findViewById(R.id.logView)
        logScroll = findViewById(R.id.logScroll)
        tokenEdit = findViewById(R.id.tokenEdit)
        toggleBtn = findViewById(R.id.toggleBtn)

        VoiceBox.onLog = { line ->
            runOnUiThread {
                logView.append(line + "\n")
                logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }

        toggleBtn.setOnClickListener { toggleServer() }
        findViewById<Button>(R.id.refreshBtn).setOnClickListener { refreshStatus() }

        requestRuntimePermissions()
        refreshStatus()

        // Phase-0 Vulkan probe: verify the Mali GPU is usable from this app.
        Thread {
            try {
                val r = VkProbe.run()
                android.util.Log.i("VkProbe", r)
                try { java.io.File(filesDir, "vkprobe.txt").writeText(r) } catch (_: Throwable) {}
            } catch (t: Throwable) {
                android.util.Log.e("VkProbe", "probe error: $t")
            }
        }.start()
    }

    private fun toggleServer() {
        if (!running) {
            val i = Intent(this, VoiceBoxService::class.java)
            i.putExtra(VoiceBoxService.EXTRA_TOKEN, tokenEdit.text.toString().trim())
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
            running = true
            toggleBtn.text = "停止服务"
            Toast.makeText(this, "服务启动中… 查看日志确认端口", Toast.LENGTH_SHORT).show()
        } else {
            stopService(Intent(this, VoiceBoxService::class.java))
            running = false
            toggleBtn.text = "启动服务"
        }
    }

    private fun refreshStatus() {
        val cr = contentResolver
        val tts = Settings.Secure.getString(cr, Settings.Secure.TTS_DEFAULT_SYNTH)
        val vrs = Settings.Secure.getString(cr, "voice_recognition_service")
        statusView.text = buildString {
            appendLine("设备: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("默认 TTS 引擎: ${tts ?: "<未配置>"}")
            appendLine("语音识别服务: ${vrs ?: "<未配置>"}")
            appendLine("系统识别可用性: ${android.speech.SpeechRecognizer.isRecognitionAvailable(this@MainActivity)}")
        }
    }

    private fun requestRuntimePermissions() {
        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) requestPermissions(needed.toTypedArray(), 1)
    }
}
