package com.webbookarchiver.core.llm

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Servidor HTTP mínimo con la API de OpenAI, para que otras apps del móvil (o del
 * ordenador, en modo red local) usen el enrutador como si fuera FreeLLMAPI:
 *
 *  - GET  /health, GET /, GET /v1/models
 *  - POST /v1/chat/completions (JSON o streaming SSE)
 *  - POST /v1/images/generations (si hay [ImageGenerator]; acepta "image" en base64 para editar)
 *
 * Autenticación: "Authorization: Bearer <token>" (también se acepta x-api-key).
 * Por defecto solo escucha en 127.0.0.1.
 */
class ApiServer(
    private val router: Router,
    private val token: String,
    private val port: Int = DEFAULT_PORT,
    private val lan: Boolean = false,
    private val log: (String) -> Unit = {},
    /** Generación y edición de imágenes (/v1/images/generations); null = sin imágenes. */
    private val images: ImageGenerator? = null,
) {
    companion object {
        const val DEFAULT_PORT = 3001
        private const val MAX_BODY = 8 * 1024 * 1024

        /** Token aleatorio con el mismo aspecto que los de FreeLLMAPI. */
        fun newToken(): String {
            val b = ByteArray(24).also { SecureRandom().nextBytes(it) }
            return "freellmapi-" + b.joinToString("") { "%02x".format(it) }
        }
    }

    private var server: ServerSocket? = null
    private var pool: ExecutorService? = null
    private val active = AtomicInteger()
    val activeRequests: Int get() = active.get()

    val isRunning: Boolean get() = server?.isClosed == false
    /** Puerto real (útil con port = 0 en las pruebas). */
    val boundPort: Int get() = server?.localPort ?: -1

    @Synchronized
    fun start() {
        if (isRunning) return
        val s = ServerSocket()
        s.reuseAddress = true
        val addr = if (lan) InetAddress.getByName("0.0.0.0") else InetAddress.getLoopbackAddress()
        s.bind(InetSocketAddress(addr, port), 50)
        server = s
        val p = Executors.newFixedThreadPool(8) { r -> Thread(r, "wba-api").apply { isDaemon = true } }
        pool = p
        Thread({
            while (!s.isClosed) {
                val c = try { s.accept() } catch (_: IOException) { break }
                try {
                    p.execute { handle(c) }
                } catch (_: Exception) {
                    c.close()
                }
            }
        }, "wba-api-accept").apply { isDaemon = true }.start()
        log("API escuchando en ${if (lan) "0.0.0.0" else "127.0.0.1"}:${s.localPort}")
    }

    @Synchronized
    fun stop() {
        try { server?.close() } catch (_: IOException) {}
        server = null
        pool?.shutdownNow()
        pool = null
    }

    // ---------------------------------------------------------------- HTTP

    private class Request(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)

    private fun handle(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 30_000
                val input = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()
                val req = readRequest(input) ?: return
                s.soTimeout = 0
                route(req, out)
            } catch (_: SocketException) {
                // el cliente cerró la conexión
            } catch (e: Exception) {
                log("API: ${e.message}")
            }
        }
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString(Charsets.ISO_8859_1.name())
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > 16384) throw IOException("cabecera demasiado larga")
        }
        return buf.toString(Charsets.ISO_8859_1.name())
    }

    private fun readRequest(input: InputStream): Request? {
        val start = readLine(input) ?: return null
        val parts = start.split(' ')
        if (parts.size < 2) return null
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len > MAX_BODY) throw IOException("cuerpo demasiado grande")
        val body = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = input.read(body, read, len - read)
            if (n < 0) break
            read += n
        }
        return Request(parts[0].uppercase(), parts[1].substringBefore('?'), headers, body)
    }

    private fun send(out: OutputStream, status: Int, body: String, type: String = "application/json", extra: String = "") {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 $status ${reason(status)}\r\n")
            append("Content-Type: $type; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append(extra)
            append(CORS)
            append("Connection: close\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(bytes)
        out.flush()
    }

    private fun error(out: OutputStream, status: Int, message: String, type: String = "invalid_request_error") {
        val o = JSONObject().put("error", JSONObject().put("message", message).put("type", type).put("code", status))
        send(out, status, o.toString())
    }

    private fun reason(s: Int) = when (s) {
        200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"
        404 -> "Not Found"; 405 -> "Method Not Allowed"; 429 -> "Too Many Requests"
        502 -> "Bad Gateway"; 503 -> "Service Unavailable"; else -> "Error"
    }

    private val CORS = "Access-Control-Allow-Origin: *\r\n" +
        "Access-Control-Allow-Headers: Authorization, Content-Type, x-api-key\r\n" +
        "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"

    private fun authorized(req: Request): Boolean {
        val bearer = req.headers["authorization"]?.removePrefix("Bearer ")?.removePrefix("bearer ")?.trim()
        val given = bearer ?: req.headers["x-api-key"]?.trim() ?: return false
        return constantTimeEquals(given, token)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        val x = a.toByteArray(); val y = b.toByteArray()
        var diff = x.size xor y.size
        for (i in 0 until maxOf(x.size, y.size)) diff = diff or ((x.getOrElse(i) { 0 }).toInt() xor (y.getOrElse(i) { 0 }).toInt())
        return diff == 0
    }

    private fun route(req: Request, out: OutputStream) {
        if (req.method == "OPTIONS") {
            out.write("HTTP/1.1 204 No Content\r\n${CORS}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
            return
        }
        val path = req.path.trimEnd('/').ifEmpty { "/" }
        when {
            path == "/" || path == "/health" || path == "/api/health" -> {
                if (req.method != "GET") return error(out, 405, "método no permitido")
                send(out, 200, JSONObject().put("status", "ok").put("service", "web-book-archiver-freellmapi").toString())
            }
            path == "/v1/models" || path == "/models" -> {
                if (!authorized(req)) return error(out, 401, "token no válido", "authentication_error")
                val data = JSONArray()
                router.listModels().forEach { (id, owner) ->
                    data.put(JSONObject().put("id", id).put("object", "model").put("created", 0).put("owned_by", owner))
                }
                send(out, 200, JSONObject().put("object", "list").put("data", data).toString())
            }
            path == "/v1/chat/completions" || path == "/chat/completions" -> {
                if (req.method != "POST") return error(out, 405, "usa POST")
                if (!authorized(req)) return error(out, 401, "token no válido", "authentication_error")
                val chatReq = try {
                    ChatRequest.fromJson(JSONObject(req.body.toString(Charsets.UTF_8)))
                } catch (e: Exception) {
                    return error(out, 400, "petición no válida: ${e.message}")
                }
                active.incrementAndGet()
                try {
                    if (chatReq.stream) stream(chatReq, out) else complete(chatReq, out)
                } finally {
                    active.decrementAndGet()
                }
            }
            path == "/v1/images/generations" || path == "/images/generations" -> {
                if (req.method != "POST") return error(out, 405, "usa POST")
                if (!authorized(req)) return error(out, 401, "token no válido", "authentication_error")
                val gen = images ?: return error(out, 404, "este servidor no genera imágenes")
                val body = try { JSONObject(req.body.toString(Charsets.UTF_8)) } catch (e: Exception) {
                    return error(out, 400, "petición no válida: ${e.message}")
                }
                val prompt = body.optString("prompt").ifBlank { return error(out, 400, "falta prompt") }
                var image: ByteArray? = null
                var mime: String? = null
                val img = body.optString("image")
                if (img.startsWith("data:")) {
                    mime = img.substringAfter("data:").substringBefore(";")
                    image = try { java.util.Base64.getDecoder().decode(img.substringAfter(",")) } catch (_: Exception) {
                        return error(out, 400, "imagen base64 no válida")
                    }
                } else if (img.isNotEmpty()) {
                    return error(out, 400, "image debe ir en base64 (data:image/png;base64,…)")
                }
                active.incrementAndGet()
                try {
                    val r = gen.generate(prompt, image, mime)
                    log("imagen generada con ${r.provider} (${r.bytes.size / 1024} KB)")
                    val b64 = java.util.Base64.getEncoder().encodeToString(r.bytes)
                    send(out, 200, JSONObject().put("created", System.currentTimeMillis() / 1000)
                        .put("data", JSONArray().put(JSONObject().put("b64_json", b64))).toString())
                } catch (e: Exception) {
                    error(out, 502, e.message ?: "no se pudo generar la imagen", "api_error")
                } finally {
                    active.decrementAndGet()
                }
            }
            else -> error(out, 404, "ruta desconocida: ${req.path}")
        }
    }

    private fun usageJson(r: ChatResult) = JSONObject()
        .put("prompt_tokens", r.promptTokens)
        .put("completion_tokens", r.completionTokens)
        .put("total_tokens", r.promptTokens + r.completionTokens)

    private fun complete(req: ChatRequest, out: OutputStream) {
        val r = try {
            router.chat(req, null)
        } catch (e: NoRouteException) {
            return error(out, 503, e.message ?: "sin modelos", "no_route")
        } catch (e: IllegalArgumentException) {
            return error(out, 400, e.message ?: "modelo no válido")
        } catch (e: Exception) {
            return error(out, 502, e.message ?: "error del proveedor", "upstream_error")
        }
        val o = JSONObject()
            .put("id", "chatcmpl-" + UUID.randomUUID().toString().replace("-", ""))
            .put("object", "chat.completion")
            .put("created", System.currentTimeMillis() / 1000)
            .put("model", r.model)
            .put("choices", JSONArray().put(JSONObject()
                .put("index", 0)
                .put("message", JSONObject().put("role", "assistant").put("content", r.text))
                .put("finish_reason", r.finishReason)))
            .put("usage", usageJson(r))
            .put("x_provider", r.provider)
        send(out, 200, o.toString(), extra = "X-Routed-Via: ${r.model.replace(Regex("[\\r\\n]"), "")}\r\n")
    }

    private fun stream(req: ChatRequest, out: OutputStream) {
        val id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "")
        val created = System.currentTimeMillis() / 1000
        var headerSent = false
        var clientGone = false

        fun sendHeader() {
            if (headerSent) return
            headerSent = true
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\n" +
                "Cache-Control: no-cache\r\n${CORS}Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }

        fun event(o: JSONObject) {
            sendHeader()
            out.write("data: $o\n\n".toByteArray(Charsets.UTF_8))
            out.flush()
        }

        fun chunk(model: String, delta: JSONObject, finish: String?) = JSONObject()
            .put("id", id).put("object", "chat.completion.chunk").put("created", created).put("model", model)
            .put("choices", JSONArray().put(JSONObject().put("index", 0).put("delta", delta)
                .put("finish_reason", finish ?: JSONObject.NULL)))

        val result = try {
            router.chat(req) { text ->
                if (clientGone) return@chat false
                try {
                    if (!headerSent) event(chunk(req.model, JSONObject().put("role", "assistant").put("content", ""), null))
                    event(chunk(req.model, JSONObject().put("content", text), null))
                    true
                } catch (_: IOException) {
                    clientGone = true
                    false
                }
            }
        } catch (e: Exception) {
            if (!headerSent) {
                if (e is IllegalArgumentException) return error(out, 400, e.message ?: "modelo no válido")
                val status = if (e is NoRouteException) 503 else 502
                return error(out, status, e.message ?: "error", if (e is NoRouteException) "no_route" else "upstream_error")
            }
            // Ya se había empezado a enviar: el error va dentro del stream.
            try {
                event(JSONObject().put("error", JSONObject().put("message", e.message ?: "error").put("type", "upstream_error")))
                out.write("data: [DONE]\n\n".toByteArray()); out.flush()
            } catch (_: IOException) {}
            return
        }
        if (clientGone) return
        try {
            event(chunk(result.model, JSONObject(), result.finishReason).put("usage", usageJson(result)).put("x_provider", result.provider))
            out.write("data: [DONE]\n\n".toByteArray())
            out.flush()
        } catch (_: IOException) {}
    }
}
