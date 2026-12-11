package com.geniex.demo

import android.content.Context
import android.net.Uri
import com.geniex.demo.bean.ModelData
import com.geniex.sdk.ModelManagerWrapper
import com.geniex.sdk.bean.HubSource
import com.geniex.sdk.bean.ModelPullInput
import com.geniex.sdk.bean.ModelType
import java.io.File
import java.util.Locale

/**
 * Everything that talks to the SDK's model manager lives here, so the SDK
 * upgrade surface is one file:
 *   - list()   -> ModelManagerWrapper.list()
 *   - import() -> ModelManagerWrapper.pullFlow(ModelPullInput(hub = LOCALFS))
 *   - remove() -> ModelManagerWrapper.remove()
 *
 * The SDK requires models to be imported (manifest + cache) before loading;
 * passing a raw .gguf path to LlmCreateInput crashes the native backend.
 */
object ModelStore {

    private const val VISION_PREFS = "geniex_model_vision"

    private val QUANT_RE = Regex(
        "(IQ\\d_[A-Z]+|Q\\d_K_[SML]|Q\\d_0|Q\\d_K|BF16|F16)",
        RegexOption.IGNORE_CASE,
    )

    fun quantOf(name: String): String =
        QUANT_RE.find(name)?.value?.uppercase(Locale.US) ?: "Q4_0"

    fun displayName(importedName: String): String = importedName.substringAfterLast('/')

    fun isMmprojName(name: String): Boolean =
        name.substringAfterLast('/').contains("mmproj", ignoreCase = true)

    /** mmproj path remembered at import time, as a fallback when the SDK omits it. */
    fun savedMmproj(context: Context, modelName: String): File? =
        context.getSharedPreferences(VISION_PREFS, Context.MODE_PRIVATE)
            .getString(modelName, null)
            ?.let { File(it) }
            ?.takeIf { it.isFile }

    fun toModelData(importedName: String, hasVision: Boolean = false): ModelData {
        val display = displayName(importedName)
        // 本地模型只认真实的 mmproj；名字里的 "VL" 不能当证据。
        val isVision =
            hasVision ||
                (!importedName.startsWith("local/") &&
                    (display.contains("VL", true) || display.contains("vision", true)))
        return ModelData(
            id = importedName,
            displayName = display,
            modelName = importedName,
            type = if (isVision) "vlm" else "chat",
            runtime = "llama_cpp",
            quant = quantOf(display),
            hub = "LOCALFS",
        )
    }

    suspend fun list(): List<ModelData> {
        val names = runCatching { ModelManagerWrapper.list() }.getOrDefault(emptyList())
        return names.map { name ->
            // LOCALFS 目录里带 mmproj 时，SDK 的 manifest 会把它记成 VLM。
            // 不能只看文件名猜，否则无审查版这种名字里没有 "VL" 的模型
            // 会被当成纯文本加载，视觉塔永远用不上。
            val paths = runCatching { ModelManagerWrapper.getPaths(name) }.getOrNull()
            val hasVision = if (name.startsWith("local/")) {
                // 本地 GGUF 的 general.tags 常写着 image-text-to-text，SDK 可能
                // 仅凭 tags 报 VLM；只有真的带 mmproj 才算视觉模型，否则会把
                // 纯文本模型送进 VlmWrapper。
                !paths?.mmproj_path.isNullOrEmpty()
            } else {
                paths?.model_type == ModelType.VLM || !paths?.mmproj_path.isNullOrEmpty()
            }
            toModelData(name, hasVision)
        }
    }

    suspend fun remove(modelName: String) {
        runCatching { ModelManagerWrapper.remove(modelName) }
    }

    /**
     * Copies the picked document(s) into a private staging folder (SAF grants
     * are per-document, the native loader needs a real path), then lets the
     * SDK import the whole folder. Staging is always cleaned up.
     *
     * Pass [mmprojUri] together with the main GGUF to import a vision model:
     * the SDK infers the mmproj/vision manifest from the directory contents,
     * and the pair is loaded as one model entry.
     *
     * @return imported model name, e.g. "local/Qwen3.5-9B-Q4_0"
     */
    suspend fun import(
        context: Context,
        uri: Uri,
        displayName: String,
        mmprojUri: Uri? = null,
        mmprojName: String? = null,
        deleteSource: Boolean,
        onProgress: (Int) -> Unit,
    ): String {
        val baseName = displayName.substringBeforeLast('.')
        val modelName = "local/$baseName"
        val staging = File(context.filesDir, "import_staging/$baseName")
        try {
            staging.mkdirs()
            val files = ArrayList<Pair<Uri, String>>()
            files.add(uri to displayName)
            if (mmprojUri != null) {
                files.add(mmprojUri to (mmprojName ?: "mmproj.gguf"))
            }
            for ((source, name) in files) {
                val dest = File(staging, name)
                context.contentResolver.openInputStream(source)?.use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                } ?: error("无法读取所选文件：$name")
            }

            // Re-importing the same repo would otherwise hit the old cache.
            remove(modelName)

            val input = ModelPullInput(
                model_name = modelName,
                precision = quantOf(displayName),
                hub = HubSource.LOCALFS,
                local_path = staging.absolutePath,
                display_name = baseName,
                model_type = if (mmprojUri != null) ModelType.VLM else null,
            )
            var failure: String? = null
            ModelManagerWrapper.pullFlow(input).collect { event ->
                when (event) {
                    is ModelManagerWrapper.PullEvent.Progress -> {
                        val total = event.files.sumOf { if (it.total_bytes > 0) it.total_bytes else 0L }
                        val done = event.files.sumOf { it.downloaded_bytes }
                        onProgress(if (total > 0) ((done * 100) / total).toInt() else 0)
                    }
                    is ModelManagerWrapper.PullEvent.Completed -> Unit
                    is ModelManagerWrapper.PullEvent.Error ->
                        failure = "导入失败 rc=${event.code}: ${event.message}"
                }
            }
            failure?.let { error(it) }

            val paths = runCatching { ModelManagerWrapper.getPaths(modelName) }.getOrNull()
            var mmprojPath = paths?.mmproj_path?.takeIf { it.isNotEmpty() }
            if (mmprojUri != null && (mmprojPath == null || !File(mmprojPath).isFile)) {
                // 兜底：如果 SDK 没有把 mmproj 写进 manifest，就把它放到模型
                // 缓存目录里。加载端会扫描主模型同目录的 mmproj*.gguf，并显式
                // 传给 VlmCreateInput，所以不依赖 manifest 也能用。
                val modelDir = paths?.model_dir?.takeIf { it.isNotEmpty() }?.let { File(it) }
                    ?: paths?.model_path?.takeIf { it.isNotEmpty() }?.let { File(it).parentFile }
                val source = File(staging, mmprojName ?: "mmproj.gguf")
                if (modelDir != null && source.isFile) {
                    val dest = File(modelDir, source.name)
                    runCatching {
                        if (!dest.isFile) source.copyTo(dest, overwrite = true)
                    }.onSuccess {
                        if (dest.isFile) mmprojPath = dest.absolutePath
                    }.onFailure {
                        LogBus.add("MODEL", "mmproj fallback copy failed: ${it.message}")
                    }
                }
            }
            LogBus.add(
                "MODEL",
                "imported $modelName mmproj=${mmprojPath ?: "-"} type=${paths?.model_type}"
            )
            val visionPrefs = context.getSharedPreferences(VISION_PREFS, Context.MODE_PRIVATE)
            if (mmprojUri != null && mmprojPath != null) {
                visionPrefs.edit().putString(modelName, mmprojPath).apply()
            } else {
                visionPrefs.edit().remove(modelName).apply()
            }

            if (deleteSource) {
                for ((source, _) in files) {
                    runCatching {
                        android.provider.DocumentsContract.deleteDocument(context.contentResolver, source)
                    }
                }
            }
            return modelName
        } finally {
            runCatching { staging.deleteRecursively() }
        }
    }
}
