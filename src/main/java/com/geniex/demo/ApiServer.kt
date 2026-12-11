package com.geniex.demo

import android.content.Context
import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.VlmWrapper
import com.geniex.sdk.bean.ChatMessage
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ProfilingData
import com.geniex.sdk.bean.ToolCall
import com.geniex.sdk.bean.VlmChatMessage
import com.geniex.sdk.bean.VlmContent
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Holds the currently loaded runtime so the API server can use it. */
object LlmRuntime {
    @Volatile var wrapper: LlmWrapper? = null
    @Volatile var vlm: VlmWrapper? = null
    @Volatile var modelName: String = "local-model"
    @Volatile var ready: Boolean = false
    @Volatile var isVlm: Boolean = false
    @Volatile var computeUnit: String = ""
}

/**
 * OpenAI-compatible HTTP server:
 *   GET  /v1/models
 *   POST /v1/chat/completions   (text + image content, stream / non-stream)
 *
 * Up to 8 requests may wait in the queue; generations themselves are serialized
 * because a single llama.cpp context cannot run two batches at once.
 */
object ApiServer {

    private const val TOOL_OPEN = "<tool_call>"
    private const val THINK_CLOSE = "</think"
    private const val TOOL_CLOSE = "</tool_call>"

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile var running: Boolean = false
        private set
    @Volatile var port: Int = 18080
        private set
    private var acceptThread: Thread? = null
    private val generationLock = Any()
    private val queueSlots = Semaphore(8)

    fun start(context: Context, port: Int, onResult: (Boolean, String) -> Unit) {
        if (running) {
            onResult(true, "already running")
            return
        }
        try {
            val ss = ServerSocket(port, 50, InetAddress.getByName("0.0.0.0"))
            serverSocket = ss
            this.port = port
            running = true
            acceptThread = Thread {
                while (running && !ss.isClosed) {
                    try {
                        val socket = ss.accept()
                        Thread { runCatching { handle(context.applicationContext, socket) } }.start()
                    } catch (e: Exception) {
                        if (!running) break
                    }
                }
            }.apply { isDaemon = true }
            acceptThread?.start()
            onResult(true, "started")
        } catch (e: Exception) {
            running = false
            onResult(false, e.message ?: "start failed")
        }
    }

    /** 等待正在生成的请求结束（unload 前调用，避免 native 释放后被回调）。 */
    fun awaitIdle(timeoutMs: Long = 5000) {
        val waiter = Thread { synchronized(generationLock) { } }
        waiter.start()
        waiter.join(timeoutMs)
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread = null
    }

    // ---------------- HTTP plumbing ----------------

    private fun handle(context: Context, socket: Socket) {
        socket.use { s ->
            s.soTimeout = 180_000
            val input = BufferedInputStream(s.getInputStream())
            val header = StringBuilder()
            var last4 = 0
            while (true) {
                val b = input.read()
                if (b == -1) return
                header.append(b.toChar())
                last4 = (last4 shl 8) or b
                if (last4 == 0x0D0A0D0A) break
                if (header.length > 32_768) return
            }
            val lines = header.toString().split("\r\n")
            val parts = lines.firstOrNull()?.split(" ") ?: return
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore('?')
            val headers = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) headers[lines[i].substring(0, idx).trim().lowercase(Locale.US)] =
                    lines[i].substring(idx + 1).trim()
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val body = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(body, read, length - read)
                if (n <= 0) break
                read += n
            }
            LogBus.add("API", "$method $path")
            val out = s.getOutputStream()

            if (method == "OPTIONS") {
                writeResponse(out, 204, "text/plain", "")
                return
            }
            when {
                method == "GET" && path == "/v1/models" -> {
                    val data = JSONArray().put(
                        JSONObject()
                            .put("id", LlmRuntime.modelName)
                            .put("object", "model")
                            .put("created", 0)
                            .put("owned_by", "geniex")
                    )
                    writeResponse(
                        out, 200, "application/json",
                        JSONObject().put("object", "list").put("data", data).toString()
                    )
                }
                method == "POST" && path == "/v1/chat/completions" -> {
                    chatCompletions(context, String(body, 0, read, Charsets.UTF_8), out)
                }
                else -> writeResponse(out, 404, "application/json", errorBody("not found", "invalid_request_error", "not_found"))
            }
        }
    }

    private fun chatCompletions(context: Context, body: String, out: OutputStream) {
        if (!LlmRuntime.ready) {
            writeResponse(
                out, 503, "application/json",
                errorBody("no model loaded", "server_error", "model_not_loaded")
            )
            return
        }
        val req = runCatching { JSONObject(body) }.getOrNull()
        if (req == null) {
            writeResponse(
                out, 400, "application/json",
                errorBody("invalid JSON body", "invalid_request_error", "bad_json")
            )
            return
        }
        if (!queueSlots.tryAcquire(30, TimeUnit.SECONDS)) {
            writeResponse(
                out, 503, "application/json",
                errorBody("too many queued requests", "server_error", "busy")
            )
            return
        }
        try {
            val stream = req.optBoolean("stream", false)
            LogBus.add(
                "API",
                "chat model=${LlmRuntime.modelName} stream=$stream temp=${req.opt("temperature")} " +
                    "top_p=${req.opt("top_p")} max_tokens=${req.opt("max_tokens")}"
            )
            val cfg = GenConfig.generationConfig(context)
            val maxOut = req.optInt("max_tokens", req.optInt("max_completion_tokens", 0))
            maxOut.takeIf { it > 0 }?.let { cfg.maxTokens = it }
            applyRequestOverrides(req, cfg)
            val thinking = req.optBoolean("enable_thinking", GenConfig.thinking(context))
            val hasImage = hasImagePart(req)
            if (hasImage && LlmRuntime.vlm == null) {
                // 图片不会进纯文本模型。以前这里静默丢图，模型只能看到文字，
                // 经常答非所问；明确报错让调用方知道要换视觉模型。
                writeResponse(
                    out, 400, "application/json",
                    errorBody(
                        "当前模型不支持图片输入：没有加载 mmproj 视觉编码器。" +
                            "请先导入“主模型 + mmproj”，或移除图片后重试。",
                        "invalid_request_error",
                        "image_not_supported"
                    )
                )
                return
            }

            synchronized(generationLock) {
                try {
                    if (hasImage) {
                        runVlm(context, req, cfg, stream, out, thinking)
                    } else {
                        val wrapper = LlmRuntime.wrapper
                        if (wrapper != null) {
                            runLlm(context, wrapper, req, cfg, stream, out, thinking)
                        } else if (LlmRuntime.vlm != null) {
                            // 只加载了视觉模型时，纯文本请求也走 VLM，
                            // 否则 OpenCode 发完图片后的普通追问会 503。
                            runVlm(context, req, cfg, stream, out, thinking)
                        } else {
                            writeResponse(
                                out, 503, "application/json",
                                errorBody("no text model loaded", "server_error", "model_not_loaded")
                            )
                            return
                        }
                    }
                } catch (e: Exception) {
                    LogBus.add("API", "error: ${e.message}")
                    runCatching {
                        writeResponse(
                            out, 500, "application/json",
                            errorBody(e.message ?: "internal error", "server_error", "internal")
                        )
                    }
                }
            }
        } finally {
            queueSlots.release()
        }
    }

    private fun runLlm(
        context: Context,
        wrapper: LlmWrapper,
        req: JSONObject,
        cfg: GenerationConfig,
        stream: Boolean,
        out: OutputStream,
        thinking: Boolean,
    ) {
        val messagesJson = req.optJSONArray("messages") ?: JSONArray()
        val tools = if (req.optString("tool_choice") == "none") null
        else req.optJSONArray("tools")?.takeIf { it.length() > 0 }
        // 工具定义注入 system prompt，而不是交给 native 模板：GenieX 的 tools 通道
        // 会把工具调用当成特殊 token 吞掉，文本流里只剩空串。
        val messages = if (tools != null) injectTools(chatMessages(messagesJson), tools)
        else chatMessages(messagesJson)
        runCatching { runBlocking { wrapper.reset() } }
        val prompt = runBlocking {
            wrapper.applyChatTemplate(messages.toTypedArray(), null, thinking, true, true)
        }.getOrThrow().formattedText

        emitChat(
            stream, out, tools != null, thinking, modelId(req),
            estimateTokens(prompt), includeUsage(req),
        ) { onToken ->
            var profile: ProfilingData? = null
            runBlocking {
                wrapper.generateStreamFlow(prompt, config = cfg).collect { r ->
                    when (r) {
                        is LlmStreamResult.Token -> onToken(r.text)
                        is LlmStreamResult.Completed -> profile = r.profile
                        is LlmStreamResult.Error -> throw r.throwable
                    }
                }
            }
            profile
        }
    }

    /** 工具定义以文本形式注入 system prompt，避免 GenieX 原生 tools 通道吞 token。 */
    private fun toolInstruction(tools: JSONArray): String = buildString {
        append("You can call the following tools. Definitions (JSON):\n")
        append(tools.toString())
        append("\n\nTo call a tool, reply with only this block and no other text:\n")
        append("<tool_call>\n{\"name\": \"<tool name>\", \"arguments\": {<arguments>}}\n</tool_call>\n")
        append("You may emit several <tool_call> blocks. Do not invent tool results; wait for them.")
    }

    /** 把 OpenAI tools 定义注入 system prompt，输出走文本化的 <tool_call> 格式。 */
    private fun injectTools(messages: ArrayList<ChatMessage>, tools: JSONArray): ArrayList<ChatMessage> {
        val instruction = toolInstruction(tools)
        val idx = messages.indexOfFirst { it.role == "system" }
        return if (idx >= 0) {
            val m = messages[idx]
            val copy = ArrayList(messages)
            copy[idx] = ChatMessage(
                role = m.role,
                content = (m.content + "\n\n" + instruction).trim(),
                toolCalls = m.toolCalls,
                toolCallId = m.toolCallId,
                toolName = m.toolName,
                reasoningContent = m.reasoningContent,
            )
            copy
        } else {
            ArrayList<ChatMessage>().apply {
                add(ChatMessage(role = "system", content = instruction))
                addAll(messages)
            }
        }
    }

    /** Same as [injectTools], for the VLM message type. */
    private fun injectToolsVlm(
        messages: ArrayList<VlmChatMessage>,
        tools: JSONArray,
    ): ArrayList<VlmChatMessage> {
        val instruction = toolInstruction(tools)
        val idx = messages.indexOfFirst { it.role == "system" }
        return if (idx >= 0) {
            val m = messages[idx]
            val contents = ArrayList(m.contents)
            contents.add(VlmContent("text", instruction))
            ArrayList(messages).apply {
                this[idx] = VlmChatMessage(
                    role = m.role,
                    contents = contents,
                    toolCalls = m.toolCalls,
                    toolCallId = m.toolCallId,
                    toolName = m.toolName,
                    reasoningContent = m.reasoningContent,
                )
            }
        } else {
            ArrayList<VlmChatMessage>().apply {
                add(
                    VlmChatMessage(
                        role = "system",
                        contents = listOf(VlmContent("text", instruction)),
                    )
                )
                addAll(messages)
            }
        }
    }

    /** Converts OpenAI messages (including assistant tool_calls / role=tool) into SDK messages. */
    private fun chatMessages(messagesJson: JSONArray): ArrayList<ChatMessage> {
        val list = ArrayList<ChatMessage>()
        for (i in 0 until messagesJson.length()) {
            val m = messagesJson.optJSONObject(i) ?: continue
            val calls = ArrayList<ToolCall>()
            m.optJSONArray("tool_calls")?.let { arr ->
                for (j in 0 until arr.length()) {
                    val c = arr.optJSONObject(j) ?: continue
                    val fn = c.optJSONObject("function")
                    val name = fn?.optString("name").orEmpty()
                    if (name.isBlank()) continue
                    calls.add(
                        ToolCall(
                            id = c.optString("id").ifBlank { newCallId() },
                            name = name,
                            arguments = argumentsText(fn?.opt("arguments")),
                        )
                    )
                }
            }
            list.add(
                ChatMessage(
                    role = m.optString("role", "user").let { if (it == "developer") "system" else it },
                    content = textOf(m),
                    toolCalls = calls,
                    toolCallId = m.optString("tool_call_id").takeIf { it.isNotBlank() },
                    toolName = m.optString("name").takeIf { it.isNotBlank() },
                )
            )
        }
        return list
    }

    private fun argumentsText(value: Any?): String = when (value) {
        null -> "{}"
        is JSONObject, is JSONArray -> value.toString()
        is String -> value.ifBlank { "{}" }
        else -> "{}"
    }

    private fun newCallId(): String =
        "call_" + java.util.UUID.randomUUID().toString().replace("-", "").take(24)

    /** Splits `<tool_call>{...}</tool_call>` blocks out of generated text. */
    private fun parseToolCalls(text: String): Pair<String, List<ToolCall>> {
        val calls = ArrayList<ToolCall>()
        val sb = StringBuilder()
        var idx = 0
        while (true) {
            val start = text.indexOf(TOOL_OPEN, idx)
            if (start < 0) {
                sb.append(text, idx, text.length)
                break
            }
            sb.append(text, idx, start)
            val end = text.indexOf(TOOL_CLOSE, start)
            if (end < 0) {
                sb.append(text, start, text.length)
                break
            }
            val call = parseOneCall(text.substring(start + TOOL_OPEN.length, end))
            if (call != null) calls.add(call)
            else sb.append(text, start, end + TOOL_CLOSE.length)
            idx = end + TOOL_CLOSE.length
        }
        if (calls.isEmpty()) {
            val trimmed = text.trim()
            // 只有形如 {"name": ..., "arguments": ...} 的裸对象才当作工具调用，
            // 避免把普通 JSON 回答误判。
            if (trimmed.startsWith("{") && trimmed.contains("\"arguments\"")) {
                parseOneCall(trimmed)?.let {
                    calls.add(it)
                    sb.setLength(0)
                }
            }
        }
        return sb.toString().trim() to calls
    }

    private fun parseOneCall(raw: String): ToolCall? {
        val body = raw.replace("```json", "").replace("```", "").trim()
        if (body.isBlank()) return null
        return parseJsonCall(body) ?: parseXmlCall(body)
    }

    private fun parseJsonCall(body: String): ToolCall? = runCatching {
        val o = JSONObject(body)
        val fn = o.optJSONObject("function")
        val name = o.optString("name").ifBlank { fn?.optString("name").orEmpty() }
        if (name.isBlank()) return@runCatching null
        val args = o.opt("arguments") ?: fn?.opt("arguments")
        ToolCall(id = newCallId(), name = name, arguments = argumentsText(args))
    }.getOrNull()

    /** Qwen 原生格式：<function=name><parameter=key>value</parameter></function> */
    private fun parseXmlCall(body: String): ToolCall? {
        val name = Regex("<function=([^>\\s]+)>").find(body)?.groupValues?.get(1)?.trim()
        if (name.isNullOrBlank()) return null
        val args = JSONObject()
        Regex("<parameter=([^>\\s]+)>\\s*([\\s\\S]*?)\\s*</parameter>").findAll(body).forEach { m ->
            args.put(m.groupValues[1].trim(), coerceValue(m.groupValues[2].trim()))
        }
        return ToolCall(id = newCallId(), name = name, arguments = args.toString())
    }

    private fun coerceValue(v: String): Any {
        if (v.isEmpty()) return ""
        val parsed = runCatching { JSONArray("[$v]") }.getOrNull()
        if (parsed != null && parsed.length() == 1) {
            val x = parsed.opt(0)
            if (x != null && x != JSONObject.NULL) return x
        }
        return v
    }

    private fun runVlm(
        context: Context,
        req: JSONObject,
        cfg: GenerationConfig,
        stream: Boolean,
        out: OutputStream,
        thinking: Boolean,
    ) {
        val vlm = LlmRuntime.vlm ?: return
        val messagesJson = req.optJSONArray("messages") ?: JSONArray()
        // 视觉路径同样走文本化工具调用，和纯文本模型保持一致。
        val tools = if (req.optString("tool_choice") == "none") null
        else req.optJSONArray("tools")?.takeIf { it.length() > 0 }
        val vlmMessages = ArrayList<VlmChatMessage>()
        val tempFiles = ArrayList<java.io.File>()
        for (i in 0 until messagesJson.length()) {
            val m = messagesJson.optJSONObject(i) ?: continue
            val role = m.optString("role", "user").let { if (it == "developer") "system" else it }
            val contents = ArrayList<VlmContent>()
            val content = m.opt("content")
            if (content is String) {
                contents.add(VlmContent("text", content))
            } else if (content is JSONArray) {
                for (j in 0 until content.length()) {
                    val part = content.optJSONObject(j) ?: continue
                    when (part.optString("type")) {
                        "text" -> contents.add(VlmContent("text", part.optString("text", "")))
                        "image_url" -> {
                            val url = part.optJSONObject("image_url")?.optString("url") ?: ""
                            val file = decodeImage(context, url)
                            if (file != null) {
                                tempFiles.add(file)
                                contents.add(VlmContent("image", file.absolutePath))
                            }
                        }
                    }
                }
            }
            val calls = ArrayList<ToolCall>()
            m.optJSONArray("tool_calls")?.let { arr ->
                for (j in 0 until arr.length()) {
                    val c = arr.optJSONObject(j) ?: continue
                    val fn = c.optJSONObject("function")
                    val name = fn?.optString("name").orEmpty()
                    if (name.isBlank()) continue
                    calls.add(
                        ToolCall(
                            id = c.optString("id").ifBlank { newCallId() },
                            name = name,
                            arguments = argumentsText(fn?.opt("arguments")),
                        )
                    )
                }
            }
            val msg = VlmChatMessage(
                role = role,
                contents = contents,
                toolCalls = calls,
                toolCallId = m.optString("tool_call_id").takeIf { it.isNotBlank() },
                toolName = m.optString("name").takeIf { it.isNotBlank() },
            )
            vlmMessages.add(msg)
        }
        if (vlmMessages.isEmpty()) throw IllegalStateException("empty messages")

        val finalMessages = if (tools != null) injectToolsVlm(vlmMessages, tools) else vlmMessages
        runCatching { runBlocking { vlm.reset() } }
        val template = runBlocking {
            vlm.applyChatTemplate(finalMessages.toTypedArray(), null, thinking)
        }.getOrThrow()
        val withMedia =
            if (tempFiles.isNotEmpty()) {
                // 会话里可能有多张历史图片：模板会给每张图一个占位符，
                // 只注册最后一条用户消息会导致占位符和图片数量不一致，
                // 生成随即失败（OpenCode 表现为 stream ended without finish_reason）。
                vlm.injectMediaPathsToConfig(finalMessages.toTypedArray(), cfg)
            } else {
                // 纯文本请求（图片轮之后的追问）没有媒体路径可注入。
                cfg
            }

        try {
            emitChat(
                stream, out, tools != null, thinking, modelId(req),
                estimateTokens(template.formattedText), includeUsage(req),
            ) { onToken ->
                var profile: ProfilingData? = null
                runBlocking {
                    vlm.generateStreamFlow(template.formattedText, withMedia).collect { r ->
                        when (r) {
                            is LlmStreamResult.Token -> onToken(r.text)
                            is LlmStreamResult.Completed -> profile = r.profile
                            is LlmStreamResult.Error -> throw r.throwable
                        }
                    }
                }
                profile
            }
        } finally {
            tempFiles.forEach { runCatching { it.delete() } }
        }
    }

    /** Accepts OpenAI "data:image/...;base64,..." URLs and writes a temp file. */
    private fun decodeImage(context: Context, url: String): java.io.File? {
        if (!url.startsWith("data:", ignoreCase = true)) return null
        val comma = url.indexOf(',')
        if (comma <= 0) return null
        val header = url.substring(5, comma)
        if (!header.contains("base64", true)) return null
        return runCatching {
            val bytes = Base64.getDecoder().decode(url.substring(comma + 1))
            val ext = when {
                header.contains("png", true) -> "png"
                header.contains("webp", true) -> "webp"
                else -> "jpg"
            }
            val f = java.io.File(context.cacheDir, "api_img_${System.nanoTime()}.$ext")
            f.writeBytes(bytes)
            f
        }.getOrNull()
    }

    /** True only when a message really carries an `image_url` part. */
    private fun hasImagePart(req: JSONObject): Boolean {
        val messages = req.optJSONArray("messages") ?: return false
        for (i in 0 until messages.length()) {
            val content = messages.optJSONObject(i)?.opt("content") ?: continue
            if (content !is JSONArray) continue
            for (j in 0 until content.length()) {
                if (content.optJSONObject(j)?.optString("type") == "image_url") return true
            }
        }
        return false
    }


    private fun textOf(m: JSONObject): String {
        val content = m.opt("content")
        if (content is String) return content
        if (content is JSONArray) {
            val sb = StringBuilder()
            for (i in 0 until content.length()) {
                val part = content.optJSONObject(i) ?: continue
                if (part.optString("type") == "text") sb.append(part.optString("text", ""))
            }
            return sb.toString()
        }
        return ""
    }

    /** OpenAI 参数透传：temperature/top_p/top_k/min_p/penalties/seed/stop。 */
    private fun applyRequestOverrides(req: JSONObject, cfg: GenerationConfig) {
        val sampler = cfg.samplerConfig ?: return
        if (req.has("temperature")) sampler.temperature = req.optDouble("temperature").toFloat()
        if (req.has("top_p")) sampler.topP = req.optDouble("top_p").toFloat()
        if (req.has("top_k")) sampler.topK = req.optInt("top_k")
        if (req.has("min_p")) sampler.minP = req.optDouble("min_p").toFloat()
        if (req.has("repetition_penalty")) {
            sampler.repetitionPenalty = req.optDouble("repetition_penalty").toFloat()
        }
        if (req.has("presence_penalty")) {
            sampler.presencePenalty = req.optDouble("presence_penalty").toFloat()
        }
        if (req.has("frequency_penalty")) {
            sampler.frequencyPenalty = req.optDouble("frequency_penalty").toFloat()
        }
        if (req.has("seed")) sampler.seed = req.optInt("seed")

        val stop = req.opt("stop")
        val stops: List<String> = when (stop) {
            is JSONArray -> (0 until stop.length()).map { stop.optString(it) }.filter { it.isNotBlank() }
            is String -> listOf(stop).filter { it.isNotBlank() }
            else -> emptyList()
        }
        if (stops.isNotEmpty()) {
            cfg.stopWords = stops.toTypedArray()
            cfg.stopCount = stops.size
        }
    }

    /** Emits SSE chunks or one aggregated JSON response, with optional tool-call parsing. */
    private fun emitChat(
        stream: Boolean,
        out: OutputStream,
        toolsEnabled: Boolean,
        thinkingEnabled: Boolean,
        modelId: String,
        promptEstimate: Int,
        includeUsage: Boolean,
        generate: ((String) -> Unit) -> ProfilingData?,
    ) {
        val created = System.currentTimeMillis() / 1000

        if (!stream) {
            val sb = StringBuilder()
            val profile = generate { sb.append(it) }
            val full = sb.toString()
            val (reasoning, answer) = splitThinking(full, thinkingEnabled)
            val (content, calls) = if (toolsEnabled) parseToolCalls(answer) else answer to emptyList()
            val message = JSONObject().put("role", "assistant")
            message.put("content", if (content.isEmpty() && calls.isNotEmpty()) JSONObject.NULL else content)
            if (reasoning.isNotEmpty()) message.put("reasoning_content", reasoning)
            if (calls.isNotEmpty()) message.put("tool_calls", callsJson(calls))
            val resp = JSONObject()
                .put("id", "chatcmpl-" + System.currentTimeMillis())
                .put("object", "chat.completion")
                .put("created", created)
                .put("model", modelId)
                .put(
                    "choices", JSONArray().put(
                        JSONObject()
                            .put("index", 0)
                            .put("message", message)
                            .put("logprobs", JSONObject.NULL)
                            .put("finish_reason", finishReason(profile, calls.isNotEmpty()))
                    )
                )
                .put("usage", usageJson(profile, promptEstimate, estimateTokens(full)))
            writeResponse(out, 200, "application/json", resp.toString())
            return
        }

        out.write(
            ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/event-stream\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: close\r\n" +
                "Access-Control-Allow-Origin: *\r\n\r\n").toByteArray()
        )
        out.flush()
        val id = "chatcmpl-" + System.currentTimeMillis()

        fun send(obj: JSONObject) {
            runCatching {
                out.write("data: $obj\n\n".toByteArray())
                out.flush()
            }
        }

        fun deltaChunk(delta: JSONObject) {
            send(
                JSONObject()
                    .put("id", id)
                    .put("object", "chat.completion.chunk")
                    .put("created", created)
                    .put("model", modelId)
                    .put(
                        "choices", JSONArray().put(
                            JSONObject()
                                .put("index", 0)
                                .put("delta", delta)
                                .put("logprobs", JSONObject.NULL)
                                .put("finish_reason", JSONObject.NULL)
                        )
                    )
            )
        }

        val sentContent = StringBuilder()
        fun contentChunk(text: String) {
            if (text.isEmpty()) return
            sentContent.append(text)
            deltaChunk(JSONObject().put("content", text))
        }

        // OpenAI 流式第一帧带 role。
        deltaChunk(JSONObject().put("role", "assistant").put("content", ""))

        fun reasoningChunk(text: String) {
            if (text.isEmpty()) return
            deltaChunk(JSONObject().put("reasoning_content", text))
        }

        val buf = StringBuilder()
        var thinkSent = 0
        var answerStart = 0
        var answerSent = 0
        var thinkDone = !thinkingEnabled
        var toolStopped = false

        val profile = generate { text ->
            buf.append(text)
            if (!thinkDone) {
                val idx = buf.indexOf(THINK_CLOSE)
                if (idx < 0) {
                    val safe = maxOf(thinkSent, buf.length - (THINK_CLOSE.length - 1))
                    if (safe > thinkSent) {
                        reasoningChunk(buf.substring(thinkSent, safe))
                        thinkSent = safe
                    }
                    return@generate
                }
                if (idx > thinkSent) {
                    reasoningChunk(buf.substring(thinkSent, idx))
                    thinkSent = idx
                }
                val gt = buf.indexOf('>', idx)
                answerStart = if (gt >= 0) gt + 1 else buf.length
                answerSent = answerStart
                thinkDone = true
                if (answerStart >= buf.length) return@generate
            }
            if (toolStopped) return@generate
            val full = buf.toString()
            if (!toolsEnabled) {
                if (full.length > answerSent) {
                    contentChunk(full.substring(answerSent))
                    answerSent = full.length
                }
                return@generate
            }
            val start = full.indexOf(TOOL_OPEN, answerStart)
            if (start >= 0) {
                if (start > answerSent) contentChunk(full.substring(answerSent, start))
                answerSent = start
                toolStopped = true
                return@generate
            }
            val safe = maxOf(answerSent, full.length - (TOOL_OPEN.length - 1))
            if (safe > answerSent) {
                contentChunk(full.substring(answerSent, safe))
                answerSent = safe
            }
        }

        val full = buf.toString()
        if (!thinkDone) {
            if (full.length > thinkSent) reasoningChunk(full.substring(thinkSent))
            thinkSent = full.length
        }
        val answer = if (thinkDone) full.substring(answerStart) else ""
        val (content, calls) = if (toolsEnabled) parseToolCalls(answer) else answer to emptyList()
        if (calls.isEmpty()) {
            // 没有解析出工具调用时，把 <tool_call> 之后被闸门截住的内容原样补发。
            // 否则模型吐出一个格式错误的块时，流式客户端会收到空回复。
            if (answerSent < full.length) contentChunk(full.substring(answerSent))
        } else {
            // 正常工具调用：只补发工具块之后、还没流式发过的正文。
            // parseToolCalls 会 trim，所以前缀比较要允许开头空白差异。
            val already = sentContent.toString()
            val prefix = if (content.startsWith(already)) already else already.trimStart()
            if (content.length > prefix.length && content.startsWith(prefix)) {
                contentChunk(content.substring(prefix.length))
            }
        }
        if (calls.isNotEmpty()) {
            send(
                JSONObject()
                    .put("id", id)
                    .put("object", "chat.completion.chunk")
                    .put("created", created)
                    .put("model", modelId)
                    .put(
                        "choices", JSONArray().put(
                            JSONObject()
                                .put("index", 0)
                                .put(
                                    "delta",
                                    JSONObject().put("role", "assistant")
                                        .put("tool_calls", streamCallsJson(calls))
                                )
                                .put("logprobs", JSONObject.NULL)
                                .put("finish_reason", JSONObject.NULL)
                        )
                    )
            )
        }
        val usage = usageJson(profile, promptEstimate, estimateTokens(full))
        send(
            JSONObject()
                .put("id", id)
                .put("object", "chat.completion.chunk")
                .put("created", created)
                .put("model", modelId)
                .put(
                    "choices", JSONArray().put(
                        JSONObject()
                            .put("index", 0)
                            .put("delta", JSONObject())
                            .put("logprobs", JSONObject.NULL)
                            .put("finish_reason", finishReason(profile, calls.isNotEmpty()))
                    )
                )
                .put("usage", usage)
        )
        if (includeUsage) {
            send(
                JSONObject()
                    .put("id", id)
                    .put("object", "chat.completion.chunk")
                    .put("created", created)
                    .put("model", modelId)
                    .put("choices", JSONArray())
                    .put("usage", usage)
            )
        }
        runCatching { out.write("data: [DONE]\n\n".toByteArray()); out.flush() }
    }

    private fun finishReason(profile: ProfilingData?, hasCalls: Boolean): String {
        if (hasCalls) return "tool_calls"
        val reason = profile?.stopReason?.lowercase(Locale.US) ?: return "stop"
        return when {
            reason.contains("length") || reason.contains("max") || reason.contains("limit") -> "length"
            else -> "stop"
        }
    }

    private fun modelId(req: JSONObject): String =
        req.optString("model").ifBlank { LlmRuntime.modelName }

    private fun includeUsage(req: JSONObject): Boolean =
        req.optJSONObject("stream_options")?.optBoolean("include_usage", false) ?: false

    /** 粗略 token 估算：CJK 按 1 字 1 token，其他按 4 字符 1 token。 */
    private fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var cjk = 0
        var other = 0
        for (ch in text) {
            val c = ch.code
            if ((c in 0x4E00..0x9FFF) || (c in 0x3040..0x30FF) || (c in 0xAC00..0xD7AF)) cjk++ else other++
        }
        return cjk + other / 4
    }

    private fun usageJson(
        profile: ProfilingData?,
        promptEstimate: Int,
        completionEstimate: Int,
    ): JSONObject {
        val prompt = profile?.totalPromptTokens?.toInt()?.takeIf { it > 0 } ?: promptEstimate
        val completion = profile?.generatedTokens?.toInt()?.takeIf { it > 0 } ?: completionEstimate
        return JSONObject()
            .put("prompt_tokens", prompt)
            .put("completion_tokens", completion)
            .put("total_tokens", prompt + completion)
    }

    /** Splits Qwen-style reasoning (text before `</think`) from the final answer. */
    private fun splitThinking(text: String, enabled: Boolean): Pair<String, String> {
        if (!enabled) return "" to text
        val idx = text.indexOf(THINK_CLOSE)
        if (idx < 0) return text.trim() to ""
        val gt = text.indexOf('>', idx)
        val reasoning = text.substring(0, idx).trim()
        val answer = if (gt >= 0) text.substring(gt + 1).trimStart() else ""
        return reasoning to answer
    }

    private fun callsJson(calls: List<ToolCall>): JSONArray {
        val arr = JSONArray()
        calls.forEach { c ->
            arr.put(
                JSONObject()
                    .put("id", c.id)
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject().put("name", c.name).put("arguments", c.arguments)
                    )
            )
        }
        return arr
    }

    private fun streamCallsJson(calls: List<ToolCall>): JSONArray {
        val arr = JSONArray()
        calls.forEachIndexed { i, c ->
            arr.put(
                JSONObject()
                    .put("index", i)
                    .put("id", c.id)
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject().put("name", c.name).put("arguments", c.arguments)
                    )
            )
        }
        return arr
    }

    private fun errorBody(message: String, type: String, code: String): String =
        JSONObject()
            .put(
                "error",
                JSONObject()
                    .put("message", message)
                    .put("type", type)
                    .put("param", JSONObject.NULL)
                    .put("code", code)
            )
            .toString()

    private fun writeResponse(out: OutputStream, code: Int, type: String, body: String) {
        val bytes = body.toByteArray()
        val head = "HTTP/1.1 $code ${statusText(code)}\r\n" +
            "Content-Type: $type\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Headers: *\r\n" +
            "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n\r\n"
        out.write(head.toByteArray())
        out.write(bytes)
        out.flush()
    }

    private fun statusText(code: Int) = when (code) {
        200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"; 404 -> "Not Found"
        500 -> "Internal Server Error"; 503 -> "Service Unavailable"; else -> "OK"
    }
}
