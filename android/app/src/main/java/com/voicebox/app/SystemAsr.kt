package com.voicebox.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import com.huawei.hiai.asr.IAsrListener
import com.huawei.hiai.asr.IAsrService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Client for Huawei's built-in HiAI ASR service (com.huawei.hiai.asr.AsrService,
 * AIDL com.huawei.hiai.asr.IAsrService), reconstructed from the device's dex.
 * File input: init with audio_src_type=2 (file), startListening with extra "file"=<pcm path>.
 * PCM must be 16 kHz mono s16le.
 */
object SystemAsr {
    private const val ACTION = "com.huawei.hiai.asr.service.IAsrService"
    private const val PKG = "com.huawei.hiai"

    /** feed PCM directly through IAsrService.writePcm (audio_src_type=0 "user"). */
    fun recognizeUser(ctx: Context, pcmPath: String, timeoutMs: Long = 30000): String {
        val connLatch = CountDownLatch(1)
        val svc = AtomicReference<IAsrService?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                svc.set(IAsrService.Stub.asInterface(service)); connLatch.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        if (!ctx.bindService(Intent(ACTION).setPackage(PKG), conn, Context.BIND_AUTO_CREATE)) return "ERR: bindService returned false"
        if (!connLatch.await(15, TimeUnit.SECONDS)) return "ERR: service connect timeout"
        val service = svc.get() ?: return "ERR: null service"
        val initLatch = CountDownLatch(1); val resLatch = CountDownLatch(1)
        val text = AtomicReference(""); val error = AtomicReference(Int.MIN_VALUE)
        val listener = object : IAsrListener.Stub() {
            override fun onInit(params: Bundle?) { VoiceBox.log("sysasr-user onInit"); initLatch.countDown() }
            override fun onRecordStart() {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onRecordEnd() {}
            override fun onError(code: Int) { error.set(code); VoiceBox.log("sysasr-user onError $code"); resLatch.countDown() }
            override fun onResults(results: Bundle?) { text.set(results?.getString("results_recognition") ?: ""); VoiceBox.log("sysasr-user results: ${text.get()}"); resLatch.countDown() }
            override fun onPartialResults(results: Bundle?) { VoiceBox.log("sysasr-user partial: ${results?.getString("results_recognition")}") }
            override fun onEnd() { VoiceBox.log("sysasr-user onEnd"); resLatch.countDown() }
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onLexiconUpdated(key: String?, errorCode: Int) {}
            override fun onSubText(params: Bundle?) {}
            override fun onUpdateParams(params: Bundle?) {}
        }
        try {
            val initIntent = Intent().apply { putExtra("packageName", ctx.packageName); putExtra("audio_src_type", 0) }
            service.init(initIntent, listener)
            initLatch.await(8, TimeUnit.SECONDS)
            service.startListening(Intent(), listener)
            val data = java.io.File(pcmPath).readBytes()
            var off = 0
            while (off < data.size) {
                val n = minOf(3200, data.size - off)
                val chunk = data.copyOfRange(off, off + n)
                service.writePcm(chunk, n, listener)
                off += n
                Thread.sleep(3)
            }
            VoiceBox.log("sysasr-user writePcm done, ${data.size} bytes")
            try { service.stopListening(listener) } catch (_: Exception) {}
            val done = resLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
            val out = if (text.get().isNotEmpty()) text.get() else "ERR: no result (err=${error.get()} done=$done)"
            try { service.destroy(listener) } catch (_: Exception) {}
            return out
        } finally {
            try { ctx.unbindService(conn) } catch (_: Exception) {}
        }
    }

    fun recognize(ctx: Context, pcmPath: String, timeoutMs: Long = 30000): String {
        val connLatch = CountDownLatch(1)
        val svc = AtomicReference<IAsrService?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                svc.set(IAsrService.Stub.asInterface(service))
                connLatch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        val bound = try {
            ctx.bindService(Intent(ACTION).setPackage(PKG), conn, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) {
            return "ERR: bindService threw: $e"
        }
        if (!bound) return "ERR: bindService returned false"
        if (!connLatch.await(15, TimeUnit.SECONDS)) return "ERR: service connect timeout"
        val service = svc.get() ?: return "ERR: null service"

        val initLatch = CountDownLatch(1)
        val resLatch = CountDownLatch(1)
        val text = AtomicReference("")
        val error = AtomicReference(Int.MIN_VALUE)
        val listener = object : IAsrListener.Stub() {
            override fun onInit(params: Bundle?) {
                VoiceBox.log("sysasr onInit: $params")
                initLatch.countDown()
            }

            override fun onRecordStart() {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onRecordEnd() {}

            override fun onError(code: Int) {
                error.set(code)
                VoiceBox.log("sysasr onError $code")
                initLatch.countDown()
                resLatch.countDown()
            }

            override fun onResults(results: Bundle?) {
                val t = results?.getString("results_recognition") ?: ""
                text.set(t)
                VoiceBox.log("sysasr results: $t")
                resLatch.countDown()
            }

            override fun onPartialResults(results: Bundle?) {
                VoiceBox.log("sysasr partial: ${results?.getString("results_recognition")}")
            }

            override fun onEnd() {
                VoiceBox.log("sysasr onEnd")
                resLatch.countDown()
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onLexiconUpdated(key: String?, errorCode: Int) {}
            override fun onSubText(params: Bundle?) {}
            override fun onUpdateParams(params: Bundle?) {}
        }

        try {
            val initIntent = Intent().apply {
                putExtra("packageName", ctx.packageName)
                putExtra("audio_src_type", 2) // 2 = file
            }
            service.init(initIntent, listener)
            initLatch.await(8, TimeUnit.SECONDS)

            val startIntent = Intent().apply { putExtra("file", pcmPath) }
            service.startListening(startIntent, listener)
            val done = resLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
            val out = if (text.get().isNotEmpty()) text.get() else "ERR: no result (err=${error.get()} done=$done)"
            try { service.destroy(listener) } catch (_: Exception) {}
            return out
        } finally {
            try { ctx.unbindService(conn) } catch (_: Exception) {}
        }
    }
}
