# GenieX SDK 升级指南

这个 demo 的 SDK 依赖在 `build.gradle`：

```gradle
implementation("com.qualcomm.qti:geniex-android:0.12.0")
```

升级时按下面顺序检查，绝大多数改动都会集中在这几处。

## 1. 初始化

`MainActivity.initGenieXSdk()`
- `GenieXSdk.getInstance().init(context, callback)`
- 为了支持自定义数据目录，这里传入的是覆写了 `getFilesDir()` 的 `ContextWrapper`
- 升级后如果 init 增加参数或回调字段，只改这一处

## 2. 模型管理（`ModelStore.kt`）

| 用途 | 调用 |
|---|---|
| 列出已导入模型 | `ModelManagerWrapper.list()` |
| 取模型真实路径 | `ModelManagerWrapper.getPaths(name)` |
| 导入本地 GGUF | `ModelPullInput(hub = HubSource.LOCALFS, local_path = dir)` + `pullFlow` |
| 删除 | `ModelManagerWrapper.remove(name)` |

注意：SDK 要求模型先“导入”（生成 manifest / 缓存布局），**不能**把裸 `.gguf` 路径直接传给 `LlmCreateInput`，否则 CPU 报 `Model loading failed`、GPU/NPU 直接 native crash。

## 3. 推理

- 文本：`LlmWrapper.builder().llmCreateInput(...)`，生成用 `applyChatTemplate` + `generateStreamFlow(prompt, config = cfg)`
- 多模态：`VlmWrapper.builder().vlmCreateInput(...)`，`VlmChatMessage/VlmContent` + `injectMediaPathsToConfig`
- 两个 wrapper 的 `generateStreamFlow` 参数顺序在 0.12 里是 `(prompt, inputIds?, embeds?, ?, config)`，Kotlin 调用请用命名参数 `config = cfg`

## 4. 配置（`GenConfig.kt`）

`ModelConfig` 的可调字段：`nCtx / nThreads / nThreadsBatch / nBatch / nUBatch / nSeqMax / nGpuLayers`
`SamplerConfig` 的可调字段：`temperature / topP / topK / minP / repetitionPenalty / presencePenalty / frequencyPenalty / seed`
`GenerationConfig`：`maxTokens` + `samplerConfig`

如果升级后新增字段，只需改 `GenConfig.kt` 和配置弹窗的字段表。

## 5. 服务与权限（`ApiService.kt` / `KeepAliveService.kt`）

- 两个前台服务都是 `foregroundServiceType="dataSync"`
- Manifest 需要：`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`POST_NOTIFICATIONS`
- Android 14+：`startForeground(id, notification, FOREGROUND_SERVICE_TYPE_DATA_SYNC)`，且必须在 `onCreate` 里立即调用

## 6. 错误码

`rc=-100203` → manifest 推断失败（量化名/文件布局不匹配）
`rc=-100000` → IO 错误（通常是路径不可读）
`rc=-100017` → 磁盘不足

错误码定义在 SDK 的 `sdk/model-manager/src/ffi/types.rs`，升级后对照一次。

## 7. 快速自检

1. 导入一个 Q4_0 的 GGUF（`Qwen3.5-9B` 约 5.4G）
2. 加载选 CPU，能对话
3. 点 API → 启动，`curl http://127.0.0.1:18080/v1/models`
4. 发一条 `/v1/chat/completions`（stream=false）
5. 导入视觉模型时同时选中主模型 + `mmproj*.gguf`（文件选择器支持多选），加载后列表会带「视觉」标记；再用 `image_url` base64 测一次
6. 没加载视觉模型时发图片应返回 HTTP 400 `image_not_supported`，而不是静默丢图
7. VLM 路径也支持 tools：工具定义注入 system prompt，输出按文本 `<tool_call>` 解析；`runVlm` 里把 `tools != null` 传给 `emitChat`，不要用 GenieX 原生 tools 通道
