package com.voicebox.app

import android.content.Context
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * On-device offline ASR backed by sherpa-onnx (same runtime and models as the
 * asr-bench app).
 *
 * Models live in:
 *   <filesDir>/models/sensevoice/model.int8.onnx + tokens.txt
 *   <filesDir>/models/qwen3/{conv_frontend,encoder.int8,decoder.int8}.onnx + tokenizer/
 *
 * SenseVoice is the default and is warmed up when the HTTP service starts.
 * Qwen3 is loaded lazily on its first request and then kept resident.
 *
 * VoiceBox serializes TTS and ASR with its device lock; [lock] additionally
 * protects the lazily-created recognizers and every decode call.
 */
object AsrEngine {
    const val SENSEVOICE = "sensevoice"
    const val QWEN3 = "qwen3"
    val MODELS = listOf(SENSEVOICE, QWEN3)
    const val DEFAULT_MODEL = SENSEVOICE
    const val ENGINE = "sherpa-onnx"

    // Same thread count as the asr-bench measurements (4 threads, CPU).
    const val NUM_THREADS = 4

    data class DecodeResult(
        val ok: Boolean,
        val model: String,
        val text: String,
        val elapsedMs: Long,
        val loadMs: Long,
        val error: String?,
        val errorKind: String?,
        val hint: String?,
    )

    private val lock = Any()

    // SenseVoice recognizers cached per language (language is baked into the
    // model config, so each distinct language needs its own recognizer).
    private val svByLang = ConcurrentHashMap<String, OfflineRecognizer>()

    @Volatile
    private var qwen: OfflineRecognizer? = null

    @Volatile
    private var svLoadMs: Long = -1

    @Volatile
    private var qwenLoadMs: Long = -1

    @Volatile
    private var svError: String? = null

    @Volatile
    private var qwenError: String? = null

    /**
     * Returns "sensevoice" or "qwen3"; unknown/blank input maps to the default
     * (blank only). "auto" is intentionally rejected: the plugin's first
     * version selects a model explicitly.
     */
    fun normalizeModel(raw: String?): String? {
        return when (raw?.trim()?.lowercase().orEmpty()) {
            "", "default", "sensevoice", "sense-voice", "sv" -> SENSEVOICE
            "qwen3", "qwen-3", "qwen" -> QWEN3
            else -> null
        }
    }

    private val SENSEVOICE_LANGS = setOf("auto", "zh", "en", "ja", "ko", "yue")

    /** Maps an OpenAI-style language code (zh, zh-CN, yue, ...) to a SenseVoice language; unknown -> auto. */
    fun normalizeSenseVoiceLanguage(raw: String?): String {
        val s = raw?.trim()?.lowercase().orEmpty().substringBefore('-')
        return if (s in SENSEVOICE_LANGS) s else "auto"
    }

    /**
     * Maps an OpenAI-style model id to a local model. Plain aliases work; any
     * id containing "qwen" routes to Qwen3-ASR and any id containing
     * "sensevoice" to SenseVoice (e.g. SiliconFlow's
     * "FunAudioLLM/SenseVoiceSmall"). Blank -> default. Unknown -> null.
     */
    fun normalizeOpenAiModel(raw: String?): String? {
        val s = raw?.trim()?.lowercase().orEmpty()
        if (s.isEmpty()) return DEFAULT_MODEL
        normalizeModel(s)?.let { return it }
        return when {
            s.contains("qwen") -> QWEN3
            s.contains("sensevoice") || s.contains("sense-voice") -> SENSEVOICE
            else -> null
        }
    }

    fun modelRoot(ctx: Context): File = File(ctx.filesDir, "models")

    private fun missingFiles(ctx: Context, model: String): List<String> {
        val rel = when (model) {
            SENSEVOICE -> listOf(
                "sensevoice/model.int8.onnx",
                "sensevoice/tokens.txt",
            )
            QWEN3 -> listOf(
                "qwen3/conv_frontend.onnx",
                "qwen3/encoder.int8.onnx",
                "qwen3/decoder.int8.onnx",
                "qwen3/tokenizer/vocab.json",
                "qwen3/tokenizer/merges.txt",
                "qwen3/tokenizer/tokenizer_config.json",
            )
            else -> emptyList()
        }
        val root = modelRoot(ctx)
        return rel.filterNot { File(root, it).isFile }
    }

    fun status(ctx: Context): JSONObject {
        val obj = JSONObject()
        obj.put("engine", ENGINE)
        obj.put("defaultModel", DEFAULT_MODEL)
        obj.put("threads", NUM_THREADS)
        obj.put("modelDir", modelRoot(ctx).absolutePath)
        val arr = JSONArray()
        for (name in MODELS) {
            val missing = missingFiles(ctx, name)
            val loaded = if (name == SENSEVOICE) svByLang.isNotEmpty() else qwen != null
            val loadMs = if (name == SENSEVOICE) svLoadMs else qwenLoadMs
            val err = if (name == SENSEVOICE) svError else qwenError
            val o = JSONObject()
            o.put("name", name)
            o.put("available", missing.isEmpty())
            o.put("loaded", loaded)
            o.put("loadMs", if (loadMs >= 0) loadMs else JSONObject.NULL)
            o.put("error", err ?: JSONObject.NULL)
            o.put("itn", name == SENSEVOICE)
            if (missing.isNotEmpty()) o.put("missing", JSONArray(missing))
            arr.put(o)
        }
        obj.put("models", arr)
        return obj
    }

    /**
     * Best-effort warmup of the default model. Returns null on success or an
     * error string; never throws.
     */
    fun warmUp(ctx: Context): String? {
        return try {
            synchronized(lock) { ensureRecognizer(ctx, SENSEVOICE, "auto") }
            null
        } catch (t: Throwable) {
            t.message ?: t.toString()
        }
    }

    /**
     * Decodes 16 kHz mono 16-bit little-endian PCM. The caller (VoiceBox)
     * already serializes TTS and ASR on the phone.
     */
    fun decode(ctx: Context, model: String, pcm16k: ByteArray, language: String = "auto"): DecodeResult {
        return synchronized(lock) {
            val rec: OfflineRecognizer
            val loadedNowMs: Long
            try {
                val (r, ms) = ensureRecognizer(ctx, model, language)
                rec = r
                loadedNowMs = ms
            } catch (t: Throwable) {
                val msg = t.message ?: t.toString()
                return@synchronized DecodeResult(
                    ok = false,
                    model = model,
                    text = "",
                    elapsedMs = 0,
                    loadMs = 0,
                    error = msg,
                    errorKind = if (msg.contains("model files missing")) "model_missing" else "load_failed",
                    hint = "Deploy the model files under ${modelRoot(ctx)} (see README).",
                )
            }

            val samples = pcm16LeToFloat(pcm16k)
            if (samples.isEmpty()) {
                return@synchronized DecodeResult(
                    ok = false, model = model, text = "", elapsedMs = 0, loadMs = loadedNowMs,
                    error = "empty audio", errorKind = "empty_audio", hint = null,
                )
            }

            val t0 = SystemClock.elapsedRealtime()
            try {
                val stream = rec.createStream()
                try {
                    stream.acceptWaveform(samples, 16000)
                    rec.decode(stream)
                    val text = rec.getResult(stream).text.trim()
                    DecodeResult(
                        ok = true,
                        model = model,
                        text = text,
                        elapsedMs = SystemClock.elapsedRealtime() - t0,
                        loadMs = loadedNowMs,
                        error = null,
                        errorKind = null,
                        hint = null,
                    )
                } finally {
                    stream.release()
                }
            } catch (t: Throwable) {
                DecodeResult(
                    ok = false,
                    model = model,
                    text = "",
                    elapsedMs = SystemClock.elapsedRealtime() - t0,
                    loadMs = loadedNowMs,
                    error = t.message ?: t.toString(),
                    errorKind = "decode_failed",
                    hint = null,
                )
            }
        }
    }

    /** Creates the recognizer if needed. Returns (recognizer, loadTimeIfLoadedNow). */
    private fun ensureRecognizer(ctx: Context, model: String, language: String = "auto"): Pair<OfflineRecognizer, Long> {
        return when (model) {
            SENSEVOICE -> {
                val lang = normalizeSenseVoiceLanguage(language)
                svByLang[lang]?.let { return it to 0L }
                val missing = missingFiles(ctx, SENSEVOICE)
                if (missing.isNotEmpty()) {
                    val msg = "SenseVoice model files missing under ${modelRoot(ctx)}: ${missing.joinToString()}"
                    svError = msg
                    throw IllegalStateException(msg)
                }
                val root = modelRoot(ctx)
                val cfg = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80, dither = 0.0f),
                    modelConfig = OfflineModelConfig(
                        senseVoice = OfflineSenseVoiceModelConfig(
                            model = File(root, "sensevoice/model.int8.onnx").absolutePath,
                            language = lang,
                            useInverseTextNormalization = true,
                        ),
                        tokens = File(root, "sensevoice/tokens.txt").absolutePath,
                        numThreads = NUM_THREADS,
                        debug = false,
                        // nova7 (Kirin 985): NNAPI routes supported ops to the
                        // Da Vinci NPU; sherpa-onnx falls back to CPU per-subgraph.
                        provider = "nnapi",
                    ),
                )
                val t0 = SystemClock.elapsedRealtime()
                try {
                    val r = OfflineRecognizer(null, cfg)
                    val ms = SystemClock.elapsedRealtime() - t0
                    svByLang[lang] = r
                    svLoadMs = ms
                    svError = null
                    VoiceBox.log("asr: SenseVoice($lang) loaded in ${ms}ms (threads=$NUM_THREADS)")
                    r to ms
                } catch (t: Throwable) {
                    svError = t.message ?: t.toString()
                    throw IllegalStateException("SenseVoice load failed: ${t.message ?: t}", t)
                }
            }

            QWEN3 -> {
                qwen?.let { return it to 0L }
                val missing = missingFiles(ctx, QWEN3)
                if (missing.isNotEmpty()) {
                    val msg = "Qwen3 model files missing under ${modelRoot(ctx)}: ${missing.joinToString()}"
                    qwenError = msg
                    throw IllegalStateException(msg)
                }
                val root = modelRoot(ctx)
                val qdir = File(root, "qwen3")
                val cfg = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 128, dither = 0.0f),
                    modelConfig = OfflineModelConfig(
                        qwen3Asr = OfflineQwen3AsrModelConfig(
                            convFrontend = File(qdir, "conv_frontend.onnx").absolutePath,
                            encoder = File(qdir, "encoder.int8.onnx").absolutePath,
                            decoder = File(qdir, "decoder.int8.onnx").absolutePath,
                            tokenizer = File(qdir, "tokenizer").absolutePath,
                            maxTotalLen = 1024,
                            maxNewTokens = 512,
                            temperature = 1e-6f,
                            topP = 0.8f,
                            seed = 42,
                        ),
                        numThreads = NUM_THREADS,
                        debug = false,
                        provider = "nnapi",
                    ),
                )
                val t0 = SystemClock.elapsedRealtime()
                try {
                    val r = OfflineRecognizer(null, cfg)
                    val ms = SystemClock.elapsedRealtime() - t0
                    qwen = r
                    qwenLoadMs = ms
                    qwenError = null
                    VoiceBox.log("asr: Qwen3 loaded in ${ms}ms (threads=$NUM_THREADS)")
                    r to ms
                } catch (t: Throwable) {
                    qwenError = t.message ?: t.toString()
                    throw IllegalStateException("Qwen3 load failed: ${t.message ?: t}", t)
                }
            }

            else -> throw IllegalArgumentException("unknown model: $model")
        }
    }

    /** 16-bit little-endian PCM -> normalized floats in [-1, 1). */
    private fun pcm16LeToFloat(pcm: ByteArray): FloatArray {
        val n = pcm.size / 2
        val out = FloatArray(n)
        for (i in 0 until n) {
            val lo = pcm[2 * i].toInt() and 0xFF
            val hi = pcm[2 * i + 1].toInt() shl 8
            out[i] = ((hi or lo).toShort()).toFloat() / 32768f
        }
        return out
    }
}
