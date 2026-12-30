package com.voicebox.app

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * VoiceBox core: an embedded HTTP server bridging the phone's native
 * system TTS and on-device sherpa-onnx ASR (SenseVoice / Qwen3) to LAN clients.
 *
 * Endpoints:
 *   GET  /status              engine / service diagnostics (JSON)
 *   POST /tts                 {"text":"...","lang":"zh-CN"} -> audio bytes
 *   POST /asr?model=sensevoice|qwen3&format=auto|wav|pcm   raw audio -> JSON result
 *   GET  /v1/models           OpenAI-style model list
 *   POST /v1/audio/transcriptions  OpenAI-compatible multipart transcription
 *
 * /asr runs fully offline through AsrEngine. The OEM system recognizer is no
 * longer routed because this phone ignores EXTRA_AUDIO_SOURCE (it opens the
 * microphone) and its service is cloud-only. The old probe code is kept below
 * for reference until the on-device path has been validated.
 */
object VoiceBox {
    private const val TAG = "VoiceBox"
    const val PORT = 8686
    private const val ASR_TIMEOUT_SEC = 30L
    private const val ASR_MAX_TIMEOUT_SEC = 120L
    private const val TTS_WAIT_SEC = 20L

    @Volatile
    var appContext: Context? = null
        private set

    @Volatile
    var token: String = ""
        private set

    @Volatile
    var server: NanoHTTPD? = null
        private set

    /** UI log callback, set by the activity. */
    @Volatile
    var onLog: ((String) -> Unit)? = null

    private val asrLock = Any()
    private val ttsLock = Any()
    private val deviceLock = Any() // serializes phone TTS and on-device ASR
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile
    private var tts: TextToSpeech? = null
    private val ttsWaiters = ConcurrentHashMap<String, CompletableFuture<Boolean>>()

    @Volatile
    private var ttsInitStatus = -1

    @Volatile
    private var ttsInitError: String? = null

    fun attach(ctx: Context) {
        appContext = ctx.applicationContext
    }

    fun log(msg: String) {
        val line = "[${timeFmt.format(Date())}] $msg"
        Log.i(TAG, msg)
        onLog?.invoke(line)
    }

    // ------------------------------------------------------------------
    // server lifecycle
    // ------------------------------------------------------------------

    fun start(ctx: Context, authToken: String): String {
        stop()
        token = authToken
        attach(ctx)
        val srv = object : NanoHTTPD("127.0.0.1", PORT) {  // loopback only: single LAN entry is the C++ server on 8687
            override fun serve(session: IHTTPSession): Response {
                return try {
                    route(session)
                } catch (t: Throwable) {
                    Log.e(TAG, "route error", t)
                    log("route error: $t")
                    jsonText("""{"error":"${t.toString().replace("\"", "'")}"}""", Response.Status.INTERNAL_ERROR)
                }
            }
        }
        try {
            srv.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        } catch (e: Exception) {
            log("server start failed: $e")
            throw e
        }
        server = srv
        log("HTTP server listening on 0.0.0.0:$PORT")
        // Warm up TTS and the default ASR model in the background so the first
        // request is fast. Both take deviceLock, so TTS and ASR never overlap.
        Thread {
            val err = synchronized(deviceLock) { ensureTts() }
            if (err.isEmpty()) log("TTS engine ready") else log("TTS warmup: $err")
        }.start()
        Thread {
            val copyErr = ensureModelsFromAssets(ctx)
            if (copyErr != null) log("models: asset copy failed: $copyErr")
            val err = synchronized(deviceLock) { AsrEngine.warmUp(ctx) }
            if (err == null) log("ASR SenseVoice ready") else log("ASR warmup: $err")
        }.start()
        return "http://0.0.0.0:$PORT/"
    }

    fun stop() {
        server?.stop()
        server = null
        log("HTTP server stopped")
    }

    fun updateToken(t: String) {
        token = t
    }

    // ------------------------------------------------------------------
    // bundled models: assets/models/** -> <filesDir>/models/** on first start
    // ------------------------------------------------------------------

    private val ASSET_MODEL_FILES = mapOf(
        AsrEngine.SENSEVOICE to listOf("model.int8.onnx", "tokens.txt"),
        AsrEngine.QWEN3 to listOf(
            "conv_frontend.onnx", "encoder.int8.onnx", "decoder.int8.onnx",
            "tokenizer/vocab.json", "tokenizer/merges.txt", "tokenizer/tokenizer_config.json",
        ),
    )

    /**
     * Copies bundled assets/models/... into <filesDir>/models/ when a file is
     * missing or truncated (size mismatch vs the asset). Existing complete
     * files are kept, so adb install -r reinstalls don't re-copy 1.2GB.
     * Returns null on success or an error message.
     */
    private fun ensureModelsFromAssets(ctx: Context): String? {
        return try {
            val am = ctx.assets
            val root = File(ctx.filesDir, "models")
            for ((model, files) in ASSET_MODEL_FILES) {
                for (rel in files) {
                    val assetPath = "models/$model/$rel"
                    val dest = File(root, "$model/$rel")
                    val probe = am.open(assetPath)
                    val assetLen = probe.available().toLong()
                    probe.close()
                    if (assetLen <= 0) return "empty asset $assetPath"
                    if (dest.isFile && dest.length() == assetLen) continue
                    dest.parentFile?.mkdirs()
                    val tmp = File(dest.parentFile, "${dest.name}.copying")
                    log("models: copying $assetPath (${assetLen / (1024 * 1024)}MB)")
                    am.open(assetPath).use { ins ->
                        tmp.outputStream().use { out ->
                            val buf = ByteArray(1024 * 1024)
                            while (true) {
                                val r = ins.read(buf)
                                if (r < 0) break
                                out.write(buf, 0, r)
                            }
                        }
                    }
                    if (tmp.length() != assetLen) {
                        val got = tmp.length()
                        tmp.delete()
                        return "asset copy truncated: $assetPath got $got of $assetLen"
                    }
                    if (!tmp.renameTo(dest)) {
                        tmp.delete()
                        return "rename failed for $assetPath"
                    }
                }
            }
            null
        } catch (t: Throwable) {
            t.message ?: t.toString()
        }
    }

    // ------------------------------------------------------------------
    // routing
    // ------------------------------------------------------------------

    private fun route(session: IHTTPSession): Response {
        val uri = session.uri
        val method = session.method
        val isOpenAi = uri.startsWith("/v1")

        // unauthenticated health probe (for supervisors / uptime monitors)
        if (method == NanoHTTPD.Method.GET && uri == "/health") {
            return jsonText("""{"status":"ok"}""", Response.Status.OK)
        }

        if (token.isNotEmpty()) {
            // OpenAI clients send the key as "Authorization: Bearer <key>";
            // the original X-Token header and ?token= keep working.
            val bearer = session.headers["authorization"]?.let { h ->
                if (h.length >= 7 && h.substring(0, 7).equals("Bearer ", ignoreCase = true)) h.substring(7).trim() else null
            }
            val t = bearer ?: session.headers["x-token"] ?: session.parameters["token"]?.firstOrNull()
            if (t != token) {
                return if (isOpenAi) {
                    openAiError(Response.Status.UNAUTHORIZED, "invalid token", "authentication_error", "invalid_api_key")
                } else {
                    jsonText("""{"error":"unauthorized"}""", Response.Status.UNAUTHORIZED)
                }
            }
        }

        return when {
            method == NanoHTTPD.Method.GET && uri == "/" -> helpHtml()
            method == NanoHTTPD.Method.GET && uri == "/status" -> statusJson()
            method == NanoHTTPD.Method.GET && uri == "/v1/models" -> modelsList()
            method == NanoHTTPD.Method.POST && uri == "/tts" -> handleTts(session)
            method == NanoHTTPD.Method.POST && uri == "/v1/audio/speech" -> handleSpeech(session)
            method == NanoHTTPD.Method.POST && uri == "/asr" -> handleAsr(session)
            method == NanoHTTPD.Method.POST && uri == "/asr_sys" -> handleSysAsr(session)
            method == NanoHTTPD.Method.POST && uri == "/asr_sys_user" -> handleSysAsrUser(session)
            method == NanoHTTPD.Method.POST && uri == "/asr_ggml" -> handleAsrGgml(session)
            method == NanoHTTPD.Method.POST && uri == "/asr_ggml_devices" -> handleAsrGgml(session, devicesOnly = true)
            method == NanoHTTPD.Method.POST && uri == "/v1/audio/transcriptions" -> handleTranscriptions(session)
            method == NanoHTTPD.Method.POST && uri.startsWith("/admin/models/") -> handleModelUpload(session)
            else -> if (isOpenAi) {
                openAiError(Response.Status.NOT_FOUND, "not found: $method $uri", "invalid_request_error")
            } else {
                jsonText("""{"error":"not found: $method $uri"}""", Response.Status.NOT_FOUND)
            }
        }
    }

    /**
     * Reads the request body. Honors Content-Length (the normal case) and
     * decodes Transfer-Encoding: chunked on the fly (curl piping ffmpeg output
     * uploads with unknown length). NanoHTTPD's inputStream must NOT be read
     * to EOF on keep-alive connections: that blocks until the client closes
     * and trips the 5s socket read timeout ("Read timed out").
     */
    private fun readBody(session: IHTTPSession, maxBytes: Int = 32 * 1024 * 1024): ByteArray {
        val ins = session.inputStream
        if (session.headers["transfer-encoding"]?.contains("chunked", true) == true) {
            return readChunkedBody(ins, maxBytes)
        }
        val len = session.headers["content-length"]?.toLongOrNull()
            ?: throw IllegalArgumentException("missing Content-Length header")
        if (len < 0 || len > maxBytes) throw IllegalArgumentException("bad or too large Content-Length: $len")
        val out = ByteArray(len.toInt())
        var off = 0
        while (off < out.size) {
            val r = ins.read(out, off, out.size - off)
            if (r < 0) break
            off += r
        }
        if (off != out.size) throw IllegalArgumentException("request body truncated: got $off of ${out.size} bytes")
        return out
    }

    /** Decodes a chunked transfer body: [size][CRLF][data][CRLF]... terminated by a 0-size chunk. */
    private fun readChunkedBody(ins: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val header = readLineCrlf(ins) ?: throw IllegalArgumentException("chunked body ended without final chunk")
            val size = header.substringBefore(';').trim().toIntOrNull(16)
                ?: throw IllegalArgumentException("bad chunk size line: '$header'")
            if (size == 0) {
                // consume trailer headers until the blank line
                while (true) {
                    val t = readLineCrlf(ins) ?: break
                    if (t.isEmpty()) break
                }
                return out.toByteArray()
            }
            if (out.size() + size > maxBytes) throw IllegalArgumentException("chunked body exceeds $maxBytes bytes")
            var remaining = size
            while (remaining > 0) {
                val r = ins.read(buf, 0, minOf(buf.size, remaining))
                if (r < 0) throw IllegalArgumentException("chunked body truncated in chunk of $size bytes")
                out.write(buf, 0, r)
                remaining -= r
            }
            readLineCrlf(ins) // trailing CRLF after chunk data
        }
    }

    /** Reads one CRLF-terminated line (LF-only also accepted). Null at EOF. */
    private fun readLineCrlf(ins: java.io.InputStream): String? {
        val sb = StringBuilder()
        var sawCr = false
        while (true) {
            val b = ins.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                return if (sawCr && sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.substring(0, sb.length - 1) else sb.toString()
            }
            if (b == '\r'.code) { sawCr = true; continue }
            sawCr = false
            sb.append(b.toChar())
        }
    }

    /**
     * OpenAI-compatible TTS: POST /v1/audio/speech
     * body JSON: {input, model, voice, response_format (wav|pcm, default wav), speed, lang}
     * returns raw audio bytes.
     */
    private fun handleSpeech(session: IHTTPSession): Response {
        val ctype = session.headers["content-type"] ?: ""
        var text = ""
        var lang = "zh-CN"
        var format = "wav"
        var speed = 1.0f
        if (ctype.contains("json", true)) {
            val body = readBody(session).toString(Charsets.UTF_8)
            val obj = try { JSONObject(body) } catch (e: Exception) {
                return jsonText("""{"error":{"message":"invalid JSON body","type":"invalid_request_error","param":null,"code":null}}""", Response.Status.BAD_REQUEST)
            }
            text = obj.optString("input")
            if (text.isEmpty()) text = obj.optString("text")
            if (obj.has("lang")) lang = obj.optString("lang")
            if (obj.has("language")) lang = obj.optString("language")
            format = obj.optString("response_format", "wav").lowercase()
            speed = obj.optDouble("speed", 1.0).toFloat()
        } else {
            text = session.parameters["input"]?.firstOrNull() ?: session.parameters["text"]?.firstOrNull() ?: ""
            session.parameters["lang"]?.firstOrNull()?.let { lang = it }
            session.parameters["response_format"]?.firstOrNull()?.let { format = it.lowercase() }
            session.parameters["speed"]?.firstOrNull()?.toFloatOrNull()?.let { speed = it }
        }
        if (text.isBlank()) {
            return jsonText("""{"error":{"message":"input is required","type":"invalid_request_error","param":"input","code":null}}""", Response.Status.BAD_REQUEST)
        }
        if (format != "wav" && format != "pcm") {
            return jsonText("""{"error":{"message":"response_format '$format' is not supported on this device; use wav or pcm","type":"invalid_request_error","param":"response_format","code":"unsupported_format"}}""", Response.Status.BAD_REQUEST)
        }
        if (speed < 0.25f || speed > 4.0f) {
            return jsonText("""{"error":{"message":"speed must be within 0.25..4.0","type":"invalid_request_error","param":"speed","code":null}}""", Response.Status.BAD_REQUEST)
        }
        log("speech request: len=${text.length} lang=$lang fmt=$format speed=$speed")
        val result = synchronized(deviceLock) {
            val t = tts
            try { t?.setSpeechRate(speed) } catch (_: Exception) {}
            val r = synthesize(text, lang)
            try { t?.setSpeechRate(1.0f) } catch (_: Exception) {}
            r
        }
        if (result.error != null) {
            log("speech failed: ${result.error}")
            return jsonText("""{"error":{"message":"${result.error.replace('"', '\'')}","type":"server_error","param":null,"code":null}}""", result.status)
        }
        var bytes = result.bytes!!
        if (format == "pcm") {
            // strip the WAV container: return raw s16le samples
            val dataIdx = findDataChunk(bytes)
            if (dataIdx >= 0) bytes = bytes.copyOfRange(dataIdx, bytes.size)
        }
        val mime = if (format == "pcm") "audio/pcm" else "audio/wav"
        val resp = NanoHTTPD.newFixedLengthResponse(Response.Status.OK, mime, ByteArrayInputStream(bytes), bytes.size.toLong())
        resp.addHeader("Content-Disposition", "attachment; filename=\"speech.${if (format == "pcm") "pcm" else "wav"}\"")
        resp.addHeader("X-VoiceBox-Tts-Language", result.languageUsed)
        log("speech ok: ${bytes.size} bytes ($mime)")
        return resp
    }

    /** Index of the WAV data chunk payload, or -1. */
    private fun findDataChunk(bytes: ByteArray): Int {
        if (bytes.size < 44 || tag(bytes, 0) != "RIFF" || tag(bytes, 8) != "WAVE") return -1
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = tag(bytes, pos)
            val size = (bytes[pos + 4].toInt() and 0xff) or ((bytes[pos + 5].toInt() and 0xff) shl 8) or
                ((bytes[pos + 6].toInt() and 0xff) shl 16) or ((bytes[pos + 7].toInt() and 0xff) shl 24)
            if (id == "data") return pos + 8
            pos += 8 + size + (size and 1)
        }
        return -1
    }

    private fun handleTts(session: IHTTPSession): Response {
        val ctype = session.headers["content-type"] ?: ""
        var text = ""
        var lang = "zh-CN"
        if (ctype.contains("json", true)) {
            val body = readBody(session).toString(Charsets.UTF_8)
            val obj = JSONObject(body)
            text = obj.optString("text")
            if (obj.has("lang")) lang = obj.optString("lang")
        } else {
            text = session.parameters["text"]?.firstOrNull() ?: ""
            session.parameters["lang"]?.firstOrNull()?.let { lang = it }
        }
        if (text.isBlank()) {
            return jsonText("""{"error":"empty text"}""", Response.Status.BAD_REQUEST)
        }
        log("tts request: lang=$lang len=${text.length}")
        val result = synchronized(deviceLock) { synthesize(text, lang) }
        if (result.error != null) {
            log("tts failed: ${result.error}")
            return jsonText("""{"error":"${result.error.replace("\"", "'")}"}""", result.status)
        }
        val bytes = result.bytes!!
        val mime = mimeOf(bytes)
        val ext = extOfMime(mime)
        val resp = NanoHTTPD.newFixedLengthResponse(
            Response.Status.OK, mime, ByteArrayInputStream(bytes), bytes.size.toLong()
        )
        resp.addHeader("Content-Disposition", "attachment; filename=\"voicebox_tts.$ext\"")
        resp.addHeader("X-VoiceBox-Tts-Language", result.languageUsed)
        log("tts ok: ${bytes.size} bytes ($mime)")
        return resp
    }

    private fun handleAsr(session: IHTTPSession): Response {
        val p = session.parameters
        val format = p["format"]?.firstOrNull() ?: "auto"
        val modelRaw = p["model"]?.firstOrNull() ?: p["engine"]?.firstOrNull()
        val model = AsrEngine.normalizeModel(modelRaw)
            ?: return jsonText(
                """{"error":"unknown model '${modelRaw?.replace("\"", "'")}'; use model=sensevoice|qwen3","models":["sensevoice","qwen3"]}""",
                Response.Status.BAD_REQUEST
            )
        val bytes = readBody(session)
        if (bytes.isEmpty()) {
            return jsonText("""{"error":"empty audio body"}""", Response.Status.BAD_REQUEST)
        }
        val looksWav = bytes.size >= 12 && tag(bytes, 0) == "RIFF"
        log("asr request: ${bytes.size} bytes, model=$model, format=$format (wavDetected=$looksWav)")

        val pcm: ByteArray = when {
            format == "pcm" -> bytes
            format == "wav" || (format == "auto" && looksWav) ->
                try {
                    wavToPcm16kMono(bytes)
                } catch (e: Exception) {
                    return jsonText(
                        """{"error":"wav parse failed: ${e.message?.replace("\"", "'")}","hint":"need 16-bit PCM wav; for raw pcm use format=pcm with 16kHz mono"}""",
                        Response.Status.BAD_REQUEST
                    )
                }
            else -> bytes
        }
        if (pcm.isEmpty()) {
            return jsonText("""{"error":"empty audio after decoding"}""", Response.Status.BAD_REQUEST)
        }

        val ctx = appContext ?: return jsonText("""{"error":"service not attached"}""", Response.Status.INTERNAL_ERROR)
        val outcome = synchronized(deviceLock) { AsrEngine.decode(ctx, model, pcm) }

        val obj = JSONObject()
            .put("ok", outcome.ok)
            .put("engine", AsrEngine.ENGINE)
            .put("model", outcome.model)
            .put("text", outcome.text)
            .put("results", JSONArray().apply { if (outcome.ok) put(outcome.text) })
            .put("confidence", JSONArray())
            .put("source", "on-device")
            .put("elapsedMs", outcome.elapsedMs)
            .put("loadMs", outcome.loadMs)
            .put("pcmBytes", pcm.size)
            .put("audioSec", pcm.size / 32000.0)
            .put("itn", model == AsrEngine.SENSEVOICE)
            .put("error", outcome.error ?: JSONObject.NULL)
            .put("hint", outcome.hint ?: JSONObject.NULL)
        if (!outcome.ok) {
            log("asr failed: model=$model kind=${outcome.errorKind} err=${outcome.error}")
            val status = when (outcome.errorKind) {
                "model_missing" -> Response.Status.SERVICE_UNAVAILABLE
                "empty_audio" -> Response.Status.BAD_REQUEST
                else -> Response.Status.INTERNAL_ERROR
            }
            return jsonText(obj.toString(), status)
        }
        log("asr ok: model=$model ${outcome.elapsedMs}ms text=${outcome.text}")
        return jsonText(obj.toString(), Response.Status.OK)
    }

    /**
     * OpenAI-compatible POST /v1/audio/transcriptions: multipart form-data
     * with file (+ optional model / language / response_format), returning
     * {"task":"transcribe","language":...,"duration":...,"text":"..."}.
     * Model ids are matched leniently: anything containing "qwen" routes to
     * Qwen3-ASR, anything containing "sensevoice" to SenseVoice (e.g.
     * SiliconFlow's "FunAudioLLM/SenseVoiceSmall"); plain aliases work too.
     * Audio must be a 16-bit PCM wav or raw 16kHz mono s16le PCM (same as
     * /asr); mp3/flac/etc. get a clear 400 instead of garbage decode.
     */
    private fun handleTranscriptions(session: IHTTPSession): Response {
        val ctype = session.headers["content-type"] ?: ""
        if (!ctype.contains("multipart/form-data", true)) {
            return openAiError(Response.Status.BAD_REQUEST, "Content-Type must be multipart/form-data", "invalid_request_error")
        }
        val body = try {
            readBody(session)
        } catch (e: Exception) {
            return openAiError(Response.Status.BAD_REQUEST, e.message ?: "unreadable request body", "invalid_request_error")
        }
        val parts = try {
            parseMultipart(body, ctype)
        } catch (e: Exception) {
            return openAiError(Response.Status.BAD_REQUEST, "multipart parse failed: ${e.message}", "invalid_request_error")
        }
        val filePart = parts.firstOrNull { it.name == "file" }
            ?: return openAiError(Response.Status.BAD_REQUEST, "missing required multipart field 'file'", "invalid_request_error", "missing_file")
        if (filePart.data.isEmpty()) {
            return openAiError(Response.Status.BAD_REQUEST, "empty audio file", "invalid_request_error")
        }
        val modelRaw = parts.firstOrNull { it.name == "model" }?.text()
        val model = AsrEngine.normalizeOpenAiModel(modelRaw)
            ?: return openAiError(
                Response.Status.BAD_REQUEST,
                "unsupported model '${modelRaw?.replace("\"", "'")}'; VoiceBox serves on-device SenseVoice / Qwen3-ASR (any model id containing 'sensevoice' or 'qwen')",
                "invalid_request_error", "model_not_found"
            )
        val languageRaw = parts.firstOrNull { it.name == "language" }?.text()
        val respFormat = parts.firstOrNull { it.name == "response_format" }?.text()?.trim()?.lowercase() ?: "json"

        val bytes = filePart.data
        val looksWav = bytes.size >= 12 && tag(bytes, 0) == "RIFF" && tag(bytes, 8) == "WAVE"
        val pcm: ByteArray = when {
            looksWav -> try {
                wavToPcm16kMono(bytes)
            } catch (e: Exception) {
                return openAiError(Response.Status.BAD_REQUEST, "wav decode failed: ${e.message}; need 16-bit PCM wav", "invalid_request_error")
            }
            else -> {
                val mime = mimeOf(bytes)
                if (mime != "application/octet-stream") {
                    return openAiError(
                        Response.Status.BAD_REQUEST,
                        "unsupported audio format '$mime'; convert to 16-bit PCM wav (or send raw 16kHz mono s16le PCM) first",
                        "invalid_request_error", "unsupported_audio_format"
                    )
                }
                bytes // raw PCM, assumed 16kHz mono s16le like /asr
            }
        }
        val language = AsrEngine.normalizeSenseVoiceLanguage(languageRaw)
        if (pcm.isEmpty()) {
            // OpenAI whisper returns 200 with empty text for silent/zero-sample audio
            log("transcriptions: zero samples, returning empty text (model=$model)")
            if (respFormat == "text") {
                return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", ByteArrayInputStream(ByteArray(0)), 0)
            }
            val empty = JSONObject()
                .put("task", "transcribe")
                .put("language", if (model == AsrEngine.SENSEVOICE && language != "auto") language else "unknown")
                .put("duration", 0.0)
                .put("text", "")
            return jsonText(empty.toString(), Response.Status.OK)
        }

        val ctx = appContext ?: return openAiError(Response.Status.INTERNAL_ERROR, "service not attached", "server_error")
        log("transcriptions(gpu): ${bytes.size} bytes, model=$model, language=$language (raw='$languageRaw'), format=$respFormat")

        val gguf = ggmlModelFor(ctx, model)
            ?: return openAiError(Response.Status.SERVICE_UNAVAILABLE,
                "GPU model file for '$model' is missing in ${ctx.filesDir}", "server_error", "model_missing")

        // optional tuning fields (multipart) passed to transcribe-cli
        val extra = ArrayList<String>()
        parts.firstOrNull { it.name == "threads" }?.text()?.trim()?.toIntOrNull()?.let { extra.addAll(listOf("--threads", it.toString())) }
        parts.firstOrNull { it.name == "kv_type" }?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let { extra.addAll(listOf("--kv-type", it)) }
        parts.firstOrNull { it.name == "n_ctx" }?.text()?.trim()?.toIntOrNull()?.let { extra.addAll(listOf("--n-ctx", it.toString())) }
        parts.firstOrNull { it.name == "timestamps" }?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let { extra.addAll(listOf("--timestamps", it)) }
        parts.firstOrNull { it.name == "args" }?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let { a ->
            extra.addAll(a.split(Regex("\\s+")).filter { it.isNotEmpty() })
        }

        val wavBytes = if (looksWav) bytes else wrapWav16kMono(pcm)
        val useFlash = parts.firstOrNull { it.name == "flash" }?.text()?.trim() != "0"   // default: flash attention on
        val g = synchronized(deviceLock) {
            runGgml(ctx, gguf, wavBytes, if (language == "auto") "auto" else language, extra, useFlash)
        }
        if (!g.ok || g.text.isEmpty()) {
            log("transcriptions(gpu) failed: ok=${g.ok} exit=${g.exit} raw=${g.raw.takeLast(600)}")
            return openAiError(Response.Status.INTERNAL_ERROR,
                if (g.ok) "GPU ASR produced no text" else "GPU ASR failed (exit=${g.exit})", "server_error")
        }
        val durationSec = Math.round(pcm.size / 32000.0 * 100) / 100.0
        if (respFormat == "text") {
            val b = g.text.toByteArray(Charsets.UTF_8)
            return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", ByteArrayInputStream(b), b.size.toLong())
        }
        val langOut = if (model == AsrEngine.SENSEVOICE && language != "auto") language else "unknown"
        val obj = JSONObject()
            .put("task", "transcribe")
            .put("language", langOut)
            .put("duration", durationSec)
            .put("text", g.text)
        log("transcriptions(gpu) ok: model=$model ${g.ms}ms text=${g.text}")
        return jsonText(obj.toString(), Response.Status.OK)
    }

    /** GGUF model file for a normalized model name (GPU/Vulkan path). */
    private fun ggmlModelFor(ctx: Context, model: String): File? {
        val name = when (model) {
            AsrEngine.SENSEVOICE -> "SenseVoiceSmall-Q8_0.gguf"
            else -> "Qwen3-ASR-0.6B-Q4_K_M.gguf"
        }
        val f = File(ctx.filesDir, name)
        return if (f.isFile) f else null
    }

    /** Wrap raw 16 kHz mono s16le PCM in a 44-byte WAV header. */
    private fun wrapWav16kMono(pcm: ByteArray): ByteArray {
        val h = ByteArray(44)
        fun w32(off: Int, v: Int) {
            h[off] = (v and 0xff).toByte(); h[off + 1] = ((v shr 8) and 0xff).toByte()
            h[off + 2] = ((v shr 16) and 0xff).toByte(); h[off + 3] = ((v shr 24) and 0xff).toByte()
        }
        fun w16(off: Int, v: Int) { h[off] = (v and 0xff).toByte(); h[off + 1] = ((v shr 8) and 0xff).toByte() }
        "RIFF".forEachIndexed { i, c -> h[i] = c.code.toByte() }
        w32(4, 36 + pcm.size)
        "WAVE".forEachIndexed { i, c -> h[8 + i] = c.code.toByte() }
        "fmt ".forEachIndexed { i, c -> h[12 + i] = c.code.toByte() }
        w32(16, 16); w16(20, 1); w16(22, 1); w32(24, 16000); w32(28, 32000); w16(32, 2); w16(34, 16)
        "data".forEachIndexed { i, c -> h[36 + i] = c.code.toByte() }
        w32(40, pcm.size)
        val out = ByteArray(44 + pcm.size)
        System.arraycopy(h, 0, out, 0, 44)
        System.arraycopy(pcm, 0, out, 44, pcm.size)
        return out
    }

    private class GgmlOut(val ok: Boolean, val text: String, val raw: String, val ms: Long, val exit: Int)

    /**
     * Run transcribe-cli (ggml, Vulkan) as a child of this app and return the transcript.
     * Vulkan only works in the Android app context, so the GPU ASR lives here.
     */
    private fun runGgml(ctx: Context, gguf: File, wavBytes: ByteArray, language: String, extraArgs: List<String>, useFlash: Boolean = false): GgmlOut {
        val nativeDir = ctx.applicationInfo.nativeLibraryDir
        val bin = File(nativeDir, "libtranscribe-cli.so")
        if (!bin.isFile) return GgmlOut(false, "", "transcribe-cli not found in $nativeDir", 0, -1)
        val stamp = System.nanoTime()
        val wavFile = File(ctx.cacheDir, "gpu_asr_$stamp.wav")
        val outFile = File(ctx.cacheDir, "gpu_asr_$stamp.txt")
        try {
            wavFile.writeBytes(wavBytes)
            val cmd = mutableListOf(bin.absolutePath, "-m", gguf.absolutePath, wavFile.absolutePath, "--backend", "vulkan", "-o", outFile.absolutePath)
            if (language != "auto") cmd.addAll(listOf("-l", language))
            cmd.addAll(extraArgs)
            log("ggml(vulkan) cmd: ${cmd.joinToString(" ")}")
            val t0 = System.currentTimeMillis()
            val pb = ProcessBuilder(cmd)
            pb.environment()["LD_LIBRARY_PATH"] = nativeDir
            // Vulkan-1.1 device: flash-attn shaders need SPIR-V 1.4 -> manual attention by default.
            // flash=1 in the request tries the flash-attention path anyway (driver may accept it).
            if (!useFlash) pb.environment()["TRANSCRIBE_NO_FLASH"] = "1"
            pb.redirectErrorStream(true)
            val p = pb.start()
            val sb = StringBuilder()
            val th = Thread { try { p.inputStream.bufferedReader().forEachLine { sb.append(it).append('\n') } } catch (_: Exception) {} }
            th.start()
            val finished = try { p.waitFor(300, TimeUnit.SECONDS) } catch (e: Exception) { false }
            if (!finished) p.destroy()
            th.join(3000)
            val ms = System.currentTimeMillis() - t0
            val raw = sb.toString()
            var text = if (outFile.isFile) outFile.readText().trim() else ""
            if (text.isEmpty()) {
                text = raw.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("text:") }?.removePrefix("text:")?.trim() ?: ""
            }
            val exit = if (finished) p.exitValue() else -1
            log("ggml(vulkan) done: exit=$exit ${ms}ms text=${text.take(120)}")
            return GgmlOut(finished && exit == 0, text, raw, ms, exit)
        } catch (e: Exception) {
            return GgmlOut(false, "", "spawn failed: $e", 0, -1)
        } finally {
            try { wavFile.delete() } catch (_: Exception) {}
            try { outFile.delete() } catch (_: Exception) {}
        }
    }

    /**
     * Experimental: transcribe a 16 kHz mono s16le PCM file through Huawei's
     * built-in HiAI ASR service (com.huawei.hiai.asr.AsrService). The path is
     * passed as ?file=<path> and must be readable by the hiai process
     * (e.g. /data/local/tmp/xxx.pcm).
     */
    private fun handleSysAsr(session: IHTTPSession): Response {
        val ctx = appContext ?: return jsonText("""{"error":"service not attached"}""", Response.Status.INTERNAL_ERROR)
        val path = session.parameters["file"]?.firstOrNull()
            ?: return jsonText("""{"error":"missing ?file=<pcm path> (16k mono s16le)"}""", Response.Status.BAD_REQUEST)
        log("sysasr request: $path")
        val t0 = System.currentTimeMillis()
        val res = SystemAsr.recognize(ctx, path, 30000)
        val ms = System.currentTimeMillis() - t0
        log("sysasr done (${ms}ms): $res")
        val obj = JSONObject()
            .put("ok", !res.startsWith("ERR:"))
            .put("text", res)
            .put("elapsedMs", ms)
        return jsonText(obj.toString(), Response.Status.OK)
    }

    /** Experimental: HiAI ASR with audio_src_type=0 (user) + writePcm streaming. */
    private fun handleSysAsrUser(session: IHTTPSession): Response {
        val ctx = appContext ?: return jsonText("""{"error":"service not attached"}""", Response.Status.INTERNAL_ERROR)
        val path = session.parameters["file"]?.firstOrNull()
            ?: return jsonText("""{"error":"missing ?file=<pcm path readable by the app>"}""", Response.Status.BAD_REQUEST)
        log("sysasr-user request: $path")
        val t0 = System.currentTimeMillis()
        val res = SystemAsr.recognizeUser(ctx, path, 30000)
        val ms = System.currentTimeMillis() - t0
        log("sysasr-user done (${ms}ms): $res")
        val obj = JSONObject().put("ok", !res.startsWith("ERR:")).put("text", res).put("elapsedMs", ms)
        return jsonText(obj.toString(), Response.Status.OK)
    }

    /**
     * Experimental: run transcribe-cli (ggml, Android arm64 + Vulkan) as a child
     * process of this app (Vulkan needs the app context). 16 kHz mono wav in.
     * Query: file=<wav>  [model=<gguf>]  [backend=vulkan|cpu]  [lang=zh]
     * Output: JSON {"ok", "text", "elapsedMs", "stdout", "stderr"}.
     */
    private fun handleAsrGgml(session: IHTTPSession, devicesOnly: Boolean = false): Response {
        val ctx = appContext ?: return jsonText("""{"error":"service not attached"}""", Response.Status.INTERNAL_ERROR)
        val nativeDir = ctx.applicationInfo.nativeLibraryDir
        val bin = File(nativeDir, "libtranscribe-cli.so")
        if (!bin.isFile) return jsonText("""{"error":"transcribe-cli not found in $nativeDir"}""", Response.Status.INTERNAL_ERROR)
        val cmd = mutableListOf(bin.absolutePath)
        if (devicesOnly) {
            cmd.add("--list-devices")
        } else {
            val file = session.parameters["file"]?.firstOrNull()
                ?: return jsonText("""{"error":"missing ?file=<wav path>"}""", Response.Status.BAD_REQUEST)
            val model = session.parameters["model"]?.firstOrNull()
                ?: File(ctx.filesDir, "Qwen3-ASR-0.6B-Q4_K_M.gguf").absolutePath
            val backend = session.parameters["backend"]?.firstOrNull() ?: "vulkan"
            cmd.addAll(listOf("-m", model, file, "--backend", backend))
            session.parameters["lang"]?.firstOrNull()?.let { cmd.addAll(listOf("-l", it)) }
        }
        log("ggml cmd: ${cmd.joinToString(" ")}")
        val t0 = System.currentTimeMillis()
        val pb = ProcessBuilder(cmd)
        pb.environment()["LD_LIBRARY_PATH"] = nativeDir
        // Vulkan-1.1 device: flash-attn shaders need SPIR-V 1.4; use manual attention.
        pb.environment()["TRANSCRIBE_NO_FLASH"] = "1"
        pb.redirectErrorStream(true)
        val p = try { pb.start() } catch (e: Exception) {
            return jsonText(JSONObject().put("error", "spawn failed: $e").toString(), Response.Status.INTERNAL_ERROR)
        }
        val sb = StringBuilder()
        val th = Thread { try { p.inputStream.bufferedReader().forEachLine { sb.append(it).append('\n') } } catch (_: Exception) {} }
        th.start()
        val finished = try { p.waitFor(180, TimeUnit.SECONDS) } catch (e: Exception) { false }
        if (!finished) { p.destroy(); }
        th.join(3000)
        val ms = System.currentTimeMillis() - t0
        val out = sb.toString()
        log("ggml done (${ms}ms): " + out.takeLast(300))
        val obj = JSONObject()
            .put("ok", finished && p.exitValue() == 0)
            .put("exitCode", if (finished) p.exitValue() else -1)
            .put("elapsedMs", ms)
            .put("output", out.take(8000))
        return jsonText(obj.toString(), Response.Status.OK)
    }

    /** OpenAI-style model list so clients can discover the on-device models. */
    private fun modelsList(): Response {
        val arr = JSONArray()
        for (m in AsrEngine.MODELS) {
            arr.put(
                JSONObject()
                    .put("id", m)
                    .put("object", "model")
                    .put("created", 0)
                    .put("owned_by", "voicebox")
            )
        }
        arr.put(
            JSONObject()
                .put("id", "tts-1")
                .put("object", "model")
                .put("created", 0)
                .put("owned_by", "voicebox")
        )
        return jsonText(JSONObject().put("object", "list").put("data", arr).toString(), Response.Status.OK)
    }

    /**
     * POST /admin/models/<sensevoice|qwen3>/<relative-path> — streams the raw
     * request body into <filesDir>/models/<model>/<path>, creating parents.
     * Deploys model files over HTTP (token-protected by the global auth
     * check) so a reinstall that wipes app data doesn't need adb.
     */
    private fun handleModelUpload(session: IHTTPSession): Response {
        val ctx = appContext ?: return jsonText("""{"error":"service not attached"}""", Response.Status.INTERNAL_ERROR)
        val rel = session.uri.removePrefix("/admin/models/")
        val segments = rel.split("/")
        if (segments.size < 2) {
            return jsonText(
                """{"error":"usage: POST /admin/models/<${AsrEngine.MODELS.joinToString("|")}>/<path...>"}""",
                Response.Status.BAD_REQUEST
            )
        }
        val model = segments[0]
        if (model !in AsrEngine.MODELS) {
            return jsonText("""{"error":"unknown model '$model'; use ${AsrEngine.MODELS.joinToString("|")}"}""", Response.Status.BAD_REQUEST)
        }
        val path = segments.drop(1).joinToString("/")
        if (path.contains("..")) {
            return jsonText("""{"error":"bad path"}""", Response.Status.BAD_REQUEST)
        }
        if (session.headers["transfer-encoding"]?.contains("chunked", true) == true) {
            return jsonText("""{"error":"chunked not supported; send Content-Length"}""", Response.Status.BAD_REQUEST)
        }
        val len = session.headers["content-length"]?.toLongOrNull()
            ?: return jsonText("""{"error":"missing Content-Length"}""", Response.Status.BAD_REQUEST)
        if (len <= 0) {
            return jsonText("""{"error":"empty body"}""", Response.Status.BAD_REQUEST)
        }
        val dest = File(AsrEngine.modelRoot(ctx), "$model/$path")
        dest.parentFile?.mkdirs()
        val t0 = System.currentTimeMillis()
        var written = 0L
        try {
            dest.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                val ins = session.inputStream
                var remaining = len
                while (remaining > 0) {
                    val r = ins.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (r < 0) break
                    out.write(buf, 0, r)
                    written += r
                    remaining -= r
                }
            }
        } catch (e: Exception) {
            dest.delete()
            log("model upload failed: $model/$path after ${written}B: $e")
            return jsonText("""{"error":"upload failed: ${e.message?.replace("\"", "'")}"}""", Response.Status.INTERNAL_ERROR)
        }
        if (written != len) {
            dest.delete()
            return jsonText("""{"error":"body truncated: got $written of $len bytes"}""", Response.Status.BAD_REQUEST)
        }
        log("model upload ok: $model/$path ${written}B in ${System.currentTimeMillis() - t0}ms")
        return jsonText(
            JSONObject().put("ok", true).put("model", model).put("path", path).put("bytes", written).toString(),
            Response.Status.OK
        )
    }

    private fun statusJson(): Response {
        val ctx = appContext ?: return jsonText("""{"error":"service not attached"}""", Response.Status.INTERNAL_ERROR)
        val cr = ctx.contentResolver
        val obj = JSONObject()
            .put("server", "running")
            .put("port", PORT)
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("android", Build.VERSION.RELEASE)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("ttsDefault", Settings.Secure.getString(cr, Settings.Secure.TTS_DEFAULT_SYNTH) ?: JSONObject.NULL)
            .put("ttsReady", tts != null && ttsInitStatus == TextToSpeech.SUCCESS)
            .put("ttsInitStatus", ttsInitStatus)
            .put("ttsInitError", ttsInitError ?: JSONObject.NULL)
            .put("voiceRecognitionService", Settings.Secure.getString(cr, "voice_recognition_service") ?: JSONObject.NULL)
            .put("recognitionAvailable", SpeechRecognizer.isRecognitionAvailable(ctx))
        val arr = JSONArray()
        try {
            val q = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            val infos = ctx.packageManager.queryIntentServices(q, 0)
            for (ri in infos) {
                arr.put("${ri.serviceInfo.packageName}/${ri.serviceInfo.name}")
            }
        } catch (e: Exception) {
            obj.put("candidateQueryError", e.toString())
        }
        obj.put("recognizeCandidates", arr)
        try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            obj.put("networkValidated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: false)
            obj.put("networkHasInternet", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: false)
            val transports = JSONArray()
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) transports.put("wifi")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) transports.put("cellular")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) transports.put("ethernet")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) transports.put("vpn")
            obj.put("networkTransports", transports)
        } catch (e: Exception) {
            obj.put("networkProbeError", e.toString())
        }
        try {
            obj.put("asr", AsrEngine.status(ctx))
        } catch (e: Exception) {
            obj.put("asrError", e.toString())
        }
        return jsonText(obj.toString(2), Response.Status.OK)
    }

    private fun helpHtml(): Response {
        val html = """
            <html><body style="font-family:sans-serif;max-width:720px;margin:2em auto">
            <h1>VoiceBox</h1>
            <p>On-device TTS/ASR bridge for ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}).</p>
            <ul>
            <li><code>GET /status</code> — engine diagnostics (JSON)</li>
            <li><code>POST /tts</code> — body <code>{"text":"你好","lang":"zh-CN"}</code> (JSON) or form fields; returns audio bytes</li>
            <li><code>POST /asr?model=sensevoice|qwen3&amp;format=auto|wav|pcm</code> — body: raw audio (wav or 16kHz mono 16-bit PCM); returns JSON recognition result. Default model: sensevoice. Runs offline; models must exist under app filesDir/models.</li>
            <li><code>POST /v1/audio/transcriptions</code> — OpenAI-compatible: multipart form-data <code>file</code> (+ <code>model</code>, <code>language</code>, <code>response_format</code>); auth via <code>Authorization: Bearer &lt;token&gt;</code>; returns <code>{"task":"transcribe","language":...,"duration":...,"text":...}</code>. Model ids containing "sensevoice"/"qwen" map to the on-device models; audio must be 16-bit PCM wav or raw 16kHz mono PCM.</li>
            <li><code>GET /v1/models</code> — OpenAI-style model list</li>
            </ul>
            <p>TTS uses the phone's local system TTS engine; ASR uses sherpa-onnx (SenseVoice-Small / Qwen3-ASR-0.6B).
            TTS and ASR share a single device lock so they never run concurrently on the phone.</p>
            </body></html>
        """.trimIndent()
        val b = html.toByteArray(Charsets.UTF_8)
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", ByteArrayInputStream(b), b.size.toLong())
    }

    // ------------------------------------------------------------------
    // TTS
    // ------------------------------------------------------------------

    private data class TtsResult(val status: Response.Status, val bytes: ByteArray?, val error: String?, val languageUsed: String)

    @Volatile
    private var ttsInitLatch: CountDownLatch? = null

    /**
     * Ensures the system TTS engine is initialized. Construction is posted to
     * the main thread (TextToSpeech callbacks are delivered there); callers
     * from HTTP worker threads just wait on the latch. Returns "" on success.
     */
    private fun ensureTts(): String {
        if (tts != null && ttsInitStatus == TextToSpeech.SUCCESS) return ""
        val latch: CountDownLatch
        synchronized(ttsLock) {
            val existing = ttsInitLatch
            if (existing != null) {
                latch = existing
            } else {
                val ctx = appContext ?: return "no application context"
                val l = CountDownLatch(1)
                ttsInitLatch = l
                latch = l
                val init = Runnable {
                    if (tts == null) {
                        val inst = TextToSpeech(ctx) { s ->
                            ttsInitStatus = s
                            if (s != TextToSpeech.SUCCESS) ttsInitError = "TextToSpeech init status=$s"
                            l.countDown()
                        }
                        tts = inst
                        inst.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {}
                            override fun onDone(utteranceId: String?) {
                                ttsWaiters.remove(utteranceId)?.complete(true)
                            }
                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                ttsWaiters.remove(utteranceId)?.complete(false)
                            }
                            override fun onError(utteranceId: String?, errorCode: Int) {
                                ttsWaiters.remove(utteranceId)?.complete(false)
                            }
                        })
                    }
                }
                if (Looper.myLooper() == Looper.getMainLooper()) init.run()
                else Handler(Looper.getMainLooper()).post(init)
            }
        }
        if (!latch.await(20, TimeUnit.SECONDS)) {
            ttsInitError = "TextToSpeech init timeout"
            return "TextToSpeech init timeout"
        }
        return if (tts != null && ttsInitStatus == TextToSpeech.SUCCESS) "" else (ttsInitError ?: "TTS not initialized (status=$ttsInitStatus)")
    }

    private fun synthesize(text: String, langTag: String): TtsResult {
        val err = ensureTts()
        if (err.isNotEmpty()) return TtsResult(Response.Status.INTERNAL_ERROR, null, err, "")
        val t = tts!!

        var langUsed = langTag
        var langRes = t.setLanguage(Locale.forLanguageTag(langTag))
        if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
            val fallback = t.setLanguage(Locale.SIMPLIFIED_CHINESE)
            if (fallback == TextToSpeech.LANG_MISSING_DATA || fallback == TextToSpeech.LANG_NOT_SUPPORTED) {
                return TtsResult(Response.Status.BAD_REQUEST, null, "language '$langTag' not supported by engine (and zh-CN fallback failed)", langUsed)
            }
            langUsed = "zh-CN"
            langRes = fallback
        }

        val outFile = File(appContext!!.cacheDir, "tts_${System.currentTimeMillis()}.wav")
        val uttId = "voicebox_${System.currentTimeMillis()}"
        val waiter = CompletableFuture<Boolean>()
        ttsWaiters[uttId] = waiter
        val res = try {
            t.synthesizeToFile(text, null, outFile, uttId)
        } catch (e: Exception) {
            ttsWaiters.remove(uttId)
            return TtsResult(Response.Status.INTERNAL_ERROR, null, "synthesizeToFile threw: ${e.message}", langUsed)
        }
        if (res != TextToSpeech.SUCCESS) {
            ttsWaiters.remove(uttId)
            return TtsResult(Response.Status.INTERNAL_ERROR, null, "synthesizeToFile returned code $res", langUsed)
        }

        // synthesizeToFile is asynchronous. Prefer the engine's onDone callback;
        // also accept a *complete* WAV (engines that don't implement callbacks).
        // The old size-stable heuristic returned a 44-byte header-only file for
        // long texts, because the engine writes the header first.
        val deadline = System.currentTimeMillis() + TTS_WAIT_SEC * 1000
        var done: Boolean? = null
        while (System.currentTimeMillis() < deadline) {
            if (waiter.isDone) {
                done = waiter.getNow(false)
                break
            }
            if (outFile.exists()) {
                val candidate = try { outFile.readBytes() } catch (_: Exception) { null }
                if (candidate != null && isCompleteWav(candidate)) {
                    done = true
                    break
                }
            }
            Thread.sleep(100)
        }
        ttsWaiters.remove(uttId)
        if (done == false) {
            outFile.delete()
            return TtsResult(Response.Status.INTERNAL_ERROR, null, "TTS engine reported synthesis error (onError) for this text", langUsed)
        }
        if (!outFile.exists() || outFile.length() == 0L) {
            outFile.delete()
            return TtsResult(Response.Status.INTERNAL_ERROR, null, "synthesizeToFile produced no file within ${TTS_WAIT_SEC}s — engine may not support file output", langUsed)
        }
        val bytes = outFile.readBytes()
        outFile.delete()
        if (bytes.size >= 4 && tag(bytes, 0) == "RIFF" && !isCompleteWav(bytes)) {
            return TtsResult(Response.Status.INTERNAL_ERROR, null,
                "TTS engine produced an empty/incomplete WAV (${bytes.size} bytes) — the text may contain characters it cannot synthesize", langUsed)
        }
        return TtsResult(Response.Status.OK, bytes, null, langUsed)
    }

    /** True if bytes are a RIFF/WAVE with a non-empty, fully present data chunk. */
    private fun isCompleteWav(bytes: ByteArray): Boolean {
        if (bytes.size < 44 || tag(bytes, 0) != "RIFF" || tag(bytes, 8) != "WAVE") return false
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = tag(bytes, pos)
            val lenRaw = le32(bytes, pos + 4)
            // streaming wav: 0xFFFFFFFF size means "runs to end of file"
            val len = if (lenRaw < 0) bytes.size - pos - 8 else lenRaw
            if (id == "data") {
                val end = pos + 8L + len
                return len > 0 && end <= bytes.size
            }
            pos += 8 + len + (len and 1)
            if (pos < 0) return false
        }
        return false
    }

    // ------------------------------------------------------------------
    // ASR (the EXTRA_AUDIO_SOURCE probe)
    // ------------------------------------------------------------------

    private data class AsrOutcome(
        val ok: Boolean,
        val results: List<String>,
        val confidence: List<Float>,
        val source: String, // "final" | "partial" | "none"
        val errorCode: Int?,
        val errorName: String?,
        val elapsedMs: Long,
        val hint: String?,
        val finished: Boolean,
        val events: List<String>
    )

    private class AsrSession {
        val createdAt = System.currentTimeMillis()
        val started = CountDownLatch(1)
        val done = CountDownLatch(1)
        val partials = CopyOnWriteArrayList<String>()
        val events = CopyOnWriteArrayList<String>()
        @Volatile var finals: List<String>? = null
        @Volatile var confidence: List<Float>? = null
        @Volatile var errorCode: Int? = null
        @Volatile var startError: String? = null
        @Volatile var rmsEvents = 0
        @Volatile var bufferEvents = 0
        var recognizer: SpeechRecognizer? = null
        var pfd: ParcelFileDescriptor? = null

        fun event(name: String) {
            if (events.size < 80) events.add("${System.currentTimeMillis() - createdAt}ms:$name")
        }

        /** Must run on the main thread (SpeechRecognizer is main-thread only). */
        fun cleanup() {
            try { recognizer?.destroy() } catch (_: Exception) {}
            recognizer = null
            try { pfd?.close() } catch (_: Exception) {}
            pfd = null
        }
    }

    /**
     * Runs one recognition against a raw PCM file. SpeechRecognizer is
     * main-thread only, so the session is started/posted on the main looper
     * and this HTTP worker thread waits on latches for the callbacks.
     */
    private fun recognize(pcmFile: File, langTag: String, timeoutSec: Long, preferOffline: Boolean): AsrOutcome {
        val ctx = appContext!!
        val start = System.currentTimeMillis()
        return synchronized(asrLock) {
            if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
                return@synchronized AsrOutcome(
                    false, emptyList(), emptyList(), "none", null, null,
                    System.currentTimeMillis() - start,
                    "isRecognitionAvailable=false: no voice recognition service configured on this device. Check adb: settings get secure voice_recognition_service",
                    true, emptyList()
                )
            }
            val session = AsrSession()
            val main = Handler(Looper.getMainLooper())
            main.post { startAsrSession(ctx, session, pcmFile, langTag, preferOffline) }

            val startedOk = session.started.await(10, TimeUnit.SECONDS)
            val finished = startedOk && session.done.await(timeoutSec, TimeUnit.SECONDS)
            val elapsed = System.currentTimeMillis() - start

            // Cleanup must also happen on the main thread; give it a moment
            // so the recognizer is released before the next request runs.
            val cleanupLatch = CountDownLatch(1)
            main.post {
                session.cleanup()
                cleanupLatch.countDown()
            }
            cleanupLatch.await(5, TimeUnit.SECONDS)

            val finals = session.finals
            val errorCode = session.errorCode
            val (results, confidence, source, hint) = when {
                finals != null && finals.isNotEmpty() ->
                    Quad(finals, session.confidence ?: emptyList(), "final", null)
                session.partials.isNotEmpty() ->
                    Quad(
                        listOf(session.partials.last()), emptyList(), "partial",
                        "no final result arrived within ${timeoutSec}s; returning last partial. " +
                            "If the engine only delivers results via onPartialResults (known EXTRA_AUDIO_SOURCE quirk), " +
                            "compare the text against the expected phrase to judge."
                    )
                else ->
                    Quad(
                        emptyList(), emptyList(), "none",
                        when {
                            !startedOk -> "failed to start recognition session: ${session.startError ?: "main thread did not start it in time"}"
                            !finished -> "timeout after ${timeoutSec}s with no results; see events[] for how far the engine got. If the phone's mic indicator lit up, the engine ignored EXTRA_AUDIO_SOURCE and fell back to the microphone. Offline (no validated internet) with a cloud-only engine produces the same hang; retry with preferOffline=1 and/or timeoutSec=8."
                            else -> "session ended with no results: ${session.startError ?: errorName(errorCode) ?: "unknown"}"
                        }
                    )
            }

            AsrOutcome(
                ok = source != "none",
                results = results,
                confidence = confidence,
                source = source,
                errorCode = errorCode,
                errorName = errorName(errorCode),
                elapsedMs = elapsed,
                hint = hint,
                finished = finished,
                events = session.events.toList()
            )
        }
    }

    /** Runs on the main thread. */
    private fun startAsrSession(ctx: Context, s: AsrSession, pcmFile: File, langTag: String, preferOffline: Boolean) {
        try {
            val rec = SpeechRecognizer.createSpeechRecognizer(ctx)
            s.recognizer = rec
            val listener = object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    s.event("onReadyForSpeech")
                    log("asr: onReadyForSpeech")
                }

                override fun onBeginningOfSpeech() {
                    s.event("onBeginningOfSpeech")
                    log("asr: onBeginningOfSpeech")
                }

                override fun onRmsChanged(rmsdB: Float) {
                    s.rmsEvents++
                    if (s.rmsEvents == 1) s.event("onRmsChanged(first)")
                }

                override fun onBufferReceived(buffer: ByteArray?) {
                    s.bufferEvents++
                    if (s.bufferEvents == 1) s.event("onBufferReceived(first)")
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val r = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    if (!r.isNullOrEmpty()) {
                        s.partials.add(r[0])
                        s.event("onPartialResults(${r[0]})")
                        log("asr partial: ${r[0]}")
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {
                    s.event("onEvent($eventType)")
                    Log.d(TAG, "asr: onEvent($eventType)")
                }

                override fun onEndOfSpeech() {
                    s.event("onEndOfSpeech")
                    log("asr: onEndOfSpeech")
                }

                override fun onError(error: Int) {
                    s.errorCode = error
                    s.event("onError(${errorName(error) ?: error})")
                    log("asr: onError($error) ${errorName(error)}")
                    s.done.countDown()
                }

                override fun onResults(results: Bundle?) {
                    s.finals = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val c = results?.get(SpeechRecognizer.CONFIDENCE_SCORES)
                    if (c is FloatArray) s.confidence = c.toList()
                    s.event("onResults(${s.finals?.size ?: 0})")
                    log("asr final: ${s.finals}")
                    s.done.countDown()
                }
            }

            s.pfd = ParcelFileDescriptor.open(pcmFile, ParcelFileDescriptor.MODE_READ_ONLY)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
                // ---- the actual probe: feed our PCM file instead of the mic ----
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, s.pfd)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
            rec.setRecognitionListener(listener)
            rec.startListening(intent)
            s.event("startListening called")
        } catch (e: Exception) {
            log("asr: start failed: $e")
            s.startError = e.message
            s.errorCode = -999
            s.event("start failed: ${e.message}")
            s.done.countDown()
        } finally {
            s.started.countDown()
        }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D?)

    private fun errorName(code: Int?): String? = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO"
        SpeechRecognizer.ERROR_SERVER -> "ERROR_SERVER"
        SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT"
        SpeechRecognizer.ERROR_NO_MATCH -> "ERROR_NO_MATCH"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "ERROR_LANGUAGE_NOT_SUPPORTED"
        SpeechRecognizer.ERROR_NETWORK -> "ERROR_NETWORK"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "ERROR_TOO_MANY_REQUESTS"
        -999 -> "START_LISTENING_THREW"
        null -> null
        else -> "UNKNOWN($code)"
    }

    // ------------------------------------------------------------------
    // audio helpers
    // ------------------------------------------------------------------

    private fun tag(b: ByteArray, off: Int): String =
        if (off + 4 <= b.size) String(b, off, 4, Charsets.US_ASCII) else ""

    private fun le16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, off: Int): Int =
        le16(b, off) or (le16(b, off + 2) shl 16)

    /**
     * Parses a 16-bit PCM WAV and converts to 16kHz mono 16-bit PCM bytes.
     * Walks the RIFF chunk chain: any chunk order (LIST/INFO before fmt/data
     * is fine), and chunk size 0xFFFFFFFF (ffmpeg pipe output, which cannot
     * seek back to backfill sizes; reads as -1) means "runs to end of file".
     * Throws only on structural problems; a data chunk with 0 samples returns
     * an empty array (the caller decides how to present it).
     */
    private fun wavToPcm16kMono(input: ByteArray): ByteArray {
        if (input.size < 12) throw IllegalArgumentException("too small to be a wav")
        if (tag(input, 0) != "RIFF" || tag(input, 8) != "WAVE") throw IllegalArgumentException("not RIFF/WAVE")
        var pos = 12
        var fmtFound = false
        var audioFormat = 0
        var channels = 0
        var sampleRate = 0
        var bits = 0
        var dataOff = -1
        var dataLen = 0
        while (pos + 8 <= input.size) {
            val id = tag(input, pos)
            val lenRaw = le32(input, pos + 4)
            // streaming wav: 0xFFFFFFFF size means "until end of file"
            val len = if (lenRaw < 0) input.size - pos - 8 else lenRaw
            val body = pos + 8
            if (id == "fmt " && len >= 16) {
                audioFormat = le16(input, body)
                channels = le16(input, body + 2)
                sampleRate = le32(input, body + 4)
                bits = le16(input, body + 14)
                fmtFound = true
            } else if (id == "data" && dataOff < 0) {
                dataOff = body
                dataLen = minOf(len, input.size - body)
            }
            pos = body + len + (len and 1)
        }
        if (!fmtFound) throw IllegalArgumentException("no fmt chunk")
        if (dataOff < 0) throw IllegalArgumentException("no data chunk")
        if (audioFormat != 1) throw IllegalArgumentException("only PCM wav supported (audioFormat=$audioFormat)")
        if (bits != 16) throw IllegalArgumentException("only 16-bit wav supported (bits=$bits)")
        if (channels < 1 || channels > 2) throw IllegalArgumentException("channels=$channels unsupported (1 or 2)")

        val sampleCount = dataLen / 2
        val samples = ShortArray(sampleCount)
        for (i in 0 until sampleCount) {
            samples[i] = le16(input, dataOff + i * 2).toShort()
        }
        val mono = if (channels == 2) {
            ShortArray(sampleCount / 2) { i ->
                (((samples[2 * i].toInt() + samples[2 * i + 1].toInt()) / 2)).toShort()
            }
        } else {
            samples
        }
        val out = if (sampleRate == 16000) mono else resampleLinear(mono, sampleRate, 16000)
        log("wav: ${sampleRate}Hz ${channels}ch ${bits}bit -> 16kHz mono (${out.size} samples)")
        return shortsToBytes(out)
    }

    private fun resampleLinear(input: ShortArray, fromRate: Int, toRate: Int): ShortArray {
        if (fromRate <= 0 || input.isEmpty()) return input
        val ratio = fromRate.toDouble() / toRate
        val outLen = (input.size / ratio).toInt().coerceAtLeast(1)
        val out = ShortArray(outLen)
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val idx = srcPos.toInt()
            val frac = (srcPos - idx).toFloat()
            val a = input[idx].toInt()
            val b = if (idx + 1 < input.size) input[idx + 1].toInt() else a
            out[i] = (a + (b - a) * frac).toInt().toShort()
        }
        return out
    }

    private fun shortsToBytes(s: ShortArray): ByteArray {
        val out = ByteArray(s.size * 2)
        for (i in s.indices) {
            out[2 * i] = (s[i].toInt() and 0xFF).toByte()
            out[2 * i + 1] = ((s[i].toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    // ------------------------------------------------------------------
    // multipart/form-data parsing (the bundled nanohttpd predates
    // parseMultipartFormData, so parse the raw body directly)
    // ------------------------------------------------------------------

    private class MultipartPart(val name: String, val filename: String?, val contentType: String?, val data: ByteArray) {
        fun text(): String = String(data, Charsets.UTF_8)
    }

    private fun parseMultipart(body: ByteArray, contentType: String): List<MultipartPart> {
        val boundary = Regex("""boundary\s*=\s*(?:"([^"]+)"|([^;\s]+))""")
            .find(contentType)?.let { m -> m.groupValues[1].ifEmpty { m.groupValues[2] } }
            ?: throw IllegalArgumentException("no boundary in Content-Type")
        val delim = ("--$boundary").toByteArray(Charsets.US_ASCII)
        val parts = mutableListOf<MultipartPart>()
        var pos = indexOfBytes(body, delim, 0)
        while (pos >= 0) {
            var start = pos + delim.size
            // closing boundary "--boundary--" ends the body
            if (start + 1 < body.size && body[start] == '-'.code.toByte() && body[start + 1] == '-'.code.toByte()) break
            // skip the CRLF terminating the boundary line
            if (start < body.size && body[start] == '\r'.code.toByte()) start += 2
            else if (start < body.size && body[start] == '\n'.code.toByte()) start += 1
            val next = indexOfBytes(body, delim, start)
            if (next < 0) break
            // part data ends right before the CRLF that precedes the next boundary
            var end = next
            if (end - 1 >= start && body[end - 1] == '\n'.code.toByte()) end--
            if (end - 1 >= start && body[end - 1] == '\r'.code.toByte()) end--
            val dataStart = headerEnd(body, start, end)
            if (dataStart < 0) throw IllegalArgumentException("multipart part missing blank line after headers")
            val headerText = String(body, start, dataStart - start, Charsets.UTF_8)
            var name = ""
            var filename: String? = null
            var partCtype: String? = null
            for (line in headerText.split("\n")) {
                val l = line.trim().trimEnd('\r')
                val lower = l.lowercase()
                if (lower.startsWith("content-disposition")) {
                    Regex("""name\s*=\s*"([^"]*)""", RegexOption.IGNORE_CASE).find(l)?.let { name = it.groupValues[1] }
                        ?: Regex("""name\s*=\s*([^;\s]+)""", RegexOption.IGNORE_CASE).find(l)?.let { name = it.groupValues[1] }
                    Regex("""filename\s*=\s*"([^"]*)""", RegexOption.IGNORE_CASE).find(l)?.let { filename = it.groupValues[1] }
                } else if (lower.startsWith("content-type")) {
                    partCtype = l.substringAfter(':', "").trim()
                }
            }
            parts.add(MultipartPart(name, filename, partCtype, body.copyOfRange(dataStart, end)))
            pos = next
        }
        return parts
    }

    /** Returns the index just past the blank line separating headers from data, or -1. */
    private fun headerEnd(b: ByteArray, from: Int, limit: Int): Int {
        val i1 = indexOfBytes(b, "\r\n\r\n".toByteArray(), from).let { if (it in from until limit) it else -1 }
        val i2 = indexOfBytes(b, "\n\n".toByteArray(), from).let { if (it in from until limit) it else -1 }
        return when {
            i1 >= 0 && (i2 < 0 || i1 <= i2) -> i1 + 4
            i2 >= 0 -> i2 + 2
            else -> -1
        }
    }

    private fun indexOfBytes(h: ByteArray, n: ByteArray, from: Int): Int {
        if (n.isEmpty() || from < 0 || from >= h.size) return -1
        val last = h.size - n.size
        var i = from
        while (i <= last) {
            var j = 0
            while (j < n.size && h[i + j] == n[j]) j++
            if (j == n.size) return i
            i++
        }
        return -1
    }

    private fun mimeOf(b: ByteArray): String {
        if (b.size >= 12 && tag(b, 0) == "RIFF" && tag(b, 8) == "WAVE") return "audio/wav"
        // ID3 tag is 3 bytes; tag() reads 4, so compare the first 3 bytes directly.
        if (b.size >= 3 && b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() && b[2] == '3'.code.toByte()) return "audio/mpeg"
        if (b.size >= 2 && (b[0].toInt() and 0xFF) == 0xFF && (b[1].toInt() and 0xE0) == 0xE0) return "audio/mpeg"
        if (b.size >= 4 && tag(b, 0) == "OggS") return "audio/ogg"
        if (b.size >= 4 && tag(b, 0) == "fLaC") return "audio/flac"
        return "application/octet-stream"
    }

    private fun extOfMime(mime: String): String = when (mime) {
        "audio/wav" -> "wav"
        "audio/mpeg" -> "mp3"
        "audio/ogg" -> "ogg"
        "audio/flac" -> "flac"
        else -> "bin"
    }

    // ------------------------------------------------------------------
    // small response helpers
    // ------------------------------------------------------------------

    private fun jsonText(text: String, status: Response.Status): Response {
        val b = text.toByteArray(Charsets.UTF_8)
        return NanoHTTPD.newFixedLengthResponse(status, "application/json; charset=utf-8", ByteArrayInputStream(b), b.size.toLong())
    }

    /** OpenAI-style error envelope: {"error":{"message","type","param","code"}}. */
    private fun openAiError(status: Response.Status, message: String, type: String, code: String? = null): Response {
        val err = JSONObject()
            .put("message", message)
            .put("type", type)
            .put("param", JSONObject.NULL)
            .put("code", code ?: JSONObject.NULL)
        return jsonText(JSONObject().put("error", err).toString(), status)
    }
}
