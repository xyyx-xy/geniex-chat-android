package com.geniex.demo

import android.content.Context
import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.VlmWrapper
import com.geniex.sdk.bean.ChatMessage
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.LlmStreamResult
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
                else -> writeResponse(out, 404, "application/json", "{\"error\":\"not found\"}")
            }
        }
    }

    private fun chatCompletions(context: Context, body: String, out: OutputStream) {
        if (!LlmRuntime.ready) {
            writeResponse(out, 503, "application/json", "{\"error\":\"no model loaded\"}")
            return
        }
        val req = runCatching { JSONObject(body) }.getOrNull()
        if (req == null) {
            writeResponse(out, 400, "application/json", "{\"error\":\"bad json\"}")
            return
        }
        if (!queueSlots.tryAcquire(30, TimeUnit.SECONDS)) {
            writeResponse(out, 503, "application/json", "{\"error\":\"busy: too many queued requests\"}")
            return
        }
        try {
            val stream = req.optBoolean("stream", false)
            val cfg = GenConfig.generationConfig(context)
            req.optInt("max_tokens", 0).takeIf { it > 0 }?.let { cfg.maxTokens = it }
            val hasImage = body.contains("\"image_url\"", ignoreCase = true)

            synchronized(generationLock) {
                try {
                    if (hasImage && LlmRuntime.vlm != null) {
                        runVlm(context, req, cfg, stream, out)
                    } else {
                        val wrapper = LlmRuntime.wrapper
                        if (wrapper == null) {
                            writeResponse(out, 503, "application/json", "{\"error\":\"no text model loaded\"}")
                            return
                        }
                        runLlm(context, wrapper, req, cfg, stream, out)
                    }
                } catch (e: Exception) {
                    runCatching {
                        writeResponse(
                            out, 500, "application/json",
                            "{\"error\":\"${e.message?.replace("\"", "'")}\"}"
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
    ) {
        val messagesJson = req.optJSONArray("messages") ?: JSONArray()
        val messages = ArrayList<ChatMessage>()
        for (i in 0 until messagesJson.length()) {
            val m = messagesJson.optJSONObject(i) ?: continue
            messages.add(ChatMessage(role = m.optString("role", "user"), content = textOf(m)))
        }
        runCatching { runBlocking { wrapper.reset() } }
        val prompt = runBlocking {
            wrapper.applyChatTemplate(messages.toTypedArray(), null, GenConfig.thinking(context))
        }.getOrThrow().formattedText

        emitFlow(stream, out) { onToken ->
            runBlocking {
                wrapper.generateStreamFlow(prompt, config = cfg).collect { r ->
                    if (r is LlmStreamResult.Token) onToken(r.text)
                }
            }
        }
    }

    private fun runVlm(
        context: Context,
        req: JSONObject,
        cfg: GenerationConfig,
        stream: Boolean,
        out: OutputStream,
    ) {
        val vlm = LlmRuntime.vlm ?: return
        val messagesJson = req.optJSONArray("messages") ?: JSONArray()
        val vlmMessages = ArrayList<VlmChatMessage>()
        val tempFiles = ArrayList<java.io.File>()
        var lastUser: VlmChatMessage? = null
        for (i in 0 until messagesJson.length()) {
            val m = messagesJson.optJSONObject(i) ?: continue
            val role = m.optString("role", "user")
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
            val msg = VlmChatMessage(role = role, contents = contents)
            vlmMessages.add(msg)
            if (role == "user") lastUser = msg
        }
        if (vlmMessages.isEmpty()) throw IllegalStateException("empty messages")

        runCatching { runBlocking { vlm.reset() } }
        val template = runBlocking {
            vlm.applyChatTemplate(vlmMessages.toTypedArray(), null, GenConfig.thinking(context))
        }.getOrThrow()
        val withMedia = lastUser?.let { vlm.injectMediaPathsToConfig(arrayOf(it), cfg) } ?: cfg

        try {
            emitFlow(stream, out) { onToken ->
                runBlocking {
                    vlm.generateStreamFlow(template.formattedText, withMedia).collect { r ->
                        if (r is LlmStreamResult.Token) onToken(r.text)
                    }
                }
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

    /** Emits SSE chunks or one aggregated JSON response. */
    private fun emitFlow(stream: Boolean, out: OutputStream, generate: ((String) -> Unit) -> Unit) {
        if (stream) {
            out.write(
                ("HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/event-stream\r\n" +
                    "Cache-Control: no-cache\r\n" +
                    "Connection: close\r\n" +
                    "Access-Control-Allow-Origin: *\r\n\r\n").toByteArray()
            )
            out.flush()
            val id = "chatcmpl-" + System.currentTimeMillis()
            generate { text ->
                val delta = JSONObject()
                    .put("id", id)
                    .put("object", "chat.completion.chunk")
                    .put("model", LlmRuntime.modelName)
                    .put(
                        "choices", JSONArray().put(
                            JSONObject()
                                .put("index", 0)
                                .put("delta", JSONObject().put("content", text))
                                .put("finish_reason", JSONObject.NULL)
                        )
                    )
                runCatching {
                    out.write("data: $delta\n\n".toByteArray())
                    out.flush()
                }
            }
            runCatching { out.write("data: [DONE]\n\n".toByteArray()); out.flush() }
        } else {
            val sb = StringBuilder()
            generate { sb.append(it) }
            val resp = JSONObject()
                .put("id", "chatcmpl-" + System.currentTimeMillis())
                .put("object", "chat.completion")
                .put("model", LlmRuntime.modelName)
                .put(
                    "choices", JSONArray().put(
                        JSONObject()
                            .put("index", 0)
                            .put(
                                "message",
                                JSONObject().put("role", "assistant").put("content", sb.toString())
                            )
                            .put("finish_reason", "stop")
                    )
                )
                .put(
                    "usage",
                    JSONObject().put("prompt_tokens", 0).put("completion_tokens", 0).put("total_tokens", 0)
                )
            writeResponse(out, 200, "application/json", resp.toString())
        }
    }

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
