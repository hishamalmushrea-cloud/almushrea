package com.yugahashimoto.andcode.feature.externalenv

import com.almushrea.selfdev.env.ENV_TOOLS
import com.almushrea.selfdev.env.EnvRouter
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonNull
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue
import com.almushrea.selfdev.json.MiniJson
import com.almushrea.selfdev.json.asObjectOrNull
import com.almushrea.selfdev.json.obj
import com.almushrea.selfdev.json.str
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Minimal loopback-only HTTP/JSON-RPC server fronting [EnvRouter].
 *
 * Security model: binds 127.0.0.1 exclusively and requires the per-run
 * `X-Env-Token` header. The token is written by the service into the guest
 * workspace (`.and-code/external-env.json`, inside the app's private storage)
 * where only the provisioned guest proxy can read it — other apps on the device
 * cannot call the bridge. The full policy (master and capability switches,
 * audit) is enforced by the router; this class is transport only.
 *
 * Endpoints: GET /health, POST /mcp (JSON-RPC: initialize, ping, tools/list,
 * tools/call; notification methods are ignored). No external exposure: the
 * socket never binds a non-loopback address.
 */
class EnvHttpServer(
    private val router: EnvRouter,
    private val token: String,
    private val port: Int = PORT
) {

    init {
        // Phase 2.2 (F9): a blank token must never silently disable auth.
        require(token.isNotBlank()) { "EnvHttpServer requires a non-blank token" }
    }

    @Volatile
    private var running = false

    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(4) { runnable ->
        Thread(runnable, "external-env-http").apply { isDaemon = true }
    }

    fun start() {
        if (running) return
        val socket = ServerSocket(port, 50, InetAddress.getLoopbackAddress())
        serverSocket = socket
        running = true
        Thread {
            while (running) {
                val client = try {
                    socket.accept()
                } catch (e: Exception) {
                    if (running) continue else break
                }
                pool.execute { handle(client) }
            }
        }.apply {
            name = "external-env-accept"
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        pool.shutdownNow()
    }

    private fun handle(client: Socket) {
        client.use { socket ->
            // Phase 2.2 (F9): bound every read so a stalled/slow client
            // cannot pin a pool thread (or the server) forever.
            socket.soTimeout = READ_TIMEOUT_MS
            try {
                val input = BufferedInputStream(socket.getInputStream())
                val (code, body) = dispatch(input)
                writeResponse(socket.getOutputStream(), code, body)
            } catch (e: Exception) {
                runCatching { writeResponse(socket.getOutputStream(), 500, """{"error":"internal error"}""") }
            }
        }
    }

    private fun dispatch(input: InputStream): Pair<Int, String> {
        val requestLine = readLine(input) ?: return 400 to "{}"
        val parts = requestLine.split(" ")
        val method = parts.getOrNull(0) ?: ""
        val path = parts.getOrNull(1)?.substringBefore('?') ?: ""
        val headers = mutableMapOf<String, String>()
        var headerCount = 0
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            // Phase 2.2 (F9): cap header count so a flooding client cannot
            // hold the connection open with an unbounded header block.
            if (++headerCount > MAX_HEADERS) {
                return 431 to """{"error":"too many headers"}"""
            }
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] =
                    line.substring(idx + 1).trim()
            }
        }
        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        if (contentLength > MAX_BODY_BYTES) return 413 to """{"error":"body too large"}"""
        val body = if (contentLength > 0) readFully(input, contentLength) else ByteArray(0)
        return route(method, path, headers, body)
    }

    private fun route(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray
    ): Pair<Int, String> {
        if (path == "/health") {
            return 200 to """{"ok":true}"""
        }
        if (path != "/mcp") return 404 to """{"error":"not found"}"""
        val presented = headers["x-env-token"]
        if (presented == null || !tokenMatches(presented)) {
            return 401 to """{"error":"unauthorized"}"""
        }
        if (method != "POST") return 405 to """{"error":"method not allowed"}"""
        val request = try {
            MiniJson.parse(body.toString(Charsets.UTF_8)).asObjectOrNull()
        } catch (e: Exception) {
            null
        } ?: return 200 to rpcError(JsonNull, -32700, "parse error")
        val id: JsonValue = request["id"] ?: JsonNull
        val rpcMethod = request.str("method") ?: ""
        val params = request.obj("params") ?: emptyMap()
        return when (rpcMethod) {
            "initialize" -> 200 to rpcResult(
                id,
                JsonObject(
                    linkedMapOf<String, JsonValue>(
                        "protocolVersion" to JsonString(
                            params.str("protocolVersion") ?: "2024-11-05"
                        ),
                        "capabilities" to JsonObject(mapOf("tools" to JsonObject(emptyMap()))),
                        "serverInfo" to JsonObject(
                            mapOf(
                                "name" to JsonString("and-code-externalenv"),
                                "version" to JsonString("1.0.0")
                            )
                        )
                    )
                )
            )
            "notifications/initialized", "initialized" -> 204 to ""
            "ping" -> 200 to rpcResult(id, JsonObject(emptyMap()))
            "tools/list" -> 200 to rpcResult(
                id,
                JsonObject(
                    mapOf(
                        "tools" to JsonArray(
                            ENV_TOOLS.map { def ->
                                JsonObject(
                                    linkedMapOf<String, JsonValue>(
                                        "name" to JsonString(def.name),
                                        "description" to JsonString(def.description),
                                        "inputSchema" to JsonObject(
                                            mapOf(
                                                "type" to JsonString("object"),
                                                "properties" to JsonObject(emptyMap())
                                            )
                                        )
                                    )
                                )
                            }
                        )
                    )
                )
            )
            "tools/call" -> {
                val toolName = params.str("name") ?: ""
                val arguments = params.obj("arguments") ?: emptyMap()
                val envelope = router.handle(toolName, arguments)
                val isError =
                    (envelope.asObjectOrNull()?.get("ok") as? JsonBool)?.value != true
                200 to rpcResult(
                    id,
                    JsonObject(
                        mapOf(
                            "content" to JsonArray(
                                listOf(
                                    JsonObject(
                                        mapOf(
                                            "type" to JsonString("text"),
                                            "text" to JsonString(MiniJson.stringify(envelope))
                                        )
                                    )
                                )
                            ),
                            "isError" to JsonBool(isError)
                        )
                    )
                )
            }
            else -> 200 to rpcError(id, -32601, "method not found: $rpcMethod")
        }
    }

    private fun rpcResult(id: JsonValue, result: JsonValue): String =
        MiniJson.stringify(
            JsonObject(
                mapOf(
                    "jsonrpc" to JsonString("2.0"),
                    "id" to id,
                    "result" to result
                )
            )
        )

    private fun rpcError(id: JsonValue, code: Int, message: String): String =
        MiniJson.stringify(
            JsonObject(
                mapOf(
                    "jsonrpc" to JsonString("2.0"),
                    "id" to id,
                    "error" to JsonObject(
                        mapOf(
                            "code" to JsonNumber(code.toString()),
                            "message" to JsonString(message)
                        )
                    )
                )
            )
        )

    private fun writeResponse(output: OutputStream, code: Int, body: String) {
        val reason = when (code) {
            200 -> "OK"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            431 -> "Request Header Fields Too Large"
            else -> "Error"
        }
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(bodyBytes)
        output.flush()
    }

    private fun tokenMatches(presented: String): Boolean =
        java.security.MessageDigest.isEqual(
            presented.toByteArray(Charsets.UTF_8),
            token.toByteArray(Charsets.UTF_8)
        )

    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val byte = input.read()
            if (byte < 0) return if (buffer.size() == 0) null else buffer.toString(Charsets.US_ASCII.name())
            if (byte == '\n'.code) break
            if (byte != '\r'.code) buffer.write(byte)
            // Phase 2.2 (F9): bound line length (a peer that never sends
            // '\n' previously grew this buffer without limit).
            if (buffer.size() > MAX_LINE_BYTES) return null
        }
        return buffer.toString(Charsets.US_ASCII.name())
    }

    private fun readFully(input: InputStream, length: Int): ByteArray {
        val result = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(result, offset, length - offset)
            if (n < 0) break
            offset += n
        }
        return result
    }

    companion object {
        /** Fixed loopback port; also written to the guest token file for discovery. */
        const val PORT = 28741
        const val MAX_BODY_BYTES = 1024 * 1024
        const val READ_TIMEOUT_MS = 10_000
        const val MAX_LINE_BYTES = 8192
        const val MAX_HEADERS = 64
    }
}
