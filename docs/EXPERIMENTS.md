# 实验记录（硬件加速探索；2026-12-30 结论：CPU；2026-12-31 起产品改用 GPU）

设备：华为 nova7（JEF-AN00），麒麟 985，Android 12 / EMUI 12（SDK 31），8 核（4×A76 + 4×A55），
7.4GB RAM，Mali-G77 MP8（**Vulkan 1.1.191**）。

> **2026-12-31 更新**：用户要求 STT 走 GPU，开发 agent 新版把
> `POST /v1/audio/transcriptions` 改为转发到 Android App 的
> `transcribe-cli --backend vulkan`（GGUF 模型），并已在设备上部署、端到端验证。
> 实测（7.76s 混读 `test1.wav`）：sensevoice 6.98s、qwen3 21.36s（HTTP 端到端；App 内 6.9s / 21.3s）；
> README 另列 2.34s 短句 qwen3 17.7s、sensevoice 5.8s。
> 下面 12-30 的实验表格是旧版 transcribe.cpp 的结果，保留作历史；当前部署以新版 GPU 为准，
> legacy `POST /asr` 仍为 sherpa-onnx CPU。

## NPU（NNAPI / HiAI）

- NNAPI 只枚举到 `nnapi-reference`（CPU 参考实现），`/vendor/bin/hw` 无 neuralnetworks HAL 服务；
  npufreq 全程 384MHz、NPU power runtime_active_time=0 → **NNAPI 没走 NPU**。
- HiAI runtime 存在（`/system/lib64/libhiai.so`，`HIAI_MR_GetVersion()` = 100.520.020.100，
  `hiaiserver` 运行中），但没有匹配的 `.om` 模型转换工具链（需华为 HiAI Foundation SDK / DDK）。
- 结论：**NPU 不可用**（无 HAL、无工具）。

## GPU（Mali-G77）

- chroot（shell 域）里：`vkCreateInstance` 成功、vendor driver 加载，但 `vkEnumeratePhysicalDevices` = 0；
  OpenCL blob 初始化 SIGSEGV。
- Android App 上下文里 Vulkan 正常：`vkCmdFillBuffer` + 回读校验通过（Mali-G77，api 1.1.191，
  compute queue，16-bit storage / timeline_semaphore / buffer_device_address / shader_float16 等
  1.2 特性以 KHR 扩展形式暴露）。
- **ggml Vulkan（transcribe.cpp）** 为 Vulkan 1.2 设计，为 1.1 设备打了 7 处补丁（版本门控、
  shader target 1.1、结构体零初始化、1.2 特性门控、timeline semaphore KHR、fp16 via KHR、
  getQueue 1.0）。最终能跑通并出正确结果，但性能远不如 sherpa-onnx CPU：

| 方案 | 7.76s 中英混合音频 | CPU 时间 | 瞬时 |
|---|---|---|---|
| **sherpa-onnx Qwen3 CPU（采用）** | **3.9s** | 14.9 CPU-s | 3.8 核 |
| sherpa-onnx SenseVoice CPU | 0.36s | 1.4 CPU-s | 3.3 核 |
| transcribe Qwen3 Vulkan | 27.4s | 20.7 CPU-s | 0.66 核 |
| transcribe SenseVoice Vulkan | 5.4s | 5.1 CPU-s | 0.78 核 |
| transcribe Qwen3 CPU（ggml） | 47.5s | 144.7 CPU-s | 2.96 核 |

结论（2026-12-30 当时）：**Vulkan 路线不采用**（延迟差 7 倍、总 CPU 更高）。ggml 相关代码/模型保留在
`android/app/src/main/jniLibs` 等处，仅为历史记录，可删。2026-12-31 按用户要求已启用 GPU 路径，
见顶部更新；旧表格仍可作历史对比。

## 系统内置 ASR（com.huawei.hiai AsrService）

- 私有 AIDL `com.huawei.hiai.asr.AsrService`（非标准 RecognitionService）。
- 文件模式总 `audio source error -4`；`writePcm`（user 模式）可跑通。
- 中文识别可以，**英文词差**（github → 给看不上 / 给他部长），约 1.4 核、4s/8s 音频。
- 结论：不采用。

## 系统内置 TTS（com.huawei.hiai）—— 采用

- 通过 Android `TextToSpeech`（默认引擎 `com.huawei.hiai`）。
- 15 字：生成 0.33s（热）/ 0.91s（冷），音频 3.09s，16kHz mono WAV；中英混读好。
- 只能从 Android App 上下文调用 → 由 8686 App 桥接。

## sherpa-onnx CPU（采用）

- qwen3（准确）：3.9s / 7.76s 音频；短句 2.34s → 1.7s。
- sensevoice（快）：0.36s；英文词差。
