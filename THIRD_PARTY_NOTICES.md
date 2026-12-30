# Third-party notices

VoiceBox 以 AGPL-3.0 发布（见 `LICENSE`）。以下组件/资源由第三方提供，按各自许可证使用。
完整许可证文本与版权声明请以上游仓库为准。

简短的署名汇总见根目录 `NOTICE`。

| 组件 | 用途 | 许可证 | 上游 |
|---|---|---|---|
| sherpa-onnx 2.0.4 | C++ server（legacy CPU ASR / melo TTS）与 Android App（legacy `/asr`） | Apache-2.0 | <https://github.com/k2-fsa/sherpa-onnx> |
| ONNX Runtime | sherpa-onnx 的推理后端（通过 AAR / 动态库分发） | MIT | <https://github.com/microsoft/onnxruntime> |
| transcribe.cpp | GPU STT 推理（`libtranscribe-cli.so`） | MIT | <https://github.com/handy-computer/transcribe.cpp> |
| ggml | transcribe.cpp 的推理内核（含 Vulkan 后端） | MIT | <https://github.com/ggml-org/ggml> |
| NanoHTTPD 2.3.1 | Android App 的 HTTP 服务 | BSD-3-Clause | <https://github.com/NanoHttpd/nanohttpd> |
| Kotlin / AndroidX / Android Gradle Plugin | Android 构建与运行时依赖 | Apache-2.0 | 见各组件上游 |

仓库/发布包中可能包含：

- `vendor/sherpa-onnx-v2.0.4.aar`（本地离线归档的 sherpa-onnx + ONNX Runtime Android 包；不提交 git）
- `tools/transcribe/transcribe-src/`（transcribe.cpp + ggml 的裁剪源码，已打补丁；保留上游 LICENSE）
- `dist/libtranscribe-cli.so`（transcribe.cpp + ggml 的预编译产物，Release 附件）
- `dist/voicebox-server`（本仓库 C++ server，Release 附件）

## transcribe.cpp / ggml

- 上游：<https://github.com/handy-computer/transcribe.cpp>（MIT；ggml 同为 MIT）
- 源码快照：`tools/transcribe/transcribe-src/`，上游 commit
  `fcdf11ce393741db1bf7a84c9d3b6d74c6684866`（0.6.0）；保留上游 `LICENSE` 与
  `THIRD-PARTY-LICENSES.md`。
- 本项目修改：`tools/transcribe/transcribe-vulkan11.patch`（把 Vulkan 1.2 要求调整为
  Vulkan 1.1，适配 Mali-G77），并裁掉 samples/tests/reports/docs/catalog/bindings/tools/
  scripts 等非构建目录；未修改算法逻辑。
- Release 中的 `libtranscribe-cli.so` 由该源码构建（仓库不保存二进制）。

## 模型（不随仓库分发）

| 模型 | 许可证 | 来源 |
|---|---|---|
| Qwen3-ASR-0.6B（GGUF） | Apache-2.0 | <https://huggingface.co/handy-computer/Qwen3-ASR-0.6B-gguf> |
| SenseVoiceSmall（GGUF） | FunASR MODEL_LICENSE | <https://huggingface.co/handy-computer/SenseVoiceSmall-gguf> |
| SenseVoice-Small（ONNX，legacy） | FunASR MODEL_LICENSE | <https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17> |
| Qwen3-ASR-0.6B（ONNX，legacy） | Apache-2.0 | <https://huggingface.co/wt5719001/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25> |
| melo-tts-zh_en（legacy `/tts`） | 以 sherpa-onnx 模型页面为准 | <https://github.com/k2-fsa/sherpa-onnx/releases> |
