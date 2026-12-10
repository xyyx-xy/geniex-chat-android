package com.geniex.demo

import android.content.Context
import android.net.Uri
import com.geniex.demo.bean.ModelData
import com.geniex.sdk.ModelManagerWrapper
import com.geniex.sdk.bean.HubSource
import com.geniex.sdk.bean.ModelPullInput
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

    private val QUANT_RE = Regex(
        "(IQ\\d_[A-Z]+|Q\\d_K_[SML]|Q\\d_0|Q\\d_K|BF16|F16)",
        RegexOption.IGNORE_CASE,
    )

    fun quantOf(name: String): String =
        QUANT_RE.find(name)?.value?.uppercase(Locale.US) ?: "Q4_0"

    fun displayName(importedName: String): String = importedName.substringAfterLast('/')

    fun toModelData(importedName: String): ModelData {
        val display = displayName(importedName)
        val isVision = display.contains("VL", true) || display.contains("vision", true)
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

    suspend fun list(): List<ModelData> =
        runCatching { ModelManagerWrapper.list() }
            .getOrDefault(emptyList())
            .map(::toModelData)

    suspend fun remove(modelName: String) {
        runCatching { ModelManagerWrapper.remove(modelName) }
    }

    /**
     * Copies the picked document into a private staging folder (SAF grants are
     * per-document, the native loader needs a real path), then lets the SDK
     * import it. Staging is always cleaned up.
     *
     * @return imported model name, e.g. "local/Qwen3.5-9B-Q4_0"
     */
    suspend fun import(
        context: Context,
        uri: Uri,
        displayName: String,
        deleteSource: Boolean,
        onProgress: (Int) -> Unit,
    ): String {
        val baseName = displayName.substringBeforeLast('.')
        val modelName = "local/$baseName"
        val staging = File(context.filesDir, "import_staging/$baseName")
        try {
            staging.mkdirs()
            val dest = File(staging, displayName)
            context.contentResolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            } ?: error("无法读取所选文件")

            // Re-importing the same repo would otherwise hit the old cache.
            remove(modelName)

            val input = ModelPullInput(
                model_name = modelName,
                precision = quantOf(displayName),
                hub = HubSource.LOCALFS,
                local_path = staging.absolutePath,
                display_name = baseName,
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

            if (deleteSource) {
                runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver, uri) }
            }
            return modelName
        } finally {
            runCatching { staging.deleteRecursively() }
        }
    }
}
