# GenieX Chat Android — Run Qwen3.5-9B locally on a Snapdragon phone, with an OpenAI-compatible API

> Android on-device LLM · Snapdragon NPU (Hexagon) / Adreno GPU / CPU · GGUF Q4_0 · Qwen3.5-9B · OpenAI-compatible API · local inference backend

[中文 README](README.md)

An Android chat app that runs LLMs/VLMs **entirely on the phone**, built on Qualcomm's **GenieX SDK**. It turns the phone into a local inference backend that other tools can call over `POST /v1/chat/completions` (OpenAI-compatible).

Models are **GGUF** files (Q4_0 is recommended for Hexagon NPU). After importing a model, you can switch between **NPU / GPU / CPU**.

## Why this project

It started from one concrete goal: **run the model on the phone itself, and make the phone the backend for OpenCode**.

The developer's daily setup is OpenCode running inside a Linux environment (chroot / VM) on the phone, with inference ideally hitting the phone's Hexagon NPU directly. That gives this chain:

```
OpenCode (Linux environment on the phone)
        │  http://127.0.0.1:18080/v1
        ▼
GenieX Chat (Android app, Hexagon NPU)
        │
        ▼
Qwen3.5-9B Q4_0 (local GGUF)
```

The chroot shares the Android network namespace, so once the app listens on `0.0.0.0:18080`, the VM can simply call `127.0.0.1:18080` — no LAN, no port forwarding. The phone is both the editor host and the inference backend: effectively "OpenCode in a phone VM, wired to its own NPU".

Environment: [OpenCode Mobile (opencode-mobile-next)](https://github.com/Eslamasabry/opencode-mobile-next) — an MIT Android app that ships Ubuntu and runs OpenCode directly on the phone. Its Linux environment shares the network namespace with this app, so `127.0.0.1:18080` just works.

Origin: a fork of Qualcomm's official sample [qualcomm/ai-hub-apps · apps/geniex_chat_android](https://github.com/qualcomm/ai-hub-apps); see "Credits" below.

![architecture](docs/images/architecture.svg)

---

## Verified device & performance

Everything below was tested on a single device:

| Item | Value |
|---|---|
| Device | RedMagic 11 Pro+ (NX809J) |
| SoC | Snapdragon 8 Elite Gen 5 (SM8850) |
| OS | Android 16 (RedMagicOS 11) |
| RAM | 24 GB |
| Model | Qwen3.5-9B Q4_0 (~5.4 GB) |

Same prompt, 128 generated tokens:

| Backend | TTFT | Prefill | Decode |
|---|---|---|---|
| **Hexagon NPU** | **1.2 s** | **~730 tok/s** | **~12.5 tok/s** |
| Adreno GPU | 8.7 s | 102 tok/s | 10.1 tok/s |
| CPU | 20.2 s | 48.7 tok/s | 10.0 tok/s |

NPU prefill is ~7× the GPU and ~15× the CPU. Decode is memory-bandwidth bound, so all three are close.

---

## Features

- Local chat, text and images (VLM requires an `mmproj-*.gguf` next to the model)
- Model management: add / delete / select GGUF files
- NPU / GPU / CPU selection with automatic CPU fallback
- OpenAI-compatible API:
  - `GET /v1/models`
  - `POST /v1/chat/completions` (`stream` on/off)
  - OpenAI Vision format (`image_url` with base64 data URL)
  - **Function calling**: `tools` / `tool_calls`, streaming and non-streaming, `finish_reason: tool_calls`
  - Per-request overrides: `temperature` / `top_p` / `top_k` / `min_p` / penalties / `seed` / `max_tokens` / `stop` / `enable_thinking` / `tool_choice`
  - Standard `usage` / `finish_reason` / `created` / `logprobs`, plus `stream_options.include_usage`
  - Reasoning split from the answer: `reasoning_content` and `content` are separate streams
  - Up to 8 queued requests; generation is serialized (single llama.cpp context)
- Foreground keep-alive service once a model is loaded
- System monitor: CPU / GPU / NPU status, memory, temperatures
- Log panel: app events (load / unload / errors) plus every API request (path, model, params, errors)
- Benchmark: 3 rounds of TTFT / prefill / decode, JSON report saved to Downloads
- Model settings: context length, threads, batch, GPU layers, samplers, stop words, sliding window, MTP speculative decoding — each field has an inline Chinese hint
- 5 VS Code-style themes (Dark+, Light+, Monokai, Solarized Dark, GitHub Dark), Chinese UI

![ui](docs/images/ui-layout.svg)

## Download

- Releases: https://github.com/xyyx-xy/geniex-chat-android/releases/latest
- APK (debug signed, arm64-v8a, Android 12+)
- Version numbers, changelogs and the matching APK live on the Release page; this README describes the project itself and does not track releases

---

## Build

Requirements: JDK 17, Android SDK (compileSdk 34), Android NDK, Gradle 8/9.

```bash
export ANDROID_HOME=/path/to/android-sdk
export JAVA_HOME=/path/to/jdk17
./gradlew assembleDebug
```

Output: `build/outputs/apk/debug/app-debug.apk`

Notes for aarch64 Linux hosts:
1. The SDK `aapt2` is x86_64-only; install the distro `aapt2` and set `android.aapt2FromMavenOverride=/usr/bin/aapt2`
2. The official NDK ships x86_64 host tools only; the NDK toolchain must be shimmed with the system LLVM (see `docs/UPGRADING.md`)

API listens on `0.0.0.0:18080`:

```bash
curl http://<phone-lan-ip>:18080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{"model":"local-model","messages":[{"role":"user","content":"Hello"}]}'
```

---

## Credits / based on

1. **Qualcomm GenieX SDK** (`com.qualcomm.qti:geniex-android`) — llama.cpp / QAIRT runtimes, wrappers, model manager. BSD-3-Clause.
2. **qualcomm/ai-hub-apps** — `apps/geniex_chat_android` sample: original chat UI, activity and generation flow. BSD-3-Clause.
3. **llama.cpp** (bundled by GenieX) — GGUF inference, CPU/OpenCL/Hexagon backends. MIT.
4. **OpenCode Mobile** ([`Eslamasabry/opencode-mobile-next`](https://github.com/Eslamasabry/opencode-mobile-next)) — Android app that runs OpenCode on the phone; the main consumer of this project's API. MIT.
5. **Qualcomm QAIRT / QNN** (bundled by GenieX) — Hexagon NPU runtime.

Original copyrights remain with Qualcomm Technologies, Inc. and the respective authors. This repository keeps the BSD-3-Clause license and notices; modifications are released under BSD-3-Clause.

---

## Changes vs. the upstream sample

- Removed the model marketplace; models are imported from local GGUF via SAF
- Fixed native crashes caused by passing a raw `.gguf` path (import through the model manager is required)
- Added an OpenAI-compatible HTTP server (text + vision, streaming, request queue)
- Added a foreground keep-alive service
- Added system monitoring and benchmarking (TTFT / prefill / decode, JSON report)
- Added VS Code-style themes and Chinese localization
- Added model settings (context, threads, batch, GPU layers, samplers, stop words, sliding window, MTP)
- Send button becomes Stop while generating; fixed a crash when clearing during generation
- Refactor: `GenConfig` / `ModelStore` / `Monitor` / `ApiServer` / `ApiService` / `KeepAliveService`

---

## Known limitations

- `arm64-v8a` only, `minSdk 31` (Android 12+)
- NPU requires Snapdragon Hexagon (bundled kernels v73/v75/v79/v81/v85); other SoCs fall back to CPU
- 9B Q4_0 with 64K context needs ~10–12 GB RAM; 8 GB devices will OOM
- API generation is serialized; extra requests wait
- No authentication/API keys — use on trusted networks only
- Only verified on RedMagic 11 Pro+; other devices need testing

---

## Keywords

Android local LLM, on-device inference, Snapdragon NPU, Hexagon HTP, Adreno GPU, llama.cpp Android, GGUF, Q4_0, Qwen3.5-9B, OpenAI-compatible API, local API server, phone as inference backend, RedMagic 11 Pro+, SM8850, Snapdragon 8 Elite Gen 5, GenieX, Qualcomm AI Hub
