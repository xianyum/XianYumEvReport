package cn.xianyum.evreport.adb

import android.annotation.SuppressLint
import java.net.Socket
import java.security.KeyPair
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * ADB 无线调试 STLS 握手的 TLS 层。
 *
 * 双方都是自签名证书且都不校验链：adbd 通过比较证书公钥与 `/data/misc/adb/adb_keys`
 * 来信任客户端（即同一把已在经典 5555 通道授权过的 RSA 密钥），因此这里的信任管理器
 * 接受 adbd 出示的任意证书。
 */
internal object AdbTls {

    private const val ALIAS = "evreport"

    /** 把已连接的 [plain] socket 包装成 TLS 并完成握手；返回的 socket 拥有 [plain]。 */
    fun upgrade(plain: Socket, keyPair: KeyPair, certificate: X509Certificate): Socket {
        val context = SSLContext.getInstance("TLSv1.3")
        context.init(
            arrayOf(keyManager(keyPair.private, certificate)),
            arrayOf(trustManager()),
            SecureRandom(),
        )
        val tls = context.socketFactory.createSocket(
            plain, plain.inetAddress.hostAddress, plain.port, true
        ) as SSLSocket
        tls.startHandshake()
        return tls
    }

    private fun keyManager(privateKey: PrivateKey, certificate: X509Certificate) =
        object : X509ExtendedKeyManager() {
            override fun chooseClientAlias(
                keyTypes: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?
            ): String? = if (keyTypes?.any { it == "RSA" } == true) ALIAS else null

            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                if (alias == ALIAS) arrayOf(certificate) else null

            override fun getPrivateKey(alias: String?): PrivateKey? =
                if (alias == ALIAS) privateKey else null

            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseServerAlias(
                keyType: String?, issuers: Array<out Principal>?, socket: Socket?
            ): String? = null
        }

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private fun trustManager() = object : X509ExtendedTrustManager() {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
