// VoiceBox server for the device's Android chroot (nova7 / Kirin 985):
// sherpa-onnx ASR (SenseVoice / Qwen3, NNAPI -> Da Vinci NPU) + MeloTTS zh_en.
// OpenAI-compatible HTTP API on :8686, mirroring the Android VoiceBox app.
#include <arpa/inet.h>
#include <cmath>
#include <cstring>
#include <dirent.h>
#include <netinet/in.h>
#include <pthread.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>

#include <chrono>

#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <map>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#include "sherpa-onnx/c-api/c-api.h"

// runtime configuration (loaded from config file in main(); env vars override).
// See config/voicebox.conf in the project — keys are the same as the env names.
static const char *MODEL_DIR = "/opt/voicebox-server/models";
static const char *MELO_DIR = "/opt/voicebox-server/melo";
static const char *TOKEN = nullptr;
static const char *PROVIDER = "nnapi";
static int DEBUG = 0;
static int THREADS = 4;
static const char *CONFIG_PATH = "/opt/voicebox-server/voicebox.conf";

static std::map<std::string, std::string> g_conf;

static std::string conf_trim(const std::string &x) {
    size_t a = x.find_first_not_of(" \t\r\n");
    if (a == std::string::npos) return "";
    size_t b = x.find_last_not_of(" \t\r\n");
    return x.substr(a, b - a + 1);
}

// simple KEY=VALUE config file ('#' comments and blank lines allowed)
static void load_config_file() {
    if (const char *p = getenv("VOICEBOX_CONFIG")) if (*p) CONFIG_PATH = p;
    std::ifstream f(CONFIG_PATH);
    if (!f) { fprintf(stderr, "[voicebox] config: %s not readable (using env/defaults)\n", CONFIG_PATH); return; }
    std::string line;
    while (std::getline(f, line)) {
        line = conf_trim(line);
        if (line.empty() || line[0] == '#') continue;
        size_t eq = line.find('=');
        if (eq == std::string::npos) continue;
        g_conf[conf_trim(line.substr(0, eq))] = conf_trim(line.substr(eq + 1));
    }
}

static std::string conf_get(const char *key, const char *def) {
    if (const char *e = getenv(key)) if (*e) return e;
    auto it = g_conf.find(key);
    if (it != g_conf.end() && !it->second.empty()) return it->second;
    return def ? def : "";
}

static void init_config() {
    load_config_file();
    static std::string s_model = conf_get("VOICEBOX_MODELS", "/opt/voicebox-server/models");
    static std::string s_melo  = conf_get("VOICEBOX_MELO", "/opt/voicebox-server/melo");
    static std::string s_token = conf_get("VOICEBOX_TOKEN", "");
    static std::string s_prov  = conf_get("VOICEBOX_PROVIDER", "nnapi");
    MODEL_DIR = s_model.c_str();
    MELO_DIR  = s_melo.c_str();
    TOKEN     = s_token.empty() ? nullptr : s_token.c_str();
    PROVIDER  = s_prov.c_str();
    DEBUG     = atoi(conf_get("VOICEBOX_DEBUG", "0").c_str());
    THREADS   = atoi(conf_get("VOICEBOX_THREADS", "4").c_str());
    fprintf(stderr, "[voicebox] config: %s provider=%s threads=%d token=%s\n",
            CONFIG_PATH, PROVIDER, THREADS, TOKEN ? "(set)" : "(none)");
}

static std::mutex g_lock; // serializes recognizer/TTS work like the Android deviceLock

// ---------------------------------------------------------------- utils

static std::string read_file(const std::string &p) {
    std::ifstream f(p, std::ios::binary);
    std::ostringstream ss;
    ss << f.rdbuf();
    return ss.str();
}

static std::string json_escape(const std::string &s) {
    std::string o;
    for (char c : s) {
        switch (c) {
            case '"': o += "\\\""; break;
            case '\\': o += "\\\\"; break;
            case '\n': o += "\\n"; break;
            case '\r': o += "\\r"; break;
            case '\t': o += "\\t"; break;
            default:
                if ((unsigned char)c < 0x20) {
                    char b[8];
                    snprintf(b, sizeof(b), "\\u%04x", c);
                    o += b;
                } else o += c;
        }
    }
    return o;
}

// ---------------------------------------------------------------- WAV

struct WavInfo { int fmt = 0, ch = 0, rate = 0, bits = 0; };

static bool wav_parse(const std::string &in, WavInfo &info, std::vector<short> &samples) {
    if (in.size() < 12) return false;
    if (in.compare(0, 4, "RIFF") != 0 || in.compare(8, 4, "WAVE") != 0) return false;
    size_t pos = 12;
    bool fmt_found = false;
    long data_off = -1, data_len = 0;
    while (pos + 8 <= in.size()) {
        std::string id = in.substr(pos, 4);
        int len_raw;
        memcpy(&len_raw, in.data() + pos + 4, 4);
        long len = len_raw < 0 ? (long)in.size() - pos - 8 : len_raw; // streaming wav: 0xFFFFFFFF -> EOF
        long body = pos + 8;
        if (id == "fmt " && len >= 16) {
            memcpy(&info.fmt, in.data() + body, 2);
            memcpy(&info.ch, in.data() + body + 2, 2);
            memcpy(&info.rate, in.data() + body + 4, 4);
            memcpy(&info.bits, in.data() + body + 14, 2);
            fmt_found = true;
        } else if (id == "data" && data_off < 0) {
            data_off = body;
            data_len = std::min<long>(len, (long)in.size() - body);
        }
        pos = body + len + (len & 1);
    }
    if (!fmt_found || data_off < 0) return false;
    if (info.fmt != 1 || info.bits != 16 || info.ch < 1 || info.ch > 2) return false;
    long n = data_len / 2;
    samples.resize(n);
    for (long i = 0; i < n; i++) {
        short s;
        memcpy(&s, in.data() + data_off + i * 2, 2);
        samples[i] = s;
    }
    return true;
}

static std::vector<short> resample(const std::vector<short> &in, int from, int to) {
    if (from <= 0 || in.empty() || from == to) return in;
    double ratio = (double)from / to;
    size_t out_len = std::max<size_t>(1, in.size() / ratio);
    std::vector<short> out(out_len);
    for (size_t i = 0; i < out_len; i++) {
        double sp = i * ratio;
        size_t idx = (size_t)sp;
        float frac = (float)(sp - idx);
        int a = in[idx];
        int b = idx + 1 < in.size() ? in[idx + 1] : a;
        out[i] = (short)(a + (b - a) * frac);
    }
    return out;
}

// pcm16 (any rate/ch) -> 16k mono float samples
static std::vector<float> to_pcm16k_mono(const std::string &bytes, const std::string &format) {
    bool looks_wav = bytes.size() >= 12 && bytes.compare(0, 4, "RIFF") == 0 && bytes.compare(8, 4, "WAVE") == 0;
    std::vector<short> raw;
    WavInfo wi;
    if (looks_wav || format == "wav") {
        if (!wav_parse(bytes, wi, raw)) throw std::string("wav parse failed (need 16-bit PCM wav)");
        if (wi.ch == 2) {
            std::vector<short> m(raw.size() / 2);
            for (size_t i = 0; i < m.size(); i++) m[i] = (short)((raw[2 * i] + raw[2 * i + 1]) / 2);
            raw = m;
        }
        raw = resample(raw, wi.rate, 16000);
    } else {
        // raw 16k mono s16le
        raw.resize(bytes.size() / 2);
        for (size_t i = 0; i < raw.size(); i++) memcpy(&raw[i], bytes.data() + i * 2, 2);
    }
    std::vector<float> f(raw.size());
    for (size_t i = 0; i < raw.size(); i++) f[i] = raw[i] / 32768.0f;
    return f;
}

static std::string wav_encode(const float *samples, int n, int rate) {
    std::string out;
    unsigned int data_len = (unsigned int)(n * 2);
    out.append("RIFF", 4);
    unsigned int riff = 36 + data_len;
    out.append((char *)&riff, 4);
    out.append("WAVE", 4);
    out.append("fmt ", 4);
    unsigned int fmt_size = 16;
    out.append((char *)&fmt_size, 4);
    unsigned short audio_format = 1, channels = 1, block_align = 2, bits = 16;
    unsigned int sample_rate = (unsigned int)rate;
    unsigned int byte_rate = (unsigned int)(rate * 2);
    out.append((char *)&audio_format, 2);
    out.append((char *)&channels, 2);
    out.append((char *)&sample_rate, 4);
    out.append((char *)&byte_rate, 4);
    out.append((char *)&block_align, 2);
    out.append((char *)&bits, 2);
    out.append("data", 4);
    out.append((char *)&data_len, 4);
    for (int i = 0; i < n; i++) {
        float v = samples[i] * 32767.0f;
        if (v > 32767) v = 32767;
        if (v < -32768) v = -32768;
        short s = (short)v;
        out.append((char *)&s, 2);
    }
    return out;
}

// ---------------------------------------------------------------- multipart

struct MPart { std::string name, filename, ctype, data; };

static std::vector<MPart> parse_multipart(const std::string &body, const std::string &ctype) {
    size_t bp = ctype.find("boundary=");
    if (bp == std::string::npos) throw std::string("no boundary");
    std::string boundary = ctype.substr(bp + 9);
    size_t q = boundary.find('"');
    if (q != std::string::npos) boundary = boundary.substr(q + 1, boundary.find('"', q + 1) - q - 1);
    else { size_t sc = boundary.find(';'); if (sc != std::string::npos) boundary = boundary.substr(0, sc); }
    std::string delim = "--" + boundary;
    std::vector<MPart> parts;
    size_t pos = body.find(delim);
    while (pos != std::string::npos) {
        size_t start = pos + delim.size();
        if (start + 1 < body.size() && body[start] == '-' && body[start + 1] == '-') break;
        if (start < body.size() && body[start] == '\r') start += 2;
        else if (start < body.size() && body[start] == '\n') start += 1;
        size_t next = body.find(delim, start);
        if (next == std::string::npos) break;
        size_t end = next;
        if (end > start && body[end - 1] == '\n') end--;
        if (end > start && body[end - 1] == '\r') end--;
        size_t hs = body.find("\r\n\r\n", start);
        size_t hs2 = body.find("\n\n", start);
        size_t data_start;
        if (hs != std::string::npos && hs < end && (hs2 == std::string::npos || hs <= hs2)) data_start = hs + 4;
        else if (hs2 != std::string::npos && hs2 < end) data_start = hs2 + 2;
        else throw std::string("multipart part missing header terminator");
        std::string headers = body.substr(start, data_start - start);
        MPart p;
        std::istringstream hl(headers);
        std::string line;
        while (std::getline(hl, line)) {
            if (!line.empty() && line.back() == '\r') line.pop_back();
            std::string lower = line;
            for (auto &c : lower) c = tolower(c);
            if (lower.compare(0, 19, "content-disposition") == 0) {
                size_t npos = line.find("name=\"");
                if (npos != std::string::npos) {
                    p.name = line.substr(npos + 6, line.find('"', npos + 6) - npos - 6);
                }
                size_t fpos = line.find("filename=\"");
                if (fpos != std::string::npos) {
                    p.filename = line.substr(fpos + 10, line.find('"', fpos + 10) - fpos - 10);
                }
            } else if (lower.compare(0, 12, "content-type") == 0) {
                p.ctype = line.substr(line.find(':') + 1);
                size_t sp = p.ctype.find(' ');
                if (sp != std::string::npos) p.ctype = p.ctype.substr(0, sp);
            }
        }
        p.data = body.substr(data_start, end - data_start);
        parts.push_back(p);
        pos = next;
    }
    return parts;
}

// ---------------------------------------------------------------- engines

struct AsrEng {
    const SherpaOnnxOfflineRecognizer *rec = nullptr;
    long load_ms = 0;
};

static std::map<std::string, AsrEng> g_asr;

static std::string norm_lang(const std::string &raw) {
    std::string s = raw;
    for (auto &c : s) c = tolower(c);
    size_t dash = s.find('-');
    if (dash != std::string::npos) s = s.substr(0, dash);
    if (s == "zh" || s == "en" || s == "ja" || s == "ko" || s == "yue" || s == "auto" || s.empty()) return s.empty() ? "auto" : s;
    return "auto";
}

static std::string norm_model(const std::string &raw) {
    std::string s = raw;
    for (auto &c : s) c = tolower(c);
    if (s.empty()) return "sensevoice";
    if (s == "sensevoice" || s == "sense-voice" || s == "sv" || s == "default") return "sensevoice";
    if (s == "qwen3" || s == "qwen-3" || s == "qwen") return "qwen3";
    if (s.find("qwen") != std::string::npos) return "qwen3";
    if (s.find("sensevoice") != std::string::npos || s.find("sense-voice") != std::string::npos) return "sensevoice";
    return "";
}

static const SherpaOnnxOfflineRecognizer *ensure_asr(const std::string &model, const std::string &lang) {
    std::string key = model + ":" + (model == "sensevoice" ? norm_lang(lang) : "auto");
    auto it = g_asr.find(key);
    if (it != g_asr.end()) return it->second.rec;

    std::string root = std::string(MODEL_DIR) + "/" + model;
    // Keep the path strings alive until SherpaOnnxCreateOfflineRecognizer
    // returns: the C config only stores raw const char* pointers.
    std::string p_model = root + "/model.int8.onnx";
    std::string p_tokens = root + "/tokens.txt";
    std::string p_conv = root + "/conv_frontend.onnx";
    std::string p_encoder = root + "/encoder.int8.onnx";
    std::string p_decoder = root + "/decoder.int8.onnx";
    std::string p_tokenizer = root + "/tokenizer";
    std::string sv_lang = norm_lang(lang);
    SherpaOnnxOfflineRecognizerConfig cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.feat_config.sample_rate = 16000;
    cfg.feat_config.feature_dim = model == "sensevoice" ? 80 : 128;
    cfg.model_config.num_threads = THREADS;
    cfg.model_config.debug = DEBUG;
    cfg.model_config.provider = PROVIDER;
    if (model == "sensevoice") {
        cfg.model_config.sense_voice.model = p_model.c_str();
        cfg.model_config.sense_voice.language = sv_lang.c_str();
        cfg.model_config.sense_voice.use_itn = 1;
        cfg.model_config.tokens = p_tokens.c_str();
    } else {
        cfg.model_config.qwen3_asr.conv_frontend = p_conv.c_str();
        cfg.model_config.qwen3_asr.encoder = p_encoder.c_str();
        cfg.model_config.qwen3_asr.decoder = p_decoder.c_str();
        cfg.model_config.qwen3_asr.tokenizer = p_tokenizer.c_str();
        cfg.model_config.qwen3_asr.max_total_len = 1024;
        cfg.model_config.qwen3_asr.max_new_tokens = 512;
        cfg.model_config.qwen3_asr.temperature = 1e-6f;
        cfg.model_config.qwen3_asr.top_p = 0.8f;
        cfg.model_config.qwen3_asr.seed = 42;
        // Qwen3 uses the tokenizer dir; no separate tokens.txt (mirrors the Android app).
    }
    long t0 = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
    const SherpaOnnxOfflineRecognizer *rec = SherpaOnnxCreateOfflineRecognizer(&cfg);
    long ms = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now().time_since_epoch()).count() - t0;
    if (!rec) throw std::string("recognizer create failed for " + key);
    fprintf(stderr, "[voicebox] loaded %s in %ldms provider=%s\n", key.c_str(), ms, PROVIDER);
    g_asr[key] = {rec, ms};
    return rec;
}

struct DecodeOut { bool ok = false; std::string text, error; long elapsed_ms = 0; };

static DecodeOut asr_decode(const std::string &model, const std::string &lang, const std::vector<float> &pcm) {
    DecodeOut out;
    const SherpaOnnxOfflineRecognizer *rec;
    try {
        rec = ensure_asr(model, lang);
    } catch (const std::string &e) {
        out.error = e;
        return out;
    }
    long t0 = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
    const SherpaOnnxOfflineStream *stream = SherpaOnnxCreateOfflineStream(rec);
    SherpaOnnxAcceptWaveformOffline(stream, 16000, pcm.data(), (int)pcm.size());
    SherpaOnnxDecodeOfflineStream(rec, stream);
    const SherpaOnnxOfflineRecognizerResult *res = SherpaOnnxGetOfflineStreamResult(stream);
    out.text = (res && res->text) ? res->text : "";
    SherpaOnnxDestroyOfflineRecognizerResult(res);
    SherpaOnnxDestroyOfflineStream(stream);
    out.elapsed_ms = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now().time_since_epoch()).count() - t0;
    out.ok = true;
    return out;
}

static const SherpaOnnxOfflineTts *ensure_tts() {
    static const SherpaOnnxOfflineTts *tts = nullptr;
    static std::once_flag once;
    std::call_once(once, [] {
        // Path strings must outlive the SherpaOnnxCreateOfflineTts call.
        std::string p_model = std::string(MELO_DIR) + "/model.int8.onnx";
        std::string p_lexicon = std::string(MELO_DIR) + "/lexicon.txt";
        std::string p_tokens = std::string(MELO_DIR) + "/tokens.txt";
        std::string p_rules = std::string(MELO_DIR) + "/phone.fst," + MELO_DIR + "/date.fst," + MELO_DIR + "/number.fst";
        SherpaOnnxOfflineTtsConfig cfg;
        memset(&cfg, 0, sizeof(cfg));
        cfg.model.vits.model = p_model.c_str();
        cfg.model.vits.lexicon = p_lexicon.c_str();
        cfg.model.vits.tokens = p_tokens.c_str();
        cfg.model.num_threads = THREADS;
        cfg.model.debug = DEBUG;
        cfg.model.provider = PROVIDER;
        cfg.rule_fsts = p_rules.c_str();
        cfg.max_num_sentences = 2;
        tts = SherpaOnnxCreateOfflineTts(&cfg);
        fprintf(stderr, "[voicebox] melo tts %s provider=%s\n", tts ? "created" : "CREATE FAILED", PROVIDER);
    });
    return tts;
}

// ---------------------------------------------------------------- http

struct Req {
    std::string method, uri, query, body, ctype;
    std::map<std::string, std::string> headers;
};

static std::string url_decode(const std::string &s) {
    std::string o;
    for (size_t i = 0; i < s.size(); i++) {
        if (s[i] == '+' && o.find('%') == std::string::npos) o += ' ';
        else if (s[i] == '%' && i + 2 < s.size()) {
            o += (char)strtol(s.substr(i + 1, 2).c_str(), nullptr, 16);
            i += 2;
        } else o += s[i];
    }
    return o;
}

struct Resp {
    int status = 200;
    std::string ctype = "application/json; charset=utf-8";
    std::string body;
};

static Resp openai_err(int status, const std::string &msg, const char *type, const char *code = nullptr) {
    Resp r;
    r.status = status;
    r.body = "{\"error\":{\"message\":\"" + json_escape(msg) + "\",\"type\":\"" + type + "\",\"param\":null,\"code\":" +
             (code ? "\"" + std::string(code) + "\"" : "null") + "}}";
    return r;
}

// ---------------------------------------------------- Android app TTS bridge (8686)
// The system TTS engine (com.huawei.hiai) is only reachable through the Android
// VoiceBox app on :8686. This server proxies /v1/audio/speech to it and keeps
// the app alive with a watchdog (restart via `cmd activity start-foreground-service`).
static bool http_request(int port, const std::string &method, const std::string &path,
                         const std::string &body, const std::string &ctype,
                         const std::string &auth, int &status, std::string &resp_body,
                         std::string &resp_ctype, int timeout_sec = 120) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return false;
    struct timeval tv { timeout_sec, 0 };
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    struct sockaddr_in a {};
    a.sin_family = AF_INET;
    a.sin_port = htons(port);
    a.sin_addr.s_addr = inet_addr("127.0.0.1");
    if (connect(fd, (struct sockaddr *)&a, sizeof(a)) < 0) { close(fd); return false; }
    std::ostringstream rq;
    rq << method << " " << path << " HTTP/1.1\r\nHost: 127.0.0.1:" << port << "\r\nConnection: close\r\n";
    if (!ctype.empty()) rq << "Content-Type: " << ctype << "\r\n";
    if (!auth.empty()) rq << "Authorization: " << auth << "\r\n";
    if (!body.empty() || method == "POST") rq << "Content-Length: " << body.size() << "\r\n";
    rq << "\r\n" << body;
    std::string s = rq.str();
    size_t off = 0;
    while (off < s.size()) {
        ssize_t w = write(fd, s.data() + off, s.size() - off);
        if (w <= 0) { close(fd); return false; }
        off += (size_t)w;
    }
    std::string resp;
    char buf[65536];
    for (;;) {
        ssize_t n = read(fd, buf, sizeof(buf));
        if (n > 0) resp.append(buf, (size_t)n);
        else if (n == 0) break;
        else { close(fd); return false; }
    }
    close(fd);
    size_t he = resp.find("\r\n\r\n");
    if (he == std::string::npos) return false;
    std::string head = resp.substr(0, he);
    resp_body = resp.substr(he + 4);
    {
        std::istringstream ls(head);
        std::string line;
        std::getline(ls, line);
        size_t sp = line.find(' ');
        status = (sp == std::string::npos) ? 0 : atoi(line.c_str() + sp + 1);
    }
    resp_ctype = "application/octet-stream";
    {
        std::string lower;
        lower.reserve(head.size());
        for (char c : head) lower.push_back((char)tolower((unsigned char)c));
        size_t p = lower.find("\ncontent-type:");
        if (p == std::string::npos && lower.compare(0, 13, "content-type:") == 0) p = 0;
        if (p != std::string::npos) {
            size_t e = lower.find("\r\n", p == 0 ? 0 : p + 1);
            std::string line = head.substr(p == 0 ? 13 : p + 14, (e == std::string::npos ? head.size() : e) - (p == 0 ? 13 : p + 14));
            size_t b = line.find_first_not_of(" \t");
            if (b != std::string::npos) resp_ctype = line.substr(b);
        }
    }
    return true;
}

static void start_android_app() {
    std::string cmd = "A=/proc/1/root; LD_LIBRARY_PATH=/opt/bionic:$A/system/lib64:$A/vendor/lib64 "
                      "/opt/bionic/linker64 $A/system/bin/cmd activity start-foreground-service --user 0 "
                      "-n com.voicebox.app/.VoiceBoxService";
    if (TOKEN && *TOKEN) cmd += std::string(" -e token ") + TOKEN;
    cmd += " >/dev/null 2>&1";
    int rc = system(cmd.c_str());
    fprintf(stderr, "[voicebox] start android VoiceBox app (rc=%d)\n", rc);
}

static bool app_health() {
    int st = 0; std::string b, ct;
    if (!http_request(8686, "GET", "/health", "", "", "", st, b, ct, 2)) return false;
    return st == 200;
}

// Make sure the Android TTS app answers; start it if it is down.
static bool ensure_app(int timeout_sec = 15) {
    if (app_health()) return true;
    fprintf(stderr, "[voicebox] 8686 not reachable - starting android app\n");
    start_android_app();
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(timeout_sec);
    while (std::chrono::steady_clock::now() < deadline) {
        std::this_thread::sleep_for(std::chrono::milliseconds(300));
        if (app_health()) { fprintf(stderr, "[voicebox] 8686 is back\n"); return true; }
    }
    return false;
}

static void watchdog_loop() {
    auto last_attempt = std::chrono::steady_clock::time_point{};
    for (;;) {
        std::this_thread::sleep_for(std::chrono::seconds(5));
        if (app_health()) continue;
        auto now = std::chrono::steady_clock::now();
        if (now - last_attempt < std::chrono::seconds(20)) continue;
        last_attempt = now;
        fprintf(stderr, "[voicebox] watchdog: 8686 health check failed - restarting android app\n");
        start_android_app();
    }
}

static Resp handle_speech(const Req &req) {
    if (!ensure_app(15)) return openai_err(503, "android TTS app (8686) is not available", "server_error");
    int st = 0; std::string body, ct;
    std::string auth = (TOKEN && *TOKEN) ? std::string("Bearer ") + TOKEN : "";
    std::string rct = req.ctype.empty() ? "application/json" : req.ctype;
    if (!http_request(8686, "POST", "/v1/audio/speech", req.body, rct, auth, st, body, ct, 180))
        return openai_err(502, "failed to reach android TTS app on 8686", "server_error");
    Resp r;
    r.status = st;
    r.ctype = ct.empty() ? "application/octet-stream" : ct;
    r.body = body;
    return r;
}

static Resp handle_transcriptions_gpu(const Req &req) {
    if (!ensure_app(15)) return openai_err(503, "android GPU ASR app (8686) is not available", "server_error");
    int st = 0; std::string body, ct;
    std::string auth = (TOKEN && *TOKEN) ? std::string("Bearer ") + TOKEN : "";
    if (!http_request(8686, "POST", "/v1/audio/transcriptions", req.body, req.ctype, auth, st, body, ct, 300))
        return openai_err(502, "failed to reach android GPU ASR app on 8686", "server_error");
    Resp r;
    r.status = st;
    r.ctype = ct.empty() ? "application/json; charset=utf-8" : ct;
    r.body = body;
    return r;
}

static std::string form_field(const std::string &body, const std::string &name) {
    // application/x-www-form-urlencoded
    std::string key = name + "=";
    size_t p = body.find(key);
    if (p == std::string::npos) return "";
    size_t e = body.find('&', p);
    return url_decode(body.substr(p + key.size(), e == std::string::npos ? std::string::npos : e - p - key.size()));
}

static Resp handle_transcriptions(const Req &req) {
    if (req.ctype.find("multipart/form-data") == std::string::npos) {
        // tolerate form-urlencoded with url-less file fallback: require multipart
        return openai_err(400, "Content-Type must be multipart/form-data", "invalid_request_error");
    }
    std::vector<MPart> parts;
    try {
        parts = parse_multipart(req.body, req.ctype);
    } catch (const std::string &e) {
        return openai_err(400, "multipart parse failed: " + e, "invalid_request_error");
    }
    const MPart *file = nullptr, *model = nullptr, *lang = nullptr, *fmt = nullptr;
    for (auto &p : parts) {
        if (p.name == "file") file = &p;
        else if (p.name == "model") model = &p;
        else if (p.name == "language") lang = &p;
        else if (p.name == "response_format") fmt = &p;
    }
    if (!file || file->data.empty()) return openai_err(400, "missing required multipart field 'file'", "invalid_request_error", "missing_file");
    std::string m = norm_model(model ? model->data : "");
    if (m.empty()) return openai_err(400, "unsupported model '" + json_escape(model ? model->data : "") + "'; VoiceBox serves sensevoice / qwen3 (ids containing 'sensevoice' or 'qwen')", "invalid_request_error", "model_not_found");
    std::string language = norm_lang(lang ? lang->data : "");
    std::string rfmt = fmt ? fmt->data : "json";
    for (auto &c : rfmt) c = tolower(c);

    std::vector<float> pcm;
    try {
        pcm = to_pcm16k_mono(file->data, "auto");
    } catch (const std::string &e) {
        return openai_err(400, e, "invalid_request_error");
    }
    if (pcm.empty()) {
        Resp r;
        r.body = "{\"task\":\"transcribe\",\"language\":\"" + (language != "auto" ? language : std::string("unknown")) + "\",\"duration\":0.0,\"text\":\"\"}";
        return r;
    }
    DecodeOut out;
    {
        std::lock_guard<std::mutex> lk(g_lock);
        try {
            out = asr_decode(m, language, pcm);
        } catch (const std::string &e) {
            return openai_err(500, e, "server_error");
        }
    }
    if (!out.ok) return openai_err(500, out.error, "server_error");
    double dur = std::round(pcm.size() / 16000.0 * 100) / 100.0;
    if (rfmt == "text") {
        Resp r;
        r.ctype = "text/plain; charset=utf-8";
        r.body = out.text;
        return r;
    }
    Resp r;
    r.body = "{\"task\":\"transcribe\",\"language\":\"" + (m == "sensevoice" && language != "auto" ? language : std::string("unknown")) +
             "\",\"duration\":" + std::to_string(dur) + ",\"text\":\"" + json_escape(out.text) + "\"}";
    return r;
}

static Resp handle_tts(const Req &req) {
    std::string text, lang = "zh";
    if (req.ctype.find("json") != std::string::npos) {
        // minimal JSON field extraction
        size_t t = req.body.find("\"text\"");
        if (t != std::string::npos) {
            size_t qs = req.body.find('"', req.body.find(':', t) + 1);
            size_t qe = req.body.find('"', qs + 1);
            if (qs != std::string::npos && qe != std::string::npos) text = req.body.substr(qs + 1, qe - qs - 1);
        }
        size_t l = req.body.find("\"lang\"");
        if (l != std::string::npos) {
            size_t qs = req.body.find('"', req.body.find(':', l) + 1);
            size_t qe = req.body.find('"', qs + 1);
            if (qs != std::string::npos && qe != std::string::npos) lang = req.body.substr(qs + 1, qe - qs - 1);
        }
    } else {
        text = form_field(req.body, "text");
        std::string l = form_field(req.body, "lang");
        if (!l.empty()) lang = l;
    }
    if (text.empty()) return openai_err(400, "empty text", "invalid_request_error");
    const SherpaOnnxOfflineTts *tts;
    try {
        tts = ensure_tts();
    } catch (...) {
        return openai_err(500, "tts create failed", "server_error");
    }
    if (!tts) return openai_err(500, "tts create failed", "server_error");
    const SherpaOnnxGeneratedAudio *audio = nullptr;
    {
        std::lock_guard<std::mutex> lk(g_lock);
        audio = SherpaOnnxOfflineTtsGenerate(tts, text.c_str(), 0, 1.0f);
    }
    if (!audio || audio->n <= 0) {
        if (audio) SherpaOnnxDestroyOfflineTtsGeneratedAudio(audio);
        return openai_err(500, "tts generated no audio", "server_error");
    }
    std::string wav = wav_encode(audio->samples, audio->n, audio->sample_rate);
    SherpaOnnxDestroyOfflineTtsGeneratedAudio(audio);
    Resp r;
    r.ctype = "audio/wav";
    r.body = wav;
    return r;
}

static Resp handle_asr_legacy(const Req &req) {
    std::string model = norm_model(req.query.find("model=") != std::string::npos ? req.query.substr(req.query.find("model=") + 6) : "");
    size_t amp = model.find('&');
    if (amp != std::string::npos) model = model.substr(0, amp);
    if (model.empty()) model = "sensevoice";
    std::vector<float> pcm;
    try {
        pcm = to_pcm16k_mono(req.body, "auto");
    } catch (const std::string &e) {
        return openai_err(400, e, "invalid_request_error");
    }
    DecodeOut out;
    {
        std::lock_guard<std::mutex> lk(g_lock);
        out = asr_decode(model, "auto", pcm);
    }
    Resp r;
    r.body = "{\"ok\":true,\"engine\":\"sherpa-onnx\",\"model\":\"" + model + "\",\"text\":\"" + json_escape(out.text) +
             "\",\"elapsedMs\":" + std::to_string(out.elapsed_ms) + ",\"provider\":\"" + PROVIDER + "\"}";
    return r;
}

static Resp handle_status() {
    std::string body = "{\"server\":\"voicebox-server\",\"provider\":\"" + std::string(PROVIDER) + "\",\"threads\":" + std::to_string(THREADS) + ",\"tts\":{\"model\":\"melo-tts-zh_en\",\"loaded\":" +
                      (g_asr.count("sensevoice:auto") ? "true" : "false") + ",\"provider\":\"" + PROVIDER + "\"},\"asr\":{\"models\":[";
    bool first = true;
    for (auto &m : {"sensevoice", "qwen3"}) {
        std::string root = std::string(MODEL_DIR) + "/" + m;
        std::string probe = std::string(m) == "sensevoice" ? root + "/tokens.txt" : root + "/encoder.int8.onnx";
        bool avail = access(probe.c_str(), R_OK) == 0;
        if (!first) body += ",";
        first = false;
        body += "{\"name\":\"" + std::string(m) + "\",\"available\":" + (avail ? "true" : "false") + ",\"loaded\":" +
                (g_asr.count(std::string(m) + ":auto") ? "true" : "false") + ",\"provider\":\"" + PROVIDER + "\"}";
    }
    body += "]},\"transcriptions\":{\"backend\":\"gpu-vulkan\",\"via\":\"android app 8686\",\"model\":\"qwen3|sensevoice\"},\"legacy_asr\":{\"backend\":\"cpu\",\"via\":\"sherpa-onnx\"}}";
    Resp r;
    r.body = body;
    return r;
}

static Resp route(const Req &req) {
    std::string path = req.uri;
    // health check: always 200 when the server is alive (no auth, for monitors)
    if (req.method == "GET" && path == "/health") {
        Resp r;
        r.ctype = "application/json";
        r.body = "{\"status\":\"ok\"}";
        return r;
    }
    if (TOKEN && *TOKEN) {
        std::string auth;
        auto ah = req.headers.find("authorization");
        if (ah != req.headers.end()) auth = ah->second;
        std::string tok;
        if (auth.size() > 7 && auth.compare(0, 7, "Bearer ") == 0) tok = auth.substr(7);
        else {
            auto xt = req.headers.find("x-token");
            if (xt != req.headers.end()) tok = xt->second;
            else if (req.query.find("token=") != std::string::npos) tok = req.query.substr(req.query.find("token=") + 6);
        }
        size_t amp = tok.find('&');
        if (amp != std::string::npos) tok = tok.substr(0, amp);
        if (tok != TOKEN) return openai_err(401, "invalid token", "authentication_error", "invalid_api_key");
    }
    if (req.method == "GET" && path == "/") {
        Resp r;
        r.ctype = "text/html; charset=utf-8";
        r.body = "<html><body><h1>VoiceBox server (nova7 chroot)</h1><p>sherpa-onnx + MeloTTS zh_en, provider=" + std::string(PROVIDER) +
                 "</p><ul><li>POST /v1/audio/transcriptions (OpenAI)</li><li>POST /tts</li><li>POST /asr</li><li>POST /v1/audio/speech (proxied to the Android system TTS app)</li><li>GET /status, GET /v1/models, GET /health</li></ul></body></html>";
        return r;
    }
    if (req.method == "GET" && path == "/status") return handle_status();
    if (req.method == "GET" && path == "/v1/models") {
        Resp r;
        r.body = "{\"object\":\"list\",\"data\":[{\"id\":\"sensevoice\",\"object\":\"model\",\"owned_by\":\"voicebox\"},{\"id\":\"qwen3\",\"object\":\"model\",\"owned_by\":\"voicebox\"},{\"id\":\"tts-1\",\"object\":\"model\",\"owned_by\":\"voicebox\"}]}";
        return r;
    }
    if (req.method == "POST" && path == "/tts") return handle_tts(req);
    if (req.method == "POST" && path == "/v1/audio/speech") return handle_speech(req);
    if (req.method == "POST" && path == "/asr") return handle_asr_legacy(req);
    if (req.method == "POST" && path == "/v1/audio/transcriptions") return handle_transcriptions_gpu(req);
    return openai_err(404, "not found: " + req.method + " " + path, "invalid_request_error");
}

static void handle_conn(int fd) {
    std::string buf;
    char rb[65536];
    // read headers
    size_t hend = std::string::npos;
    while (hend == std::string::npos) {
        ssize_t n = read(fd, rb, sizeof(rb));
        if (n <= 0) break;
        buf.append(rb, n);
        hend = buf.find("\r\n\r\n");
        if (hend == std::string::npos && buf.size() > 1024 * 1024) break;
    }
    if (hend == std::string::npos) { close(fd); return; }
    std::string head = buf.substr(0, hend);
    buf = buf.substr(hend + 4);
    Req req;
    {
        std::istringstream hs(head);
        std::string line;
        std::getline(hs, line);
        if (!line.empty() && line.back() == '\r') line.pop_back();
        std::istringstream rl(line);
        std::string proto;
        rl >> req.method >> req.uri >> proto;
        size_t qm = req.uri.find('?');
        if (qm != std::string::npos) {
            req.query = req.uri.substr(qm + 1);
            req.uri = req.uri.substr(0, qm);
        }
        while (std::getline(hs, line)) {
            if (!line.empty() && line.back() == '\r') line.pop_back();
            size_t c = line.find(':');
            if (c == std::string::npos) continue;
            std::string k = line.substr(0, c), v = line.substr(c + 1);
            size_t sp = v.find(' ');
            if (sp != std::string::npos) v = v.substr(sp + 1);
            for (auto &ch : k) ch = tolower(ch);
            req.headers[k] = v;
            if (k == "content-type") req.ctype = v;
        }
    }
    // body
    size_t clen = 0;
    if (req.headers.count("content-length")) clen = atol(req.headers["content-length"].c_str());
    while (buf.size() < clen) {
        ssize_t n = read(fd, rb, sizeof(rb));
        if (n <= 0) break;
        buf.append(rb, n);
    }
    req.body = buf.substr(0, clen);

    Resp r;
    try {
        r = route(req);
    } catch (const std::exception &e) {
        r = openai_err(500, e.what(), "server_error");
    }
    std::ostringstream out;
    out << "HTTP/1.1 " << r.status << " OK\r\nContent-Type: " << r.ctype << "\r\nContent-Length: " << r.body.size() << "\r\nConnection: close\r\n\r\n" << r.body;
    std::string s = out.str();
    size_t off = 0;
    while (off < s.size()) {
        ssize_t w = write(fd, s.data() + off, s.size() - off);
        if (w <= 0) break;
        off += w;
    }
    close(fd);
}

int main(int argc, char **argv) {
    init_config();
    int port = argc > 1 ? atoi(argv[1]) : atoi(conf_get("VOICEBOX_PORT", "8686").c_str());
    int srv = socket(AF_INET, SOCK_STREAM, 0);
    int one = 1;
    setsockopt(srv, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in addr {};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = INADDR_ANY;
    addr.sin_port = htons(port);
    if (bind(srv, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        perror("bind");
        return 1;
    }
    listen(srv, 16);
    fprintf(stderr, "[voicebox] listening on :%d provider=%s models=%s melo=%s\n", port, PROVIDER, MODEL_DIR, MELO_DIR);
    // watchdog: keep the Android TTS app (8686) alive
    std::thread(watchdog_loop).detach();
    // warm up sensevoice + melo in background so the first request is fast
    std::thread([] {
        std::lock_guard<std::mutex> lk(g_lock);
        try { ensure_asr("sensevoice", "auto"); } catch (const std::string &e) { fprintf(stderr, "[voicebox] warmup asr: %s\n", e.c_str()); }
        try { ensure_tts(); } catch (...) { fprintf(stderr, "[voicebox] warmup tts failed\n"); }
    }).detach();
    while (true) {
        int fd = accept(srv, nullptr, nullptr);
        if (fd < 0) continue;
        std::thread(handle_conn, fd).detach();
    }
    return 0;
}
