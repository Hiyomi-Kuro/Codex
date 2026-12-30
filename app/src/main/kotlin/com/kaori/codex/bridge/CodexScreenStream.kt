package com.kaori.codex.bridge

import android.content.Context
import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexProtocol
import com.kaori.codex.screen.CodexImageUtils
import com.kaori.codex.screen.CodexScreenEngine
import org.json.JSONObject
import java.io.Closeable
import java.io.DataOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Opt-in loopback MJPEG-like screen stream; never uses broadcasts or external interfaces. */
object CodexScreenStream {
    private const val MAX_CLIENTS = 4
    private val lock = Any()
    private var state: StreamState? = null

    fun start(context: Context, args: Map<String, String>): JSONObject = synchronized(lock) {
        if (state?.running?.get() == true) {
            return CodexProtocol.error(
                CodexErrorCode.CONFLICT,
                "A screen stream is already running",
                extra = statusJson(state!!),
            )
        }
        val fps = (args["fps"]?.toIntOrNull() ?: 5).coerceIn(1, 15)
        val maxDimension = (args["maxDimension"]?.toIntOrNull() ?: 720).coerceIn(160, 1920)
        val quality = (args["quality"]?.toIntOrNull() ?: 70).coerceIn(1, 100)
        val requestedPort = (args["port"]?.toIntOrNull() ?: 0).coerceIn(0, 65535)
        val clientTimeoutMs = (args["clientTimeoutMs"]?.toIntOrNull() ?: 5000).coerceIn(1000, 60000)
        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), requestedPort))
            }
        } catch (exception: Exception) {
            return CodexProtocol.error(
                CodexErrorCode.BACKEND_UNAVAILABLE,
                "Unable to bind loopback stream socket: ${exception.message}",
            )
        }
        val token = randomToken()
        val stream = StreamState(
            serverSocket = server,
            port = server.localPort,
            token = token,
            fps = fps,
            maxDimension = maxDimension,
            quality = quality,
            clientTimeoutMs = clientTimeoutMs,
            startedAt = System.currentTimeMillis(),
        )
        state = stream
        val appContext = context.applicationContext
        stream.acceptThread = Thread({ acceptLoop(appContext, stream) }, "CodexStreamAccept").apply {
            isDaemon = true
            start()
        }
        stream.captureThread = Thread({ captureLoop(appContext, stream) }, "CodexStreamCapture").apply {
            isDaemon = true
            start()
        }
        JSONObject()
            .put("ok", true)
            .put("action", "screen.stream_start")
            .put("executed", true)
            .put("verified", true)
            .put("host", "127.0.0.1")
            .put("port", stream.port)
            .put("token", token)
            .put("protocol", "codex-screen-stream/1")
            .put("fps", fps)
            .put("maxDimension", maxDimension)
            .put("quality", quality)
            .put("handshake", "CODEXSTREAM <token>\\n")
            .put("framing", "4-byte BE header length + JSON header + 4-byte BE JPEG length + JPEG bytes")
            .put("notes", "Loopback only. From Termux Ubuntu use: adb forward tcp:<localPort> tcp:${stream.port} then connect to 127.0.0.1:<localPort>. Frames are not sent over broadcasts.")
    }

    fun stop(): JSONObject = synchronized(lock) {
        val current = state
            ?: return JSONObject()
                .put("ok", true)
                .put("action", "screen.stream_stop")
                .put("stopped", false)
                .put("running", false)
        current.running.set(false)
        runCatching { current.serverSocket.close() }
        current.clients.forEach { closeQuietly(it) }
        current.clients.clear()
        current.acceptThread?.interrupt()
        current.captureThread?.interrupt()
        runCatching { current.acceptThread?.join(800) }
        runCatching { current.captureThread?.join(800) }
        state = null
        statusJson(current)
            .put("ok", true)
            .put("action", "screen.stream_stop")
            .put("stopped", true)
            .put("running", false)
    }

    fun status(): JSONObject = synchronized(lock) {
        val current = state
            ?: return JSONObject()
                .put("ok", true)
                .put("action", "screen.stream_status")
                .put("running", false)
                .put("framesSent", 0)
                .put("clients", 0)
        statusJson(current)
            .put("ok", true)
            .put("action", "screen.stream_status")
    }

    private fun acceptLoop(context: Context, stream: StreamState) {
        while (stream.running.get()) {
            val client = try {
                stream.serverSocket.accept()
            } catch (_: Exception) {
                if (!stream.running.get()) break
                continue
            }
            Thread({
                try {
                    client.soTimeout = stream.clientTimeoutMs
                    val input = client.getInputStream()
                    val line = readLineBounded(input, 256)
                    val expected = "CODEXSTREAM ${stream.token}"
                    if (line == null || line.trim() != expected) {
                        closeQuietly(client)
                        return@Thread
                    }
                    if (stream.clients.size >= MAX_CLIENTS) {
                        runCatching {
                            client.getOutputStream().write("{\"ok\":false,\"error\":\"too_many_clients\"}\n".toByteArray())
                            client.getOutputStream().flush()
                        }
                        closeQuietly(client)
                        return@Thread
                    }
                    client.soTimeout = 0
                    client.tcpNoDelay = true
                    val hello = "{\"ok\":true,\"protocol\":\"codex-screen-stream/1\"}\n".toByteArray(Charsets.UTF_8)
                    client.getOutputStream().write(hello)
                    client.getOutputStream().flush()
                    stream.clients.add(client)
                } catch (_: Exception) {
                    closeQuietly(client)
                }
            }, "CodexStreamClient").apply { isDaemon = true }.start()
        }
    }

    private fun captureLoop(context: Context, stream: StreamState) {
        val intervalMs = 1000L / stream.fps
        var sequence = 0L
        while (stream.running.get()) {
            val started = System.currentTimeMillis()
            if (stream.clients.isEmpty()) {
                sleepQuietly(50L, stream.running)
                continue
            }
            var captured: com.kaori.codex.screen.CapturedBitmap? = null
            var resized: android.graphics.Bitmap? = null
            try {
                captured = CodexScreenEngine.captureRaw(context, CodexAccessibilityService.connected())
                resized = CodexImageUtils.transform(
                    captured.bitmap,
                    maxDimension = stream.maxDimension,
                    forceCopy = true,
                )
                val jpeg = CodexImageUtils.encode(resized, "jpeg", stream.quality)
                sequence++
                val header = JSONObject()
                    .put("type", "frame")
                    .put("seq", sequence)
                    .put("width", resized.width)
                    .put("height", resized.height)
                    .put("format", "jpeg")
                    .put("quality", stream.quality)
                    .put("timestamp", System.currentTimeMillis())
                    .put("rotation", captured.geometry.rotation)
                    .put("displayWidth", captured.geometry.width)
                    .put("displayHeight", captured.geometry.height)
                    .put("backend", captured.backend)
                val headerBytes = header.toString().toByteArray(Charsets.UTF_8)
                val delivered = sendFrame(stream, headerBytes, jpeg)
                if (delivered) {
                    stream.framesSent.incrementAndGet()
                    stream.lastFrameAt = System.currentTimeMillis()
                    stream.lastError = null
                }
            } catch (exception: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            } catch (exception: Exception) {
                stream.lastError = exception.message ?: exception.javaClass.simpleName
                sleepQuietly(200L, stream.running)
            } finally {
                resized?.let { if (!it.isRecycled) it.recycle() }
                captured?.bitmap?.let { if (!it.isRecycled) it.recycle() }
            }
            val elapsed = System.currentTimeMillis() - started
            if (elapsed < intervalMs) sleepQuietly(intervalMs - elapsed, stream.running)
        }
    }

    private fun sendFrame(stream: StreamState, header: ByteArray, jpeg: ByteArray): Boolean {
        var delivered = false
        val iterator = stream.clients.iterator()
        while (iterator.hasNext()) {
            val client = iterator.next()
            try {
                val output: OutputStream = client.getOutputStream()
                val data = DataOutputStream(output)
                data.writeInt(header.size)
                data.write(header)
                data.writeInt(jpeg.size)
                data.write(jpeg)
                data.flush()
                delivered = true
            } catch (_: Exception) {
                stream.clients.remove(client)
                closeQuietly(client)
            }
        }
        return delivered
    }

    private fun statusJson(stream: StreamState): JSONObject = JSONObject()
        .put("running", stream.running.get())
        .put("runningFlag", stream.running.get())
        .put("host", "127.0.0.1")
        .put("port", stream.port)
        .put("fps", stream.fps)
        .put("maxDimension", stream.maxDimension)
        .put("quality", stream.quality)
        .put("clients", stream.clients.size)
        .put("framesSent", stream.framesSent.get())
        .put("startedAt", stream.startedAt)
        .put("uptimeMs", System.currentTimeMillis() - stream.startedAt)
        .put("lastFrameAt", stream.lastFrameAt.takeIf { it > 0 } ?: JSONObject.NULL)
        .put("lastError", stream.lastError ?: JSONObject.NULL)
        .put("loopbackOnly", true)

    private fun readLineBounded(input: java.io.InputStream, maxLength: Int): String? {
        val bytes = java.io.ByteArrayOutputStream()
        while (bytes.size() <= maxLength) {
            val value = input.read()
            if (value < 0) break
            if (value == '\n'.code) return bytes.toString("UTF-8")
            bytes.write(value)
        }
        return if (bytes.size() in 1..maxLength) bytes.toString("UTF-8") else null
    }

    private fun sleepQuietly(ms: Long, running: AtomicBoolean) {
        if (ms <= 0) return
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            running.set(false)
        }
    }

    private fun closeQuietly(closeable: Closeable) {
        runCatching { closeable.close() }
    }

    private fun randomToken(): String {
        val bytes = ByteArray(18)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private class StreamState(
        val serverSocket: ServerSocket,
        val port: Int,
        val token: String,
        val fps: Int,
        val maxDimension: Int,
        val quality: Int,
        val clientTimeoutMs: Int,
        val startedAt: Long,
    ) {
        val running = AtomicBoolean(true)
        val clients = CopyOnWriteArrayList<Socket>()
        val framesSent = AtomicLong()
        @Volatile var lastFrameAt: Long = 0L
        @Volatile var lastError: String? = null
        var acceptThread: Thread? = null
        var captureThread: Thread? = null
    }
}
