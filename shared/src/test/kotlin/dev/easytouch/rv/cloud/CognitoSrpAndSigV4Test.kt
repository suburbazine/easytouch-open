package dev.easytouch.rv.cloud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateCrtKey
import java.util.Base64

class CognitoSrpAndSigV4Test {

    @Test
    fun `Cognito padHex follows Java BigInteger sign padding convention`() {
        assertEquals("0080", CognitoSrpAuth.padHex(BigInteger("80", 16)))
        assertEquals("00ff", CognitoSrpAuth.padHex(BigInteger("ff", 16)))
        assertEquals("7f", CognitoSrpAuth.padHex(BigInteger("7f", 16)))
        assertEquals("0a", CognitoSrpAuth.padHex(BigInteger("a", 16)))
    }

    @Test
    fun `Cognito timestamp does not zero pad single digit day`() {
        // 2026-01-05T03:04:05Z -> Mon Jan 5 03:04:05 UTC 2026
        val epochMs = 1767582245_000L
        assertEquals("Mon Jan 5 03:04:05 UTC 2026", CognitoSrpAuth.formatCognitoTimestamp(epochMs))
    }

    @Test
    fun `Cognito SRP prime and secret hash are well formed`() {
        assertTrue(CognitoSrpAuth.N.bitLength() >= 3072)
        val hash = CognitoSrpAuth.secretHash("user@example.com", "client123", "secret456")
        assertEquals(44, hash.length) // Base64 of 32-byte HMAC-SHA256
    }

    @Test
    fun `AWS SigV4 produces properly structured Authorization header`() {
        val creds = AwsTempCredentials("AKIAEXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", "session-tok")
        val headers = AwsSigV4.signHeaders(
            method = "POST",
            host = "dynamodb.us-east-1.amazonaws.com",
            canonicalUri = "/",
            service = "dynamodb",
            region = "us-east-1",
            credentials = creds,
            payload = """{"TableName":"User_Accounts"}""".toByteArray(),
            extraHeaders = mapOf("X-Amz-Target" to "DynamoDB_20120810.GetItem"),
            epochMs = 1767582245_000L,
        )
        val auth = headers["Authorization"]!!
        assertTrue(auth.startsWith("AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/20260105/us-east-1/dynamodb/aws4_request"))
        assertTrue(auth.contains("SignedHeaders=host;x-amz-date;x-amz-security-token;x-amz-target"))
        assertEquals("20260105T030405Z", headers["X-Amz-Date"])
    }

    @Test
    fun `PemKeyParser parses both PKCS8 and PKCS1 RSA private keys cleanly`() {
        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val kp = kpg.generateKeyPair()
        val pkcs8Encoded = kp.private.encoded
        val pkcs8Pem = "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pkcs8Encoded) +
            "\n-----END PRIVATE KEY-----"

        val parsedPkcs8 = PemKeyParser.parsePrivateKey(pkcs8Pem) as RSAPrivateCrtKey
        assertArrayEquals(pkcs8Encoded, parsedPkcs8.encoded)

        // Extract inner PKCS#1 OCTET STRING from the PKCS#8 PrivateKeyInfo and verify wrapPkcs1InPkcs8 round-trip!
        // PKCS#8 structure: 30 <len> 02 01 00 30 0D 06 09 ... 05 00 04 <len> <pkcs1>
        val oidMarker = byteArrayOf(0x05, 0x00, 0x04)
        var offset = -1
        for (i in 0..(pkcs8Encoded.size - oidMarker.size)) {
            if (pkcs8Encoded[i] == oidMarker[0] && pkcs8Encoded[i + 1] == oidMarker[1] && pkcs8Encoded[i + 2] == oidMarker[2]) {
                offset = i + 3
                break
            }
        }
        assertTrue("Expected OCTET STRING marker in PKCS#8 key", offset > 0)
        // Skip DER length bytes of OCTET STRING
        val lenByte = pkcs8Encoded[offset].toInt() and 0xFF
        val pkcs1Start = if (lenByte < 0x80) offset + 1 else offset + 1 + (lenByte and 0x7F)
        val pkcs1Der = pkcs8Encoded.copyOfRange(pkcs1Start, pkcs8Encoded.size)
        val pkcs1Pem = "-----BEGIN RSA PRIVATE KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pkcs1Der) +
            "\n-----END RSA PRIVATE KEY-----"

        val parsedPkcs1 = PemKeyParser.parsePrivateKey(pkcs1Pem) as RSAPrivateCrtKey
        assertNotNull(parsedPkcs1)
        assertEquals((kp.private as RSAPrivateCrtKey).modulus, parsedPkcs1.modulus)
        assertEquals((kp.private as RSAPrivateCrtKey).privateExponent, parsedPkcs1.privateExponent)
    }
}
