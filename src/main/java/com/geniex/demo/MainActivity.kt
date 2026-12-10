// ---------------------------------------------------------------------
// Copyright (c) 2026 Qualcomm Technologies, Inc. and/or its subsidiaries.
// SPDX-License-Identifier: BSD-3-Clause
// ---------------------------------------------------------------------
package com.geniex.demo

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.SimpleAdapter
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.widget.doAfterTextChanged
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.RecyclerView
import com.geniex.demo.bean.ModelData
import com.geniex.demo.bean.getSupportPluginIds
import com.geniex.demo.bean.isNpuModel
import com.geniex.demo.databinding.ActivityMainBinding
import com.geniex.demo.databinding.DialogSelectPluginIdBinding
import com.geniex.demo.listeners.CustomDialogInterface
import com.geniex.demo.utils.ExecShell
import com.geniex.demo.utils.GgufVisionConfig
import com.geniex.demo.utils.GgufVisionReader
import com.geniex.demo.utils.ImgUtil
import com.geniex.demo.utils.inflate
import com.geniex.sdk.GenieXSdk
import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.ModelManagerWrapper
import com.geniex.sdk.VlmWrapper
import com.geniex.sdk.bean.ChatMessage
import com.geniex.sdk.bean.ComputeUnitValue
import com.geniex.sdk.bean.HubSource
import com.geniex.sdk.bean.LlmCreateInput
import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ModelConfig
import com.geniex.sdk.bean.ModelPullInput
import com.geniex.sdk.bean.VlmChatMessage
import com.geniex.sdk.bean.VlmContent
import com.geniex.sdk.bean.VlmCreateInput
import com.gyf.immersionbar.ktx.immersionBar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.util.Locale

/**
 * 单 Activity 聊天界面。
 *
 * 模块分工（按职责拆开，方便单独改）：
 *  - 模型列表 / 导入 / 删除      -> ModelStore.kt
 *  - 模型与采样参数              -> GenConfig.kt
 *  - 系统监控                    -> Monitor.kt
 *  - OpenAI 兼容服务             -> ApiServer.kt + ApiService.kt
 *  - 后台保活                    -> KeepAliveService.kt
 *
 * 这里只保留：视图初始化、对话流程、弹窗、生命周期。
 * SDK 升级时先看 docs/UPGRADING.md。
 */
class MainActivity : AppCompatActivity() {
    private val binding: ActivityMainBinding by inflate()

    /** modelName -> percent, for every in-flight pull (multi-download support). */
    private val myModelsDialog = java.util.concurrent.atomic.AtomicReference<androidx.appcompat.app.AlertDialog?>(null)
    @Volatile private var currentImport: Pair<String, Int>? = null
    private lateinit var llDownloading: LinearLayout
    private lateinit var tvDownloadProgress: TextView
    private lateinit var pbDownloading: ProgressBar
    private lateinit var spModelList: Spinner
    private lateinit var btnLoadModel: Button
    private lateinit var btnUnloadModel: Button
    private lateinit var btnStop: Button
    private lateinit var etInput: EditText
    private lateinit var btnSend: TextView
    private lateinit var btnClearHistory: TextView
    private lateinit var btnAddImage: Button

    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: ChatAdapter

    private lateinit var scrollImages: HorizontalScrollView
    private lateinit var topScrollContainer: LinearLayout
    private lateinit var llLoading: LinearLayout
    private lateinit var vTip: View

    private lateinit var llmWrapper: LlmWrapper
    private lateinit var vlmWrapper: VlmWrapper
    private val modelScope = CoroutineScope(Dispatchers.IO)

    private val chatList = arrayListOf<ChatMessage>()
    private val vlmChatList = arrayListOf<VlmChatMessage>()
    private val modelList: MutableList<ModelData> = mutableListOf()
    private var selectModelId = ""

    private var isLoadLlmModel = false
    private var isLoadVlmModel = false

    /**
     * Vision geometry of the currently loaded VLM, read from its mmproj GGUF.
     * Null for LLM-only models, and when the mmproj declares nothing usable —
     * image preprocessing then falls back to [FALLBACK_VLM_IMAGE_SIZE].
     */
    private var vlmVisionConfig: GgufVisionConfig? = null

    private var enableThinking = false
    private var isGenerating = false

    private val savedImageFiles = mutableListOf<File>()
    private val messages = arrayListOf<Message>()
    private var loadingMessageIndex: Int = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager.apply(this)
        try {
            immersionBar {
                statusBarColorInt(Color.WHITE)
                statusBarDarkFont(true)
            }
            initView()
            setListeners()
            initData()
            requestNotificationPermission()
        } catch (t: Throwable) {
            showStartupError(t)
        }
    }

    private fun showStartupError(t: Throwable) {
        val trace = Log.getStackTraceString(t)
        runCatching {
            File(getExternalFilesDir(null), "startup_error.txt").writeText(trace)
        }
        runCatching {
            val dir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
            File(dir, "geniex_startup_error.txt").writeText(trace)
        }
        val tv = TextView(this).apply {
            text = "启动失败：\n\n$trace"
            textSize = 12f
            setPadding(40, 80, 40, 40)
        }
        setContentView(android.widget.ScrollView(this).apply { addView(tv) })
    }

    private fun requestNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 44)
        }
    }

    private fun saveReportToDownloads(name: String, content: String) {
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/json")
                }
                val uri = contentResolver.insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                ) ?: return@runCatching
                contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray()) }
            } else {
                val dir = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS
                )
                File(dir, name).writeText(content)
            }
        }
    }

    private fun resetLoadState() {
        isLoadLlmModel = false
        isLoadVlmModel = false
        // Stale geometry would size preprocessing for the previous model.
        vlmVisionConfig = null
    }

    private fun initView() {
        adapter = ChatAdapter(messages)
        binding.rvChat.adapter = adapter

        llDownloading = findViewById(R.id.ll_downloading)
        tvDownloadProgress = findViewById(R.id.tv_download_progress)
        pbDownloading = findViewById(R.id.pb_downloading)
        spModelList = findViewById(R.id.sp_model_list)
        spModelList.adapter =
            object : SimpleAdapter(
                this,
                modelList.map {
                    val map = mutableMapOf<String, String>()
                    map["displayName"] = it.displayName
                    map
                },
                R.layout.item_model,
                arrayOf("displayName"),
                intArrayOf(R.id.tv_model_id),
            ) {
            }
        spModelList.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long,
                ) {
                    if (position !in modelList.indices) return
                    selectModelId = modelList[position].id

                    messages.clear()
                    adapter.notifyDataSetChanged()
                    binding.rvChat.scrollTo(0, 0)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {
                    selectModelId = ""
                }
            }
        btnLoadModel = findViewById(R.id.btn_load_model)
        btnUnloadModel = findViewById(R.id.btn_unload_model)
        btnStop = findViewById(R.id.btn_stop)
        findViewById<Button>(R.id.btn_my_models).setOnClickListener { showMyModelsDialog() }
        findViewById<Button>(R.id.btn_config).setOnClickListener { showConfigDialog() }
        etInput = findViewById(R.id.et_input)
        btnAddImage = findViewById(R.id.btn_add_image)

        btnSend = findViewById(R.id.btn_send)
        btnSend.isEnabled = false
        etInput.doAfterTextChanged { refreshSendButtonState() }
        btnClearHistory = findViewById(R.id.btn_clear_history)
        scrollImages = findViewById(R.id.scroll_images)
        topScrollContainer = findViewById(R.id.ll_images_container)
        llLoading = findViewById(R.id.ll_loading)
        vTip = findViewById<View>(R.id.v_tip)

        findViewById<Button>(R.id.btn_test).setOnClickListener {
            Thread {
                val exeFile = File(filesDir, "geniex_test_llm")
                val chmodProcess = Runtime.getRuntime().exec("chmod 755 " + exeFile.absolutePath)
                chmodProcess.waitFor()
                Log.d(TAG, "exeFile exe? ${exeFile.canExecute()}")
                Log.d(TAG, "Exe Thread:${Thread.currentThread().name}")
                ExecShell()
                    .executeCommand(
                        arrayOf(
                            "cat",
                            "/sys/devices/soc0/sku",
                        ),
                    ).forEach {
                        Log.d(TAG, "cmd:$it")
                    }
            }.start()
        }

        findViewById<View>(R.id.v_tip).setOnClickListener {
            Toast.makeText(this, "please unload model first", Toast.LENGTH_SHORT).show()
        }
    }

    private fun parseModelList() {
        modelList.clear()
    }

    private fun initData() {
        parseModelList()
        initGenieXSdk()
    }

    /**
     * Step 1. initGenieXSdk environment
     */
    private fun showMyModelsDialog() {
        myModelsDialog.set(
            AlertDialog.Builder(this)
                .setTitle("我的模型")
                .setMessage("加载中…")
                .setNegativeButton("关闭", null)
                .setPositiveButton("刷新") { _, _ -> refreshMyModelsDialog() }
                .setNeutralButton("清除日志") { _, _ ->
                    runCatching { File(filesDir, "crash_last.txt").delete() }
                    refreshMyModelsDialog()
                }
                .create()
        )
        myModelsDialog.get()?.show()
        refreshMyModelsDialog()
    }

    private fun refreshMyModelsDialog() {
        val dlg = myModelsDialog.get() ?: return
        if (!dlg.isShowing) return
        modelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val items = modelList.toList()
            val rows = items.map { m ->
                val resolved = if (m.path.isNullOrBlank()) {
                    runCatching { ModelManagerWrapper.getPaths(m.modelName)?.model_path }.getOrNull()
                } else m.path
                val size = resolved?.let { p -> runCatching { File(p).length() }.getOrDefault(0L) } ?: 0L
                val mb = size / (1024.0 * 1024.0)
                val sizeText = if (mb > 1024) String.format(Locale.US, "%.1fG", mb / 1024) else String.format(Locale.US, "%.0fM", mb)
                "${m.displayName}  $sizeText"
            }
            runOnUiThread {
                if (!dlg.isShowing) return@runOnUiThread
                val text = StringBuilder()
                if (rows.isEmpty()) {
                    text.append("还没有扫描到模型，点「扫描模型」")
                } else {
                    text.append("共 ${rows.size} 个模型：\n\n")
                    rows.forEach { text.append("• ").append(it).append('\n') }
                }
                val crash = runCatching {
                    File(filesDir, "crash_last.txt").takeIf { it.exists() }?.readText()?.takeLast(2000)
                }.getOrNull()
                if (!crash.isNullOrBlank()) text.append("\n上次崩溃日志：\n").append(crash)
                dlg.setMessage(text.toString())
            }
        }
    }

    private var lastCpuTotal = 0L
    private var lastCpuIdle = 0L

    private fun startKeepAlive() {
        try {
            val intent = Intent(this, KeepAliveService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (_: Exception) {
        }
    }

    private fun stopKeepAlive() {
        runCatching { stopService(Intent(this, KeepAliveService::class.java)) }
    }

    private fun lanIp(): String? {
        return runCatching {
            java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
                .asSequence()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.asSequence() }
                .filterIsInstance<java.net.Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress }
                ?.hostAddress
        }.getOrNull()
    }

    private fun showApiDialog() {
        val prefs = getSharedPreferences("geniex_api", MODE_PRIVATE)
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(prefs.getInt("port", 18080).toString())
        }
        val box = android.widget.FrameLayout(this)
        val lp = android.widget.FrameLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        val m = (20 * resources.displayMetrics.density).toInt()
        lp.setMargins(m, m / 2, m, 0)
        box.addView(input, lp)

        val state = buildString {
            append("模型：").append(LlmRuntime.modelName)
            append(if (LlmRuntime.ready) "（已加载）" else "（未加载）").append("\n")
            append("状态：").append(if (ApiServer.running) "运行中" else "未启动").append("\n")
            append("本机：http://127.0.0.1:").append(ApiServer.port).append("/v1\n")
            lanIp()?.let { append("局域网：http://").append(it).append(":").append(ApiServer.port).append("/v1") }
        }

        AlertDialog.Builder(this)
            .setTitle("API 服务（OpenAI 兼容）")
            .setMessage(state)
            .setView(box)
            .setPositiveButton("启动") { _, _ ->
                val port = input.text.toString().toIntOrNull() ?: 18080
                prefs.edit().putInt("port", port).apply()
                startApiService(port)
            }
            .setNeutralButton("停止") { _, _ ->
                stopService(Intent(this, ApiService::class.java))
                ApiServer.stop()
                Toast.makeText(this, "API 已停止", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("保活设置") { _, _ -> requestBackgroundPermissions() }
            .show()
    }

    private fun startApiService(port: Int) {
        if (!LlmRuntime.ready) {
            Toast.makeText(this, "请先加载模型，再启动 API", Toast.LENGTH_LONG).show()
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 43)
        }
        val intent = Intent(this, ApiService::class.java).putExtra("port", port)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        Toast.makeText(this, "API 已启动：http://127.0.0.1:$port/v1", Toast.LENGTH_LONG).show()
    }

    private fun requestBackgroundPermissions() {
        try {
            val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        android.net.Uri.parse("package:$packageName"),
                    )
                )
            } else {
                Toast.makeText(this, "已允许后台运行", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "请在系统设置里允许后台运行", Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshModelSpinner(selectedId: String) {
        if (!::spModelList.isInitialized) return
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            runOnUiThread { refreshModelSpinner(selectedId) }
            return
        }
        val data = modelList.map {
            val map = mutableMapOf<String, String>()
            map["displayName"] = it.displayName
            map
        }
        spModelList.adapter = SimpleAdapter(
            this,
            data,
            R.layout.item_model,
            arrayOf("displayName"),
            intArrayOf(R.id.tv_model_id),
        )
        val idx = modelList.indexOfFirst { it.id == selectedId }
        if (idx >= 0) spModelList.setSelection(idx)
    }

    private fun initGenieXSdk() {
        GenieXSdk.getInstance().init(
            this,
            object : GenieXSdk.InitCallback {
                override fun onSuccess() {
                    // 拉取已导入模型；不自动加载，交给用户点“加载”。
                    loadImportedModels()
                }

                override fun onFailure(reason: String) {
                    Log.e(TAG, "GenieXSdk init failed: $reason")
                }
            },
        )
    }

    private fun onLoadModelSuccess(tip: String) {
        runOnUiThread {
            Toast
                .makeText(
                    this@MainActivity,
                    tip,
                    Toast.LENGTH_SHORT,
                ).show()
            // change UI
            btnAddImage.visibility = View.INVISIBLE
            if (isLoadVlmModel) {
                btnAddImage.visibility = View.VISIBLE
            }
            btnUnloadModel.visibility = View.VISIBLE
            llLoading.visibility = View.INVISIBLE
            btnStop.visibility = View.VISIBLE
            refreshSendButtonState()
        }
    }

    private fun onLoadModelFailed(tip: String) {
        runOnUiThread {
            vTip.visibility = View.GONE
            Toast.makeText(this@MainActivity, tip, Toast.LENGTH_SHORT).show()
            // change UI
            btnAddImage.visibility = View.INVISIBLE
            btnUnloadModel.visibility = View.GONE
            llLoading.visibility = View.INVISIBLE
        }
    }

    private fun hasLoadedModel(): Boolean = isLoadLlmModel || isLoadVlmModel

    /**
     * Send is enabled only when (a) a model is loaded, (b) no inference
     * is in flight, and (c) there is something to send — text or an
     * attached image (VLM only).
     */
    private fun stopGeneration() {
        modelScope.launch {
            runCatching {
                if (isLoadVlmModel) vlmWrapper.stopStream() else llmWrapper.stopStream()
            }
        }
        isGenerating = false
        removeLoadingIndicator()
        refreshSendButtonState()
        Toast.makeText(this, "已停止生成", Toast.LENGTH_SHORT).show()
    }

    private fun refreshSendButtonState() {
        runOnUiThread {
            val hasText = etInput.text?.isNotBlank() == true
            val hasAttachment = savedImageFiles.isNotEmpty()
            if (isGenerating) {
                btnSend.text = "停止"
                btnSend.isEnabled = true
            } else {
                btnSend.text = "发送"
                btnSend.isEnabled = hasLoadedModel() && (hasText || hasAttachment)
            }
        }
    }

    /**
     * Checks the Rust model manager's cache for [modelData]. Uses
     * `getPaths`, which canonicalises the name (so `ai-hub-models/<repo>`
     * and `qualcomm/<repo>` map to the same on-disk entry) and returns
     * null while the pull is still in `.inflight/`.
     */

    private var autoRetryCpu = false
    private var lastTtft = 0.0
    private var lastPrefill = 0.0
    private var lastDecode = 0.0

    private fun loadModel(
        selectModelData: ModelData,
        modelDataPluginId: String,
        nGpuLayers: Int,
        deviceId: String? = null,
    ) {
        modelScope.launch {
            resetLoadState()
            val managed = if (selectModelData.modelName.startsWith("local/")) {
                runCatching { ModelManagerWrapper.getPaths(selectModelData.modelName) }.getOrNull()
            } else null
            val modelPath2 = managed?.model_path ?: selectModelData.path
            if (modelPath2.isNullOrBlank() || !File(modelPath2).exists()) {
                onLoadModelFailed("模型文件不存在，请重新导入：${modelPath2 ?: "未设置路径"}")
                return@launch
            }
            val modelFile = File(modelPath2)
            val mmprojFile = managed?.mmproj_path?.takeIf { it.isNotEmpty() }?.let { File(it) }
                ?: modelFile.parentFile?.listFiles()
                    ?.firstOrNull { it.isFile && it.name.startsWith("mmproj", true) && it.name.endsWith(".gguf", true) }
            val pluginId = managed?.runtime_id?.ifEmpty { modelDataPluginId } ?: modelDataPluginId
            val resolvedDeviceId = deviceId
            when (selectModelData.type) {
                "chat", "llm" -> {
                    // QAIRT rejects non-zero n_ctx / n_gpu_layers (both fixed at compile
                    // time in the AI Hub bundle) — and the Kotlin ModelConfig defaults
                    // are non-zero, so zero them explicitly for the qairt path.
                    val isQairt = pluginId == "qairt"
                    val conf =
                        if (isQairt) {
                            ModelConfig(nCtx = 0, nGpuLayers = 0)
                        } else {
                            GenConfig.modelConfig(this@MainActivity, nGpuLayers)
                        }
                    LlmWrapper
                        .builder()
                        .llmCreateInput(
                            LlmCreateInput(
                                model_path = modelPath2,
                                tokenizer_path = managed?.tokenizer_path ?: "",
                                config = conf,
                                runtime_id = pluginId,
                                compute_unit = resolvedDeviceId ?: ComputeUnitValue.NPU.value,
                            ),
                        ).build()
                        .onSuccess { wrapper ->
                            isLoadLlmModel = true
                            llmWrapper = wrapper
                            autoRetryCpu = false
                            LlmRuntime.wrapper = wrapper
                            LlmRuntime.modelName = selectModelData.displayName
                            LlmRuntime.computeUnit = resolvedDeviceId ?: "npu"
                            LlmRuntime.isVlm = false
                            LlmRuntime.vlm = null
                            LlmRuntime.ready = true
                            startKeepAlive()
                            onLoadModelSuccess("llm model loaded")
                        }.onFailure { error ->
                            if (!autoRetryCpu && deviceId != "cpu") {
                                autoRetryCpu = true
                                runOnUiThread {
                                    Toast.makeText(
                                        this@MainActivity,
                                        "NPU/GPU 加载失败，自动改用 CPU 重试…",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                                loadModel(selectModelData, modelDataPluginId, nGpuLayers, "cpu")
                            } else {
                                onLoadModelFailed(error.message.toString())
                            }
                        }
                }

                "multimodal", "vlm" -> {
                    val isNpuVlm = pluginId == "qairt"
                    // Size image preprocessing from the tower this model actually
                    // ships, not from a constant: Qwen3.5-VL is 768/16 (576
                    // tokens) but Qwen2.5-VL is 560/14 (1600), so one hardcoded
                    // number mis-sizes every other model in the catalog.
                    vlmVisionConfig =
                        mmprojFile?.let { GgufVisionReader.read(it) }
                    vlmVisionConfig?.let {
                        Log.d(
                            TAG,
                            "vision tower: ${it.imageSize}px, patch ${it.patchSize}, " +
                                "merge ${it.spatialMergeSize} -> ${it.tokenCount} image tokens",
                        )
                    } ?: Log.w(TAG, "no vision config from mmproj; preprocessing at $FALLBACK_VLM_IMAGE_SIZE")
                    val config =
                        if (isNpuVlm) {
                            // QAIRT rejects non-zero n_ctx / n_gpu_layers for VLM too.
                            ModelConfig(nCtx = 0, nGpuLayers = 0, nThreads = 8)
                        } else {
                            ModelConfig(
                                // One image costs tokenCount tokens (576 on
                                // Qwen3.5-VL, 1600 on Qwen2.5-VL). nCtx = 1024
                                // left too little room for the prompt plus a
                                // reply, and a second image turn died inside
                                // mtmd_tokenize with "failed to initialize
                                // batch". Leave room for an image, its answer and
                                // a follow-up turn.
                                nCtx = vlmContextSize(vlmVisionConfig),
                                nThreads = 4,
                                // geniex >= 0.10 warms up with a multi-token batch;
                                // nBatch = 1 trips GGML_ASSERT(n_tokens_all <= n_batch).
                                nBatch = 2048,
                                nUBatch = 512,
                                nGpuLayers = nGpuLayers,
                            )
                        }
                    VlmWrapper
                        .builder()
                        .vlmCreateInput(
                            VlmCreateInput(
                                model_path = modelPath2,
                                mmproj_path = mmprojFile?.absolutePath,
                                config = config,
                                runtime_id = pluginId,
                                compute_unit = resolvedDeviceId ?: "HTP0",
                            ),
                        ).build()
                        .onSuccess {
                            isLoadVlmModel = true
                            vlmWrapper = it
                            LlmRuntime.vlm = it
                            LlmRuntime.isVlm = true
                            LlmRuntime.computeUnit = resolvedDeviceId ?: "npu"
                            LlmRuntime.modelName = selectModelData.displayName
                            LlmRuntime.ready = true
                            startKeepAlive()
                            onLoadModelSuccess("vlm model loaded")
                        }.onFailure { error ->
                            onLoadModelFailed(error.message.toString())
                        }
                }

                else -> {
                    onLoadModelFailed("model type error")
                }
            }
        }
    }

    private val pickModelLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) onModelPicked(uri)
        }

    /** Maps a SAF document Uri to a real filesystem path (local storage only). */
    private fun queryDisplayName(uri: Uri): String? =
        runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (c.moveToFirst() && idx >= 0) c.getString(idx) else null
            }
        }.getOrNull()

    private fun onModelPicked(uri: Uri) {
        val name = queryDisplayName(uri) ?: ""
        if (!name.lowercase().endsWith(".gguf")) {
            Toast.makeText(this, "请选择 .gguf 文件", Toast.LENGTH_LONG).show()
            return
        }
        importModelFile(uri)
    }

    private var pendingDeleteSource = true

    private fun showImportDialog() {
        AlertDialog.Builder(this)
            .setTitle("导入模型")
            .setMessage("SDK 需要导入后才能加载。导入时会复制到应用缓存：\n\n· 删除原文件：只占一份空间\n· 保留原文件：占两份空间")
            .setPositiveButton("导入并删除原文件") { _, _ ->
                pendingDeleteSource = true
                pickModelLauncher.launch(arrayOf("*/*"))
            }
            .setNeutralButton("导入并保留原文件") { _, _ ->
                pendingDeleteSource = false
                pickModelLauncher.launch(arrayOf("*/*"))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- model import / listing ----------------

    private fun importModelFile(uri: Uri) {
        if (hasLoadedModel()) {
            Toast.makeText(this, "请先卸载当前模型", Toast.LENGTH_SHORT).show()
            return
        }
        val name = queryDisplayName(uri) ?: "model.gguf"
        currentImport = name to 0
        binding.llDownloading.visibility = View.VISIBLE
        tvDownloadProgress.text = "复制中…"
        modelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val result = runCatching {
                ModelStore.import(
                    context = this@MainActivity,
                    uri = uri,
                    displayName = name,
                    deleteSource = pendingDeleteSource,
                    onProgress = { pct ->
                        currentImport = name to pct
                        runOnUiThread {
                            tvDownloadProgress.text = "$pct%"
                            refreshMyModelsDialog()
                        }
                    },
                )
            }
            currentImport = null
            runOnUiThread {
                binding.llDownloading.visibility = View.GONE
                result.onSuccess { imported ->
                    Toast.makeText(this@MainActivity, "导入完成：$imported", Toast.LENGTH_LONG).show()
                    loadImportedModels(imported)
                }.onFailure { error ->
                    Toast.makeText(this@MainActivity, error.message ?: "导入失败", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun loadImportedModels(selectName: String? = null) {
        modelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val items = ModelStore.list()
            modelList.clear()
            modelList.addAll(items)
            runOnUiThread {
                refreshModelSpinner(selectName ?: items.firstOrNull()?.id ?: "")
                modelList.firstOrNull { it.id == selectName }?.let { startLoadModel(it) }
            }
        }
    }

    // ---------------- dialogs ----------------

    private fun showMonitorDialog() {
        val dlg = AlertDialog.Builder(this)
            .setTitle("系统监控")
            .setMessage("读取中…")
            .setNegativeButton("关闭", null)
            .create()
        dlg.show()
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val runnable = object : Runnable {
            override fun run() {
                if (!dlg.isShowing) return
                dlg.setMessage(com.geniex.demo.Monitor.snapshot())
                handler.postDelayed(this, 1000)
            }
        }
        handler.post(runnable)
    }

    private fun showConfigDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 20)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(container) }
        val fields = linkedMapOf<String, EditText>()

        fun header(text: String) {
            container.addView(TextView(this).apply {
                this.text = text
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(0, 30, 0, 10)
            })
        }

        fun addRows(keys: List<String>) {
            keys.forEach { key ->
                val (default, labelText) = com.geniex.demo.GenConfig.fields.getValue(key)
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row.addView(TextView(this).apply {
                    text = labelText
                    width = (150 * resources.displayMetrics.density).toInt()
                    textSize = 13f
                })
                val edit = EditText(this).apply {
                    inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                        android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or
                        android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
                    setText(
                        if (key in com.geniex.demo.GenConfig.floatKeys)
                            com.geniex.demo.GenConfig.float(this@MainActivity, key, default).toString()
                        else com.geniex.demo.GenConfig.int(this@MainActivity, key, default.toInt()).toString()
                    )
                    textSize = 13f
                }
                row.addView(edit)
                container.addView(row)
                fields[key] = edit
            }
        }

        fun applyPreset(values: Map<String, Float>, thinking: Boolean) {
            values.forEach { (k, v) ->
                fields[k]?.setText(
                    if (k in com.geniex.demo.GenConfig.floatKeys) v.toString() else v.toInt().toString()
                )
            }
            enableThinking = thinking
            com.geniex.demo.GenConfig.setThinking(this, thinking)
            findViewById<TextView>(R.id.btn_thinking).text = if (thinking) "思考：开" else "思考：关"
        }

        val presets = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun presetButton(title: String, values: Map<String, Float>, thinking: Boolean = true) {
            presets.addView(Button(this).apply {
                text = title
                textSize = 11f
                setOnClickListener { applyPreset(values, thinking) }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        // OpenCode 后端：长上下文 + 思考开 + NPU 全卸载。
        presetButton(
            "OpenCode 32K",
            mapOf(
                "nCtx" to 32768f, "nThreads" to 6f, "nThreadsBatch" to 6f,
                "nBatch" to 512f, "nUBatch" to 128f, "nSeqMax" to 1f,
                "nGpuLayers" to 999f, "maxTokens" to 4096f,
                "temperature" to 0.4f, "topP" to 0.95f, "topK" to 40f, "minP" to 0.05f,
                "repetitionPenalty" to 1.0f, "presencePenalty" to 0.0f,
                "frequencyPenalty" to 0.0f, "seed" to -1f,
            ),
        )
        presetButton(
            "OpenCode 64K",
            mapOf(
                "nCtx" to 65536f, "nThreads" to 6f, "nThreadsBatch" to 6f,
                "nBatch" to 512f, "nUBatch" to 128f, "nSeqMax" to 1f,
                "nGpuLayers" to 999f, "maxTokens" to 4096f,
                "temperature" to 0.4f, "topP" to 0.95f, "topK" to 40f, "minP" to 0.05f,
                "repetitionPenalty" to 1.0f, "presencePenalty" to 0.0f,
                "frequencyPenalty" to 0.0f, "seed" to -1f,
            ),
        )
        presetButton(
            "CPU 兜底 16K",
            mapOf(
                "nCtx" to 16384f, "nThreads" to 8f, "nThreadsBatch" to 8f,
                "nBatch" to 256f, "nUBatch" to 64f, "nSeqMax" to 1f,
                "nGpuLayers" to 0f, "maxTokens" to 2048f,
                "temperature" to 0.4f, "topP" to 0.95f, "topK" to 40f, "minP" to 0.05f,
                "repetitionPenalty" to 1.0f, "presencePenalty" to 0.0f,
                "frequencyPenalty" to 0.0f, "seed" to -1f,
            ),
        )
        container.addView(presets)

        header("模型加载")
        addRows(listOf("nCtx", "nThreads", "nThreadsBatch", "nBatch", "nUBatch", "nSeqMax", "nGpuLayers"))
        header("生成采样")
        addRows(listOf("maxTokens", "temperature", "topP", "topK", "minP", "repetitionPenalty", "presencePenalty", "frequencyPenalty", "seed"))
        header("高级（留空 = 默认）")
        val textFields = linkedMapOf<String, EditText>()
        fun textRow(key: String, label: String, hint: String) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(TextView(this).apply {
                text = label
                width = (150 * resources.displayMetrics.density).toInt()
                textSize = 13f
            })
            val edit = EditText(this).apply {
                setText(com.geniex.demo.GenConfig.string(this@MainActivity, key))
                this.hint = hint
                textSize = 13f
            }
            row.addView(edit)
            container.addView(row)
            textFields[key] = edit
        }
        textRow("spec_type", "投机解码 spec_type", "draft-mtp")
        textRow("spec_draft_model", "草稿模型路径", "留空则用同一文件内的 MTP 头")
        textRow("power_mode", "能耗模式 power_mode", "performance / balance / powersave")
        textRow("chat_template_path", "自定义模板路径", "留空使用模型自带")
        textRow("stop_words", "停止词", "逗号分隔，如 </s>,<|end|>")

        val extraNumbers = linkedMapOf<String, EditText>()
        fun numberRow(key: String, label: String, default: Float) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(TextView(this).apply {
                text = label
                width = (150 * resources.displayMetrics.density).toInt()
                textSize = 13f
            })
            val edit = EditText(this).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                    android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or
                    android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
                setText(
                    if (key in com.geniex.demo.GenConfig.floatKeys)
                        com.geniex.demo.GenConfig.float(this@MainActivity, key, default).toString()
                    else com.geniex.demo.GenConfig.int(this@MainActivity, key, default.toInt()).toString()
                )
                textSize = 13f
            }
            row.addView(edit)
            container.addView(row)
            extraNumbers[key] = edit
        }
        numberRow("spec_n_max", "投机最大 token 数", 6f)
        numberRow("spec_n_min", "投机最小 token 数", 0f)
        numberRow("spec_p_min", "投机概率阈值", 0f)
        numberRow("sliding_window", "滑动窗口（1 开 / 0 关）", 0f)
        numberRow("sliding_window_keep", "滑动窗口保留 token", 0f)

        container.addView(TextView(this).apply {
            text = "提示：nGpuLayers=0 全部 CPU；999 表示尽量卸载到 GPU/NPU。修改后需重新 Load 模型。"
            textSize = 11f
            setPadding(0, 10, 0, 0)
        })

        AlertDialog.Builder(this)
            .setTitle("模型配置")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                val values = HashMap<String, Float>()
                fields.forEach { (key, edit) ->
                    edit.text.toString().toFloatOrNull()?.let { values[key] = it }
                }
                extraNumbers.forEach { (key, edit) ->
                    edit.text.toString().toFloatOrNull()?.let { values[key] = it }
                }
                com.geniex.demo.GenConfig.save(this, values)
                textFields.forEach { (key, edit) ->
                    com.geniex.demo.GenConfig.setString(this, key, edit.text.toString().trim())
                }
                Toast.makeText(this, "已保存，重新加载模型后生效", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showModelsDialog() {
        val labels = modelList.map { it.displayName }.toMutableList()
        labels.add("＋ 添加模型")
        AlertDialog.Builder(this)
            .setTitle("模型")
            .setItems(labels.toTypedArray()) { _, index ->
                if (index == labels.size - 1) {
                    showImportDialog()
                    return@setItems
                }
                val item = modelList[index]
                selectModelId = item.id
                refreshModelSpinner(item.id)
                if (hasLoadedModel()) {
                    Toast.makeText(this, "请先卸载当前模型", Toast.LENGTH_SHORT).show()
                } else {
                    startLoadModel(item)
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showSettingsDialog() {
        val items = arrayOf("模型配置", "系统监控", "性能压测", "切换外观", "权限与后台", "关于")
        AlertDialog.Builder(this)
            .setTitle("设置")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showConfigDialog()
                    1 -> showMonitorDialog()
                    2 -> runBenchmark()
                    3 -> showThemePicker()
                    4 -> requestBackgroundPermissions()
                    5 -> AlertDialog.Builder(this)
                        .setTitle("GenieX")
                        .setMessage(
                            "本地大模型推理 + OpenAI 兼容 API\n\n" +
                                "模型：${LlmRuntime.modelName}\n" +
                                "后端：GenieX SDK (llama.cpp / Hexagon NPU)"
                        )
                        .setPositiveButton("好", null)
                        .show()
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showInspectorDialog() {
        val text = buildString {
            append("模型：").append(LlmRuntime.modelName).append('\n')
            append("上下文：").append(GenConfig.int(this@MainActivity, "nCtx")).append('\n')
            append("温度：").append(GenConfig.float(this@MainActivity, "temperature")).append('\n')
            append("思考：").append(if (enableThinking) "开" else "关").append('\n')
            if (LlmRuntime.ready) {
                append("后端：").append(LlmRuntime.computeUnit.uppercase()).append("\n\n")
            } else append('\n')
            if (lastDecode > 0) {
                append(String.format(Locale.US, "上一次：TTFT %.0f ms · prefill %.1f · decode %.1f tok/s\n\n",
                    lastTtft, lastPrefill, lastDecode))
            } else {
                append("还没有生成记录\n\n")
            }
            append(Monitor.snapshot())
        }
        AlertDialog.Builder(this)
            .setTitle("运行状态")
            .setMessage(text)
            .setPositiveButton("压测") { _, _ -> runBenchmark() }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showThemePicker() {
        val labels = ThemeManager.presets.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("外观")
            .setSingleChoiceItems(labels, ThemeManager.index(this)) { dialog, which ->
                ThemeManager.setIndex(this, which)
                dialog.dismiss()
                recreate()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toggleTheme() {
        val prefs = getSharedPreferences("geniex_ui", MODE_PRIVATE)
        val dark = !prefs.getBoolean("dark", true)
        prefs.edit().putBoolean("dark", dark).apply()
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
            if (dark) androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
            else androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO
        )
        recreate()
    }

    private fun setListeners() {
        btnAddImage.setOnClickListener {
            openGallery()
        }

        btnClearHistory.setOnClickListener {
            clearHistory()
        }
        findViewById<Button>(R.id.btn_import).setOnClickListener {
            pendingDeleteSource = false
            pickModelLauncher.launch(arrayOf("*/*"))
        }
        findViewById<Button>(R.id.btn_monitor).setOnClickListener {
            showMonitorDialog()
        }
        enableThinking = GenConfig.thinking(this)
        findViewById<TextView>(R.id.btn_thinking).apply {
            text = if (enableThinking) "思考：开" else "思考：关"
            setOnClickListener {
                enableThinking = !enableThinking
                GenConfig.setThinking(this@MainActivity, enableThinking)
                text = if (enableThinking) "思考：开" else "思考：关"
            }
        }
        findViewById<Button>(R.id.btn_theme).setOnClickListener { showThemePicker() }
        findViewById<Button>(R.id.btn_api).setOnClickListener {
            showApiDialog()
        }
        /*
         * Step 4. load model
         */
        btnLoadModel.setOnClickListener {
            val selectModelData = modelList.firstOrNull { it.id == selectModelId }
            if (selectModelData == null) {
                Toast.makeText(this, "模型未选中，请重新选择", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            Log.d(TAG, "current select model data:$selectModelData")
            if (hasLoadedModel()) {
                Toast.makeText(this@MainActivity, "please unload first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val imported = selectModelData.modelName.startsWith("local/")
            val path = selectModelData.path
            if (!imported && (path.isNullOrBlank() || !File(path).exists())) {
                Toast.makeText(this, "模型文件不存在，请重新添加", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            startLoadModel(selectModelData)
        }

        /*
         * Step 5. send message
         */
        btnSend.setOnClickListener {
            if (isGenerating) {
                stopGeneration()
                return@setOnClickListener
            }
            if (!hasLoadedModel()) {
                Toast
                    .makeText(this@MainActivity, "please load model first", Toast.LENGTH_SHORT)
                    .show()
                return@setOnClickListener
            }
            // Guard against re-entry: a second click while a previous
            // generate() is still running would race on the native handle
            // and crash the app.
            if (isGenerating) return@setOnClickListener
            isGenerating = true
            refreshSendButtonState()

            if (savedImageFiles.isNotEmpty()) {
                messages.add(Message("", MessageType.IMAGES, savedImageFiles.map { it }))
                reloadRecycleView()
            }

            val inputString = etInput.text.trim().toString()
            etInput.setText("")
            etInput.clearFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(etInput.windowToken, 0)

            if (inputString.isNotEmpty()) {
                messages.add(Message(inputString, MessageType.USER))
                reloadRecycleView()
            }

            showLoadingIndicator()

            val supportFunctionCall = false
            var tools: String? = null
            if (supportFunctionCall) {
                // if this model support 'function call'
                tools =
                    "[{\"type\":\"function\",\"function\":{\"name\": \"campaign_investigation\",\"description\": \"Check campaign limits and determine appropriate action. If customer has reached limit, return a message (hardcoded or generated by model). If limit not reached, contact support.\",\"parameters\": {\"type\": \"object\", \"properties\":{\"campaign_name\":{\"type\": \"string\",\"description\": \"The name of the campaign to investigate\"}}, \"required\":[\"campaign_name\"]}}}]"
            }

            if (!hasLoadedModel()) {
                Toast.makeText(this@MainActivity, "model not loaded", Toast.LENGTH_SHORT).show()
                isGenerating = false
                refreshSendButtonState()
                return@setOnClickListener
            }

            modelScope.launch {
                try {
                    val selectModelData = modelList.firstOrNull { it.id == selectModelId }
                    if (selectModelData == null) {
                        Toast.makeText(this@MainActivity, "模型未选中，请重新选择", Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    val isNpu = selectModelData.runtime == "qairt"
                    Log.d(TAG, "isNpu: $isNpu")

                    val sb = StringBuilder()
                    if (isLoadVlmModel) {
                        val contents =
                            savedImageFiles
                                .map {
                                    VlmContent("image", it.absolutePath)
                                }.toMutableList()
                        contents.add(VlmContent("text", inputString))
                        clearImages()
                        val sendMsg = VlmChatMessage(role = "user", contents = contents)
                        vlmChatList.add(sendMsg)

                        Log.d(TAG, "before apply chat template:$vlmChatList")
                        vlmWrapper
                            .applyChatTemplate(vlmChatList.toTypedArray(), tools, enableThinking)
                            .onSuccess { result ->
                                Log.d(TAG, "vlm chat template:${result.formattedText}")
                                val baseConfig =
                                    GenConfig.generationConfig(this@MainActivity)
                                // Only inject the current turn's media: SDK tokenizes
                                // incrementally, so re-passing history bitmaps breaks
                                // mtmd_tokenize (markers/bitmaps mismatch).
                                val configWithMedia =
                                    vlmWrapper.injectMediaPathsToConfig(
                                        arrayOf(sendMsg),
                                        baseConfig,
                                    )

                                Log.d(TAG, "Config has ${configWithMedia.imageCount} images")

                                vlmWrapper
                                    .generateStreamFlow(
                                        result.formattedText,
                                        configWithMedia,
                                    ).collect { handleResult(sb, it) }
                            }.onFailure {
                                runOnUiThread {
                                    Toast
                                        .makeText(
                                            this@MainActivity,
                                            it.message,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                }
                            }
                    } else {
                        chatList.add(ChatMessage(role = "user", inputString))
                        // Apply chat template and generate
                        llmWrapper
                            .applyChatTemplate(
                                chatList.toTypedArray(),
                                tools,
                                enableThinking,
                            ).onSuccess { templateOutput ->
                                Log.d(TAG, "chat template:${templateOutput.formattedText}")
                                llmWrapper
                                    .generateStreamFlow(
                                        prompt = templateOutput.formattedText,
                                        config = GenConfig.generationConfig(this@MainActivity),
                                    ).collect { streamResult ->
                                        handleResult(sb, streamResult)
                                    }
                            }.onFailure { error ->
                                runOnUiThread {
                                    Toast
                                        .makeText(
                                            this@MainActivity,
                                            error.message,
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                }
                            }
                    }

                    clearImages()
                } finally {
                    removeLoadingIndicator()
                    isGenerating = false
                    refreshSendButtonState()
                }
            }
        }

        /*
         * Step 6. others
         */
        btnUnloadModel.setOnClickListener {
            if (!hasLoadedModel()) {
                Toast.makeText(this@MainActivity, "model not loaded", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            // Unload model and cleanup
            val handleUnloadResult = fun(result: Int) {
                LlmRuntime.ready = false
                LlmRuntime.wrapper = null
                LlmRuntime.vlm = null
                LlmRuntime.isVlm = false
                stopKeepAlive()
                resetLoadState()
                chatList.clear()
                vlmChatList.clear()
                runOnUiThread {
                    vTip.visibility = View.GONE
                    btnUnloadModel.visibility = View.GONE
                    btnStop.visibility = View.GONE
                    btnAddImage.visibility = View.INVISIBLE
                    messages.clear()
                    clearImages()
                    reloadRecycleView()
                    Toast
                        .makeText(
                            this@MainActivity,
                            if (result == 0) {
                                "unload success"
                            } else {
                                "unload failed and error code: $result"
                            },
                            Toast.LENGTH_SHORT,
                        ).show()
                    refreshSendButtonState()
                }
            }
            modelScope.launch {
                if (isLoadVlmModel) {
                    vlmWrapper.stopStream()
                    vlmWrapper.destroy()
                    vlmChatList.clear()
                    handleUnloadResult(0)
                } else if (isLoadLlmModel) {
                    llmWrapper.stopStream()
                    llmWrapper.destroy()
                    chatList.clear()
                    handleUnloadResult(0)
                } else {
                    handleUnloadResult(0)
                }
            }
        }
        btnStop.setOnClickListener { runBenchmark() }
    }

    /** 3 轮固定提示词压测，输出 TTFT / prefill / decode 与设备状态。 */
    private fun runBenchmark() {
        val wrapper = LlmRuntime.wrapper
        if (!LlmRuntime.ready || wrapper == null) {
            Toast.makeText(this, "请先加载模型", Toast.LENGTH_SHORT).show()
            return
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("性能压测")
            .setMessage("准备中…")
            .setNegativeButton("关闭", null)
            .create()
        dlg.show()

        modelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val prompt = buildString {
                repeat(40) {
                    append("请详细分析下面这段代码的作用、边界条件、潜在 bug 和优化方向，并给出示例。\n")
                }
            }
            val rounds = 3
            val rows = ArrayList<String>()
            val ttfts = ArrayList<Double>()
            val prefills = ArrayList<Double>()
            val decodes = ArrayList<Double>()

            for (i in 1..rounds) {
                runOnUiThread { dlg.setMessage("第 $i/$rounds 轮生成中…") }
                runCatching { wrapper.reset() }
                var profile: com.geniex.sdk.bean.ProfilingData? = null
                runCatching {
                    wrapper
                        .generateStreamFlow(prompt, config = GenConfig.generationConfig(this@MainActivity, 128))
                        .collect { result ->
                            if (result is LlmStreamResult.Completed) profile = result.profile
                        }
                }.onFailure { error ->
                    runOnUiThread { dlg.setMessage("压测失败：${error.message}") }
                    return@launch
                }
                val p = profile ?: continue
                ttfts.add(p.ttftMs)
                prefills.add(p.prefillSpeed)
                decodes.add(p.decodingSpeed)
                rows.add(
                    String.format(
                        Locale.US,
                        "第%d轮  TTFT %.0f ms | prefill %.1f tok/s | decode %.1f tok/s | 生成 %d tok",
                        i, p.ttftMs, p.prefillSpeed, p.decodingSpeed, p.generatedTokens,
                    )
                )
            }

            if (ttfts.isEmpty()) {
                runOnUiThread { dlg.setMessage("没有拿到有效结果") }
                return@launch
            }
            val avgTtft = ttfts.average()
            val avgPrefill = prefills.average()
            val avgDecode = decodes.average()
            val summary = String.format(
                Locale.US,
                "平均 TTFT %.0f ms\n平均 prefill %.1f tok/s\n平均 decode %.1f tok/s",
                avgTtft, avgPrefill, avgDecode,
            )
            val device = Monitor.snapshot().lines().take(6).joinToString("\n")
            val report = buildString {
                append("模型：").append(LlmRuntime.modelName).append('\n')
                append("上下文：").append(GenConfig.int(this@MainActivity, "nCtx")).append('\n')
                append(rows.joinToString("\n")).append("\n\n")
                append(summary).append("\n\n").append(device)
            }
            runCatching {
                val json = org.json.JSONObject()
                    .put("model", LlmRuntime.modelName)
                    .put("nCtx", GenConfig.int(this@MainActivity, "nCtx"))
                    .put("avg_ttft_ms", avgTtft)
                    .put("avg_prefill_tok_s", avgPrefill)
                    .put("avg_decode_tok_s", avgDecode)
                    .put("rounds", org.json.JSONArray(rows))
                    .put("device", device)
                val text = json.toString(2)
                File(filesDir, "bench_report.json").writeText(text)
                saveReportToDownloads("geniex_bench.json", text)
            }
            runOnUiThread {
                dlg.setMessage("$report\n\n报告已保存：下载/geniex_bench.json")
            }
        }
    }

    private fun startLoadModel(selectModelData: ModelData) {
        vTip.visibility = View.VISIBLE
        llLoading.visibility = View.VISIBLE

        val supportPluginIds = selectModelData.getSupportPluginIds()
        Log.d(TAG, "support plugin_id:$supportPluginIds")
        var modelDataPluginId = "llama_cpp"
        var nGpuLayers = 0
        if (supportPluginIds.size > 1) {
            val dialogBinding = DialogSelectPluginIdBinding.inflate(layoutInflater)
            val isGgufLlmModel =
                !selectModelData.isNpuModel() &&
                    (selectModelData.type == "chat" || selectModelData.type == "llm")
            supportPluginIds.forEach {
                when (it) {
                    "cpu" -> {
                        dialogBinding.rbCpu.visibility = View.VISIBLE
                    }

                    "gpu" -> {
                        dialogBinding.rbGpu.visibility = View.VISIBLE
                    }

                    "npu" -> {
                        dialogBinding.rbNpu.visibility = View.VISIBLE
                        dialogBinding.rbNpu.isChecked = true
                    }
                }
            }
            if (isGgufLlmModel) {
                dialogBinding.rbNpu.visibility = View.VISIBLE
            }
            dialogBinding.rgSelectPluginId.setOnCheckedChangeListener { _, checkedId ->
                dialogBinding.llGpuLayers.visibility =
                    if (checkedId == R.id.rb_gpu) View.VISIBLE else View.GONE
            }

            val dialogOnClickListener =
                object : CustomDialogInterface.OnClickListener() {
                    override fun onClick(
                        dialog: DialogInterface?,
                        which: Int,
                    ) {
                        nGpuLayers = 0
                        var ggufLlmDeviceId: String? = null
                        val checkedId = dialogBinding.rgSelectPluginId.checkedRadioButtonId
                        if (checkedId == R.id.rb_gpu) {
                            if (dialogBinding.llGpuLayers.visibility == View.VISIBLE) {
                                nGpuLayers =
                                    dialogBinding.etGpuLayers.text
                                        .toString()
                                        .toIntOrNull() ?: 0
                                if (nGpuLayers == 0) {
                                    Toast
                                        .makeText(
                                            this@MainActivity,
                                            "nGpuLayers min value is 1",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    return
                                }
                            }
                            ggufLlmDeviceId = ComputeUnitValue.GPU.value
                        } else if (checkedId == R.id.rb_npu) {
                            nGpuLayers = 999
                            ggufLlmDeviceId = ComputeUnitValue.NPU.value
                        } else if (checkedId == R.id.rb_cpu) {
                            ggufLlmDeviceId = ComputeUnitValue.CPU.value
                        }
                        when (which) {
                            DialogInterface.BUTTON_POSITIVE -> {
                                dialog?.dismiss()
                                loadModel(selectModelData, modelDataPluginId, nGpuLayers, ggufLlmDeviceId)
                            }

                            DialogInterface.BUTTON_NEGATIVE -> {
                                llLoading.visibility = View.INVISIBLE
                                vTip.visibility = View.GONE
                            }
                        }
                    }
                }
            val alertDialog =
                AlertDialog
                    .Builder(this)
                    .setView(dialogBinding.root)
                    .setNegativeButton("取消", dialogOnClickListener)
                    .setPositiveButton("确定", dialogOnClickListener)
                    .setCancelable(false)
                    .create()
            alertDialog.show()
            dialogOnClickListener.resetPositiveButton(alertDialog)
        } else {
            val deviceId = if ("npu" == supportPluginIds[0]) ComputeUnitValue.NPU.value else null
            loadModel(selectModelData, "llama_cpp", nGpuLayers, deviceId)
        }
    }

    fun handleResult(
        sb: StringBuilder,
        streamResult: LlmStreamResult,
    ) {
        when (streamResult) {
            is LlmStreamResult.Token -> {
                removeLoadingIndicator()
                runOnUiThread {
                    sb.append(streamResult.text)
                    Message(sb.toString(), MessageType.ASSISTANT).let { lastMsg ->
                        val size = messages.size
                        if (size == 0) {
                            messages.add(lastMsg)
                        } else {
                            val msg = messages[size - 1]
                            if (msg.type != MessageType.ASSISTANT) {
                                messages.add(lastMsg)
                            } else {
                                messages[size - 1] = lastMsg
                            }
                        }
                    }
                    adapter.notifyDataSetChanged()
                }
                Log.d(TAG, "Token: ${streamResult.text}")
            }

            is LlmStreamResult.Completed -> {
                lastTtft = streamResult.profile.ttftMs
                lastPrefill = streamResult.profile.prefillSpeed
                lastDecode = streamResult.profile.decodingSpeed
                removeLoadingIndicator()
                if (isLoadVlmModel) {
                    vlmChatList.add(
                        VlmChatMessage(
                            "assistant",
                            listOf(VlmContent("text", sb.toString())),
                        ),
                    )
                } else {
                    chatList.add(ChatMessage("assistant", sb.toString()))
                }

                runOnUiThread {
                    val content = sb.toString()
                    val size = messages.size
                    if (size == 0) {
                        messages.add(Message(content, MessageType.ASSISTANT))
                    } else {
                        messages[size - 1] = Message(content, MessageType.ASSISTANT)
                    }

                    val ttft = String.format(Locale.US, "%.2f", streamResult.profile.ttftMs)
                    val promptTokens = streamResult.profile.promptTokens
                    val prefillSpeed =
                        String.format(Locale.US, "%.2f", streamResult.profile.prefillSpeed)

                    val generatedTokens = streamResult.profile.generatedTokens
                    val decodingSpeed =
                        String.format(Locale.US, "%.2f", streamResult.profile.decodingSpeed)

                    val profileData =
                        "TTFT: $ttft ms; Prompt Tokens: $promptTokens; \nPrefilling Speed: $prefillSpeed tok/s\nGenerated Tokens: $generatedTokens; Decoding Speed: $decodingSpeed tok/s"
                    messages.add(
                        Message(
                            profileData,
                            MessageType.PROFILE,
                        ),
                    )
                    reloadRecycleView()
                }
                Log.d(TAG, "Completed: ${streamResult.profile}")
            }

            is LlmStreamResult.Error -> {
                removeLoadingIndicator()
                runOnUiThread {
                    val reason = streamResult.throwable.message ?: streamResult.throwable.toString()
                    messages.add(Message("Error: $reason", MessageType.PROFILE))
                    reloadRecycleView()
                }
                Log.d(TAG, "Error: $streamResult")
            }
        }
    }

    private fun openGallery() {
        val intent = Intent(Intent.ACTION_PICK, null)
        intent.setDataAndType(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*")
        startActivityForResult(intent, 1)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == 0) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                openGallery()
            } else {
                Toast.makeText(this, "Not allow", Toast.LENGTH_SHORT).show()
            }
        } else if (requestCode == 2001) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                openCamera()
            } else {
                Toast.makeText(this, "Camera not allow", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        super.onActivityResult(requestCode, resultCode, data)

        var bitmap: Bitmap? = null
        if (requestCode == 1) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                val inputStream = contentResolver.openInputStream(data.data!!)
                bitmap = BitmapFactory.decodeStream(inputStream)
            }
        } else if (requestCode == 1001 && resultCode == Activity.RESULT_OK) {
            photoFile?.let {
                bitmap = BitmapFactory.decodeFile(it.absolutePath)
            }
        }

        bitmap?.let {
            try {
                val file = File(filesDir, "chat_${System.currentTimeMillis()}.jpg")
                val success = saveBitmapToFile(it, file)
                if (success) {
                    Log.d(TAG, "Save success: ${file.absolutePath}")
                    savedImageFiles.add(file)
                    refreshTopScrollContainer()
                } else {
                    Toast.makeText(this, "Save Image failed", Toast.LENGTH_SHORT).show()
                }
            } catch (e: FileNotFoundException) {
                Log.e(TAG, "save image failed", e)
            }
        }
    }

    private fun saveBitmapToFile(
        bitmap: Bitmap,
        file: File,
    ): Boolean =
        try {
            val tempDir = File(this.filesDir, "tmp").apply { if (!exists()) mkdirs() }

            val tempFile =
                File(
                    tempDir,
                    "tmp_${System.currentTimeMillis()}.jpg",
                )
            FileOutputStream(tempFile).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 100, out)
            }

            // Crop straight from the full-size temp file. Pre-downscaling on the
            // *longest* edge first would leave the shorter edge under the target
            // (e.g. 448x355), forcing squareCrop to upscale it back — two lossy
            // resamples for a softer result. squareCrop samples down internally.
            ImgUtil.squareCrop(
                imageFile = tempFile,
                outFile = file,
                size = vlmVisionConfig?.imageSize ?: FALLBACK_VLM_IMAGE_SIZE,
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "saveBitmapToFile failed", e)
            false
        }

    private fun clearHistory() {
        // 生成过程中清空会移除 messages 里正在写入的最后一条，必须先停。
        if (isGenerating) stopGeneration()
        if (isLoadLlmModel) {
            chatList.clear()
            modelScope.launch {
                llmWrapper.reset()
            }
        }
        if (isLoadVlmModel) {
            vlmChatList.clear()
            modelScope.launch {
                vlmWrapper.reset()
            }
        }
        messages.clear()
        clearImages()
        reloadRecycleView()
    }

    private var popupWindow: PopupWindow? = null

    private fun showPopupMenu(anchorView: View) {
        if (popupWindow?.isShowing == true) {
            popupWindow?.dismiss()
            return
        }

        val popupView = LayoutInflater.from(this).inflate(R.layout.menu_layout, null)

        popupWindow =
            PopupWindow(
                popupView,
                anchorView.width * 2,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                true,
            )

        popupWindow?.isOutsideTouchable = true
        popupWindow?.elevation = 10f

        val btnCamera = popupView.findViewById<Button>(R.id.btn_camera)
        val btnPhoto = popupView.findViewById<Button>(R.id.btn_photo)

        btnCamera.setOnClickListener {
            popupWindow?.dismiss()
            checkAndOpenCamera()
        }
        btnPhoto.setOnClickListener {
            popupWindow?.dismiss()
            openGallery()
        }

        popupView.measure(
            View.MeasureSpec.UNSPECIFIED,
            View.MeasureSpec.UNSPECIFIED,
        )
        val popupHeight = popupView.measuredHeight
        popupWindow?.showAsDropDown(anchorView, 0, -anchorView.height - popupHeight)
    }

    private var photoUri: Uri? = null
    private var photoFile: File? = null

    private fun checkAndOpenCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA),
                2001,
            )
        } else {
            openCamera()
        }
    }

    private fun openCamera() {
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        photoFile =
            File(
                getExternalFilesDir(Environment.DIRECTORY_PICTURES),
                "photo_${System.currentTimeMillis()}.jpg",
            )
        photoUri =
            FileProvider.getUriForFile(
                this,
                "${applicationContext.packageName}.fileprovider",
                photoFile!!,
            )

        intent.putExtra(MediaStore.EXTRA_OUTPUT, photoUri)
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        startActivityForResult(intent, 1001)
    }

    private fun clearImages() {
        savedImageFiles.clear()
        refreshTopScrollContainer()
    }

    private fun refreshTopScrollContainer() {
        refreshSendButtonState()
        runOnUiThread {
            topScrollContainer.removeAllViews()
            if (savedImageFiles.isEmpty()) {
                scrollImages.visibility = View.GONE
                return@runOnUiThread
            }

            scrollImages.visibility = View.VISIBLE

            for (file in savedImageFiles) {
                val itemView =
                    LayoutInflater
                        .from(this)
                        .inflate(R.layout.item_image_scroll, topScrollContainer, false)
                val ivImage = itemView.findViewById<ImageView>(R.id.iv_image)
                val btnRemove = itemView.findViewById<ImageButton>(R.id.btn_remove)

                ivImage.setImageURI(Uri.fromFile(file))

                btnRemove.setOnClickListener {
                    savedImageFiles.remove(file)
                    refreshTopScrollContainer()
                }
                topScrollContainer.addView(itemView)
            }
        }
    }

    private fun reloadRecycleView() {
        adapter.notifyDataSetChanged()
        binding.rvChat.scrollToPosition(messages.size - 1)
    }

    private fun showLoadingIndicator() {
        runOnUiThread {
            if (loadingMessageIndex >= 0) return@runOnUiThread
            messages.add(Message("", MessageType.LOADING))
            loadingMessageIndex = messages.size - 1
            reloadRecycleView()
        }
    }

    private fun removeLoadingIndicator() {
        runOnUiThread {
            val idx = loadingMessageIndex
            if (idx < 0 || idx >= messages.size) {
                loadingMessageIndex = -1
                return@runOnUiThread
            }
            if (messages[idx].type == MessageType.LOADING) {
                messages.removeAt(idx)
                adapter.notifyItemRemoved(idx)
            }
            loadingMessageIndex = -1
        }
    }

    companion object {
        private const val TAG = "GenieXDemo"

        /**
         * Square edge length used for image preprocessing when the mmproj GGUF
         * does not declare one. Only a fallback — the real value is read per
         * model by [GgufVisionReader], since feeding a tower a smaller square
         * than it was trained on silently discards detail.
         */
        private const val FALLBACK_VLM_IMAGE_SIZE = 448

        /** Room for an image, its answer, and a follow-up turn, over the image cost. */
        private const val VLM_CTX_HEADROOM = 2048

        /** nCtx must be at least this regardless of image cost. */
        private const val VLM_MIN_CTX = 4096

        /**
         * Context size that fits one image of [vision]'s token cost plus room to
         * answer and ask again. Rounded up to a power of two, which is what
         * llama.cpp KV-cache allocation prefers.
         */
        private fun vlmContextSize(vision: GgufVisionConfig?): Int {
            val needed = (vision?.tokenCount ?: 0) + VLM_CTX_HEADROOM
            var ctx = VLM_MIN_CTX
            while (ctx < needed) ctx *= 2
            return ctx
        }
    }
}
