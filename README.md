# VoiceBox (nova7) — 本地 OpenAI 兼容语音服务

在华为 nova7（JEF-AN00，Kirin 985，Android 12）的 Arch chroot 中运行的本地语音服务：

- **STT**：Android App 内运行 [transcribe.cpp](https://github.com/handy-computer/transcribe.cpp)
  （ggml + Vulkan）GPU 推理，模型为 Qwen3-ASR-0.6B / SenseVoice-Small（GGUF）。
- **TTS**：调用 Android 系统 TTS（测试设备上为华为 `com.huawei.hiai`）。
- **C++ 服务**：监听 8687，提供 OpenAI 兼容接口、转发到 Android App（8686），并负责 watchdog。
- **legacy 回退**：C++ 内置 sherpa-onnx CPU ASR（`/asr`）与 melo TTS（`/tts`），保留作回退/诊断。

> 本项目与设备环境绑定（Android + Arch chroot + bionic + 设备 GPU 驱动），已在华为 nova7 上验证。
> 其他设备需要自行适配路径、TTS 引擎和 Vulkan 驱动。

## 接口

- **LAN**：`http://DEVICE_IP:8687/v1`（把 `DEVICE_IP` 换成设备地址）
- **可选 HTTPS**：`https://voicebox.example.com/v1`（见下文 nginx 示例）
- 鉴权：`Authorization: Bearer <token>`（也接受 `X-Token`、`?token=`）；`GET /health` 免鉴权
- 默认 token：`defaulttoken`（在 `config/voicebox.conf`）；**部署前请修改**，详见“token”。

| 接口 | 说明 |
|---|---|
| `POST /v1/audio/transcriptions` | OpenAI STT（GPU）：multipart `file` + `model=sensevoice\|qwen3` |
| `POST /v1/audio/speech` | OpenAI TTS（系统 TTS）：JSON `input`；`response_format` 支持 `wav` / `pcm`，默认 wav |
| `GET /v1/models` | `sensevoice`、`qwen3`、`tts-1` |
| `GET /health` | 免鉴权健康检查 |
| `POST /asr?model=...` | legacy：C++ 内置 sherpa-onnx CPU ASR（回退/诊断） |
| `POST /tts` | legacy：melo TTS（C++ 内置） |
| `GET /status` | 状态（provider / threads / 模型加载情况 / `transcriptions.backend`） |

完整字段见 [`docs/API.md`](docs/API.md)。

## 架构

```
LAN client ──► C++ server :8687  (chroot, /opt/voicebox-server/voicebox-server)
                 ├─ /v1/audio/transcriptions → 转发 →
                 │       Android app :8686 (仅 127.0.0.1) → transcribe-cli (ggml Vulkan, GPU)
                 │                                                     模型：Qwen3-ASR-0.6B / SenseVoice-Small (GGUF)
                 ├─ /v1/audio/speech → 转发 →
                 │       Android app :8686 → Android 系统 TTS（华为 com.huawei.hiai）
                 ├─ legacy /asr → sherpa-onnx CPU（回退/诊断）
                 ├─ legacy /tts → melo TTS（CPU）
                 └─ watchdog：每 5s GET 127.0.0.1:8686/health；失败则拉起 App（20s 限流）
```

- **8687** 是公开入口；**8686** 只监听 127.0.0.1（loopback），仅由 C++ 服务调用 / watchdog 探活。
- 系统 TTS 只能在 Android App 上下文调用，所以 App 是必需的桥。
- 细节见 [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)。

## 文件布局

```
android/                     Android App 工程（Gradle/Kotlin，包名 com.voicebox.app）
server/                      C++ server 源码与构建脚本
config/voicebox.conf         默认配置（token 默认 defaulttoken）
config/voicebox-app.conf     App 的 token 配置（必须与 server 一致）
config/voicebox-supervisor.ini  supervisor 示例（taskset 绑核）
config/nginx-voicebox.example.conf  nginx HTTPS 反代示例
scripts/                     安装 / supervisor 接入 / 启动 / 停止 / 状态脚本
tools/transcribe/            GPU 推理引擎（transcribe.cpp）补丁与构建脚本
tools/transcribe/transcribe-src/  上游 transcribe.cpp 源码快照（已打 Vulkan 1.1 补丁）
docs/                        API / 架构 / 构建 / 实验记录
RELEASE.md                   Release 附件说明（APK / server / libtranscribe-cli.so）
LICENSE / NOTICE / THIRD_PARTY_NOTICES.md  许可证与第三方声明
dist/                        本地 Release 暂存目录（APK、server、GPU 库；已 gitignore，不入库）
vendor/                      本地归档依赖（sherpa-onnx AAR；已 gitignore，不入库）
```

## 快速开始（在设备的 Arch chroot 内，root）

1. **准备运行时库**（不在仓库内）。服务端需要 `/opt/voicebox-server/lib`：

   ```sh
   install -d /opt/voicebox-server/lib
   unzip -j vendor/sherpa-onnx-v2.0.4.aar \
     jni/arm64-v8a/libonnxruntime.so jni/arm64-v8a/libsherpa-onnx-c-api.so \
     -d /opt/voicebox-server/lib
   cp "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so" \
     /opt/voicebox-server/lib/
   ```

2. **设置 token**：修改 `config/voicebox.conf` 的 `VOICEBOX_TOKEN` 和
   `config/voicebox-app.conf` 的 `TOKEN`（两边必须一致）。默认是 `defaulttoken`，
   请换成随机值。
3. **准备模型**：GGUF（App）、legacy ONNX（server）与 melo 模型都不随仓库分发，
   见下面“模型”一节。
4. **安装**：

   ```sh
   scripts/install.sh             # server 二进制/默认配置/App 配置/APK
   scripts/install-supervisor.sh  # /etc/supervisor.d/voicebox.ini
   scripts/status.sh              # supervisor + 8687/8686 健康状态 + 绑核
   ```

   `install.sh` 只在 `/opt/voicebox-server/voicebox.conf` 不存在时安装默认配置；
   但它**每次都会用 `config/voicebox-app.conf` 覆盖 App 的 token 配置**，所以项目里的
   App 配置要保持最新。
5. **验证**：

   ```sh
   curl -s http://127.0.0.1:8687/health
   curl -s -H "Authorization: Bearer $TOKEN" http://127.0.0.1:8687/v1/models
   ```

> 从 git clone 出来时 `dist/` 是空的：先下载 Release 附件，或按
> [`docs/BUILD.md`](docs/BUILD.md) 构建。本项目的构建产物（APK、server、
> `libtranscribe-cli.so`）不提交；第三方 sherpa-onnx AAR 也不提交，默认构建由
> JitPack 拉取，离线归档副本在 `vendor/`。如果 `vendor/` 为空，可从 JitPack 下载或让
> Gradle 解析（见 [`docs/BUILD.md`](docs/BUILD.md)）。

## supervisor

C++ 服务由设备上的系统 supervisor 管理（要求 `/etc/supervisord.conf` 包含
`/etc/supervisor.d/*.ini`）：

- 程序定义：`config/voicebox-supervisor.ini` → `/etc/supervisor.d/voicebox.ini`
- 启动命令：`/usr/bin/taskset -c 4-6 /opt/bionic/linker64 /opt/voicebox-server/voicebox-server 8687`
- 示例绑核 **4-6**（nova7 的三个大核）；按你的设备调整 CPU 列表与 `VOICEBOX_THREADS`。
- `scripts/install-supervisor.sh` 幂等安装并 reload；`scripts/status.sh` 看状态/绑核。
- **只监督 C++ 服务**；Android App 由 C++ 的 watchdog 拉起，不是 supervisor 程序。
- 手动操作：`supervisorctl status voicebox-server`、`supervisorctl restart voicebox-server`。

## 可选：HTTPS（nginx）

`config/nginx-voicebox.example.conf` 是模板：复制到 `/etc/nginx/conf.d/voicebox.conf`，
把 `server_name` 改为你的域名，把证书路径改为实际路径，然后 reload nginx。规则：

- 80 → 308 HTTPS；443 终止 TLS 后反代 `http://127.0.0.1:8687`
- `client_max_body_size 64m`，`proxy_read_timeout/proxy_send_timeout 300s`，关闭代理缓冲
- 证书可以用 Let's Encrypt、acme.sh 或其他 ACME 客户端管理

## token

- 默认 token 是 `defaulttoken`，仅供本地试用；对外暴露前请换成随机值。
- 8687 调 8686（STT/TTS 转发）使用同一个 token；两边必须一致。
- App 读取 token 的顺序：`files/voicebox.conf` 优先，intent extra 仅作兜底。
- **改 token 的完整步骤**：
  1. 改 `/opt/voicebox-server/voicebox.conf` 与项目 `config/voicebox.conf`；
  2. 改 App 的 `<files>/voicebox.conf` 与项目 `config/voicebox-app.conf`；
  3. 重启 C++ 服务（`supervisorctl restart voicebox-server` 或 `scripts/start-server.sh`）；
  4. 重启 App（`scripts/stop-app.sh` 后再 `scripts/start-app.sh`）。

  只重启 C++ 服务不够：App 不会重新读取配置。

## 模型

### App 的 GPU STT（GGUF，不随仓库/APK 分发）

放到 `/data/user/0/com.voicebox.app/files/`（保持 App uid、644 权限、SELinux label）：

| 文件 | 来源 | 许可证 |
|---|---|---|
| `Qwen3-ASR-0.6B-Q4_K_M.gguf` | <https://huggingface.co/handy-computer/Qwen3-ASR-0.6B-gguf> | Apache-2.0 |
| `SenseVoiceSmall-Q8_0.gguf` | <https://huggingface.co/handy-computer/SenseVoiceSmall-gguf> | FunASR MODEL_LICENSE |

`scripts/install.sh` 不会下载或复制这两个文件。

### 服务端 legacy 模型（可选）

GPU STT 与系统 TTS 转发不依赖这些模型；缺失时只影响 legacy `/asr`、`/tts` 等接口。

- `/opt/voicebox-server/models/sensevoice/`：`model.int8.onnx`、`tokens.txt`
  （来自 `csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17`）
- `/opt/voicebox-server/models/qwen3/`：Qwen3-ASR-0.6B ONNX 模型
  （来自 `wt5719001/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25`）
- `/opt/voicebox-server/melo/`：`model.int8.onnx`、`lexicon.txt`、`tokens.txt`、
  `phone.fst`、`date.fst`、`number.fst`（melo-tts-zh_en，sherpa-onnx TTS 模型）

## 配置

`/opt/voicebox-server/voicebox.conf`（键与同名环境变量一致，环境变量优先）：

```
VOICEBOX_TOKEN=defaulttoken   # 对外 token；部署前请修改
VOICEBOX_PORT=8687
VOICEBOX_THREADS=3            # 只影响 legacy CPU 路径与 melo TTS
VOICEBOX_PROVIDER=cpu         # 只影响 legacy CPU 路径与 melo TTS
VOICEBOX_MODELS=/opt/voicebox-server/models
VOICEBOX_MELO=/opt/voicebox-server/melo
```

`/opt/voicebox-server/voicebox.conf` 的示例由 `config/voicebox.conf` 安装。

## 性能

GPU（Vulkan，Mali-G77）：

| 音频 | qwen3 (GPU) | sensevoice (GPU) |
|---|---|---|
| 2.34s 短句 | 17.7s | 5.8s |
| 7.76s 混读 | 21.4s | — |

- 每次请求包含约 1.8s 的模型加载（transcribe-cli 每次进程启动时加载）。
- flash attention 默认开启（`flash=0` 可关）；GPU 路径需要支持 Vulkan 的驱动。
- legacy `/asr`（sherpa-onnx CPU，qwen3 约 3.9s / sensevoice 约 0.36s）只作回退/诊断。
- 系统 TTS（8686）：15 字约 0.33s 生成 / 3.09s 音频，中英混读好。
- 更多记录见 [`docs/EXPERIMENTS.md`](docs/EXPERIMENTS.md)。

## 已知限制

- TTS 只有 `wav` / `pcm`（无 mp3 编码器）；客户端需用 `response_format: "wav"`（默认）。
- sensevoice 英文词识别差；要准确用 qwen3。
- GPU 路径较慢（qwen3 约 17–21s/次）——这是当前 Vulkan 方案的现状。
- 8686 不对外（loopback）；App 可能被系统杀，由 watchdog 拉回（建议加电池白名单）。
- 8687 由系统 supervisor 管理（autostart）；App 由 C++ watchdog 拉起。
- Release 里的 APK 是 debug 构建；正式发布请用 release 签名重新构建（见 [`RELEASE.md`](RELEASE.md)）。

## 发布

发布附件（APK、`voicebox-server`、`libtranscribe-cli.so`）放在 GitHub Releases，
`dist/` 仅作本地暂存；见 [`RELEASE.md`](RELEASE.md)。

## 许可证

本项目以 **GNU AGPL v3.0** 发布，见 [`LICENSE`](LICENSE)。
第三方组件与模型许可证见 [`NOTICE`](NOTICE) 和
[`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md)。
模型文件不随仓库分发，请遵守各自上游许可证。
