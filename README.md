# GenieX Chat Android：在骁龙手机上本地跑 Qwen3.5-9B，并暴露 OpenAI 兼容 API

> 安卓本地大模型 / 手机端 LLM 推理 / 骁龙 NPU（Hexagon）+ Adreno GPU + CPU / GGUF Q4_0 / Qwen3.5-9B / OpenAI API 兼容服务 / 端侧 AI 后端

这是一个可以在**安卓手机本地**运行大语言模型（LLM / VLM）的聊天 App，基于高通 **GenieX SDK**，支持把手机直接变成一台可被其他程序调用的**本地推理后端**（提供 `POST /v1/chat/completions`，协议与 OpenAI 兼容）。

模型文件使用 **GGUF**（推荐 `Q4_0`，Hexagon NPU 支持最好），通过 App 内的「添加模型」导入后，可在 **Hexagon NPU / Adreno GPU / CPU** 三种计算单元之间切换。

## 项目由来

这个项目起源于一个很具体的目标：**让手机自己跑模型，再把手机变成 OpenCode 的后端**。

日常开发用的是跑在手机 Linux 环境（chroot / VM）里的 OpenCode，而模型推理希望直接吃手机的 Hexagon NPU。于是有了这条链路：

```
OpenCode（手机内的 Linux 环境）
        │  http://127.0.0.1:18080/v1
        ▼
GenieX Chat（Android App，Hexagon NPU）
        │
        ▼
Qwen3.5-9B Q4_0（本地 GGUF）
```

chroot 与 Android 共享网络命名空间，App 监听 `0.0.0.0:18080` 后，VM 内直接访问 `127.0.0.1:18080` 即可，不需要局域网、不需要端口转发。手机既是编辑器宿主，也是推理后端——可以理解为「手机版 VM 里的 OpenCode，接自己的 NPU」。

运行环境：[OpenCode Mobile（opencode-mobile-next）](https://github.com/Eslamasabry/opencode-mobile-next) —— 一个内置 Ubuntu、在手机上直接运行 OpenCode 的 Android 应用（MIT）。它提供的 Linux 环境与本 App 共享网络命名空间，所以 `127.0.0.1:18080` 可以直接连。

项目来源：在高通官方示例 [qualcomm/ai-hub-apps · apps/geniex_chat_android](https://github.com/qualcomm/ai-hub-apps) 基础上二次开发，详见下文「代码来源与借鉴」。

![架构图](docs/images/architecture.svg)

![界面布局](docs/images/ui-layout.svg)

[English README](README_EN.md)

## 下载

- Release 页面：https://github.com/xyyx-xy/geniex-chat-android/releases/latest
- APK（debug 签名，arm64-v8a，Android 12+）
- 版本号、更新内容与对应安装包都在 Release 页面，本 README 只描述项目本身，不跟随版本变化


---

## 已验证设备与性能

目前只在下面这台机器上完整跑通：

| 项目 | 信息 |
|---|---|
| 机型 | 红魔 11 Pro+（RedMagic 11 Pro+，NX809J） |
| 芯片 | 第五代骁龙 8 至尊版（SM8850 / Snapdragon 8 Elite Gen 5） |
| 系统 | Android 16（RedMagicOS 11） |
| 内存 | 24 GB |
| 模型 | Qwen3.5-9B Q4_0（约 5.4 GB） |

同一段提示词、128 token 生成，三档计算单元实测：

| 计算单元 | TTFT | Prefill | Decode |
|---|---|---|---|
| **Hexagon NPU** | **1.2 s** | **约 730 tok/s** | **约 12.5 tok/s** |
| Adreno GPU | 8.7 s | 102 tok/s | 10.1 tok/s |
| CPU | 20.2 s | 48.7 tok/s | 10.0 tok/s |

> 结论：NPU 的 prefill 是 GPU 的约 7 倍、CPU 的约 15 倍；decode 受手机内存带宽限制，三档差距不大。

---

## 功能

- 本地聊天：文本 + 图片（VLM，导入时同时选中主模型和 `mmproj*.gguf`，文件选择器支持多选）
- 模型管理：添加 / 删除 / 选择 GGUF，支持多模型
- 三种后端：`NPU` / `GPU` / `CPU`，NPU/GPU 失败会自动回退 CPU 重试
- OpenAI 兼容 API：
  - `GET /v1/models`
  - `POST /v1/chat/completions`（`stream` 开/关）
  - 支持 OpenAI Vision 格式（`image_url` + base64 data URL）
  - **Function calling**：`tools` / `tool_calls`，流式与非流式都支持，`finish_reason: tool_calls`
  - 请求级参数透传：`temperature` / `top_p` / `top_k` / `min_p` / 各类惩罚 / `seed` / `max_tokens` / `stop` / `enable_thinking` / `tool_choice`
  - 标准 `usage` / `finish_reason` / `created` / `logprobs`，支持 `stream_options.include_usage`
  - 思考内容与正文分离：`reasoning_content` 与 `content` 各走各的，不污染回答
  - 最多 8 个请求排队；生成串行（单 llama.cpp context 的限制）
- 后台保活：模型加载后自动启动前台服务，锁屏后仍可被调用
- 系统监控：CPU / GPU / NPU 状态、内存、温度
- 日志面板：App 事件（加载 / 卸载 / 报错）与每条 API 请求（路径、模型、参数、错误）
- 性能压测：3 轮 TTFT / prefill / decode，生成 JSON 报告到「下载」
- 模型参数：上下文长度、线程、batch、GPU 层数、采样参数、停止词、滑动窗口、投机解码（MTP）等，每个参数下方都有中文说明
- 外观：VS Code 风格 5 套主题（Dark+ / Light+ / Monokai / Solarized Dark / GitHub Dark）
- 中文界面

---

## 构建

环境要求：

- JDK 17
- Android SDK（compileSdk 34）
- Android NDK（工程使用 `ANDROID_NDK` 环境变量）
- Gradle 8.x / 9.x

```bash
export ANDROID_HOME=/path/to/android-sdk
export JAVA_HOME=/path/to/jdk17
./gradlew assembleDebug
```

> 在 **aarch64 Linux** 上构建时有两个坑：
> 1. SDK 自带的 `aapt2` 是 x86_64 的，需要安装发行版提供的 aarch64 `aapt2`，并设置
>    `android.aapt2FromMavenOverride=/usr/bin/aapt2`
> 2. 官方 NDK 只有 x86_64 主机版本，需要用系统 clang/LLVM 替换 NDK 内的工具链（详见 `docs/UPGRADING.md` 所在机器的构建记录）

APK 输出：`build/outputs/apk/debug/app-debug.apk`

API 默认监听 `0.0.0.0:18080`：

```bash
curl http://<手机局域网IP>:18080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{"model":"local-model","messages":[{"role":"user","content":"你好"}]}'
```

---

## 代码来源与借鉴

本项目**不是从零实现**，而是在高通官方示例基础上做的二次开发：

1. **Qualcomm GenieX SDK**（`com.qualcomm.qti:geniex-android`）
   - 提供 llama.cpp / QAIRT 运行时、`LlmWrapper` / `VlmWrapper`、模型管理器
   - 许可证：BSD-3-Clause
2. **`qualcomm/ai-hub-apps` 的 `apps/geniex_chat_android` 示例**
   - 本项目以它为起点：原有聊天界面、`MainActivity`、`ChatAdapter`、模型加载和生成流程
   - 许可证：BSD-3-Clause
3. **llama.cpp**（通过 GenieX 内置）
   - GGUF 推理、CPU / OpenCL / Hexagon 后端
   - 许可证：MIT
4. **OpenCode Mobile**（[`Eslamasabry/opencode-mobile-next`](https://github.com/Eslamasabry/opencode-mobile-next)）
   - 手机上运行 OpenCode 的 Android 应用，也是本项目 API 的主要调用方
   - 许可证：MIT
5. **Qualcomm QAIRT / QNN**（GenieX 自带二进制）
   - Hexagon NPU 运行时

原始版权归 Qualcomm Technologies, Inc. 及相关作者所有。本仓库保留 BSD-3-Clause 许可证与版权声明，二次修改部分同样以 BSD-3-Clause 发布。

---

## 相比上游示例做了什么

- 移除官方模型市场，改为**本地 GGUF 导入**（文件选择器 + 应用私有缓存）
- 修复上游“直接传裸 gguf 路径导致 native 崩溃”的问题，改为必须走模型管理器导入
- 新增 **OpenAI 兼容 HTTP 服务**（文本 + 图片、流式/非流式、8 请求排队）
- 补齐 **function calling**（`tools` / `tool_calls`）、请求级采样参数透传、真实 `usage`、`reasoning_content` 思考分离
- 新增 **日志面板**：App 事件与 API 请求统一记录，便于排查
- 模型配置删除预设、为每个参数加上中文说明
- 新增 **前台保活服务**（模型加载后自动启动）
- 新增 **系统监控**（CPU/GPU/NPU/内存/温度）与 **性能压测**（TTFT / prefill / decode，输出 JSON）
- 新增 **VS Code 风格主题** 与中文界面
- 新增模型参数页：nCtx、线程、batch、GPU 层数、采样、停止词、滑动窗口、MTP 投机解码
- 生成过程中「发送」变为「停止」；修复生成中清空导致的数组越界崩溃
- 重构：`GenConfig` / `ModelStore` / `Monitor` / `ApiServer` / `ApiService` / `KeepAliveService` 职责拆分

---

## 已知限制

- 仅支持 **arm64-v8a**，`minSdk 31`（Android 12+）
- NPU 需要骁龙 Hexagon（本项目打包 v73/v75/v79/v81/v85）；非高通设备只能 CPU
- 9B Q4_0 + 64K 上下文约 10~12GB 内存，8GB 机型会 OOM
- API 生成是串行的（单 context），并发请求会排队
- Function calling 通过 system prompt 注入工具定义实现（GenieX 原生 tools 通道会把工具调用当特殊 token 吞掉），复杂多工具场景可能不如原生模板稳；视觉模型（VLM）路径目前只做对话，不注入 tools
- 视觉模型必须成对导入主模型 + `mmproj*.gguf`；纯文本模型收到图片会直接返回 400 `image_not_supported`。VLM 上下文上限 32K，避免 KV cache 撑爆手机内存
- 默认上下文 64K；调到 256K 会占用约 19GB 内存，24GB 机型也容易被系统杀
- 未适配局域网发现、鉴权、API Key；仅建议在可信网络使用
- 仅在红魔 11 Pro+ 上完整验证，其他机型需自行测试

---

## 搜索关键词

安卓本地大模型、手机跑大模型、端侧推理、骁龙 NPU、Hexagon HTP、Adreno GPU、llama.cpp Android、GGUF、Q4_0、Qwen3.5-9B、Qwen3.5、OpenAI 兼容 API、本地 API 服务、手机做后端、红魔 11 Pro+、SM8850、8 Elite Gen 5、GenieX、Qualcomm AI Hub、离线 AI 助手
