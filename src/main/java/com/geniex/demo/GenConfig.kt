package com.geniex.demo

import android.content.Context
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.ModelConfig
import com.geniex.sdk.bean.SamplerConfig

/**
 * Single source of truth for the tunables exposed in the UI.
 *
 * Both the chat path (MainActivity.loadModel / generate) and the
 * HTTP API (ApiServer) read from here, so an SDK upgrade only needs this file
 * plus the two wrapper calls to be revisited.
 */
object GenConfig {

    private const val PREFS = "geniex_model_cfg"

    /** Keys stored as Float instead of Int. */
    val floatKeys = setOf(
        "temperature", "topP", "minP",
        "repetitionPenalty", "presencePenalty", "frequencyPenalty",
        "spec_p_min",
    )

    /** key -> (default, Chinese label). Order is the order shown in the dialog. */
    val fields: LinkedHashMap<String, Pair<Float, String>> = linkedMapOf(
        "nCtx" to (65536f to "上下文长度"),
        "nThreads" to (4f to "CPU 线程数"),
        "nThreadsBatch" to (4f to "批处理线程数"),
        "nBatch" to (512f to "批大小 nBatch"),
        "nUBatch" to (128f to "微批 nUBatch"),
        "nSeqMax" to (1f to "并发序列数"),
        "nGpuLayers" to (0f to "GPU/NPU 卸载层数"),
        "maxTokens" to (8192f to "最大生成 token"),
        "temperature" to (0.7f to "温度 temperature"),
        "topP" to (0.9f to "Top-P"),
        "topK" to (40f to "Top-K"),
        "minP" to (0.05f to "Min-P"),
        "repetitionPenalty" to (1.0f to "重复惩罚"),
        "presencePenalty" to (0.0f to "存在惩罚"),
        "frequencyPenalty" to (0.0f to "频率惩罚"),
        "seed" to (-1f to "随机种子（-1 随机）"),
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 262144 的上下文会吃掉 ~19G 内存；一次性压回 64K，之后用户仍可自己调。 */
    fun migrateContextSize(context: Context) {
        val p = prefs(context)
        if (p.getBoolean("ctx_cap_65536", false)) return
        val cur = p.getInt("nCtx", 65536)
        if (cur > 65536) p.edit().putInt("nCtx", 65536).apply()
        p.edit().putBoolean("ctx_cap_65536", true).apply()
    }

    fun int(context: Context, key: String, def: Int = fields[key]?.first?.toInt() ?: 0): Int =
        prefs(context).getInt(key, def)

    fun float(context: Context, key: String, def: Float = fields[key]?.first ?: 0f): Float =
        prefs(context).getFloat(key, def)

    fun save(context: Context, values: Map<String, Float>) {
        val editor = prefs(context).edit()
        values.forEach { (key, value) ->
            if (key in floatKeys) editor.putFloat(key, value) else editor.putInt(key, value.toInt())
        }
        editor.apply()
    }

    /** ModelConfig for the llama.cpp runtime (qairt passes zeros instead). */
    fun modelConfig(context: Context, nGpuLayers: Int): ModelConfig =
        ModelConfig(
            nCtx = int(context, "nCtx"),
            nThreads = int(context, "nThreads"),
            nThreadsBatch = int(context, "nThreadsBatch"),
            nBatch = int(context, "nBatch"),
            nUBatch = int(context, "nUBatch"),
            nSeqMax = int(context, "nSeqMax"),
            nGpuLayers = nGpuLayers,
            // 高级项：默认留空/0 时 SDK 使用内置行为。
            chat_template_path = string(context, "chat_template_path"),
            spec_type = string(context, "spec_type"),
            spec_draft_model = string(context, "spec_draft_model"),
            spec_n_max = int(context, "spec_n_max", 6),
            spec_n_min = int(context, "spec_n_min", 0),
            spec_p_min = float(context, "spec_p_min", 0f),
            power_mode = string(context, "power_mode"),
        )

    fun string(context: Context, key: String, def: String = ""): String =
        prefs(context).getString(key, def) ?: def

    fun setString(context: Context, key: String, value: String) {
        prefs(context).edit().putString(key, value).apply()
    }

    fun thinking(context: Context): Boolean =
        prefs(context).getBoolean("enable_thinking", true)

    fun setThinking(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("enable_thinking", enabled).apply()
    }

    fun generationConfig(context: Context, maxTokensOverride: Int = 0): GenerationConfig {
        val sampler = SamplerConfig(
            temperature = float(context, "temperature"),
            topP = float(context, "topP"),
            topK = int(context, "topK"),
            minP = float(context, "minP"),
            repetitionPenalty = float(context, "repetitionPenalty"),
            presencePenalty = float(context, "presencePenalty"),
            frequencyPenalty = float(context, "frequencyPenalty"),
            seed = int(context, "seed"),
        )
        val stopWords = string(context, "stop_words")
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toTypedArray()
        return GenerationConfig(
            maxTokens = if (maxTokensOverride > 0) maxTokensOverride else int(context, "maxTokens"),
            samplerConfig = sampler,
            stopWords = stopWords.takeIf { it.isNotEmpty() },
            stopCount = stopWords.size,
            slidingWindow = int(context, "sliding_window", 0) == 1,
            slidingWindowNKeep = int(context, "sliding_window_keep", 0),
        )
    }
}
