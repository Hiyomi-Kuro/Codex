package com.kaori.codex.bridge

import android.content.Context
import com.kaori.codex.protocol.CodexErrorCode
import com.kaori.codex.protocol.CodexJson
import com.kaori.codex.protocol.CodexProtocol
import com.kaori.codex.protocol.CodexToolCatalog
import com.kaori.codex.protocol.CodexToolRegistry
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Opt-in token-protected JSON-lines server bound only to 127.0.0.1.
 * It reduces overhead for high-frequency callers while keeping the Broadcast path unchanged.
 */
object CodexLocalServer {
    private const val MAX_CLIENTS = 4
    private const val MAX_REQUEST_BYTES = 256 * 1024
    private val lock = Any()
    private var state: ServerState? = null

    fun start(context: Context, args: Map<String, String>): JSONObject = synchronized(lock) {
        if (state?.running?.get() == true) {
            return CodexProtocol.error(
                CodexErrorCode.CONFLICT,
                "Local JSON server is already running",
                extra = statusJson(state!!, revealToken = false),
            )
        }
        val port = (args["port"]?.toIntOrNull() ?: 0).coerceIn(0, 65535)
        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
            }
        } catch (exception: Exception) {
            return CodexProtocol.error(
                CodexErrorCode.BACKEND_UNAVAILABLE,
                "Unable to bind loopback server: ${exception.message}",
            )
        }
        val tokenBytes = ByteArray(18)
        SecureRandom().nextBytes(tokenBytes)
        val token = tokenBytes.joinToString("") { "%02x".format(it) }
        val serverState = ServerState(server, server.localPort, token)
        state = serverState
        val appContext = context.applicationContext
        serverState.acceptThread = Thread({ acceptLoop(appContext, serverState) }, "CodexLocalAccept").apply {
            isDaemon = true
            start()
        }
        JSONObject()
            .put("ok", true)
            .put("action", "bridge.server_start")
            .put("executed", true)
            .put("verified", true)
            .put("host", "127.0.0.1")
            .put("port", serverState.port)
            .put("token", token)
            .put("protocol", "codex-json-lines/1")
            .put("loopbackOnly", true)
            .put("request", "{ \"token\": \"...\", \"tool\": \"ui.dump\", \"args\": {...}, \"requestId\": \"...\" }\\n")
            .put("notes", "Opt-in loopback only. From Termux Ubuntu use adb forward tcp:<localPort> tcp:${serverState.port} and connect to 127.0.0.1:<localPort>.")
    }

    fun stop(): JSONObject = synchronized(lock) {
        val current = state ?: return JSONObject()
            .put("ok", true)
            .put("action", "bridge.server_stop")
            .put("stopped", false)
            .put("running", false)
        current.running.set(false)
        runCatching { current.serverSocket.close() }
        current.clients.forEach { runCatching { it.close() } }
        current.clients.clear()
        current.acceptThread?.interrupt()
        runCatching { current.acceptThread?.join(600) }
        state = null
        statusJson(current, revealToken = false)
            .put("ok", true)
            .put("action", "bridge.server_stop")
            .put("stopped", true)
            .put("running", false)
    }

    fun status(args: Map<String, String>): JSONObject = synchronized(lock) {
        val current = state ?: return JSONObject()
            .put("ok", true)
            .put("action", "bridge.server_status")
            .put("running", false)
            .put("requestsHandled", 0)
            .put("clients", 0)
        statusJson(current, revealToken = args["revealToken"]?.lowercase()?.toBooleanStrictOrNull() ?: false)
            .put("ok", true)
            .put("action", "bridge.server_status")
    }

    private fun statusJson(state: ServerState, revealToken: Boolean): JSONObject = JSONObject()
        .put("running", state.running.get())
        .put("host", "127.0.0.1")
        .put("port", state.port)
        .put("loopbackOnly", true)
        .put("clients", state.clients.size)
        .put("requestsHandled", state.requestsHandled.get())
        .put("startedAt", state.startedAt)
        .put("lastError", state.lastError ?: JSONObject.NULL)
        .apply { if (revealToken) put("token", state.token) }

    private fun acceptLoop(context: Context, state: ServerState) {
        while (state.running.get()) {
            val socket = try {
                state.serverSocket.accept()
            } catch (_: Exception) {
                if (!state.running.get()) break
                continue
            }
            if (state.clients.size >= MAX_CLIENTS) {
                runCatching { socket.close() }
                continue
            }
            state.clients.add(socket)
            Thread({
                serveClient(context, state, socket)
            }, "CodexLocalClient").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun serveClient(context: Context, state: ServerState, socket: Socket) {
        try {
            socket.soTimeout = 60_000
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            while (state.running.get()) {
                val line = readLine(input, MAX_REQUEST_BYTES) ?: break
                if (line.isBlank()) continue
                val response = handleLine(context, state, line)
                val bytes = (response.toString() + "\n").toByteArray(Charsets.UTF_8)
                output.write(bytes)
                output.flush()
                state.requestsHandled.incrementAndGet()
            }
        } catch (exception: Exception) {
            state.lastError = exception.message ?: exception.javaClass.simpleName
        } finally {
            state.clients.remove(socket)
            runCatching { socket.close() }
        }
    }

    private fun handleLine(context: Context, state: ServerState, line: String): JSONObject {
        val request = try {
            JSONObject(line)
        } catch (exception: Exception) {
            return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Request is not valid JSON")
        }
        val token = request.optString("token")
        if (token != state.token) {
            return CodexProtocol.error(CodexErrorCode.PERMISSION_DENIED, "Invalid loopback auth token")
        }
        val requestId = request.optString("requestId").takeIf { it.matches(Regex("[A-Za-z0-9._-]{1,96}")) }
            ?: ("sock-" + UUID.randomUUID().toString().take(12))
        val op = request.optString("op")
        if (op == "tools") {
            return toolsResponse(context, requestId)
        }
        if (op == "ping") {
            return JSONObject()
                .put("ok", true)
                .put("requestId", requestId)
                .put("protocolVersion", com.kaori.codex.protocol.CODEX_PROTOCOL_VERSION)
                .put("bridge", "codex")
                .put("accessibilityConnected", CodexAccessibilityService.connected() != null)
        }
        val tool = request.optString("tool").takeIf { it.isNotBlank() }
            ?: return CodexProtocol.error(CodexErrorCode.INVALID_ARGUMENT, "Missing tool name")
        val argsObject = request.optJSONObject("args") ?: JSONObject()
        val args = HashMap<String, String>()
        val keys = argsObject.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = argsObject.opt(key)
            if (value == null || value === JSONObject.NULL) continue
            args[key] = when (value) {
                is String -> value
                is Number, is Boolean -> value.toString()
                else -> value.toString()
            }
        }
        val timeout = request.optLong("timeoutMs").takeIf { it > 0 }?.let { it.coerceIn(1000, 30000) }
        return CodexToolRegistry.execute(context, tool, args, requestId, timeout)
    }

    private fun toolsResponse(context: Context, requestId: String): JSONObject {
        val catalog = CodexToolCatalog.load(context)
        return JSONObject()
            .put("ok", true)
            .put("requestId", requestId)
            .put("protocolVersion", com.kaori.codex.protocol.CODEX_PROTOCOL_VERSION)
            .put("toolCount", catalog.tools.size)
            .put("tools", catalog.names().let { names ->
                org.json.JSONArray(names)
            })
            .put("catalog", catalog.toJson(includeSchema = true))
    }

    private fun readLine(input: InputStream, maxBytes: Int): String? {
        val output = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0) {
                return if (output.size() == 0) null else output.toString("UTF-8")
            }
            if (value == '\n'.code) return output.toString("UTF-8").trimEnd('\r')
            if (output.size() >= maxBytes) {
                throw IllegalStateException("Request line exceeds $maxBytes bytes")
            }
            output.write(value)
        }
    }

    private class ServerState(
        val serverSocket: ServerSocket,
        val port: Int,
        val token: String,
    ) {
        val running = AtomicBoolean(true)
        val startedAt = System.currentTimeMillis()
        val requestsHandled = AtomicLong()
        val clients = CopyOnWriteArrayList<Socket>()
        @Volatile var lastError: String? = null
        var acceptThread: Thread? = null
    }
}
