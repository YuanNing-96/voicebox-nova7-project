# VoiceBox Android App

Android 端前台服务 + NanoHTTPD，默认只监听 `127.0.0.1:8686`，给设备上的 C++ 服务（8687）提供：

- **系统 TTS**：Android `TextToSpeech`（测试设备默认 `com.huawei.hiai`）→ `/tts`、`/v1/audio/speech`
- **GPU STT**：`libtranscribe-cli.so`（transcribe.cpp + ggml Vulkan）+ GGUF 模型 → `/v1/audio/transcriptions`
- **legacy CPU ASR**：sherpa-onnx + ONNX 模型 → `/asr`（可选，不随 App 分发模型）

包名 `com.voicebox.app`，minSdk 31，targetSdk 35，仅 arm64-v8a；当前版本 `0.9.2-ggml`（versionCode 12）。

## 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/health` | 健康检查（免鉴权） |
| GET | `/status` | 诊断 JSON（TTS/ASR 状态、模型加载、网络） |
| GET | `/v1/models` | OpenAI 风格模型列表 |
| POST | `/v1/audio/transcriptions` | OpenAI STT（GPU/Vulkan）：multipart `file` + `model=sensevoice\|qwen3`；支持 `language`、`response_format`，以及 `flash`、`threads`、`kv_type`、`n_ctx`、`timestamps`、`args` 调优字段 |
| POST | `/v1/audio/speech` | OpenAI TTS（系统 TTS）：JSON，`response_format` 支持 `wav` / `pcm` |
| POST | `/tts` | legacy 系统 TTS 接口 |
| POST | `/asr?model=...` | legacy sherpa-onnx CPU ASR（需要 `files/models/` 下的 ONNX 模型） |
| POST | `/asr_ggml` | 实验性低层 GPU 转写接口 |
| POST | `/admin/models/<model>/<path>` | legacy ONNX 模型上传（token 鉴权） |

鉴权：配置了 token 时接受 `Authorization: Bearer <token>`、`X-Token: <token>` 或 `?token=`。
token 来自 `files/voicebox.conf` 的 `TOKEN=...`；服务启动时读取，读不到时才回退到 intent extra。
因此修改 token 后要重启 App，配置文件优先于 App 界面的输入。

## 模型

GPU 路径需要把以下 GGUF 放到 App 私有目录 `/data/user/0/com.voicebox.app/files/`
（保持 App uid、644 权限、SELinux label 与目录一致）：

| 文件 | 来源 | 许可证 |
|---|---|---|
| `Qwen3-ASR-0.6B-Q4_K_M.gguf` | <https://huggingface.co/handy-computer/Qwen3-ASR-0.6B-gguf> | Apache-2.0 |
| `SenseVoiceSmall-Q8_0.gguf` | <https://huggingface.co/handy-computer/SenseVoiceSmall-gguf> | FunASR MODEL_LICENSE |

App 不内置、不下载这些模型；根目录 `scripts/install.sh` 也不会复制它们。

legacy CPU ASR 还需要 ONNX 模型（可选，只影响 `/asr`）：

- `files/models/sensevoice/model.int8.onnx` + `tokens.txt`
- `files/models/qwen3/...`

## 构建

需要 JDK 17、Android SDK（compileSdk 35、build-tools 35.0.0）、Gradle 8.7。
工程使用 AGP 8.5.2 + Kotlin 1.9.24，仅打包 arm64-v8a。

```bash
cd android
gradle assembleDebug                              # 默认：JitPack 拉取 sherpa-onnx
gradle -PuseLocalSherpaAar=true assembleDebug     # 离线：使用 ../vendor/ 下的 AAR
# → app/build/outputs/apk/debug/app-debug.apk
```

- 依赖：**sherpa-onnx 2.0.4**（Apache-2.0，含 ONNX Runtime）默认由 JitPack 依赖
  `com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v2.0.4` 解析；AAR 不提交 git，离线归档副本在
  `../vendor/sherpa-onnx-v2.0.4.aar`。离线构建用上面的 `-PuseLocalSherpaAar=true`。
- GPU STT 的 `app/src/main/jniLibs/arm64-v8a/libtranscribe-cli.so` **不在仓库中**：
  构建 APK 前需要从 Release 附件取得，或按
  [`../tools/transcribe/README.md`](../tools/transcribe/README.md) 从源码构建并复制到该路径。
- `local.properties` 不提交，按本机 SDK 路径生成。
- `settings.gradle.kts` 的 maven 镜像（阿里云优先、官方回退，另加 JitPack）可按网络环境调整。

## 安装与运行

```bash
adb install -r ../dist/voicebox-0.9.2.apk   # Release 附件或本地构建产物
adb shell am start -n com.voicebox.app/.MainActivity
```

token 配置文件由根目录 `scripts/install.sh`（root）写入；也可以手工写入
`/data/user/0/com.voicebox.app/files/voicebox.conf` 后启动服务。App 是前台服务
`VoiceBoxService`，被系统杀后由 C++ 服务的 watchdog 拉起。

- 建议允许后台活动 / 加入电池白名单，避免系统冻结 8686。
- 如果使用 legacy 系统 ASR 功能，需要授予麦克风权限；GPU 文件转写和 TTS 不需要麦克风。
- 系统 TTS 是否访问厂商云端取决于设备上的 TTS 引擎；本项目不控制该行为。

## 安全与已知限制

- 8686 只监听 loopback，不要直接暴露到公网；对外只开放 8687（可经 nginx HTTPS）。
- App 不校验模型文件来源；请只使用可信的模型文件。
- GPU 路径依赖设备的 Vulkan 驱动，当前只在华为 nova7（Mali-G77，Vulkan 1.1）上验证。
- 系统 TTS 只提供设备当前音色；TTS 仅 `wav`/`pcm`（经 server 转发时）。
- Release 中的 APK 为 debug 构建；对外分发请重新构建并签名。

## 许可证

本项目以 GNU AGPL v3.0 发布；第三方组件与模型许可证见根目录
[`THIRD_PARTY_NOTICES.md`](../THIRD_PARTY_NOTICES.md)。
