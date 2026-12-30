package com.kaori.codex.bridge

import android.content.Context
import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Filtered Android logcat query and bounded polling subscriptions. */
object CodexLogcat {
    private const val MAX_SUBSCRIPTIONS = 8
    private const val MAX_LINES = 2000
    private const val MAX_BYTES = 262144
    private val PACKAGE_PATTERN = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
    private val TAG_PATTERN = Regex("[A-Za-z0-9_.:/-]{1,96}")
    private val TIME_PATTERN = Regex("[A-Za-z0-9 :._+-]{1,64}")
    private val LINE_PATTERN = Regex(
        "^\\d{2}-\\d{2}\\s+(\\d{2}:\\d{2}:\\d{2}\\.\\d{3})\\s+(\\d+)\\s+(\\d+)\\s+([VDIWEF])\\s+(.*?):\\s?(.*)$",
    )

    fun query(context: Context, args: Map<String, String>): JSONObject {
        return try {
        val fetchArgs = LinkedHashMap(args)
        val level = validateLevel(args["level"])
        fetchArgs["level"] = level
        val linesLimit = (args["lines"]?.toIntOrNull() ?: 200).coerceIn(1, MAX_LINES)
        val maxBytes = (args["maxBytes"]?.toIntOrNull() ?: 65536).coerceIn(1, MAX_BYTES)
        fetchArgs["lines"] = linesLimit.toString()
        val resolvedPid = resolvePid(context, args)
        if (resolvedPid.error != null) return resolvedPid.error
        val raw = fetchRawLines(context, fetchArgs, resolvedPid.pid, maxBytes)
        if (!raw.ok) {
            return CodexProtocol.error(
                raw.errorCode ?: CodexErrorCode.BACKEND_UNAVAILABLE,
                raw.error ?: "logcat query failed",
            ).put("executed", false).put("verified", false)
        }
        val keyword = args["keyword"]?.takeIf { it.isNotBlank() }?.lowercase()
        val filtered = if (keyword == null) raw.lines else raw.lines.filter { it.lowercase().contains(keyword) }
        val events = JSONArray()
        filtered.forEach { events.put(parseLine(it)) }
        val text = filtered.joinToString("\n")
        JSONObject()
            .put("ok", true)
            .put("action", "logcat.query")
            .put("executed", true)
            .put("verified", true)
            .put("backend", "adb")
            .put("level", level)
            .put("tag", args["tag"] ?: JSONObject.NULL)
            .put("pid", resolvedPid.pid ?: JSONObject.NULL)
            .put("package", args["package"] ?: JSONObject.NULL)
            .put("keyword", keyword ?: JSONObject.NULL)
            .put("count", filtered.size)
            .put("lines", events)
            .put("text", text)
            .put("truncated", raw.truncated)
            .put("maxBytes", maxBytes)
    } catch (exception: IllegalArgumentException) {
        CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Invalid logcat filter")
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun subscribe(context: Context, args: Map<String, String>): JSONObject {
        return try {
        val level = validateLevel(args["level"])
        val keyword = args["keyword"]?.takeIf { it.isNotBlank() }?.lowercase()
        val intervalMs = (args["intervalMs"]?.toIntOrNull() ?: 750).coerceIn(300, 5000)
        val bufferSize = (args["bufferSize"]?.toIntOrNull() ?: 200).coerceIn(10, 500)
        val resolvedPid = resolvePid(context, args)
        if (resolvedPid.error != null) return resolvedPid.error
        val fetchArgs = LinkedHashMap<String, String>()
        args["tag"]?.let { fetchArgs["tag"] = it }
        args["since"]?.let { fetchArgs["since"] = it }
        args["until"]?.let { fetchArgs["until"] = it }
        args["package"]?.let { fetchArgs["package"] = it }
        args["pid"]?.let { fetchArgs["pid"] = it }
        fetchArgs["level"] = level
        fetchArgs["lines"] = maxOf(200, bufferSize * 2).coerceAtMost(1000).toString()
        synchronized(subscriptions) {
            cleanupSubscriptions()
            if (subscriptions.size >= MAX_SUBSCRIPTIONS) {
                return CodexProtocol.error(
                    CodexErrorCode.LIMIT_EXCEEDED,
                    "Too many active logcat subscriptions (max $MAX_SUBSCRIPTIONS)",
                )
            }
        }
        val id = "logsub-" + UUID.randomUUID().toString().take(12)
        val subscription = LogcatSubscription(
            id = id,
            context = context.applicationContext,
            fetchArgs = fetchArgs,
            keyword = keyword,
            intervalMs = intervalMs,
            bufferSize = bufferSize,
        )
        subscriptions[id] = subscription
        subscription.start()
        JSONObject()
            .put("ok", true)
            .put("action", "logcat.subscribe")
            .put("subscriptionId", id)
            .put("level", level)
            .put("intervalMs", intervalMs)
            .put("bufferSize", bufferSize)
            .put("keyword", keyword ?: JSONObject.NULL)
            .put("executed", true)
            .put("verified", true)
    } catch (exception: IllegalArgumentException) {
        CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, exception.message ?: "Invalid logcat filter")
    } catch (exception: Exception) {
        CodexProtocol.error(CodexErrorCode.BACKEND_UNAVAILABLE, exception.message ?: exception.javaClass.simpleName)
    }
    }

    fun poll(args: Map<String, String>): JSONObject {
        val id = args["subscriptionId"]?.takeIf { it.isNotBlank() }
            ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing subscriptionId")
        val subscription = subscriptions[id]
            ?: return CodexProtocol.error(CodexErrorCode.NOT_FOUND, "Unknown or expired logcat subscription: $id")
        val waitMs = (args["waitMs"]?.toLongOrNull() ?: 0L).coerceIn(0L, 30_000L)
        val maxEvents = (args["maxEvents"]?.toIntOrNull() ?: 50).coerceIn(1, 200)
        val sinceSeq = args["sinceSeq"]?.toLongOrNull()
        val deadline = System.currentTimeMillis() + waitMs
        subscription.lock.withLock {
            var events = subscription.select(maxEvents, sinceSeq)
            while (events.isEmpty() && System.currentTimeMillis() < deadline) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                runCatching {
                    subscription.condition.await(remaining, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
                if (!subscriptions.containsKey(id)) {
                    return CodexProtocol.error(CodexErrorCode.NOT_FOUND, "Logcat subscription was released")
                }
                events = subscription.select(maxEvents, sinceSeq)
            }
            if (events.isNotEmpty()) {
                val next = events.last().optLong("seq")
                subscription.lastDeliveredSeq = maxOf(subscription.lastDeliveredSeq, next)
            }
            val array = JSONArray()
            events.forEach { array.put(it) }
            return JSONObject()
                .put("ok", true)
                .put("action", "logcat.poll")
                .put("subscriptionId", id)
                .put("events", array)
                .put("count", events.size)
                .put("nextSeq", subscription.lastDeliveredSeq)
                .put("timedOut", events.isEmpty() && waitMs > 0)
                .put("lastError", subscription.lastError ?: JSONObject.NULL)
        }
    }

    fun unsubscribe(args: Map<String, String>): JSONObject {
        val id = args["subscriptionId"]?.takeIf { it.isNotBlank() }
            ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing subscriptionId")
        val subscription = subscriptions.remove(id)
        subscription?.stop()
        return JSONObject()
            .put("ok", true)
            .put("action", "logcat.unsubscribe")
            .put("subscriptionId", id)
            .put("unsubscribed", subscription != null)
    }

    private fun validateLevel(raw: String?): String {
        val level = (raw ?: "V").uppercase()
        require(level in setOf("V", "D", "I", "W", "E", "F")) { "level must be V, D, I, W, E, or F" }
        return level
    }

    private fun resolvePid(context: Context, args: Map<String, String>): PidResolution {
        args["pid"]?.takeIf { it.isNotBlank() }?.let { raw ->
            val pid = raw.toIntOrNull()?.takeIf { it > 0 }
                ?: throw IllegalArgumentException("pid must be a positive integer")
            return PidResolution(pid, null)
        }
        val packageName = args["package"]?.takeIf { it.isNotBlank() } ?: return PidResolution(null, null)
        require(packageName.matches(PACKAGE_PATTERN)) { "Invalid package name" }
        val exec = AdbServerClient.exec("pidof $packageName", timeoutMs = 4000, maxOutputBytes = 4096)
        if (exec.exitCode != 0 || exec.timedOut) {
            return PidResolution(
                null,
                JSONObject()
                    .put("ok", true)
                    .put("action", "logcat.query")
                    .put("executed", true)
                    .put("verified", true)
                    .put("lines", JSONArray())
                    .put("count", 0)
                    .put("text", "")
                    .put("truncated", false)
                    .put("note", "Process for $packageName is not running (pidof returned no pid)")
                    .put("pid", JSONObject.NULL),
            )
        }
        val pid = exec.stdout.toString(Charsets.UTF_8).trim().split(Regex("\\s+"))
            .firstOrNull()?.toIntOrNull()
        if (pid == null) {
            return PidResolution(
                null,
                JSONObject()
                    .put("ok", true)
                    .put("action", "logcat.query")
                    .put("executed", true)
                    .put("verified", true)
                    .put("lines", JSONArray())
                    .put("count", 0)
                    .put("text", "")
                    .put("truncated", false)
                    .put("note", "Process for $packageName is not running")
                    .put("pid", JSONObject.NULL),
            )
        }
        return PidResolution(pid, null)
    }

    private data class PidResolution(val pid: Int?, val error: JSONObject?)

    private data class RawFetch(
        val ok: Boolean,
        val lines: List<String>,
        val truncated: Boolean,
        val errorCode: CodexErrorCode? = null,
        val error: String? = null,
    )

    private fun fetchRawLines(
        context: Context,
        args: Map<String, String>,
        resolvedPid: Int?,
        maxBytes: Int,
    ): RawFetch {
        val level = validateLevel(args["level"])
        val linesLimit = (args["lines"]?.toIntOrNull() ?: 200).coerceIn(1, MAX_LINES)
        val tag = args["tag"]?.takeIf { it.isNotBlank() }
        tag?.let { require(it.matches(TAG_PATTERN)) { "Invalid logcat tag" } }
        val since = args["since"]?.takeIf { it.isNotBlank() }
        val until = args["until"]?.takeIf { it.isNotBlank() }
        since?.let { require(it.matches(TIME_PATTERN)) { "Invalid since time" } }
        until?.let { require(it.matches(TIME_PATTERN)) { "Invalid until time" } }
        val pid = resolvedPid ?: args["pid"]?.takeIf { it.isNotBlank() }?.toIntOrNull()
        pid?.let { require(it > 0) { "pid must be a positive integer" } }
        val builder = StringBuilder("logcat -d -v threadtime")
        if (since != null) builder.append(" -T '").append(since).append("'")
        if (until != null) {
            builder.append(" -t '").append(until).append("'")
        } else {
            builder.append(" -t ").append(linesLimit)
        }
        if (pid != null) builder.append(" --pid=").append(pid)
        if (tag != null) {
            builder.append(' ').append(tag).append(':').append(level).append(" *:S")
        } else {
            builder.append(" *:").append(level)
        }
        val exec = AdbServerClient.exec(builder.toString(), timeoutMs = 12_000, maxOutputBytes = maxBytes)
        if (exec.timedOut) {
            return RawFetch(false, emptyList(), false, CodexErrorCode.TIMEOUT, "ADB logcat timed out")
        }
        if (exec.exitCode != 0) {
            return RawFetch(
                false,
                emptyList(),
                exec.truncated,
                CodexErrorCode.BACKEND_UNAVAILABLE,
                "ADB logcat failed (exit ${exec.exitCode}): ${exec.outputText.take(512)}",
            )
        }
        val text = exec.stdout.toString(Charsets.UTF_8)
        var lines = text.split('\n')
            .map { it.trimEnd('\r') }
            .filter { it.isNotBlank() && !it.startsWith("--------- beginning of") }
        if (exec.truncated && lines.isNotEmpty()) {
            // The last line may be cut in the middle of UTF-8/bytes; drop it when truncated.
            lines = lines.dropLast(1)
        }
        return RawFetch(true, lines, exec.truncated)
    }

    private fun parseLine(raw: String): JSONObject {
        val match = LINE_PATTERN.matchEntire(raw)
        if (match != null) {
            return JSONObject()
                .put("timestamp", match.groupValues[1])
                .put("pid", match.groupValues[2].toIntOrNull() ?: JSONObject.NULL)
                .put("tid", match.groupValues[3].toIntOrNull() ?: JSONObject.NULL)
                .put("level", match.groupValues[4])
                .put("tag", match.groupValues[5].trim())
                .put("message", match.groupValues[6])
                .put("raw", raw)
        }
        return JSONObject()
            .put("timestamp", JSONObject.NULL)
            .put("pid", JSONObject.NULL)
            .put("tid", JSONObject.NULL)
            .put("level", JSONObject.NULL)
            .put("tag", JSONObject.NULL)
            .put("message", raw)
            .put("raw", raw)
    }

    private fun cleanupSubscriptions() {
        val cutoff = System.currentTimeMillis() - 30 * 60 * 1000L
        val iterator = subscriptions.entries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            val subscription = item.value
            if (subscription.lastActivity < cutoff && subscription.buffer.isEmpty()) {
                subscription.stop()
                iterator.remove()
            }
        }
    }

    private class LogcatSubscription(
        val id: String,
        val context: Context,
        val fetchArgs: Map<String, String>,
        val keyword: String?,
        val intervalMs: Int,
        val bufferSize: Int,
    ) {
        val lock = ReentrantLock()
        val condition = lock.newCondition()
        val buffer = ArrayDeque<JSONObject>()
        val sequence = AtomicLong()
        @Volatile var lastDeliveredSeq: Long = 0L
        @Volatile var lastError: String? = null
        @Volatile var lastActivity: Long = System.currentTimeMillis()
        @Volatile var running = true
        private var thread: Thread? = null
        private var baseline: List<String>? = null

        fun start() {
            thread = Thread({ loop() }, "CodexLogcat-$id").apply {
                isDaemon = true
                start()
            }
        }

        fun stop() {
            running = false
            thread?.interrupt()
            lock.withLock { condition.signalAll() }
            runCatching { thread?.join(300) }
        }

        private fun loop() {
            while (running) {
                try {
                    val raw = fetchRawLines(context, fetchArgs, null, MAX_BYTES)
                    if (raw.ok) {
                        lastError = null
                        val previous = baseline
                        if (previous == null) {
                            baseline = raw.lines
                        } else {
                            val overlap = overlapLength(previous, raw.lines)
                            val newLines = raw.lines.drop(overlap)
                            if (newLines.isNotEmpty()) {
                                lock.withLock {
                                    for (line in newLines) {
                                        if (keyword != null && !line.lowercase().contains(keyword)) continue
                                        val event = parseLine(line).put("seq", sequence.incrementAndGet())
                                            .put("timestampMs", System.currentTimeMillis())
                                        buffer.addLast(event)
                                        while (buffer.size > bufferSize) buffer.removeFirst()
                                    }
                                    condition.signalAll()
                                }
                            }
                            baseline = raw.lines
                        }
                        lastActivity = System.currentTimeMillis()
                    } else {
                        lastError = raw.error
                    }
                } catch (exception: Exception) {
                    lastError = exception.message ?: exception.javaClass.simpleName
                }
                try {
                    Thread.sleep(intervalMs.toLong())
                } catch (_: InterruptedException) {
                    if (!running) break
                }
            }
        }

        private fun overlapLength(previous: List<String>, current: List<String>): Int {
            val max = minOf(previous.size, current.size)
            for (size in max downTo 1) {
                var matches = true
                for (i in 0 until size) {
                    if (previous[previous.size - size + i] != current[i]) {
                        matches = false
                        break
                    }
                }
                if (matches) return size
            }
            return 0
        }

        fun select(maxEvents: Int, sinceSeq: Long?): List<JSONObject> = lock.withLock {
            val threshold = sinceSeq ?: lastDeliveredSeq
            buffer.filter { it.optLong("seq") > threshold }.take(maxEvents)
        }
    }

    private val subscriptions = ConcurrentHashMap<String, LogcatSubscription>()
}