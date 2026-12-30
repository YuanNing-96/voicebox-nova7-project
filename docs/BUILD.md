# 构建

源码仓库**不含本项目的构建产物**（APK、`voicebox-server`、`libtranscribe-cli.so`）；
第三方 AAR 也不提交 git（本地离线归档在 `vendor/`）。`dist/` 是本地 Release 暂存目录（已 `.gitignore`），
部署可直接使用 GitHub Releases 的附件，或按本文从源码构建。附件清单见 [`RELEASE.md`](../RELEASE.md)。

## C++ server（chroot 侧）

- 工具链：Android NDK **r26d**（`aarch64-linux-android31-clang++`，bionic）
- 依赖：sherpa-onnx **2.0.4** 的 C API 头（`sherpa-onnx/c-api/c-api.h`）与库
  （`libsherpa-onnx-c-api.so`、`libonnxruntime.so`；运行位置 `/opt/voicebox-server/lib/`）

```bash
ANDROID_NDK_HOME=/path/to/android-ndk-r26d \
SHERPA_ONNX_DIR=/path/to/sherpa-onnx-2.0.4 \
SHERPA_LIB_DIR=/opt/voicebox-server/lib \
server/build.sh
# 产出 server/voicebox-server
cp server/voicebox-server dist/voicebox-server
```

运行时依赖（设备上）：

```sh
LD_LIBRARY_PATH=/opt/voicebox-server/lib:/opt/bionic:/proc/1/root/system/lib64:/proc/1/root/vendor/lib64
/opt/bionic/linker64 /opt/voicebox-server/voicebox-server 8687
```

`lib/` 的取材方式见根目录 README：从 `vendor/sherpa-onnx-v2.0.4.aar`（或 JitPack 的
同一个 AAR）提取 `libonnxruntime.so`、`libsherpa-onnx-c-api.so`，`libc++_shared.so`
从 NDK 取。

## GPU STT 引擎（transcribe-cli）

- 源码：`tools/transcribe/transcribe-src/`（transcribe.cpp + ggml，MIT；上游
  `fcdf11ce393741db1bf7a84c9d3b6d74c6684866`，已应用 Vulkan 1.1 补丁）。
- 补丁：`tools/transcribe/transcribe-vulkan11.patch`。
- 构建：

  ```bash
  ANDROID_NDK_HOME=<ndk-r26d> tools/transcribe/build-transcribe-android.sh
  # 产物：tools/transcribe/transcribe-src/build-android/bin/transcribe-cli

  # APK 打包需要它：
  cp tools/transcribe/transcribe-src/build-android/bin/transcribe-cli \
     android/app/src/main/jniLibs/arm64-v8a/libtranscribe-cli.so
  # Release 暂存：
  cp tools/transcribe/transcribe-src/build-android/bin/transcribe-cli \
     dist/libtranscribe-cli.so
  ```

- 依赖：Android NDK r26d、cmake ≥ 3.20、宿主机 C++17 编译器、`glslc`、Vulkan 头
  （含 `vulkan.hpp`）、SPIRV-Headers CMake 配置。细节见
  [`tools/transcribe/README.md`](../tools/transcribe/README.md)。
- 仓库不提交 `libtranscribe-cli.so` 与 `transcribe-src/build-android/`；可以从 Release
  附件取预编译版，或按上面构建。
- App 调用方式：`libtranscribe-cli.so -m <gguf> <wav> --backend vulkan -o <txt>`，由
  Android App 以子进程方式运行；C++ server 只把 `POST /v1/audio/transcriptions` 转发给
  App（8686）。

## Android App

- 工程：`android/`（Gradle + AGP 8.5.2 + Kotlin 1.9.24）
- 需要：JDK 17、Android SDK（compileSdk 35、build-tools 35.0.0）、Gradle 8.7
- 依赖：
  - **sherpa-onnx 2.0.4**（Apache-2.0；含 ONNX Runtime）：默认按 JitPack 依赖
    `com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v2.0.4` 解析，供 App 内 legacy CPU ASR 使用。
    `settings.gradle.kts` 已加入 `https://jitpack.io`。
    - 仓库不提交 AAR；本地归档副本在 `vendor/sherpa-onnx-v2.0.4.aar`（已 gitignore）。
    - AAR 也可从 JitPack 获取：
      <https://jitpack.io/com/github/k2-fsa/sherpa-onnx/sherpa-onnx/v2.0.4/sherpa-onnx-v2.0.4.aar>。
  - GPU STT 的 `app/src/main/jniLibs/arm64-v8a/libtranscribe-cli.so`：不在仓库中，需从
    Release 附件取得，或先按上一节构建并复制到该路径。
- 构建：

  ```bash
  cd android
  gradle assembleDebug                              # 默认：JitPack 解析 sherpa-onnx
  gradle -PuseLocalSherpaAar=true assembleDebug     # 离线：用 vendor/ 里的 AAR
  # → app/build/outputs/apk/debug/app-debug.apk
  ```

  `android/local.properties` 不提交，按本机 SDK 路径生成；首次构建需要 maven 依赖
  （`settings.gradle.kts` 配置了阿里云镜像 + JitPack，可按自己的网络环境调整）。
  `-PuseLocalSherpaAar=true` 只替换 sherpa-onnx 这一个依赖，其余 Gradle/Android 依赖仍需
  本机缓存或网络。

- 复制到 Release 暂存：

  ```bash
  cp app/build/outputs/apk/debug/app-debug.apk ../dist/voicebox-0.9.2.apk
  ```

- 当前 GPU 路径 (`/v1/audio/transcriptions`) 不需要 App 的 ONNX 模型，只需要 GGUF；
  sherpa-onnx（JitPack 依赖 / `vendor/` AAR）还供 App 内 legacy `/asr` 使用。

## 服务端运行时库 / 模型

- `/opt/voicebox-server/lib`：运行 C++ server 必需。可从 `vendor/sherpa-onnx-v2.0.4.aar`
  （或从 JitPack 下载的同一个 AAR）提取两个库，`libc++_shared.so` 从 NDK 取
  （命令见根目录 README）。这个目录不随仓库或 Release 打包。
- `/opt/voicebox-server/models`、`melo/`：legacy `/asr`、`/tts` 用；GPU STT 与系统 TTS
  转发不依赖它们（但 server 二进制仍链接 sherpa 库）。
- App 的 GGUF 模型、legacy ONNX 模型、melo 模型都不随仓库/APK 分发，来源见根目录 README。

## 改 token / 端口

**token**（两端必须一致）：

1. 改 `/opt/voicebox-server/voicebox.conf`（部署环境）与 `config/voicebox.conf`（项目默认）；
2. 改 App 的 `<files>/voicebox.conf` 与项目 `config/voicebox-app.conf`；
3. 重启 C++ 服务，再重启 App（`scripts/stop-app.sh` + `scripts/start-app.sh`）。

只重启 C++ 服务不会让 App 读取新 token（App 以配置文件优先，intent extra 仅兜底）。
另外，`scripts/install.sh` 每次都会用 `config/voicebox-app.conf` 覆盖 App 的配置，所以
项目里的 App 配置也要同步，否则下次安装会把旧 token 写回。默认 token 是 `defaulttoken`。

**端口**：改 `VOICEBOX_PORT` 后，还要同步修改：
- `config/voicebox-supervisor.ini` 的启动参数（当前写死 `8687`）；
- nginx 示例/实际 upstream 中的 `127.0.0.1:8687`；
- 客户端的 base URL。

## 接口与端点说明

- `POST /v1/audio/transcriptions`：GPU STT（转发到 App）；C++ 端的 `VOICEBOX_PROVIDER` /
  `VOICEBOX_THREADS` 只影响 legacy CPU 路径。
- `POST /asr`：legacy sherpa-onnx CPU（C++ 内置）。
- `POST /v1/audio/speech` / `POST /tts`：系统 TTS（经 App）/ melo TTS（C++ 内置）。
- `GET /status`：包含 `transcriptions.backend`（GPU 路径）与 legacy 模型状态。
- `/asr_ggml`、`/asr_ggml_devices`、`/asr_sys*`：App 内的实验/诊断端点，不属于对外 OpenAI 路径。
