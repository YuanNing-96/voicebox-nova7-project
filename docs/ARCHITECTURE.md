# VoiceBox 架构（nova7）

## 组件

| 组件 | 位置 | 端口 | 说明 |
|---|---|---|---|
| **C++ server** `voicebox-server` | 设备 chroot：`/opt/voicebox-server/voicebox-server` | **8687**（0.0.0.0） | 统一入口：OpenAI STT/TTS 转发、legacy CPU ASR、melo TTS、watchdog |
| **Android app** `com.voicebox.app` | nova7 Android，前台服务 `VoiceBoxService` | **8686**（仅 127.0.0.1） | 系统 TTS（Android `TextToSpeech`）+ **GPU ASR**（transcribe-cli，ggml Vulkan，子进程） |

```
LAN client
   │  http://DEVICE_IP:8687/v1/...
   ▼
C++ server (chroot, root)  ── 8687 ──┐
   ├─ /v1/audio/transcriptions  → Android app → transcribe-cli (ggml Vulkan, GPU) qwen3/sensevoice
   ├─ /tts                      → melo (sherpa-onnx, CPU)
   ├─ /asr                      → sherpa-onnx (CPU) legacy 回退
   ├─ /v1/audio/speech ──127.0.0.1:8686──► Android app (VoiceBoxService)
   │                                          └─ android.speech.tts → com.huawei.hiai (系统 TTS)
   └─ watchdog thread：每 5s GET 127.0.0.1:8686/health
                        失败 → `/opt/bionic/linker64 /proc/1/root/system/bin/cmd activity
                                start-foreground-service --user 0 -n com.voicebox.app/.VoiceBoxService`
```

## 生命周期 / watchdog

- 8687 启动后（由系统 supervisor 启动，见下）会起一个 **watchdog 线程**：
  - 每 **5 秒** `GET http://127.0.0.1:8686/health`。
  - 非 200 / 连接失败 → 调用 `cmd activity start-foreground-service` 拉起 App。
  - 两次拉起尝试至少间隔 **20 秒**（避免刷屏）。
  - 日志：`[voicebox] watchdog: 8686 health check failed - restarting android app`，
    成功后 `[voicebox] start android VoiceBox app (rc=0)`。
- 收到 `POST /v1/audio/speech` 或 GPU `POST /v1/audio/transcriptions` 时，也会先确保 App 活着：
  `GET /health` 失败 → 立即拉起并轮询最多 **15 秒** → 再转发。
- App 侧：`VoiceBoxService` 是**前台服务**（常驻通知），返回 `START_STICKY`；被系统杀后由 watchdog 拉回。
  建议配合电池白名单 / 允许后台活动。
- **8686 只绑 127.0.0.1**：外部只能通过 8687。
- GPU 转写在 App 的子进程（`transcribe-cli`）里运行，不在 supervisor 中，也不受 C++ 服务的 CPU 绑核影响。

## 配置与 token

| 文件 | 归属 | 内容 |
|---|---|---|
| `/opt/voicebox-server/voicebox.conf` | C++ server | `VOICEBOX_TOKEN` / `VOICEBOX_PORT` / `VOICEBOX_THREADS` / `VOICEBOX_PROVIDER` / `VOICEBOX_MODELS` / `VOICEBOX_MELO`（环境变量同名可覆盖） |
| `/data/user/0/com.voicebox.app/files/voicebox.conf` | Android app | `TOKEN=...`（服务启动时读取；读不到时回退 intent extra `token`） |

- 默认 `VOICEBOX_TOKEN=defaulttoken` / `TOKEN=defaulttoken`；部署前请修改。
- 8687 调 8686 时使用同一个 token（`Authorization: Bearer <TOKEN>`）。
- **改 token**：同时修改 server 与 App 两端的配置 → 重启 C++ 服务 → 重启 App。
  App 以配置文件优先；只重启 C++ 服务不会让 App 读到新值。
- watchdog 拉起 App 时把 token 作为 `-e token` 传入；但 App 优先读 `files/voicebox.conf`。

## 数据与模型

- chroot：`/opt/voicebox-server/`
  - `voicebox-server`、`voicebox.conf`
  - `lib/`：`libsherpa-onnx-c-api.so`、`libonnxruntime.so`、`libc++_shared.so`
    （可从 `vendor/sherpa-onnx-v2.0.4.aar` 或 JitPack 的同一个 AAR 提取前两个，
    `libc++_shared.so` 从 NDK 取）
  - `models/sensevoice/`（`model.int8.onnx`、`tokens.txt`）、`models/qwen3/`（ONNX 模型）
  - `melo/`（melo-tts-zh_en 模型 + lexicon/fst）
  - 二进制依赖 bionic：`LD_LIBRARY_PATH=/opt/voicebox-server/lib:/opt/bionic:/proc/1/root/system/lib64:/proc/1/root/vendor/lib64`，由 `/opt/bionic/linker64` 启动
- Android：`/data/user/0/com.voicebox.app/files/`
  - `voicebox.conf`
  - GPU STT 的 GGUF 模型：`Qwen3-ASR-0.6B-Q4_K_M.gguf`、`SenseVoiceSmall-Q8_0.gguf`
  - legacy CPU ASR 的 ONNX 模型（可选）：`models/sensevoice/`、`models/qwen3/`
- GPU STT 与系统 TTS 转发不依赖 `/opt/voicebox-server/models`、`melo/` 或 App 的 legacy ONNX 模型；
  这些仅影响 legacy `/asr`、`/tts` 等接口。模型文件不随仓库分发，来源见根目录 README。

## 进程 / 开机自启（系统默认 supervisor）

- C++ server 由设备上的系统默认 supervisor 管理（`/etc/supervisord.conf` 的
  `[include] files = /etc/supervisor.d/*.ini`），程序名 `voicebox-server`。
- 程序定义：`config/voicebox-supervisor.ini` → `/etc/supervisor.d/voicebox.ini`；
  `autostart=true` / `autorestart=true` / `startsecs=5` / `stopwaitsecs=15` / `user=root`。
- 启动命令：

```
/usr/bin/taskset -c 4-6 /opt/bionic/linker64 \
  /opt/voicebox-server/voicebox-server 8687
```

- `taskset -c 4-6` 是 nova7 的示例（绑 4-6 三个大核）；按设备调整。线程数 `VOICEBOX_THREADS=3`
  只影响 legacy CPU 路径与 melo TTS。
- 环境变量：`VOICEBOX_CONFIG=/opt/voicebox-server/voicebox.conf`，
  `LD_LIBRARY_PATH=/opt/voicebox-server/lib:/opt/bionic:/proc/1/root/system/lib64:/proc/1/root/vendor/lib64`。
- 日志：`/var/log/supervisor/voicebox-server.log`（由 supervisor 收集 stderr）。
- 安装/更新：`scripts/install-supervisor.sh` 幂等写入 ini 并
  `supervisorctl reread && supervisorctl update voicebox-server`。
- 手动控制：`supervisorctl status voicebox-server`、
  `supervisorctl start|stop|restart voicebox-server`、`scripts/status.sh`。
- **App 不是 supervisor 程序**：由 8687 的 watchdog 负责拉起；`scripts/start-server.sh`
  检测到 supervisor 托管时只调用 `supervisorctl start`，不再直接 `pkill`/`setsid`。
- 未由 supervisor 托管时的回退：`scripts/start-server.sh` 用 `taskset -c 4-6` 直接启动，
  日志 `/tmp/voicebox-server.log`。

## 注意

- 8687 依赖 chroot（Arch）与 bionic 环境（`/opt/bionic`、`/proc/1/root` 挂载）。
- 8686 的 App 被 force-stop 后仍会被 watchdog 拉起（5s 内）。
- 无 mp3 编码器：TTS 只出 wav/pcm。
- GPU 路径的 `transcribe-cli` 每次请求都会启动新进程并加载模型，延迟较高；见根目录 README 的性能表。

## HTTPS（可选，nginx）

- 示例：`config/nginx-voicebox.example.conf` → `/etc/nginx/conf.d/voicebox.conf`；
  将 `server_name` 与证书路径改为自己的域名/证书。
- 80 返回 308 跳到 HTTPS；443 终止 TLS 后反代 `127.0.0.1:8687`；
  `client_max_body_size 64m`、`proxy_read_timeout/proxy_send_timeout 300s`、关闭代理缓冲。
- 证书可用 Let's Encrypt、acme.sh 或其他 ACME 客户端管理；续期后 reload nginx。
- 只改 vhost 时用 `nginx -t && nginx -s reload`；如果 nginx 由 supervisor 管理，先确认其配置路径。
