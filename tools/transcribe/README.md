# transcribe-cli（GPU STT）

`/v1/audio/transcriptions` 的 GPU 推理由 Android App 以子进程方式执行
`libtranscribe-cli.so`。它是 [transcribe.cpp](https://github.com/handy-computer/transcribe.cpp)
（ggml + Vulkan）的 CLI，App 调用时带 `--backend vulkan`。

## 本目录内容

| 路径 | 说明 |
|---|---|
| `transcribe-src/` | 已打 Vulkan 1.1 补丁的上游源码快照（构建所需部分；上游 commit `fcdf11ce393741db1bf7a84c9d3b6d74c6684866`，transcribe.cpp 0.6.0） |
| `transcribe-vulkan11.patch` | 让 Vulkan 1.2 代码在 Vulkan 1.1（Mali-G77）上工作的补丁；`transcribe-src/` 已应用 |
| `build-transcribe-android.sh` | Android arm64 交叉编译脚本 |

上游是 MIT 项目，许可证和第三方声明保留在 `transcribe-src/LICENSE`、
`transcribe-src/THIRD-PARTY-LICENSES.md`。为控制仓库体积，源码快照删除了
`samples/`、`tests/`、`reports/`、`docs/`、`catalog/`、`bindings/`、`tools/`、
`scripts/` 等非构建目录；需要完整上游时：

```sh
git clone https://github.com/handy-computer/transcribe.cpp.git transcribe-src
cd transcribe-src
git checkout fcdf11ce393741db1bf7a84c9d3b6d74c6684866
patch -p1 < ../transcribe-vulkan11.patch
```

## 构建

需要：Android NDK r26d、cmake ≥ 3.20、宿主机 C++17 编译器、`glslc`、
Vulkan 头文件（含 `vulkan.hpp`）、SPIRV-Headers 的 CMake 配置。

```sh
ANDROID_NDK_HOME=/path/to/android-ndk-r26d ./build-transcribe-android.sh
# 产物：transcribe-src/build-android/bin/transcribe-cli

# 构建 APK 前放到 Android 原生库目录（Gradle 会打进 APK）：
cp transcribe-src/build-android/bin/transcribe-cli \
   ../../android/app/src/main/jniLibs/arm64-v8a/libtranscribe-cli.so

# 同时复制到本地 Release 暂存目录：
cp transcribe-src/build-android/bin/transcribe-cli ../../dist/libtranscribe-cli.so
```

- 产物需要重命名为 `libtranscribe-cli.so` 才能被 Android 打包到 `nativeLibraryDir`；
  App 会把它当可执行文件启动。
- 仓库不保存 `libtranscribe-cli.so`；它由构建得到，或者从 Release 附件下载。
- 如果只想构建/使用 APK，可直接使用 Release 里的 APK（已含该库），不需要本步骤。

## 模型

GPU 使用的 GGUF 模型不随仓库/APK 分发，见根目录 README 的「模型」一节：

- `Qwen3-ASR-0.6B-Q4_K_M.gguf` — `handy-computer/Qwen3-ASR-0.6B-gguf`
- `SenseVoiceSmall-Q8_0.gguf` — `handy-computer/SenseVoiceSmall-gguf`

许可证信息见根目录 `THIRD_PARTY_NOTICES.md`。
