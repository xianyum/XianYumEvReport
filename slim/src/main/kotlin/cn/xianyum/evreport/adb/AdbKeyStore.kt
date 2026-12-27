package cn.xianyum.evreport.adb

import android.content.Context
import android.util.Log
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * 持久化应用侧 ADB RSA 密钥对到 `filesDir/adb_keys/`。
 * 格式：私钥 PKCS#8、公钥 X.509（SubjectPublicKeyInfo）原始字节。
 * 不使用 Android Keystore：标准 ADB 公钥认证需要暴露原始 modulus/exponent（见 AdbProtocolClient）。
 */
class AdbKeyStore(context: Context) {

    private val keyDir: File = File(context.filesDir, "adb_keys")
    private val privFile: File = File(keyDir, "adb_key.priv")
    private val pubFile: File = File(keyDir, "adb_key.pub")
    private val certFile: File = File(keyDir, "adb_key.crt")

    @Volatile private var cached: KeyPair? = null
    @Volatile private var cachedCert: X509Certificate? = null

    /** 读取已保存密钥；不存在或损坏时生成新的 2048 位 RSA 密钥对并写盘。 */
    @Synchronized
    fun loadOrGenerate(): KeyPair {
        cached?.let { return it }

        if (privFile.exists() && pubFile.exists()) {
            try {
                val factory = KeyFactory.getInstance("RSA")
                val priv = factory.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
                val pub = factory.generatePublic(X509EncodedKeySpec(pubFile.readBytes()))
                val pair = KeyPair(pub, priv)
                cached = pair
                return pair
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load saved keypair, regenerating: $e")
            }
        }

        val gen = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val pair = gen.generateKeyPair()
        keyDir.mkdirs()
        privFile.writeBytes(pair.private.encoded)
        pubFile.writeBytes(pair.public.encoded)
        cached = pair
        return pair
    }

    /**
     * 携带同一公钥的自签名证书，用于经典端口消失后无线调试的 TLS（STLS）握手。
     * 以 DER 缓存在密钥旁，每次恢复尝试复用同一张证书；损坏或与密钥不匹配则重新生成。
     */
    @Synchronized
    fun loadOrGenerateCertificate(): X509Certificate {
        cachedCert?.let { return it }
        val pair = loadOrGenerate()

        if (certFile.exists()) {
            try {
                val cert = AdbCertificate.fromDer(certFile.readBytes())
                if (cert.publicKey.encoded.contentEquals(pair.public.encoded)) {
                    cachedCert = cert
                    return cert
                }
                Log.w(TAG, "Cached certificate does not match the keypair, regenerating")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load saved certificate, regenerating: $e")
            }
        }

        val cert = AdbCertificate.forKeyPair(pair)
        keyDir.mkdirs()
        certFile.writeBytes(cert.encoded)
        cachedCert = cert
        return cert
    }

    private companion object {
        const val TAG = "AdbKeyStore"
    }
}
