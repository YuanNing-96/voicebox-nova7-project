# Release 附件

源码仓库不保存本项目的构建产物（第三方 AAR 仍在仓库）。下面的文件由 `dist/` 提供
（`dist/` 已加入 `.gitignore`），
上传到 GitHub Releases：

| 文件 | 源码/构建 | 说明 |
|---|---|---|
| `dist/voicebox-0.9.2.apk` | `android/`，Gradle | Android App；当前是 debug 构建 |
| `dist/voicebox-server` | `server/voicebox-server.cpp` + `server/build.sh` | chroot 侧 C++ server |
| `dist/libtranscribe-cli.so` | `tools/transcribe/transcribe-src/` + `tools/transcribe/build-transcribe-android.sh` | GPU STT 引擎；由 `transcribe-cli` 重命名 |
| `dist/SHA256SUMS` | `sha256sum` | 上面三个文件的校验和 |

## 构建命令

```sh
# C++ server → server/voicebox-server
ANDROID_NDK_HOME=<ndk-r26d> \
SHERPA_ONNX_DIR=<sherpa-onnx-2.0.4> \
SHERPA_LIB_DIR=<lib dir> \
server/build.sh

# GPU STT → tools/transcribe/transcribe-src/build-android/bin/transcribe-cli
ANDROID_NDK_HOME=<ndk-r26d> tools/transcribe/build-transcribe-android.sh
# 复制为 APK 需要的名字：
cp tools/transcribe/transcribe-src/build-android/bin/transcribe-cli \
   android/app/src/main/jniLibs/arm64-v8a/libtranscribe-cli.so
cp tools/transcribe/transcribe-src/build-android/bin/transcribe-cli \
   dist/libtranscribe-cli.so

# Android App → android/app/build/outputs/apk/debug/app-debug.apk
(cd android && gradle assembleDebug)
cp android/app/build/outputs/apk/debug/app-debug.apk dist/voicebox-0.9.2.apk
```

## 校验

```sh
cd dist
sha256sum -c SHA256SUMS
```

发布说明里建议同时列出：版本、APK 的签名状态、模型需要单独下载（不随 APK 打包）、
以及 C++ server 运行所需的 `/opt/voicebox-server/lib` 来源（见根目录 README）。

## 备注

- sherpa-onnx AAR（56MB）是第三方预编译包，**不提交 git**，默认由 JitPack 依赖解析；
  本地离线归档副本在 `vendor/sherpa-onnx-v2.0.4.aar`，它不是本项目构建产物，也不是
  Release 附件。
- `dist/` 里的 APK 是 debug 签名；正式发布请用 release keystore 重新构建。
- 上传 Release 时，GitHub 会自动生成对应 tag/commit 的源码 zip 和 tar.gz。
