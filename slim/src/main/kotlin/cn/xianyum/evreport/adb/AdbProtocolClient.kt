package cn.xianyum.evreport.adb

import android.util.Base64
import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Arrays
import javax.net.ssl.SSLException

/**
 * 车载本机 ADB 协议客户端（经典 127.0.0.1:5555 与无线调试 TLS 端口），精简移植自原版：
 * - 经典端口：RSA 公钥鉴权握手 + `shell:` 服务执行；
 * - 无线调试端口：adbd 以 `STLS` 应答开局，升级 TLS 后协议完全相同，`tcpip:5555`
 *   用来把经典端口重新拉起（重启后自动恢复 ADB）。
 *
 * 协议要点（Android system/core/adb）：
 * - 24 字节小端包头，payload 校验和为未签名字节累加，magic = ~command；
 * - AUTH 用 NONEwithRSA 对 `(15 字节 ASN.1 前缀 ‖ token)` 签名；
 * - 公钥序列化为 524 字节小端 blob 后 Base64，附加 ` bydmate@dilink\0` 作为 host id。
 */
internal class AdbProtocolClient(
    private val keyPair: KeyPair,
    private val host: String = "127.0.0.1",
    private val port: Int = 5555,
    private val certificateProvider: () -> X509Certificate = { AdbCertificate.forKeyPair(keyPair) },
) {

    @Volatile private var socket: Socket? = null
    @Volatile private var tlsSocket: Socket? = null
    @Volatile private var input: InputStream? = null
    @Volatile private var output: OutputStream? = null
    @Volatile private var localStreamId: Int = 1

    @Volatile var lastConnectFailure: AdbConnectFailure? = null
        private set

    @Synchronized
    fun connect(): Boolean {
        if (isConnectedInternal()) {
            lastConnectFailure = null
            return true
        }
        disconnectInternal()
        // 一旦 adbd 发过 AUTH，之后任何失败（拒绝密钥或 60s 弹窗超时）都表示"端口通、未被信任"。
        var classicAuthStarted = false
        // 一旦 adbd 提出 STLS，之后的 TLS 层失败表示密钥未被信任；普通传输错误仍视为端口不可达。
        var stlsStarted = false
        try {
            val s = Socket(host, port).apply {
                soTimeout = SOCKET_TIMEOUT_MS
                tcpNoDelay = true
            }
            socket = s
            input = s.getInputStream()
            output = s.getOutputStream()

            val hostBanner = "host::\u0000".toByteArray(Charsets.UTF_8)
            writePacket(A_CNXN, A_VERSION_AUTH, MAX_PAYLOAD, hostBanner)

            var first = readPacket()
            if (first.command == A_STLS) {
                // 无线调试：应答 STLS 后整个包层进入 TLS，adbd 会重发 banner。
                Log.d(TAG, "Daemon requested TLS, upgrading")
                stlsStarted = true
                first = upgradeToTls(s)
            }
            val ok = when (first.command) {
                A_CNXN -> {
                    Log.i(TAG, "Connected (no auth required)")
                    true
                }
                A_AUTH -> {
                    if (first.arg0 == AUTH_TOKEN) {
                        classicAuthStarted = true
                        authenticate(first.payload)
                    } else {
                        Log.e(TAG, "Unexpected AUTH arg0=${first.arg0}")
                        disconnectInternal()
                        false
                    }
                }
                else -> {
                    Log.e(TAG, "Unexpected handshake response cmd=0x${first.command.toString(16)}")
                    disconnectInternal()
                    false
                }
            }
            lastConnectFailure = if (ok) null else failureAfter(classicAuthStarted || stlsStarted)
            return ok
        } catch (e: SSLException) {
            return connectFailed(e, classicAuthStarted || stlsStarted)
        } catch (e: Exception) {
            return connectFailed(e, classicAuthStarted)
        }
    }

    private fun upgradeToTls(plain: Socket): Packet {
        writePacket(A_STLS, A_STLS_VERSION, 0, EMPTY)
        val tls = AdbTls.upgrade(plain, keyPair, certificateProvider())
        tlsSocket = tls
        input = tls.getInputStream()
        output = tls.getOutputStream()
        return readPacket()
    }

    private fun connectFailed(e: Exception, authRejected: Boolean): Boolean {
        Log.w(TAG, "Connect failed: ${e.message}")
        disconnectInternal()
        lastConnectFailure = failureAfter(authRejected)
        return false
    }

    @Synchronized
    fun exec(cmd: String): String? = openService("shell:$cmd")

    /**
     * 打开 ADB 服务流（`shell:…`、`tcpip:5555` 等），收集 daemon 回写到流关闭为止；传输错误返回 null。
     */
    @Synchronized
    fun openService(service: String): String? {
        // 懒重连：socket 可能在两次调用间静默断开，失败前内联重试一次。
        if (!isConnectedInternal() && !connect()) return null
        return try {
            val localId = localStreamId
            localStreamId += 1

            val payload = "$service\u0000".toByteArray(Charsets.UTF_8)
            writePacket(A_OPEN, localId, 0, payload)

            var remoteId = 0
            var gotOkay = false
            for (i in 0 until 20) {
                val pkt = readPacket()
                if (pkt.command == A_OKAY && pkt.arg1 == localId) {
                    remoteId = pkt.arg0
                    gotOkay = true
                    break
                }
                handleStalePacket(pkt)
            }
            if (!gotOkay) {
                Log.e(TAG, "$service: never got OKAY for localId=$localId")
                return null
            }

            val sb = StringBuilder()
            for (i in 0 until 500) {
                val pkt = readPacket()
                when {
                    pkt.command == A_WRTE && pkt.arg0 == remoteId && pkt.arg1 == localId -> {
                        sb.append(String(pkt.payload, Charsets.UTF_8))
                        writePacket(A_OKAY, localId, remoteId, EMPTY)
                    }
                    pkt.command == A_CLSE && pkt.arg0 == remoteId -> {
                        writePacket(A_CLSE, localId, remoteId, EMPTY)
                        break
                    }
                    else -> handleStalePacket(pkt)
                }
            }
            sb.toString().trim()
        } catch (e: Exception) {
            Log.w(TAG, "$service failed: ${e.message}")
            disconnectInternal()
            null
        }
    }

    @Synchronized
    fun isConnected(): Boolean = isConnectedInternal()

    @Synchronized
    fun disconnect() {
        disconnectInternal()
    }

    private fun failureAfter(authStarted: Boolean): AdbConnectFailure =
        if (authStarted) AdbConnectFailure.AUTH_REJECTED else AdbConnectFailure.UNREACHABLE

    private fun isConnectedInternal(): Boolean {
        val s = socket ?: return false
        return s.isConnected && !s.isClosed
    }

    private fun disconnectInternal() {
        runCatching { tlsSocket?.close() }
        runCatching { socket?.close() }
        tlsSocket = null
        socket = null
        input = null
        output = null
        localStreamId = 1
    }

    /**
     * 处理 AUTH 挑战：
     * 1. 用私钥签 `(ADB_AUTH_PADDING ‖ token)` 发 AUTH(SIG)；
     * 2. 若设备回 CNXN —— 密钥已被信任；
     * 3. 若设备再次回 AUTH(TOKEN) —— 发 524 字节公钥，DiLink 弹出「Allow ADB debugging?」，
     *    等待用户点 Allow（最长 60 秒），同意后设备回 CNXN。
     */
    private fun authenticate(token: ByteArray): Boolean {
        val sig = signAuthToken(token, keyPair)
        Log.d(TAG, "Auth step 1: sending signature (${sig.size}B)")
        writePacket(A_AUTH, AUTH_SIGNATURE, 0, sig)

        var resp = readPacket()
        if (resp.command == A_CNXN) {
            Log.i(TAG, "Connected via signature auth (key was known)")
            return true
        }
        if (resp.command == A_AUTH && resp.arg0 == AUTH_TOKEN) {
            val pub = serializePublicKey(keyPair)
            Log.d(TAG, "Sending RSA public key for device approval (${pub.size}B)")
            writePacket(A_AUTH, AUTH_RSAPUBLICKEY, 0, pub)

            val s = socket
            try {
                s?.soTimeout = USER_PROMPT_TIMEOUT_MS
                resp = readPacket()
            } finally {
                s?.soTimeout = SOCKET_TIMEOUT_MS
            }
            if (resp.command == A_CNXN) {
                Log.i(TAG, "Connected via public key auth (user accepted)")
                return true
            }
        }
        Log.e(TAG, "Auth failed. Last response: 0x${resp.command.toString(16)}")
        disconnectInternal()
        return false
    }

    /** 对过期流的 CLSE/WRTE 静默应答，保持 daemon 状态正常。 */
    private fun handleStalePacket(pkt: Packet) {
        when (pkt.command) {
            A_CLSE -> writePacket(A_CLSE, pkt.arg1, pkt.arg0, EMPTY)
            A_WRTE -> writePacket(A_OKAY, pkt.arg1, pkt.arg0, EMPTY)
            else -> Log.d(TAG, "shell: skipping stale 0x${pkt.command.toString(16)}")
        }
    }

    private fun writePacket(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        val out = output ?: throw IOException("not connected")
        val header = buildHeader(command, arg0, arg1, payload)
        out.write(header)
        if (payload.isNotEmpty()) out.write(payload)
        out.flush()
    }

    private fun readPacket(): Packet {
        val header = ByteBuffer.wrap(readBytes(24)).order(ByteOrder.LITTLE_ENDIAN)
        val command = header.int
        val arg0 = header.int
        val arg1 = header.int
        val payloadLen = header.int
        header.int  // checksum — ignored on read
        header.int  // magic — ignored on read
        val payload = if (payloadLen > 0) readBytes(payloadLen) else EMPTY
        return Packet(command, arg0, arg1, payload)
    }

    private fun readBytes(n: Int): ByteArray {
        val ins = input ?: throw IOException("not connected")
        val buf = ByteArray(n)
        var read = 0
        while (read < n) {
            val r = ins.read(buf, read, n - read)
            if (r < 0) throw IOException("EOF after $read of $n bytes")
            read += r
        }
        return buf
    }

    private data class Packet(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray,
    )

    companion object {
        // ADB 协议魔数（小端 ASCII），见 system/core/adb/transport.cpp
        const val A_CNXN: Int = 0x4E584E43
        const val A_AUTH: Int = 0x48545541
        const val A_OPEN: Int = 0x4E45504F
        const val A_OKAY: Int = 0x59414B4F
        const val A_CLSE: Int = 0x45534C43
        const val A_WRTE: Int = 0x45545257
        const val A_STLS: Int = 0x534C5453  // "STLS" — 无线调试握手升级

        const val A_STLS_VERSION: Int = 0x01000000
        const val A_VERSION_AUTH: Int = 0x01000001
        const val MAX_PAYLOAD: Int = 262144

        const val AUTH_TOKEN: Int = 1
        const val AUTH_SIGNATURE: Int = 2
        const val AUTH_RSAPUBLICKEY: Int = 3

        const val SOCKET_TIMEOUT_MS = 5_000
        const val USER_PROMPT_TIMEOUT_MS = 60_000

        private const val TAG = "AdbProtocolClient"
        private val EMPTY = ByteArray(0)

        /** ADB AUTH 使用的 15 字节 SHA-1 DigestInfo 前缀（NONEwithRSA + 该前缀）。 */
        internal val ADB_AUTH_PADDING: ByteArray = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2B, 0x0E,
            0x03, 0x02, 0x1A, 0x05, 0x00, 0x04, 0x14
        )

        // daemon 期望 base64 公钥后带 NUL 结尾的 host id
        private const val ADB_PUBKEY_USERNAME = " bydmate@dilink\u0000"

        /** 构造 24 字节小端 ADB 包头。 */
        internal fun buildHeader(command: Int, arg0: Int, arg1: Int, payload: ByteArray): ByteArray {
            val buf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(command)
            buf.putInt(arg0)
            buf.putInt(arg1)
            buf.putInt(payload.size)
            var checksum = 0
            for (b in payload) checksum += (b.toInt() and 0xFF)
            buf.putInt(checksum)
            buf.putInt(command.inv())
            return buf.array()
        }

        /** 对 `(ADB_AUTH_PADDING ‖ token)` 签名（NONEwithRSA 只做 PKCS#1 v1.5 padding）。 */
        internal fun signAuthToken(token: ByteArray, keyPair: KeyPair): ByteArray {
            val padded = Arrays.copyOf(ADB_AUTH_PADDING, ADB_AUTH_PADDING.size + token.size)
            System.arraycopy(token, 0, padded, ADB_AUTH_PADDING.size, token.size)
            val sig = Signature.getInstance("NONEwithRSA")
            sig.initSign(keyPair.private)
            sig.update(padded)
            return sig.sign()
        }

        /** 序列化 RSA 公钥为 ADB 公钥格式：524 字节小端 + Base64(NO_WRAP) + host id。 */
        internal fun serializePublicKey(keyPair: KeyPair): ByteArray {
            val pub = keyPair.public as RSAPublicKey
            var modulus = pub.modulus
            val one = BigInteger.ONE
            val r32 = one.shiftLeft(32)
            val mask32 = r32.subtract(one)
            val n0inv = modulus.and(mask32).modInverse(r32).negate().mod(r32)
            var rr = one.shiftLeft(4096).mod(modulus)

            val buf = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(64)
            buf.putInt(n0inv.toInt())
            for (i in 0 until 64) {
                buf.putInt(modulus.and(mask32).toInt())
                modulus = modulus.shiftRight(32)
            }
            for (i in 0 until 64) {
                buf.putInt(rr.and(mask32).toInt())
                rr = rr.shiftRight(32)
            }
            buf.putInt(pub.publicExponent.toInt())

            val b64 = Base64.encodeToString(buf.array(), Base64.NO_WRAP)
            return (b64 + ADB_PUBKEY_USERNAME).toByteArray(Charsets.UTF_8)
        }
    }
}
