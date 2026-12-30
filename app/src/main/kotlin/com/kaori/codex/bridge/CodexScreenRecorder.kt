package com.kaori.codex.bridge

import android.content.Context
import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexProtocol
import org.json.JSONObject
import java.util.UUID

/** ADB-screenrecord based bounded screen recording with truthful status reporting. */
object CodexScreenRecorder {
    private val lock = Any()
    private var active: Recording? = null
    private var lastStatus: JSONObject? = null

    fun start(context: Context, args: Map<String, String>): JSONObject = synchronized(lock) {
        if (active?.status == "recording") {
            return CodexProtocol.error(
                CodexErrorCode.CONFLICT,
                "A screen recording is already active",
                extra = JSONObject().put("recordingId", active?.id),
            )
        }
        val width = args["width"]?.toIntOrNull()
        val height = args["height"]?.toIntOrNull()
        if (width != null || height != null) {
            if (width == null || height == null || width < 16 || height < 16 || width > 4096 || height > 4096) {
                return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "width and height must both be valid (16..4096)")
            }
            if (width % 2 != 0 || height % 2 != 0) {
                return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "width and height must be even for H.264 recording")
            }
        }
        val bitRate = (args["bitRate"]?.toIntOrNull() ?: 4_000_000).coerceIn(100_000, 50_000_000)
        val timeLimitSec = (args["timeLimitSec"]?.toIntOrNull() ?: 60).coerceIn(1, 300)
        val baseName = safeName(args["fileName"] ?: "record-${System.currentTimeMillis()}", "record-${System.currentTimeMillis()}")
        val fileName = if (baseName.endsWith(".mp4", ignoreCase = true)) baseName else "$baseName.mp4"
        val id = UUID.randomUUID().toString().take(8)
        val remotePath = "/data/local/tmp/codex-record-$id.mp4"
        val logPath = "/data/local/tmp/codex-record-$id.log"
        val sizeOption = if (width != null && height != null) "--size ${width}x$height " else ""
        val command = "nohup screenrecord --time-limit $timeLimitSec --bit-rate $bitRate " +
            "${sizeOption}$remotePath >$logPath 2>&1 & echo \$!"
        val exec = AdbServerClient.exec(command, timeoutMs = 5000, maxOutputBytes = 16 * 1024)
        if (exec.exitCode != 0 || exec.timedOut) {
            return CodexProtocol.error(
                CodexErrorCode.BACKEND_UNAVAILABLE,
                "Unable to start screenrecord through ADB",
                extra = JSONObject().put("output", exec.outputText.take(2048)).put("exitCode", exec.exitCode ?: JSONObject.NULL),
            )
        }
        val pid = exec.stdout.toString(Charsets.UTF_8).trim().lines().lastOrNull()?.trim()?.toIntOrNull()
        if (pid == null) {
            return CodexProtocol.error(
                CodexErrorCode.BACKEND_UNAVAILABLE,
                "ADB screenrecord did not report a process ID",
                extra = JSONObject().put("output", exec.outputText.take(2048)),
            )
        }
        val recording = Recording(
            id = id,
            remotePath = remotePath,
            logPath = logPath,
            pid = pid,
            startedAt = System.currentTimeMillis(),
            timeLimitSec = timeLimitSec,
            width = width,
            height = height,
            bitRate = bitRate,
            fileName = fileName,
            status = "recording",
        )
        active = recording
        lastStatus = statusJson(recording)
        Thread({
            try {
                Thread.sleep(timeLimitSec * 1000L + 1500L)
            } catch (_: InterruptedException) {
                return@Thread
            }
            synchronized(lock) {
                if (active?.id == recording.id && active?.status == "recording") {
                    refreshLocked(context, recording)
                }
            }
        }, "CodexRecordMonitor").apply { isDaemon = true }.start()
        statusJson(recording)
            .put("ok", true)
            .put("action", "screen.record_start")
            .put("executed", true)
            .put("verified", true)
    }

    fun stop(context: Context): JSONObject = synchronized(lock) {
        val recording = active
        if (recording == null || recording.status != "recording") {
            return CodexProtocol.error(
                CodexErrorCode.NOT_FOUND,
                "No active screen recording",
                extra = lastStatus?.let { JSONObject().put("lastResult", it) } ?: JSONObject(),
            )
        }
        if (recording.pid != null) {
            runCatching {
                AdbServerClient.exec("kill -INT ${recording.pid}", timeoutMs = 3000, maxOutputBytes = 4096)
            }
            val deadline = System.currentTimeMillis() + 2500
            while (System.currentTimeMillis() < deadline) {
                if (!processAlive(recording.pid)) break
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        val result = finalizeRecording(context, recording, "completed")
        result
    }

    fun status(context: Context): JSONObject = synchronized(lock) {
        val recording = active
        if (recording != null && recording.status == "recording") {
            refreshLocked(context, recording)
        }
        val current = active
        if (current != null) {
            statusJson(current)
                .put("ok", true)
                .put("action", "screen.record_status")
        } else {
            val last = lastStatus
            if (last != null) {
                JSONObject(last.toString())
                    .put("ok", true)
                    .put("action", "screen.record_status")
                    .put("recording", false)
                    .put("status", last.optString("status", "completed"))
                    .put("lastResult", true)
            } else {
                JSONObject()
                    .put("ok", true)
                    .put("action", "screen.record_status")
                    .put("recording", false)
                    .put("status", "idle")
            }
        }
    }

    private fun refreshLocked(context: Context, recording: Recording) {
        if (recording.status != "recording") return
        val alive = recording.pid?.let { processAlive(it) } ?: false
        val elapsed = System.currentTimeMillis() - recording.startedAt
        if (!alive || elapsed > recording.timeLimitSec * 1000L + 2000L) {
            finalizeRecording(context, recording, if (elapsed > recording.timeLimitSec * 1000L + 2000L) "completed" else "completed")
        }
    }

    private fun processAlive(pid: Int): Boolean {
        val result = runCatching {
            AdbServerClient.exec("kill -0 $pid", timeoutMs = 2500, maxOutputBytes = 1024)
        }.getOrNull() ?: return false
        return result.exitCode == 0 && !result.timedOut
    }

    private fun finalizeRecording(context: Context, recording: Recording, status: String): JSONObject {
        val fetch = runCatching {
            AdbServerClient.exec("cat ${recording.remotePath}", timeoutMs = 15000, maxOutputBytes = 64 * 1024 * 1024)
        }.getOrNull()
        val log = runCatching {
            AdbServerClient.exec("cat ${recording.logPath}", timeoutMs = 3000, maxOutputBytes = 8192).outputText.trim()
        }.getOrDefault("")
        runCatching {
            AdbServerClient.exec("rm -f ${recording.remotePath} ${recording.logPath}", timeoutMs = 3000, maxOutputBytes = 1024)
        }
        val bytes = fetch?.stdout
        val valid = fetch != null && fetch.exitCode == 0 && !fetch.timedOut && !fetch.truncated &&
            bytes != null && bytes.isNotEmpty()
        val relativePath = "recordings/${recording.fileName}"
        val result = if (valid && bytes != null) {
            val saved = CodexFileStore.writeMedia(context, relativePath, bytes, overwrite = true)
            if (saved.optBoolean("ok")) {
                JSONObject()
                    .put("ok", true)
                    .put("action", "screen.record_stop")
                    .put("recordingId", recording.id)
                    .put("status", "completed")
                    .put("recording", false)
                    .put("executed", true)
                    .put("verified", true)
                    .put("path", saved.optString("path"))
                    .put("size", saved.optLong("size"))
                    .put("sha256", saved.optString("sha256"))
                    .put("width", recording.width ?: JSONObject.NULL)
                    .put("height", recording.height ?: JSONObject.NULL)
                    .put("bitRate", recording.bitRate)
                    .put("durationLimitSec", recording.timeLimitSec)
                    .put("elapsedMs", System.currentTimeMillis() - recording.startedAt)
                    .put("chunked", true)
                    .put("downloadTool", "file.read_chunk")
            } else {
                saved.put("action", "screen.record_stop")
            }
        } else {
            val reason = when {
                fetch == null -> "ADB fetch failed"
                fetch.timedOut -> "ADB fetch timed out"
                fetch.truncated -> "Recording exceeds the backend transfer limit"
                bytes == null || bytes.isEmpty() -> "Recording produced no data" + if (log.isNotEmpty()) ": $log" else ""
                else -> "screenrecord fetch failed with exit code ${fetch.exitCode}" + if (log.isNotEmpty()) ": $log" else ""
            }
            CodexProtocol.error(CodexErrorCode.IO_ERROR, reason)
                .put("action", "screen.record_stop")
                .put("recordingId", recording.id)
                .put("status", "failed")
                .put("recording", false)
                .put("executed", true)
                .put("verified", false)
                .put("log", log)
        }
        val finalRecording = recording.copy(
            status = if (result.optBoolean("ok")) "completed" else "failed",
            completedAt = System.currentTimeMillis(),
            error = if (result.optBoolean("ok")) null else result.optString("error"),
            localPath = result.optString("path").takeIf { it.isNotBlank() },
            size = result.optLong("size").takeIf { it > 0 },
            sha256 = result.optString("sha256").takeIf { it.isNotBlank() },
        )
        active = null
        lastStatus = statusJson(finalRecording)
            .put("ok", result.optBoolean("ok"))
            .put("path", finalRecording.localPath ?: JSONObject.NULL)
            .put("size", finalRecording.size ?: JSONObject.NULL)
            .put("sha256", finalRecording.sha256 ?: JSONObject.NULL)
            .apply { if (finalRecording.error != null) put("error", finalRecording.error) }
        return result.put("recordingId", recording.id)
    }

    private fun statusJson(recording: Recording): JSONObject = JSONObject()
        .put("recordingId", recording.id)
        .put("status", recording.status)
        .put("recording", recording.status == "recording")
        .put("startedAt", recording.startedAt)
        .put("elapsedMs", (recording.completedAt ?: System.currentTimeMillis()) - recording.startedAt)
        .put("timeLimitSec", recording.timeLimitSec)
        .put("width", recording.width ?: JSONObject.NULL)
        .put("height", recording.height ?: JSONObject.NULL)
        .put("bitRate", recording.bitRate)
        .put("fileName", recording.fileName)
        .put("remotePath", recording.remotePath)
        .put("backend", "adb")
        .put("path", recording.localPath ?: JSONObject.NULL)
        .put("size", recording.size ?: JSONObject.NULL)
        .put("sha256", recording.sha256 ?: JSONObject.NULL)
        .apply { recording.error?.let { put("error", it) } }

    private fun safeName(raw: String, fallback: String): String {
        val cleaned = raw.replace('/', '_').replace('\\', '_').replace('\u0000', '_').trim()
            .take(80)
        return cleaned.ifEmpty { fallback }
    }

    private data class Recording(
        val id: String,
        val remotePath: String,
        val logPath: String,
        val pid: Int?,
        val startedAt: Long,
        val timeLimitSec: Int,
        val width: Int?,
        val height: Int?,
        val bitRate: Int,
        val fileName: String,
        val status: String,
        val completedAt: Long? = null,
        val error: String? = null,
        val localPath: String? = null,
        val size: Long? = null,
        val sha256: String? = null,
    )
}
