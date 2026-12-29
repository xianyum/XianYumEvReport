package cn.xianyum.evreport.config

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 轻量单会话 HTTP 服务：车机屏幕显示二维码（http://局域网IP:端口/token），手机扫码打开表单页
 * 提交 Webhook URL 与请求头。只有一个守护线程（accept + 同步处理请求，无连接池），
 * 会话保存 / 取消 / 超时（5 分钟）后立即关闭 socket，不常驻、不轮询。
 */
class PhoneConfigServer(
    private val initialConfig: String,
    private val onSubmit: (JSONObject) -> String?,
    private val onEnded: (EndReason) -> Unit,
) {

    enum class EndReason { SAVED, TIMEOUT, CLOSED, ERROR }

    val token: String = generateToken()

    private val running = AtomicBoolean(false)
    private val ended = AtomicBoolean(false)
    private val wrongTokens = AtomicInteger(0)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port: Int = 0

    /** 绑定 0.0.0.0 的随机端口并开始监听；失败返回 false。 */
    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return false
        return try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName(BIND_HOST), 0), BACKLOG)
            ss.soTimeout = ACCEPT_TIMEOUT_MS
            serverSocket = ss
            port = ss.localPort
            Thread({ acceptLoop(ss) }, "PhoneConfigServer").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "session start port=$port")
            true
        } catch (e: Exception) {
            Log.w(TAG, "start failed: ${e.message}")
            runCatching { serverSocket?.close() }
            serverSocket = null
            running.set(false)
            false
        }
    }

    fun url(host: String): String = "http://$host:$port/$token"

    fun stop() = end(EndReason.CLOSED)

    private fun end(reason: EndReason) {
        if (!ended.compareAndSet(false, true)) return
        running.set(false)
        runCatching { serverSocket?.close() }
        Log.i(TAG, "session end reason=$reason")
        onEnded(reason)
    }

    private fun acceptLoop(ss: ServerSocket) {
        val deadline = System.currentTimeMillis() + SESSION_TIMEOUT_MS
        try {
            while (running.get()) {
                if (System.currentTimeMillis() >= deadline) {
                    end(EndReason.TIMEOUT)
                    break
                }
                val client = try {
                    ss.accept()
                } catch (e: SocketTimeoutException) {
                    continue
                }
                if (!running.get()) {
                    runCatching { client.close() }
                    break
                }
                try {
                    handle(client)
                } catch (e: Exception) {
                    Log.w(TAG, "handle failed: ${e.message}")
                } finally {
                    runCatching { client.close() }
                }
                if (ended.get()) break
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.w(TAG, "accept failed: ${e.message}")
                end(EndReason.ERROR)
            }
        } finally {
            runCatching { ss.close() }
        }
    }

    private fun handle(client: Socket) {
        client.soTimeout = READ_TIMEOUT_MS
        val input = BufferedInputStream(client.getInputStream())
        val output = client.getOutputStream()
        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 3) {
            respond(output, 400, "text/plain; charset=utf-8", "Bad Request")
            return
        }
        val method = parts[0].uppercase(Locale.US)
        val path = parts[1]

        var contentLength = 0
        var bodyTooLarge = false
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            if (line.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)) {
                val len = line.substring(colon + 1).trim().toIntOrNull()
                if (len == null || len < 0 || len > MAX_BODY_BYTES) {
                    bodyTooLarge = true
                } else {
                    contentLength = len
                }
            }
        }

        // 手机浏览器自动请求的图标，直接忽略且不计入错误 token 次数
        if (path.substringBefore('?') == "/favicon.ico") {
            respond(output, 204, "text/plain; charset=utf-8", "")
            return
        }
        if (!isValidTokenPath(path)) {
            respondJson(output, 404, errorJson("链接已失效，请在车机上刷新二维码"))
            if (wrongTokens.incrementAndGet() >= MAX_WRONG_TOKENS) end(EndReason.CLOSED)
            return
        }
        when (method) {
            "GET" -> respond(output, 200, "text/html; charset=utf-8", PhoneConfigPage.html(initialConfig))
            "POST" -> {
                if (bodyTooLarge) {
                    respondJson(output, 413, errorJson("提交内容过大"))
                    return
                }
                val body = readBody(input, contentLength)
                if (body == null) {
                    respondJson(output, 400, errorJson("请求读取失败"))
                    return
                }
                handleSubmit(body, output)
            }
            else -> respondJson(output, 405, errorJson("不支持的请求"))
        }
    }

    private fun handleSubmit(body: String, output: OutputStream) {
        val json = runCatching { JSONObject(body) }.getOrNull()
        if (json == null) {
            respondJson(output, 400, errorJson("请求格式错误"))
            return
        }
        val url = json.optString("url", "").trim()
        val headers = JSONArray()
        val raw = json.optJSONArray("headers")
        if (raw != null) {
            for (i in 0 until raw.length()) {
                val o = raw.optJSONObject(i) ?: continue
                val key = o.optString("key", "").trim()
                val value = o.optString("value", "").trim()
                if (key.isNotEmpty() || value.isNotEmpty()) {
                    headers.put(JSONObject().put("key", key).put("value", value))
                }
            }
        }
        val config = JSONObject().put("url", url).put("headers", headers)
        val error = try {
            onSubmit(config)
        } catch (e: Exception) {
            Log.w(TAG, "submit failed: ${e.message}")
            "保存失败：" + (e.message ?: "未知错误")
        }
        if (error == null) {
            respondJson(output, 200, "{\"ok\":true}")
            end(EndReason.SAVED)
        } else {
            respondJson(output, 200, JSONObject().put("ok", false).put("error", error).toString())
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.length == 0) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length >= MAX_LINE_BYTES) return null
            sb.append(b.toChar())
        }
    }

    private fun readBody(input: InputStream, length: Int): String? {
        if (length <= 0) return ""
        val buf = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(buf, off, length - off)
            if (n < 0) return null
            off += n
        }
        return String(buf, Charsets.UTF_8)
    }

    private fun respond(output: OutputStream, code: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code ${reasonPhrase(code)}\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        if (bytes.isNotEmpty()) output.write(bytes)
        output.flush()
    }

    private fun respondJson(output: OutputStream, code: Int, body: String) =
        respond(output, code, "application/json; charset=utf-8", body)

    private fun reasonPhrase(code: Int): String = when (code) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        413 -> "Payload Too Large"
        else -> "OK"
    }

    private fun isValidTokenPath(path: String): Boolean {
        val candidate = path.substringBefore('?').trimEnd('/').removePrefix("/")
        if (candidate.isEmpty()) return false
        return MessageDigest.isEqual(candidate.toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8))
    }

    private fun errorJson(message: String): String =
        JSONObject().put("ok", false).put("error", message).toString()

    companion object {
        private const val TAG = "PhoneConfigServer"
        private const val BIND_HOST = "0.0.0.0"
        private const val BACKLOG = 4
        private const val ACCEPT_TIMEOUT_MS = 1_000
        private const val READ_TIMEOUT_MS = 5_000
        private const val SESSION_TIMEOUT_MS = 5 * 60 * 1000L
        private const val MAX_BODY_BYTES = 32 * 1024
        private const val MAX_LINE_BYTES = 4 * 1024
        private const val MAX_WRONG_TOKENS = 5

        private fun generateToken(): String {
            // 8 字节随机数 → 约 11 个字符，5 分钟一次性会话足够，二维码也更短
            val bytes = ByteArray(8)
            SecureRandom().nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}
