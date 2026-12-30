package com.kaori.codex

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.kaori.codex.bridge.CodexAccessibilityService
import com.kaori.codex.bridge.CodexFileStore
import com.kaori.codex.bridge.CodexForegroundService
import com.kaori.codex.bridge.CodexWorkflowRuntime
import com.kaori.codex.bridge.CodexWorkflowStore
import com.kaori.codex.protocol.CodexToolCatalog
import com.kaori.codex.protocol.CodexToolRegistry
import com.kaori.codex.protocol.CodexToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Lightweight bridge dashboard: permissions, tool testing, previews, workflows, media and stats. */
class MainActivity : Activity() {
    private var accessibilityPrompted = false
    private var notificationRequestInFlight = false
    private var initialized = false

    private lateinit var statusText: TextView
    private lateinit var statsText: TextView
    private lateinit var categorySpinner: Spinner
    private lateinit var toolSpinner: Spinner
    private lateinit var toolSchemaText: TextView
    private lateinit var argsInput: EditText
    private lateinit var toolResultText: TextView
    private lateinit var previewInfoText: TextView
    private lateinit var previewText: TextView
    private lateinit var previewImage: ImageView
    private lateinit var workflowListContainer: LinearLayout
    private lateinit var workflowIdInput: EditText
    private lateinit var workflowEditor: EditText
    private lateinit var workflowMessageText: TextView
    private lateinit var runIdInput: EditText
    private lateinit var runStatusText: TextView
    private lateinit var scheduleContainer: LinearLayout
    private lateinit var recordStatusText: TextView
    private lateinit var streamStatusText: TextView
    private lateinit var mediaText: TextView

    private var allTools: List<CodexToolSpec> = emptyList()
    private var filteredTools: List<CodexToolSpec> = emptyList()
    private val categories = ArrayList<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        allTools = CodexToolCatalog.load(this).tools.values.toList()
        categories.add("all")
        categories.addAll(allTools.map { it.category }.distinct().sorted())
        setContentView(buildDashboard())
        startBridgeService()
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        if (!notificationRequestInFlight && !initialized) {
            continueInitialization()
        }
        refreshStatus()
    }

    private fun continueInitialization() {
        if (!isAccessibilityEnabled()) {
            if (!accessibilityPrompted) {
                accessibilityPrompted = true
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationRequestInFlight = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_REQUEST_CODE)
            return
        }
        initialized = true
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return CodexAccessibilityService.connected() != null
        val expectedNames = setOf(
            "$packageName/.bridge.CodexAccessibilityService",
            "$packageName/com.kaori.codex.bridge.CodexAccessibilityService",
        )
        return enabledServices.split(':').any { service ->
            expectedNames.any { it.equals(service, ignoreCase = true) }
        }
    }

    private fun startBridgeService() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, CodexForegroundService::class.java))
        } catch (_: IllegalStateException) {
            // Android may reject a background start after a delayed boot event.
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == NOTIFICATION_REQUEST_CODE) {
            notificationRequestInFlight = false
            initialized = true
            refreshStatus()
        }
    }

    // --- dashboard construction -------------------------------------------

    private fun buildDashboard(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(28))
        }
        root.addView(TextView(this).apply {
            text = "Codex Android Bridge"
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xff1565c0.toInt())
        })
        root.addView(TextView(this).apply {
            text = "本地优先的 Android 感知、交互、系统管理与自动化运行时"
            textSize = 12f
            setPadding(0, dp(2), 0, dp(10))
        })

        // Status & performance
        root.addView(sectionTitle("服务状态与性能"))
        statusText = TextView(this).apply {
            textSize = 12f
            setTextIsSelectable(true)
            setPadding(0, dp(4), 0, dp(4))
        }
        root.addView(statusText)
        root.addView(buttonRow(
            "刷新状态" to { refreshStatus() },
            "无障碍设置" to { runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } },
            "刷新统计" to { refreshStats() },
        ))
        statsText = TextView(this).apply {
            textSize = 11f
            setTypeface(Typeface.MONOSPACE)
            setTextIsSelectable(true)
            setPadding(0, dp(4), 0, dp(8))
        }
        root.addView(statsText)
        root.addView(buttonRow(
            "启动本地服务" to { runToolCall("bridge.server_start", emptyMap()) { workflowMessageText.text = it } },
            "停止本地服务" to { runToolCall("bridge.server_stop", emptyMap()) { workflowMessageText.text = it } },
            "本地服务状态" to { runToolCall("bridge.server_status", emptyMap()) { workflowMessageText.text = it } },
        ))

        // Tool explorer
        root.addView(sectionTitle("工具列表与调用测试"))
        categorySpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, categories).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val category = categories[position]
                    filteredTools = if (category == "all") allTools else allTools.filter { it.category == category }
                    val labels = filteredTools.map { "${it.name} — ${it.summary}" }
                    toolSpinner.adapter = ArrayAdapter(
                        this@MainActivity,
                        android.R.layout.simple_spinner_item,
                        labels,
                    ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        root.addView(categorySpinner)
        toolSpinner = Spinner(this).apply {
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    filteredTools.getOrNull(position)?.let { showToolSchema(it) }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        root.addView(toolSpinner)
        toolSchemaText = TextView(this).apply {
            textSize = 11f
            setTypeface(Typeface.MONOSPACE)
            setTextIsSelectable(true)
            setPadding(0, dp(4), 0, dp(4))
        }
        root.addView(toolSchemaText)
        argsInput = EditText(this).apply {
            hint = "参数 JSON，例如 {\"mode\":\"compact\"}"
            textSize = 12f
            setTypeface(Typeface.MONOSPACE)
            minLines = 2
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        root.addView(argsInput)
        root.addView(buttonRow("调用工具" to { testSelectedTool() }))
        toolResultText = TextView(this).apply {
            textSize = 11f
            setTypeface(Typeface.MONOSPACE)
            setTextIsSelectable(true)
            setPadding(0, dp(4), 0, dp(8))
        }
        root.addView(toolResultText)

        // Screen preview
        root.addView(sectionTitle("当前屏幕、节点预览与元素标注"))
        root.addView(buttonRow(
            "刷新 UI 预览" to { refreshUiPreview() },
            "刷新标注截图" to { refreshAnnotatedPreview() },
        ))
        previewInfoText = TextView(this).apply {
            textSize = 11f
            setTextIsSelectable(true)
        }
        root.addView(previewInfoText)
        previewText = TextView(this).apply {
            textSize = 11f
            setTypeface(Typeface.MONOSPACE)
            setTextIsSelectable(true)
            setPadding(0, dp(4), 0, dp(6))
        }
        root.addView(previewText)
        previewImage = ImageView(this).apply {
            adjustViewBounds = true
            setPadding(0, dp(4), 0, dp(8))
        }
        root.addView(previewImage)

        // Workflows
        root.addView(sectionTitle("工作流管理"))
        workflowListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(workflowListContainer)
        root.addView(buttonRow("刷新工作流" to { refreshWorkflows() }))
        workflowIdInput = EditText(this).apply {
            hint = "工作流 ID（新建可留空）"
            textSize = 12f
            setSingleLine(true)
        }
        root.addView(workflowIdInput)
        workflowEditor = EditText(this).apply {
            hint = "JSON / YAML 工作流定义"
            textSize = 11f
            setTypeface(Typeface.MONOSPACE)
            minLines = 8
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        root.addView(workflowEditor)
        root.addView(buttonRow(
            "保存" to { saveWorkflowFromEditor() },
            "校验" to { validateEditor() },
            "运行编辑器" to { runEditorDefinition() },
        ))
        val importPath = EditText(this).apply {
            hint = "导入文件路径（app 存储内）"
            textSize = 12f
            setSingleLine(true)
        }
        root.addView(importPath)
        root.addView(buttonRow(
            "导入" to {
                runToolCall(
                    "workflow.import",
                    mapOf("sourcePath" to importPath.text.toString().trim()),
                ) { workflowMessageText.text = it }
            },
            "运行所选/ID" to {
                val id = workflowIdInput.text.toString().trim()
                if (id.isNotEmpty()) runWorkflow(id) else workflowMessageText.text = "请输入工作流 ID"
            },
        ))
        workflowMessageText = TextView(this).apply {
            textSize = 11f
            setTypeface(Typeface.MONOSPACE)
            setTextIsSelectable(true)
            setPadding(0, dp(4), 0, dp(4))
        }
        root.addView(workflowMessageText)
        runIdInput = EditText(this).apply {
            hint = "运行 ID (runId)"
            textSize = 12f
            setSingleLine(true)
        }
        root.addView(runIdInput)
        root.addView(buttonRow(
            "刷新任务状态" to {
                val runId = runIdInput.text.toString().trim()
                if (runId.isNotEmpty()) {
                    runToolCall("workflow.status", mapOf("runId" to runId, "includeResults" to "true")) {
                        runStatusText.text = it.take(6000)
                    }
                }
            },
            "暂停" to { workflowRunControl("workflow.pause") },
            "恢复" to { workflowRunControl("workflow.resume") },
            "取消" to { workflowRunControl("workflow.cancel") },
        ))
        runStatusText = TextView(this).apply {
            textSize = 11f
            setTypeface(Typeface.MONOSPACE)
            setTextIsSelectable(true)
            setPadding(0, dp(4), 0, dp(6))
        }
        root.addView(runStatusText)
        scheduleContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scheduleInput = EditText(this).apply {
            hint = "调度参数 delayMs,intervalMs,count（默认 0,0,1）"
            setText("0,0,1")
            textSize = 12f
            setSingleLine(true)
        }
        root.addView(scheduleInput)
        root.addView(buttonRow(
            "调度当前 ID" to {
                val id = workflowIdInput.text.toString().trim()
                if (id.isEmpty()) {
                    workflowMessageText.text = "请先填写/选择工作流 ID"
                } else {
                    val parts = scheduleInput.text.toString().split(',').map { it.trim() }
                    runToolCall(
                        "workflow.schedule",
                        mapOf(
                            "workflowId" to id,
                            "delayMs" to (parts.getOrNull(0)?.ifBlank { "0" } ?: "0"),
                            "intervalMs" to (parts.getOrNull(1)?.ifBlank { "0" } ?: "0"),
                            "count" to (parts.getOrNull(2)?.ifBlank { "1" } ?: "1"),
                        ),
                    ) {
                        workflowMessageText.text = it
                        refreshSchedules()
                    }
                }
            },
            "刷新定时任务" to { refreshSchedules() },
        ))
        root.addView(scheduleContainer)

        // Media / record / stream
        root.addView(sectionTitle("截图、录屏与屏幕流"))
        recordStatusText = TextView(this).apply { textSize = 11f; setTextIsSelectable(true) }
        streamStatusText = TextView(this).apply { textSize = 11f; setTextIsSelectable(true) }
        mediaText = TextView(this).apply { textSize = 11f; setTextIsSelectable(true) }
        root.addView(buttonRow(
            "开始录屏" to { runToolCall("screen.record_start", mapOf("timeLimitSec" to "60")) { recordStatusText.text = it } },
            "停止录屏" to { runToolCall("screen.record_stop", emptyMap()) { recordStatusText.text = it } },
            "录屏状态" to { runToolCall("screen.record_status", emptyMap()) { recordStatusText.text = it } },
        ))
        root.addView(recordStatusText)
        root.addView(buttonRow(
            "开始屏幕流" to {
                runToolCall(
                    "screen.stream_start",
                    mapOf("fps" to "5", "maxDimension" to "720", "quality" to "70"),
                ) { streamStatusText.text = it }
            },
            "停止屏幕流" to { runToolCall("screen.stream_stop", emptyMap()) { streamStatusText.text = it } },
            "屏幕流状态" to { runToolCall("screen.stream_status", emptyMap()) { streamStatusText.text = it } },
        ))
        root.addView(streamStatusText)
        root.addView(buttonRow(
            "普通截图" to {
                runToolCall("screen.capture", mapOf("format" to "png")) { text ->
                    previewInfoText.text = text.take(2000)
                    refreshMedia()
                }
            },
            "刷新媒体列表" to { refreshMedia() },
        ))
        root.addView(mediaText)

        return ScrollView(this).apply { addView(root) }
    }

    private fun sectionTitle(title: String): TextView = TextView(this).apply {
        text = title
        textSize = 17f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(16), 0, dp(6))
        setTextColor(0xff1565c0.toInt())
    }

    private fun buttonRow(vararg buttons: Pair<String, () -> Unit>): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            for ((label, action) in buttons) {
                addView(Button(this@MainActivity).apply {
                    text = label
                    textSize = 11f
                    isAllCaps = false
                    setPadding(dp(8), 0, dp(8), 0)
                    setOnClickListener { action() }
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
            }
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun appendLine(container: LinearLayout, text: String, actionLabel: String? = null, action: (() -> Unit)? = null) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(TextView(this).apply {
            this.text = text
            textSize = 11f
            setTextIsSelectable(true)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (actionLabel != null && action != null) {
            row.addView(Button(this).apply {
                this.text = actionLabel
                textSize = 10f
                isAllCaps = false
                setOnClickListener { action() }
            })
        }
        container.addView(row)
    }

    // --- actions -----------------------------------------------------------

    private fun runToolCall(
        tool: String,
        args: Map<String, String>,
        onResult: (String) -> Unit,
    ) {
        Thread({
            val response = CodexToolRegistry.execute(
                this,
                tool,
                args,
                "ui-" + UUID.randomUUID().toString().take(12),
            )
            val text = response.toString(2).take(12000)
            runOnUiThread { onResult(text) }
        }, "CodexUiTool").apply { isDaemon = true }.start()
    }

    private fun refreshStatus() {
        Thread({
            val health = CodexToolRegistry.execute(this, "bridge.health", emptyMap(), "ui-status-" + System.currentTimeMillis())
            val adb = health.optJSONObject("adb")?.optBoolean("serverReachable") ?: false
            val accessibility = CodexAccessibilityService.connected() != null || isAccessibilityEnabled()
            val lines = buildString {
                append("无障碍已连接: ").append(accessibility).append('\n')
                append("无障碍服务运行: ").append(CodexAccessibilityService.connected() != null).append('\n')
                append("ADB 服务可达: ").append(adb).append('\n')
                append("通知服务: ").append(CodexForegroundService.isRunning()).append('\n')
                append("协议版本: ").append(com.kaori.codex.protocol.CODEX_PROTOCOL_VERSION).append('\n')
                append("工具数量: ").append(allTools.size)
            }
            runOnUiThread { statusText.text = lines }
        }, "CodexUiStatus").apply { isDaemon = true }.start()
    }

    private fun refreshStats() {
        Thread({
            val stats = CodexToolRegistry.stats()
            val tools = stats.optJSONObject("tools") ?: JSONObject()
            val caches = stats.optJSONObject("caches") ?: JSONObject()
            val queue = stats.optJSONObject("queue") ?: JSONObject()
            val builder = StringBuilder()
            builder.append("队列: ").append(queue.toString()).append('\n')
            builder.append("缓存: ").append(caches.toString()).append('\n')
            builder.append("工具调用统计:\n")
            val keys = tools.keys()
            var count = 0
            while (keys.hasNext() && count < 20) {
                val key = keys.next()
                builder.append("  ").append(key).append(": ").append(tools.optJSONObject(key)?.toString()).append('\n')
                count++
            }
            if (!keys.hasNext().not() || count == 0) builder.append("  （暂无调用）")
            val text = builder.toString()
            runOnUiThread { statsText.text = text.take(4000) }
        }, "CodexUiStats").apply { isDaemon = true }.start()
    }

    private fun showToolSchema(spec: CodexToolSpec) {
        val params = spec.params
        val properties = params.optJSONObject("properties") ?: JSONObject()
        val required = params.optJSONArray("required") ?: JSONArray()
        val builder = StringBuilder()
        builder.append(spec.name).append(" [").append(spec.category).append("]\n")
        builder.append(spec.description).append('\n')
        builder.append("后端: ").append(spec.backends.joinToString(","))
            .append(" | 修改状态: ").append(spec.mutating)
            .append(" | 幂等: ").append(spec.idempotent)
            .append(" | 可取消: ").append(spec.cancellable)
            .append(" | 超时: ").append(spec.timeoutMs).append("ms")
        spec.minSdk?.let { builder.append(" | minSdk: ").append(it) }
        builder.append("\n必填: ")
        if (required.length() == 0) builder.append("无") else {
            val list = (0 until required.length()).map { required.optString(it) }
            builder.append(list.joinToString(", "))
        }
        builder.append("\n参数:\n")
        val keys = properties.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val prop = properties.optJSONObject(key) ?: JSONObject()
            builder.append("  ").append(key).append(" (").append(prop.optString("type", "string")).append("): ")
                .append(prop.optString("description", "")).append('\n')
        }
        toolSchemaText.text = builder.toString().take(4000)
    }

    private fun testSelectedTool() {
        val spec = filteredTools.getOrNull(toolSpinner.selectedItemPosition) ?: return
        val raw = argsInput.text.toString().trim()
        val args = LinkedHashMap<String, String>()
        if (raw.isNotEmpty()) {
            try {
                val json = JSONObject(raw)
                val keys = json.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = json.opt(key)
                    if (value != null && value !== JSONObject.NULL) {
                        args[key] = if (value is String) value else value.toString()
                    }
                }
            } catch (exception: Exception) {
                toolResultText.text = "参数 JSON 无效: ${exception.message}"
                return
            }
        }
        toolResultText.text = "执行中..."
        runToolCall(spec.name, args) { toolResultText.text = it }
    }

    private fun refreshUiPreview() {
        previewText.text = "加载中..."
        runToolCall("ui.dump", mapOf("mode" to "compact", "limit" to "120")) { text ->
            try {
                val json = JSONObject(text)
                previewInfoText.text = "frameId=${json.opt("frameId")} fingerprint=${json.opt("fingerprint")} " +
                    "package=${json.opt("package")} total=${json.opt("total")} truncated=${json.opt("truncated")}"
                previewText.text = json.optString("text", text).take(5000)
            } catch (_: Exception) {
                previewText.text = text
            }
        }
    }

    private fun refreshAnnotatedPreview() {
        previewText.text = "正在采集并标注..."
        runToolCall(
            "ui.observe",
            mapOf(
                "accessibility" to "true",
                "screenshot" to "true",
                "annotations" to "true",
                "compact" to "true",
                "limit" to "100",
                "maxDimension" to "960",
                "quality" to "85",
            ),
        ) { text ->
            try {
                val json = JSONObject(text)
                val annotations = json.optJSONObject("annotations")
                val path = annotations?.optString("path")?.takeIf { it.isNotBlank() }
                    ?: json.optJSONObject("screenshot")?.optString("path")
                val accessibility = json.optJSONObject("accessibility")
                previewInfoText.text = "frameId=${json.opt("frameId")} fingerprint=${json.opt("fingerprint")} " +
                    "marks=${annotations?.opt("marks")} path=${path ?: "-"}"
                previewText.text = accessibility?.optString("text", "").orEmpty().take(4000)
                if (path != null) {
                    try {
                        val bytes = CodexFileStore.readBytes(this, path, 4L * 1024 * 1024)
                        previewImage.setImageBitmap(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                    } catch (exception: Exception) {
                        previewText.append("\n图片预览失败: ${exception.message}")
                    }
                }
            } catch (_: Exception) {
                previewInfoText.text = text.take(2000)
            }
        }
    }

    private fun refreshWorkflows() {
        Thread({
            val response = CodexToolRegistry.execute(
                this,
                "workflow.list",
                mapOf("limit" to "100"),
                "ui-wf-list-" + System.currentTimeMillis(),
            )
            runOnUiThread {
                workflowListContainer.removeAllViews()
                val workflows = response.optJSONArray("workflows") ?: JSONArray()
                if (workflows.length() == 0) {
                    appendLine(workflowListContainer, "暂无工作流")
                }
                for (index in 0 until workflows.length()) {
                    val item = workflows.optJSONObject(index) ?: continue
                    val id = item.optString("id")
                    val name = item.optString("name")
                    val stepCount = item.optInt("stepCount")
                    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    row.addView(TextView(this).apply {
                        text = "$name ($id) · $stepCount steps"
                        textSize = 11f
                        setTextIsSelectable(true)
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    fun smallButton(label: String, action: () -> Unit) {
                        row.addView(Button(this).apply {
                            text = label
                            textSize = 10f
                            isAllCaps = false
                            setOnClickListener { action() }
                        })
                    }
                    smallButton("运行") { runWorkflow(id) }
                    smallButton("编辑") {
                        workflowIdInput.setText(id)
                        runToolCall("workflow.get", mapOf("id" to id)) { text ->
                            try {
                                val obj = JSONObject(text).optJSONObject("definition")
                                workflowEditor.setText(obj?.toString(2) ?: text)
                            } catch (_: Exception) {
                                workflowEditor.setText(text)
                            }
                        }
                    }
                    smallButton("导出") {
                        runToolCall("workflow.export", mapOf("id" to id, "format" to "yaml")) { text ->
                            try {
                                val obj = JSONObject(text)
                                workflowEditor.setText(obj.optString("content", text))
                                workflowMessageText.text = "已导出 $id (YAML)"
                            } catch (_: Exception) {
                                workflowMessageText.text = text
                            }
                        }
                    }
                    smallButton("删除") {
                        runToolCall("workflow.delete", mapOf("id" to id)) {
                            workflowMessageText.text = it
                            refreshWorkflows()
                        }
                    }
                    workflowListContainer.addView(row)
                }
                if (response.optBoolean("ok").not()) {
                    workflowMessageText.text = response.optString("error", response.toString())
                }
            }
        }, "CodexUiWorkflowList").apply { isDaemon = true }.start()
    }

    private fun saveWorkflowFromEditor() {
        val id = workflowIdInput.text.toString().trim()
        val definition = workflowEditor.text.toString()
        if (definition.isBlank()) {
            workflowMessageText.text = "工作流定义不能为空"
            return
        }
        if (id.isEmpty()) {
            runToolCall("workflow.create", mapOf("definition" to definition)) {
                workflowMessageText.text = it
                refreshWorkflows()
            }
        } else {
            runToolCall("workflow.update", mapOf("id" to id, "definition" to definition)) { text ->
                workflowMessageText.text = text
                if (JSONObject(text).optBoolean("ok")) {
                    refreshWorkflows()
                } else {
                    // If it does not exist yet, create with this explicit id.
                    runToolCall("workflow.create", mapOf("id" to id, "definition" to definition)) {
                        workflowMessageText.text = it
                        refreshWorkflows()
                    }
                }
            }
        }
    }

    private fun validateEditor() {
        val definition = workflowEditor.text.toString()
        if (definition.isBlank()) {
            workflowMessageText.text = "工作流定义不能为空"
            return
        }
        runToolCall("workflow.validate", mapOf("definition" to definition)) { workflowMessageText.text = it }
    }

    private fun runEditorDefinition() {
        val definition = workflowEditor.text.toString()
        if (definition.isBlank()) {
            workflowMessageText.text = "工作流定义不能为空"
            return
        }
        runToolCall("workflow.run", mapOf("definition" to definition, "wait" to "false")) { text ->
            workflowMessageText.text = text.take(5000)
            try {
                val json = JSONObject(text)
                val runId = json.optString("runId")
                if (runId.isNotBlank()) {
                    runIdInput.setText(runId)
                    runStatusText.text = json.toString(2).take(5000)
                }
            } catch (_: Exception) {
                // message already shown
            }
        }
    }

    private fun runWorkflow(id: String) {
        runToolCall("workflow.run", mapOf("id" to id, "wait" to "false")) { text ->
            workflowMessageText.text = text.take(5000)
            try {
                val json = JSONObject(text)
                val runId = json.optString("runId")
                if (runId.isNotBlank()) {
                    runIdInput.setText(runId)
                    runStatusText.text = json.toString(2).take(5000)
                }
            } catch (_: Exception) {
                // message already shown
            }
        }
    }

    private fun workflowRunControl(tool: String) {
        val runId = runIdInput.text.toString().trim()
        if (runId.isBlank()) {
            workflowMessageText.text = "请输入运行 ID"
            return
        }
        runToolCall(tool, mapOf("runId" to runId)) { workflowMessageText.text = it }
    }

    private fun refreshSchedules() {
        scheduleContainer.removeAllViews()
        val schedules = CodexWorkflowRuntime.listSchedules()
        if (schedules.isEmpty()) {
            appendLine(scheduleContainer, "暂无定时任务（进程内调度，受 Android 后台限制影响）")
            return
        }
        schedules.forEach { item ->
            val scheduleId = item.optString("scheduleId")
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(TextView(this).apply {
                text = "${item.optString("workflowId")} · ${item.optString("status")} · " +
                    "运行 ${item.optInt("runsStarted")}/${item.optInt("count")} · next=${item.opt("nextRunAt")}"
                textSize = 11f
                setTextIsSelectable(true)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(Button(this).apply {
                text = "取消"
                textSize = 10f
                isAllCaps = false
                setOnClickListener {
                    runToolCall("workflow.unschedule", mapOf("scheduleId" to scheduleId)) {
                        workflowMessageText.text = it
                        refreshSchedules()
                    }
                }
            })
            scheduleContainer.addView(row)
        }
    }

    private fun refreshMedia() {
        Thread({
            val files = ArrayList<JSONObject>()
            for (directory in listOf("screenshots", "recordings")) {
                val result = CodexToolRegistry.execute(
                    this,
                    "file.list",
                    mapOf("path" to directory, "limit" to "30", "sort" to "mtime", "order" to "desc"),
                    "ui-media-" + directory + "-" + System.currentTimeMillis(),
                )
                val entries = result.optJSONArray("entries") ?: JSONArray()
                for (index in 0 until entries.length()) {
                    entries.optJSONObject(index)?.let { files.add(it) }
                }
            }
            val text = if (files.isEmpty()) "暂无截图或录屏文件" else files.joinToString("\n") {
                "${it.optString("path")}  ${it.optLong("size")} bytes"
            }.take(5000)
            runOnUiThread { mediaText.text = text }
        }, "CodexUiMedia").apply { isDaemon = true }.start()
    }

    private companion object {
        const val NOTIFICATION_REQUEST_CODE = 1001
    }
}
