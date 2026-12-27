package cn.xianyum.evreport.adb

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date

/**
 * 为无线调试 TLS（STLS）握手生成包裹 ADB 密钥对的自签名 X.509 证书。
 *
 * adbd 不校验证书链，只比较证书公钥是否在其 adb_keys 中，因此证书只是经典通道
 * 同一把 RSA 密钥的载体，经典通道授权过的密钥这里无需配对码。
 *
 * BouncyCastle 通过显式实例传入 builder，不注册全局 provider：Android 自带精简版
 * `com.android.org.bouncycastle`，全局注册会遮蔽系统实现。
 */
internal object AdbCertificate {

    private const val SUBJECT = "CN=evreport"
    private const val SIGNATURE_ALGORITHM = "SHA256withRSA"
    private const val VALIDITY_MS = 20L * 365 * 24 * 60 * 60 * 1000  // 20 years

    /** 为 [keyPair] 生成新的自签名证书。 */
    fun forKeyPair(keyPair: KeyPair): X509Certificate {
        val provider = BouncyCastleProvider()
        val notBefore = Date(0)
        val notAfter = Date(System.currentTimeMillis() + VALIDITY_MS)
        val name = X500Name(SUBJECT)
        val holder = JcaX509v3CertificateBuilder(
            name,
            BigInteger.ONE,
            notBefore,
            notAfter,
            name,
            SubjectPublicKeyInfo.getInstance(keyPair.public.encoded),
        ).build(
            JcaContentSignerBuilder(SIGNATURE_ALGORITHM).setProvider(provider).build(keyPair.private)
        )
        return JcaX509CertificateConverter().setProvider(provider).getCertificate(holder)
    }

    /** 解析 DER 编码证书（磁盘缓存格式）。 */
    fun fromDer(der: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509")
            .generateCertificate(der.inputStream()) as X509Certificate
}
