package dev.easytouch.rv.cloud

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.TreeMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory

data class AwsTempCredentials(
    val accessKeyId: String,
    val secretAccessKey: String,
    val sessionToken: String,
)

/**
 * Pure Kotlin AWS Signature Version 4 (AWS4-HMAC-SHA256) request signer
 * for DynamoDB GetItem and AWS IoT Control Plane certificate provisioning.
 */
object AwsSigV4 {
    fun signHeaders(
        method: String,
        host: String,
        canonicalUri: String,
        canonicalQueryString: String = "",
        service: String,
        region: String,
        credentials: AwsTempCredentials,
        payload: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
        epochMs: Long = System.currentTimeMillis(),
    ): Map<String, String> {
        val amzDate = formatAmzDate(epochMs)
        val dateStamp = amzDate.substring(0, 8)
        val payloadHash = sha256Hex(payload)

        val canonicalHeadersMap = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
        canonicalHeadersMap["host"] = host
        canonicalHeadersMap["x-amz-date"] = amzDate
        canonicalHeadersMap["x-amz-security-token"] = credentials.sessionToken
        for ((k, v) in extraHeaders) {
            canonicalHeadersMap[k.lowercase(Locale.US)] = v.trim()
        }

        val canonicalHeaders = buildString {
            for ((k, v) in canonicalHeadersMap) {
                append(k.lowercase(Locale.US)).append(':').append(v).append('\n')
            }
        }
        val signedHeaders = canonicalHeadersMap.keys.joinToString(";") { it.lowercase(Locale.US) }

        val canonicalRequest = listOf(
            method.uppercase(Locale.US),
            canonicalUri,
            canonicalQueryString,
            canonicalHeaders,
            signedHeaders,
            payloadHash,
        ).joinToString("\n")

        val credentialScope = "$dateStamp/$region/$service/aws4_request"
        val stringToSign = listOf(
            "AWS4-HMAC-SHA256",
            amzDate,
            credentialScope,
            sha256Hex(canonicalRequest.toByteArray(Charsets.UTF_8)),
        ).joinToString("\n")

        val kDate = hmac("AWS4${credentials.secretAccessKey}".toByteArray(Charsets.UTF_8), dateStamp)
        val kRegion = hmac(kDate, region)
        val kService = hmac(kRegion, service)
        val kSigning = hmac(kService, "aws4_request")
        val signature = hmac(kSigning, stringToSign).toHex()

        val authHeader =
            "AWS4-HMAC-SHA256 Credential=${credentials.accessKeyId}/$credentialScope, " +
                "SignedHeaders=$signedHeaders, Signature=$signature"

        return buildMap {
            putAll(extraHeaders)
            put("Host", host)
            put("X-Amz-Date", amzDate)
            put("X-Amz-Security-Token", credentials.sessionToken)
            put("Authorization", authHeader)
        }
    }

    private fun formatAmzDate(epochMs: Long): String {
        val sdf = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(epochMs))
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    private fun hmac(key: ByteArray, msg: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(msg.toByteArray(Charsets.UTF_8))
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}

/**
 * Pure JVM PEM certificate & RSA private-key parser (supports both PKCS#1 from AWS IoT
 * `CreateKeysAndCertificate` and PKCS#8) with zero BouncyCastle dependency.
 */
object PemKeyParser {
    // ASN.1 DER prefix for PKCS#8 RSA PrivateKeyInfo: version=0 + AlgorithmIdentifier(rsaEncryption, NULL)
    private val PKCS8_RSA_HEADER = byteArrayOf(
        0x02, 0x01, 0x00, // INTEGER 0
        0x30, 0x0D, // SEQUENCE (13 bytes)
        0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01, // OID 1.2.840.113549.1.1.1
        0x05, 0x00, // NULL
    )

    fun parseCertificate(certPem: String): X509Certificate {
        val factory = CertificateFactory.getInstance("X.509")
        return factory.generateCertificate(
            ByteArrayInputStream(certPem.trim().toByteArray(Charsets.UTF_8)),
        ) as X509Certificate
    }

    fun parsePrivateKey(keyPem: String): PrivateKey {
        val trimmed = keyPem.trim()
        val isPkcs1 = trimmed.contains("BEGIN RSA PRIVATE KEY")
        val base64Body = trimmed
            .lineSequence()
            .filterNot { it.startsWith("-----") }
            .joinToString("")
            .replace("\\s".toRegex(), "")
        val der = Base64.getDecoder().decode(base64Body)
        val pkcs8Bytes = if (isPkcs1) wrapPkcs1InPkcs8(der) else der
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8Bytes))
    }

    /**
     * Wraps a PKCS#1 RSAPrivateKey DER blob in a RFC 5208 PKCS#8 PrivateKeyInfo SEQUENCE.
     */
    fun wrapPkcs1InPkcs8(pkcs1Der: ByteArray): ByteArray {
        val octetString = ByteArrayOutputStream().apply {
            write(0x04) // OCTET STRING tag
            write(encodeDerLength(pkcs1Der.size))
            write(pkcs1Der)
        }.toByteArray()

        val bodyLen = PKCS8_RSA_HEADER.size + octetString.size
        return ByteArrayOutputStream().apply {
            write(0x30) // SEQUENCE tag
            write(encodeDerLength(bodyLen))
            write(PKCS8_RSA_HEADER)
            write(octetString)
        }.toByteArray()
    }

    private fun encodeDerLength(length: Int): ByteArray = when {
        length < 0x80 -> byteArrayOf(length.toByte())
        length <= 0xFF -> byteArrayOf(0x81.toByte(), length.toByte())
        length <= 0xFFFF -> byteArrayOf(
            0x82.toByte(),
            ((length shr 8) and 0xFF).toByte(),
            (length and 0xFF).toByte(),
        )
        else -> byteArrayOf(
            0x83.toByte(),
            ((length shr 16) and 0xFF).toByte(),
            ((length shr 8) and 0xFF).toByte(),
            (length and 0xFF).toByte(),
        )
    }

    fun buildMutualTlsSocketFactory(certPem: String, keyPem: String): SSLSocketFactory {
        val cert = parseCertificate(certPem)
        val privateKey = parsePrivateKey(keyPem)
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("easytouch-iot", privateKey, CharArray(0), arrayOf(cert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, CharArray(0))
        }
        val sslContext = SSLContext.getInstance("TLSv1.2").apply {
            // Default system TrustManager already includes Amazon Root CA 1
            init(kmf.keyManagers, null, null)
        }
        return sslContext.socketFactory
    }
}
