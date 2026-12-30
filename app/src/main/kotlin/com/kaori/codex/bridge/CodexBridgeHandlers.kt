package com.kaori.codex.bridge

import android.content.Context
import com.kaori.codex.event.CodexEventBus
import com.kaori.codex.protocol.CodexArgs
import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexJson
import com.kaori.codex.protocol.CodexProtocol
import com.kaori.codex.protocol.CodexRequestContext
import com.kaori.codex.protocol.CodexToolHandler
import com.kaori.codex.protocol.CodexToolRegistry
import com.kaori.codex.workflow.MiniYaml
import com.kaori.codex.workflow.WorkflowParser
import com.kaori.codex.workflow.WorkflowValidator
import org.json.JSONArray
import org.json.JSONObject

/** Registers a real handler for every tool declared in tool-catalog.json. */
object CodexToolHandlers {
    @Volatile
    private var cached: Map<String, CodexToolHandler>? = null

    fun handlerFor(tool: String): CodexToolHandler? = handlers()[tool]

    fun registeredNames(): Set<String> = handlers().keys

    private fun handlers(): Map<String, CodexToolHandler> {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val map = LinkedHashMap<String, CodexToolHandler>()
            fun add(name: String, handler: (Context, CodexArgs, CodexRequestContext) -> JSONObject) {
                map[name] = CodexToolHandler { context, args, request -> handler(context, args, request) }
            }
            fun withService(action: String, block: (CodexAccessibilityService, CodexArgs) -> JSONObject): CodexToolHandler =
                CodexToolHandler { _, args, _ ->
                    val service = CodexAccessibilityService.connected()
                        ?: return@CodexToolHandler CodexUiTools.unavailable(action)
                    block(service, args)
                }

            // --- bridge & tools ---
            add("bridge.health") { context, _, _ -> CodexHealth.snapshot(context) }
            add("bridge.result") { context, args, _ -> CodexRequestStore.result(context, args.raw()) }
            add("bridge.stats") { _, _, _ -> CodexToolRegistry.stats() }
            add("bridge.capabilities") { context, _, _ -> CodexToolRegistry.capabilities(context) }
            add("bridge.cancel") { _, args, _ -> CodexToolRegistry.cancel(args.requireString("requestId")) }
            add("tools.batch") { context, args, request -> batch(context, args, request) }
            add("bridge.server_start") { context, args, _ -> CodexLocalServer.start(context, args.raw()) }
            add("bridge.server_stop") { _, _, _ -> CodexLocalServer.stop() }
            add("bridge.server_status") { _, args, _ -> CodexLocalServer.status(args.raw()) }

            // --- device ---
            add("device.info") { context, _, _ -> CodexDeviceTools.info(context) }
            add("device.battery") { context, _, _ -> CodexDeviceTools.battery(context) }
            add("device.storage") { context, _, _ -> CodexDeviceTools.storage(context) }
            add("device.memory") { context, _, _ -> CodexDeviceTools.memory(context) }
            add("device.cpu") { context, _, _ -> CodexDeviceTools.cpu(context) }
            add("device.thermal") { context, _, _ -> CodexDeviceTools.thermal(context) }
            add("device.uptime") { context, _, _ -> CodexDeviceTools.uptime(context) }
            add("device.system") { context, _, _ -> CodexDeviceTools.system(context) }
            add("device.permissions") { context, _, _ -> CodexDeviceTools.permissions(context) }

            // --- adb ---
            add("adb.status") { _, _, _ -> AdbServerClient.status() }
            add("adb.shell") { context, args, _ -> AdbServerClient.shell(context, args.raw()) }
            add("adb.result_chunk") { context, args, _ -> CodexResultStore.readChunk(context, args.raw()) }

            // --- app ---
            add("app.list") { context, args, _ -> CodexAppTools.list(context, args.raw()) }
            add("app.info") { context, args, _ -> CodexAppTools.info(context, args.raw()) }
            add("app.current") { context, args, _ ->
                val service = CodexAccessibilityService.connected()
                if (service == null) CodexUiTools.unavailable("app.current")
                else CodexAppTools.current(service, args.raw())
            }
            add("app.activities") { context, args, _ -> CodexAppTools.activities(context, args.raw()) }
            add("app.launch") { context, args, _ -> CodexAppTools.launch(context, args.raw()) }
            add("app.stop") { context, args, _ -> CodexAppTools.stop(context, args.raw()) }
            add("app.restart") { context, args, _ -> CodexAppTools.restart(context, args.raw()) }
            add("app.install") { context, args, request -> CodexAppTools.install(context, args.raw(), request.requestId) }
            add("app.install_status") { context, args, _ -> CodexAppTools.installStatus(context, args.raw()) }
            add("app.uninstall") { context, args, _ -> CodexAppTools.uninstall(context, args.raw()) }
            add("app.open_url") { context, args, _ -> CodexAppTools.openUrl(context, args.raw()) }
            add("app.start_activity") { context, args, _ -> CodexAppTools.startActivity(context, args.raw()) }
            add("app.clear_cache") { context, args, _ -> CodexAppTools.clearCache(context, args.raw()) }
            add("app.clear_data") { context, args, _ -> CodexAppTools.clearData(context, args.raw()) }

            // --- file ---
            add("file.read") { context, args, _ -> CodexFileStore.read(context, args.raw()) }
            add("file.read_chunk") { context, args, _ -> CodexFileStore.readChunk(context, args.raw()) }
            add("file.read_text") { context, args, _ -> CodexFileStore.readText(context, args.raw()) }
            add("file.write") { context, args, _ -> CodexFileStore.write(context, args.raw()) }
            add("file.write_text") { context, args, _ -> CodexFileStore.writeText(context, args.raw()) }
            add("file.write_begin") { context, args, _ -> CodexFileTransferStore.begin(context, args.raw()) }
            add("file.write_chunk") { context, args, _ -> CodexFileTransferStore.writeChunk(context, args.raw()) }
            add("file.write_commit") { context, args, _ -> CodexFileTransferStore.commit(context, args.raw()) }
            add("file.write_cancel") { _, args, _ -> CodexFileTransferStore.cancel(args.raw()) }
            add("file.delete") { context, args, _ -> CodexFileStore.delete(context, args.raw()) }
            add("file.restore") { context, args, _ -> CodexFileStore.restore(context, args.raw()) }
            add("file.commit") { context, args, _ -> CodexFileStore.commit(context, args.raw()) }
            add("file.pick") { context, args, request -> CodexFileOperations.startPicker(context, args.raw(), request.requestId) }
            add("file.save") { context, args, request -> CodexFileOperations.startSaver(context, args.raw(), request.requestId) }
            add("file.result") { context, args, _ -> CodexFileOperations.result(context, args.raw()) }
            add("file.cancel") { context, args, _ -> CodexFileOperations.cancel(context, args.raw()) }
            add("file.import_selected") { context, args, _ -> CodexFileOperations.importSelected(context, args.raw()) }
            add("file.export_media") { context, args, _ -> CodexFileOperations.exportMedia(context, args.raw()) }
            add("file.list") { context, args, _ -> CodexFileStore.list(context, args.raw()) }
            add("file.stat") { context, args, _ -> CodexFileStore.stat(context, args.raw()) }
            add("file.exists") { context, args, _ -> CodexFileStore.exists(context, args.raw()) }
            add("file.search") { context, args, _ -> CodexFileStore.search(context, args.raw()) }
            add("file.copy") { context, args, _ -> CodexFileStore.copy(context, args.raw()) }
            add("file.move") { context, args, _ -> CodexFileStore.move(context, args.raw()) }
            add("file.rename") { context, args, _ -> CodexFileStore.rename(context, args.raw()) }
            add("file.mkdir") { context, args, _ -> CodexFileStore.mkdir(context, args.raw()) }
            add("file.hash") { context, args, _ -> CodexFileStore.hash(context, args.raw()) }
            add("file.compress") { context, args, _ -> CodexFileStore.compress(context, args.raw()) }
            add("file.extract") { context, args, _ -> CodexFileStore.extract(context, args.raw()) }

            // --- shizuku ---
            add("shizuku.status") { context, _, _ -> ShizukuSupport.status(context) }
            add("shizuku.request_permission") { context, _, _ -> ShizukuSupport.requestPermission(context) }
            add("shizuku.shell") { context, args, _ -> ShizukuSupport.shell(context, args.raw()) }

            // --- ui ---
            add("ui.dump") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("dump")
                CodexUiTools.dump(context, service, args.raw())
            }
            add("ui.click") { _, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("click")
                service.click(args.raw())
            }
            add("ui.long_press") { _, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("long_press")
                service.longPress(args.raw())
            }
            add("ui.tap") { _, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("tap")
                service.tap(args.raw())
            }
            add("ui.double_tap") { _, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("double_tap")
                service.doubleTap(args.raw())
            }
            add("ui.multi_gesture") { _, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("multi_gesture")
                service.multiGesture(args.raw())
            }
            add("ui.template_match") { _, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("template_match")
                service.templateMatch(args.raw())
            }
            add("ui.template_tap") { _, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("template_tap")
                service.templateTap(args.raw())
            }
            add("ui.ocr") { _, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("ocr")
                service.ocr(args.raw())
            }
            add("ui.input_text") { _, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("input_text")
                service.inputText(args.raw())
            }
            add("ui.scroll") { _, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("scroll")
                service.scroll(args.raw())
            }
            add("ui.swipe") { _, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("swipe")
                service.swipe(args.raw())
            }
            add("ui.wait") { _, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("wait")
                service.waitFor(args.raw())
            }
            add("ui.back") { _, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("back")
                service.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK, "back", args.raw())
            }
            add("ui.home") { _, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("home")
                service.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME, "home", args.raw())
            }
            add("ui.recents") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("recents")
                CodexUiTools.recents(context, service, args.raw())
            }
            add("ui.notifications") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("notifications")
                CodexUiTools.notifications(context, service, args.raw())
            }
            add("ui.quick_settings") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("quick_settings")
                CodexUiTools.quickSettings(context, service, args.raw())
            }
            add("ui.dismiss_notifications") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("dismiss_notifications")
                CodexUiTools.dismissNotifications(context, service, args.raw())
            }
            add("ui.lock_screen") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("lock_screen")
                CodexUiTools.lockScreen(context, service, args.raw())
            }
            add("ui.observe") { _, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("observe")
                CodexObserveTool.observe(service, args.raw())
            }
            add("ui.find") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("find")
                CodexUiTools.find(context, service, args.raw())
            }
            add("ui.find_all") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("find_all")
                CodexUiTools.findAll(context, service, args.raw())
            }
            add("ui.exists") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("exists")
                CodexUiTools.exists(context, service, args.raw())
            }
            add("ui.get_element") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("get_element")
                CodexUiTools.getElement(context, service, args.raw())
            }
            add("ui.get_attribute") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("get_attribute")
                CodexUiTools.getAttribute(context, service, args.raw())
            }
            add("ui.count") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("count")
                CodexUiTools.count(context, service, args.raw())
            }
            add("ui.scroll_to") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("scroll_to")
                CodexUiTools.scrollTo(context, service, args.raw())
            }
            add("ui.diff") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("diff")
                CodexUiTools.diff(context, service, args.raw())
            }
            add("ui.wait_changed") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("wait_changed")
                CodexUiTools.waitChanged(context, service, args.raw())
            }
            add("ui.wait_stable") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("wait_stable")
                CodexUiTools.waitStable(context, service, args.raw())
            }
            add("ui.wait_appeared") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("wait_appeared")
                CodexUiTools.waitAppeared(context, service, args.raw())
            }
            add("ui.wait_disappeared") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("wait_disappeared")
                CodexUiTools.waitDisappeared(context, service, args.raw())
            }
            add("ui.wait_package") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("wait_package")
                CodexUiTools.waitPackage(context, service, args.raw())
            }
            add("ui.press_key") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("press_key")
                CodexUiTools.pressKey(context, service, args.raw())
            }
            add("ui.clear_text") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("clear_text")
                CodexUiTools.clearText(context, service, args.raw())
            }
            add("ui.replace_text") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("replace_text")
                CodexUiTools.replaceText(context, service, args.raw())
            }
            add("ui.submit") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("submit")
                CodexUiTools.submit(context, service, args.raw())
            }
            add("ui.get_text") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("get_text")
                CodexUiTools.getText(context, service, args.raw())
            }
            add("ui.select_text") { context, args, _ ->
                val service = CodexAccessibilityService.connected() ?: return@add CodexUiTools.unavailable("select_text")
                CodexUiTools.selectText(context, service, args.raw())
            }

            // --- events ---
            add("event.subscribe") { _, args, _ -> CodexEventBus.subscribe(args.raw()) }
            add("event.poll") { _, args, request ->
                CodexEventBus.poll(
                    subscriptionId = args.requireString("subscriptionId"),
                    waitMs = args.long("waitMs", 0L) ?: 0L,
                    maxEvents = args.int("maxEvents", 50) ?: 50,
                    sinceSeq = args.long("sinceSeq"),
                    deadlineAt = request.deadlineAt,
                )
            }
            add("event.unsubscribe") { _, args, _ -> CodexEventBus.unsubscribe(args.requireString("subscriptionId")) }

            // --- screen ---
            add("screen.capture") { context, args, _ -> CodexScreenTools.capture(context, args.raw()) }
            add("screen.crop") { context, args, _ -> CodexScreenTools.crop(context, args.raw()) }
            add("screen.thumbnail") { context, args, _ -> CodexScreenTools.thumbnail(context, args.raw()) }
            add("screen.info") { context, _, _ -> CodexScreenTools.info(context) }
            add("screen.diff") { context, args, _ -> CodexScreenTools.diff(context, args.raw()) }
            add("screen.record_start") { context, args, _ -> CodexScreenRecorder.start(context, args.raw()) }
            add("screen.record_stop") { context, _, _ -> CodexScreenRecorder.stop(context) }
            add("screen.record_status") { context, _, _ -> CodexScreenRecorder.status(context) }
            add("screen.stream_start") { context, args, _ -> CodexScreenStream.start(context, args.raw()) }
            add("screen.stream_stop") { _, _, _ -> CodexScreenStream.stop() }
            add("screen.stream_status") { _, _, _ -> CodexScreenStream.status() }

            // --- network ---
            add("network.status") { context, _, _ -> CodexNetworkTools.status(context) }
            add("network.interfaces") { context, _, _ -> CodexNetworkTools.interfaces(context) }
            add("network.wifi_info") { context, _, _ -> CodexNetworkTools.wifiInfo(context) }
            add("network.connectivity") { context, _, _ -> CodexNetworkTools.connectivity(context) }

            // --- logcat ---
            add("logcat.query") { context, args, _ -> CodexLogcat.query(context, args.raw()) }
            add("logcat.subscribe") { context, args, _ -> CodexLogcat.subscribe(context, args.raw()) }
            add("logcat.poll") { _, args, _ -> CodexLogcat.poll(args.raw()) }
            add("logcat.unsubscribe") { _, args, _ -> CodexLogcat.unsubscribe(args.raw()) }

            // --- display ---
            add("display.info") { context, _, _ -> CodexDisplayTools.info(context) }
            add("display.list") { context, _, _ -> CodexDisplayTools.list(context) }
            add("display.rotation") { context, _, _ -> CodexDisplayTools.rotation(context) }
            add("display.set_rotation") { context, args, _ -> CodexDisplayTools.setRotation(context, args.raw()) }
            add("display.brightness") { context, _, _ -> CodexDisplayTools.brightness(context) }
            add("display.set_brightness") { context, args, _ -> CodexDisplayTools.setBrightness(context, args.raw()) }
            add("display.density") { context, _, _ -> CodexDisplayTools.density(context) }
            add("display.resolution") { context, _, _ -> CodexDisplayTools.resolution(context) }

            // --- clipboard ---
            add("clipboard.read") { context, _, _ -> CodexClipboardTools.read(context) }
            add("clipboard.write") { context, args, _ -> CodexClipboardTools.write(context, args.raw()) }
            add("clipboard.clear") { context, _, _ -> CodexClipboardTools.clear(context) }

            // --- workflow ---
            add("workflow.create") { context, args, _ ->
                CodexWorkflowStore.create(
                    context,
                    args.requireString("definition"),
                    args.string("format") ?: "auto",
                    args.string("id"),
                )
            }
            add("workflow.list") { context, args, _ -> CodexWorkflowStore.list(context, args.raw()) }
            add("workflow.get") { context, args, _ -> workflowGet(context, args.requireString("id")) }
            add("workflow.update") { context, args, _ ->
                CodexWorkflowStore.update(
                    context,
                    args.requireString("id"),
                    args.requireString("definition"),
                    args.string("format") ?: "auto",
                )
            }
            add("workflow.delete") { context, args, _ -> CodexWorkflowStore.delete(context, args.requireString("id")) }
            add("workflow.validate") { context, args, _ ->
                CodexWorkflowStore.validate(
                    context,
                    args.requireString("definition"),
                    args.string("format") ?: "auto",
                )
            }
            add("workflow.run") { context, args, _ -> workflowRun(context, args) }
            add("workflow.status") { context, args, _ -> workflowStatus(context, args) }
            add("workflow.pause") { context, args, _ -> CodexWorkflowRuntime.pause(context, args.requireString("runId")) }
            add("workflow.resume") { context, args, _ -> CodexWorkflowRuntime.resume(context, args.requireString("runId")) }
            add("workflow.cancel") { context, args, _ -> CodexWorkflowRuntime.cancel(context, args.requireString("runId")) }
            add("workflow.schedule") { context, args, _ -> workflowSchedule(context, args) }
            add("workflow.unschedule") { _, args, _ -> CodexWorkflowRuntime.unschedule(args.requireString("scheduleId")) }
            add("workflow.import") { context, args, _ -> workflowImport(context, args) }
            add("workflow.export") { context, args, _ -> workflowExport(context, args) }

            cached = map
            return map
        }
    }

    private fun batch(context: Context, args: CodexArgs, request: CodexRequestContext): JSONObject {
        val calls = args.jsonArray("calls")
            ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "calls must be a JSON array")
        if (calls.length() !in 1..50) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "calls must contain 1..50 entries")
        }
        val continueOnError = args.bool("continueOnError", false) ?: false
        val results = JSONArray()
        var succeeded = 0
        var failed = 0
        var stoppedEarly = false
        for (index in 0 until calls.length()) {
            if (request.remainingMs() <= 0) {
                stoppedEarly = true
                break
            }
            val item = calls.optJSONObject(index)
            val result = if (item == null) {
                CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Batch entry $index is not an object")
            } else {
                val tool = item.optString("tool").takeIf { it.isNotBlank() }
                if (tool == null) {
                    CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Batch entry $index is missing tool")
                } else {
                    val callArgs = HashMap<String, String>()
                    val argsObj = item.optJSONObject("args")
                    if (argsObj != null) {
                        val keys = argsObj.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            val value = argsObj.opt(key)
                            if (value == null || value === JSONObject.NULL) continue
                            callArgs[key] = when (value) {
                                is String -> value
                                is Number, is Boolean -> value.toString()
                                else -> value.toString()
                            }
                        }
                    }
                    CodexToolRegistry.executeChild(
                        context = context,
                        tool = tool,
                        rawArgs = callArgs,
                        parentRequestId = request.requestId,
                        stepIndex = index + 1,
                    )
                }
            }
            val ok = result.optBoolean("ok")
            if (ok) succeeded++ else failed++
            results.put(JSONObject()
                .put("index", index)
                .put("tool", item?.optString("tool") ?: JSONObject.NULL)
                .put("ok", ok)
                .put("response", result))
            if (!ok && !continueOnError) {
                stoppedEarly = index < calls.length() - 1
                break
            }
        }
        return JSONObject()
            .put("ok", failed == 0 && !stoppedEarly)
            .put("action", "tools.batch")
            .put("executed", true)
            .put("verified", failed == 0)
            .put("total", calls.length())
            .put("completed", results.length())
            .put("succeeded", succeeded)
            .put("failed", failed)
            .put("stoppedEarly", stoppedEarly)
            .put("results", results)
            .apply { if (failed > 0) put("error", "$failed batch step(s) failed") }
    }

    private fun workflowGet(context: Context, id: String): JSONObject {
        val record = CodexWorkflowStore.get(context, id)
            ?: return CodexProtocol.error(CodexErrorCode.NOT_FOUND, "Workflow not found: $id")
        return JSONObject()
            .put("ok", true)
            .put("id", id)
            .put("name", record.optString("name"))
            .put("description", record.optString("description"))
            .put("createdAt", record.optLong("createdAt"))
            .put("updatedAt", record.optLong("updatedAt"))
            .put("definition", record.optJSONObject("definition") ?: JSONObject())
    }

    private fun workflowRun(context: Context, args: CodexArgs): JSONObject {
        val id = args.string("id")
        val definitionText = args.string("definition")
        val definition = try {
            if (id != null && definitionText == null) {
                val record = CodexWorkflowStore.get(context, id)
                    ?: return CodexProtocol.error(CodexErrorCode.NOT_FOUND, "Workflow not found: $id")
                CodexWorkflowStore.definitionFromRecord(record)
            } else if (definitionText != null) {
                val validation = CodexWorkflowStore.validate(
                    context,
                    definitionText,
                    args.string("format") ?: "auto",
                )
                if (!validation.optBoolean("valid")) {
                    return CodexProtocol.error(
                        CodexErrorCode.INVALID_ARGUMENT,
                        validation.optString("summary").ifBlank { "Invalid workflow definition" },
                        extra = JSONObject().put("validation", validation),
                    )
                }
                WorkflowParser.parseText(definitionText, args.string("format") ?: "auto")
            } else {
                return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "id or definition is required")
            }
        } catch (exception: Exception) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Invalid workflow")
        }
        val overrides = args.jsonObject("variables")?.let { CodexJson.toMap(it) }
            ?: emptyMap()
        val maxDurationMs = (args.long("maxDurationMs") ?: 120_000L).coerceIn(100L, 300_000L)
        val state = try {
            CodexWorkflowRuntime.startRun(context, definition, overrides, maxDurationMs)
        } catch (exception: Exception) {
            return CodexProtocol.error(CodexErrorCode.BUSY, exception.message ?: "Unable to start workflow")
        }
        val wait = args.bool("wait", false) ?: false
        val waitMs = (args.long("waitMs") ?: 0L).coerceIn(0L, 30_000L)
        if (wait) {
            state.waitForTerminal(waitMs)
        }
        return state.snapshot(includeResults = true)
            .put("action", "workflow.run")
            .put("executed", true)
            .put("verified", state.statusName() == "completed")
    }

    private fun workflowStatus(context: Context, args: CodexArgs): JSONObject {
        val runId = args.requireString("runId")
        val waitMs = (args.long("waitMs") ?: 0L).coerceIn(0L, 30_000L)
        if (waitMs > 0) {
            CodexWorkflowRuntime.runState(runId)?.waitForTerminal(waitMs)
        }
        val includeResults = args.bool("includeResults", true) ?: true
        return CodexWorkflowRuntime.status(context, runId, includeResults)
            .put("action", "workflow.status")
    }

    private fun workflowSchedule(context: Context, args: CodexArgs): JSONObject {
        val workflowId = args.requireString("workflowId")
        val variables = args.jsonObject("variables")?.let { CodexJson.toMap(it) } ?: emptyMap()
        return CodexWorkflowRuntime.schedule(
            context = context,
            workflowId = workflowId,
            requestedScheduleId = args.string("scheduleId"),
            delayMs = args.long("delayMs") ?: 0L,
            intervalMs = args.long("intervalMs") ?: 0L,
            count = args.int("count") ?: 1,
            variables = variables,
        )
    }

    private fun workflowImport(context: Context, args: CodexArgs): JSONObject {
        val sourcePath = args.requireString("sourcePath")
        val read = CodexFileStore.readText(
            context,
            mapOf("path" to sourcePath, "encoding" to "utf-8", "maxBytes" to "1048576"),
        )
        if (!read.optBoolean("ok")) return read
        if (read.optBoolean("truncated")) {
            return CodexProtocol.error(CodexErrorCode.LIMIT_EXCEEDED, "Workflow file exceeds 1 MiB")
        }
        return CodexWorkflowStore.create(
            context = context,
            text = read.optString("text"),
            format = args.string("format") ?: "auto",
            requestedId = args.string("id"),
        ).put("sourcePath", sourcePath)
    }

    private fun workflowExport(context: Context, args: CodexArgs): JSONObject {
        val id = args.requireString("id")
        val record = CodexWorkflowStore.get(context, id)
            ?: return CodexProtocol.error(CodexErrorCode.NOT_FOUND, "Workflow not found: $id")
        val definition = record.optJSONObject("definition") ?: JSONObject()
        val format = (args.string("format") ?: "json").lowercase()
        if (format !in setOf("json", "yaml")) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "format must be json or yaml")
        }
        val content = if (format == "json") {
            definition.toString(2)
        } else {
            MiniYaml.emit(definition)
        }
        val result = JSONObject()
            .put("ok", true)
            .put("action", "workflow.export")
            .put("id", id)
            .put("format", format)
            .put("content", content)
        val path = args.string("path")
        if (path != null) {
            val written = CodexFileStore.writeMedia(
                context,
                path,
                content.toByteArray(Charsets.UTF_8),
                overwrite = true,
            )
            if (!written.optBoolean("ok")) return written
            result.put("path", written.optString("path"))
                .put("size", written.optLong("size"))
                .put("sha256", written.optString("sha256"))
        }
        return result
    }
}
