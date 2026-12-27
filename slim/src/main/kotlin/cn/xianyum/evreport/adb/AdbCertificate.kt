package cn.xianyum.evreport.adb

import java.io.ByteArrayOutputStream
import java.security.KeyPair
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 为无线调试 TLS（STLS）握手生成包裹 ADB 密钥对的自签名 X.509 证书。
 *
 * adbd 不校验证书链，只比较证书公钥是否在其 adb_keys 中，因此证书只是经典通道
 * 同一把 RSA 密钥的载体，经典通道授权过的密钥这里无需配对码。
 *
 * 证书用平台 `SHA256withRSA` 签名并手工拼 DER（v3、无扩展、CN=evreport），不引入
 * BouncyCastle：它只为这一次性签名服务，却会在 APK 里带入整套 provider 类。
 */
internal object AdbCertificate {

    private const val SUBJECT_COMMON_NAME = "evreport"
    private const val SIGNATURE_ALGORITHM = "SHA256withRSA"
    private const val VALIDITY_MS = 20L * 365 * 24 * 60 * 60 * 1000  // 20 years

    private const val TAG_INTEGER = 0x02
    private const val TAG_BIT_STRING = 0x03
    private const val TAG_UTF8_STRING = 0x0c
    private const val TAG_UTC_TIME = 0x17
    private const val TAG_GENERALIZED_TIME = 0x18
    private const val TAG_SEQUENCE = 0x30
    private const val TAG_SET = 0x31
    private const val TAG_CONTEXT_VERSION = 0xa0

    private val UTC: TimeZone = TimeZone.getTimeZone("UTC")

    /** AlgorithmIdentifier: sha256WithRSAEncryption (1.2.840.113549.1.1.11) + NULL 参数。 */
    private val SHA256_WITH_RSA_ALG_ID = byteArrayOf(
        0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86.toByte(), 0x48,
        0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x0b, 0x05, 0x00,
    )

    /** OID 2.5.4.3 (commonName)。 */
    private val OID_COMMON_NAME = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)

    /** 为 [keyPair] 生成新的自签名证书。 */
    fun forKeyPair(keyPair: KeyPair): X509Certificate {
        val name = derSequence(derSet(derSequence(OID_COMMON_NAME, der(TAG_UTF8_STRING, SUBJECT_COMMON_NAME.toByteArray(Charsets.UTF_8)))))
        val tbs = derSequence(
            der(TAG_CONTEXT_VERSION, der(TAG_INTEGER, byteArrayOf(2))),  // v3
            der(TAG_INTEGER, byteArrayOf(1)),                            // serialNumber = 1
            SHA256_WITH_RSA_ALG_ID,
            name,
            derSequence(derTime(0L), derTime(System.currentTimeMillis() + VALIDITY_MS)),
            name,
            keyPair.public.encoded,
        )
        val signature = Signature.getInstance(SIGNATURE_ALGORITHM).run {
            initSign(keyPair.private)
            update(tbs)
            sign()
        }
        val certDer = derSequence(
            tbs,
            SHA256_WITH_RSA_ALG_ID,
            der(TAG_BIT_STRING, byteArrayOf(0) + signature),
        )
        return fromDer(certDer)
    }

    /** 解析 DER 编码证书（磁盘缓存格式）。 */
    fun fromDer(der: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509")
            .generateCertificate(der.inputStream()) as X509Certificate

    private fun derSequence(vararg parts: ByteArray): ByteArray = der(TAG_SEQUENCE, concat(parts))

    private fun derSet(vararg parts: ByteArray): ByteArray = der(TAG_SET, concat(parts))

    private fun concat(parts: Array<out ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for (part in parts) out.write(part)
        return out.toByteArray()
    }

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        writeLength(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun writeLength(out: ByteArrayOutputStream, length: Int) {
        when {
            length < 0x80 -> out.write(length)
            length < 0x100 -> {
                out.write(0x81)
                out.write(length)
            }
            length < 0x10000 -> {
                out.write(0x82)
                out.write(length ushr 8)
                out.write(length and 0xff)
            }
            else -> error("DER content too long: $length")
        }
    }

    /** RFC 5280：1950–2049 用 UTCTime，其余年份用 GeneralizedTime，均为 UTC。 */
    private fun derTime(epochMs: Long): ByteArray {
        val utc = Calendar.getInstance(UTC).apply { timeInMillis = epochMs }.get(Calendar.YEAR) in 1950..2049
        val pattern = if (utc) "yyMMddHHmmss'Z'" else "yyyyMMddHHmmss'Z'"
        val text = SimpleDateFormat(pattern, Locale.US).apply { timeZone = UTC }.format(Date(epochMs))
        return der(if (utc) TAG_UTC_TIME else TAG_GENERALIZED_TIME, text.toByteArray(Charsets.US_ASCII))
    }
}
