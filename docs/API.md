# VoiceBox API（nova7）

Base URL（LAN）：`http://DEVICE_IP:8687`（将 `DEVICE_IP` 换成设备地址）
Base URL（本机）：`http://127.0.0.1:8687`

下面的 curl 示例假设已 `export DEVICE_IP=<设备地址>`。

鉴权：`Authorization: Bearer <token>`；也接受 `X-Token: <token>` 或 `?token=<token>`。
错误统一为 OpenAI 风格：

```json
{"error":{"message":"...","type":"invalid_request_error","param":null,"code":null}}
```

## 1. GET /health（免鉴权）

```
200 {"status":"ok"}
```

## 2. GET /v1/models

```json
{"object":"list","data":[
  {"id":"sensevoice","object":"model","created":0,"owned_by":"voicebox"},
  {"id":"qwen3","object":"model","created":0,"owned_by":"voicebox"},
  {"id":"tts-1","object":"model","created":0,"owned_by":"voicebox"}
]}
```

## 3. POST /v1/audio/transcriptions（OpenAI STT，GPU/Vulkan）

转发到 Android app 的 transcribe-cli（ggml Vulkan）。`multipart/form-data`：

| 字段 | 必填 | 说明 |
|---|---|---|
| `file` | 是 | 音频：16-bit PCM WAV，或 raw 16k 单声道 s16le（自动识别） |
| `model` | 是 | `sensevoice` 或 `qwen3`（含 `sensevoice`/`qwen` 的字样会被归一化） |
| `language` | 否 | `auto`（默认）或语言码；sensevoice 用 |
| `response_format` | 否 | `json`（默认）或 `text` |
| `flash` | 否 | `1`（默认，flash attention）/ `0`（手写 attention） |
| `threads` / `kv_type` / `n_ctx` / `timestamps` / `args` | 否 | 透传给 transcribe-cli 的调优参数（`--threads` / `--kv-type` / `--n-ctx` / `--timestamps` / 空格分隔的原始参数） |

```bash
curl -s -X POST -H "Authorization: Bearer $TOKEN" \
  -F file=@test.wav -F model=qwen3 \
  http://$DEVICE_IP:8687/v1/audio/transcriptions
# {"task":"transcribe","language":"unknown","duration":2.34,"text":"请输入 GitHub 账号。"}
```

说明：`qwen3` 自动识别语言，`language` 字段返回 `unknown`；`sensevoice` 在指定 language 时会回填。
`text` 格式时响应为 `text/plain`。

## 4. POST /v1/audio/speech（OpenAI TTS，转发到 8686 系统 TTS）

请求 JSON：

| 字段 | 必填 | 说明 |
|---|---|---|
| `input` | 是 | 文本（也接受 `text`） |
| `model` | 否 | 忽略（`tts-1`） |
| `voice` | 否 | 忽略（系统 TTS 单音色） |
| `response_format` | 否 | `wav`（**默认**）或 `pcm`；其它（mp3/opus/aac/flac）→ 400 `unsupported_format` |
| `speed` | 否 | 0.25–4.0（映射到系统 TTS 语速） |
| `lang` / `language` | 否 | 默认 `zh-CN`（系统 TTS 语言；不支时回退 zh-CN） |

响应：200，`audio/wav`（**16 kHz、单声道、16-bit**）或 `audio/pcm`（s16le）。
如果 Android app（8686）挂了，服务器会自动拉起并等它就绪（最多 15s）再转发；起不来回 503。

```bash
curl -s -X POST -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"input":"今天下午三点我们一起去公园散步","response_format":"wav"}' \
  http://$DEVICE_IP:8687/v1/audio/speech -o speech.wav
```

## 5. 旧接口（保留）

- `POST /asr?model=sensevoice|qwen3` — **CPU（sherpa-onnx）legacy 回退/诊断**；body 直接是 wav 或 raw 16k PCM；
  返回 `{"ok":true,"engine":"sherpa-onnx","model":"qwen3","text":"...","elapsedMs":3935,"provider":"cpu"}`
- `POST /tts` — melo TTS（C++ 内置）：JSON `{"text","lang"}` 或 form `text=&lang=`，返回 WAV（44.1k）
- `GET /status` — `{"server":"voicebox-server","provider":"cpu","threads":4,"tts":{...},"asr":{"models":[...]}}`

## 限制

- sensevoice 单次上限约 30s；更长请分段
- 无 mp3 编码器 → TTS 只能 wav/pcm
- CPU：qwen3 7.76s 音频 ≈ 3.9s，sensevoice ≈ 0.36s
- 8686（app）只监听 127.0.0.1，不对外
