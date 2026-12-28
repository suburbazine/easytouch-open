package dev.easytouch.rv.cloud

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class CognitoPoolConfig(
    val label: String,
    val userPoolId: String,
    val clientId: String,
    val clientSecret: String,
    val identityPoolId: String,
)

data class FederationAttempt(
    val label: String,
    val identityPoolId: String,
    val loginsPoolId: String,
)

data class CognitoTokens(
    val idToken: String,
    val accessToken: String,
    val refreshToken: String?,
    val expiresIn: Long,
)

/**
 * Pure Kotlin Amazon Cognito USER_SRP_AUTH math (RFC 5054 3072-bit group, Caldera HKDF).
 * Zero AWS SDK bloat; password never crosses the wire in plaintext.
 */
object CognitoSrpAuth {
    private const val N_HEX =
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74" +
            "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437" +
            "4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
            "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF05" +
            "98DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB" +
            "9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
            "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718" +
            "3995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33" +
            "A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7" +
            "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864" +
            "D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E2" +
            "08E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF"

    val N: BigInteger = BigInteger(N_HEX, 16)
    val G: BigInteger = BigInteger.valueOf(2)
    private val INFO = "Caldera Derived Key".toByteArray(Charsets.UTF_8)

    val K: BigInteger = BigInteger(
        1,
        sha256(hexToBytes("00${N_HEX}02")),
    )

    // Micro-Air app-level Cognito pool configurations (current + legacy generations)
    val POOL_CURRENT = CognitoPoolConfig(
        label = "current",
        userPoolId = "us-east-1_M9Hs9kugG",
        clientId = "2mfujqa7vidd2td9h08k9m061s",
        clientSecret = "bbq2v6edtn25j0pgdus7tsi4fq93rgiqfq0g0ener8m896o2euu",
        identityPoolId = "us-east-1:527ec272-ac1b-4301-8e46-464669790d6e",
    )

    val POOL_LEGACY = CognitoPoolConfig(
        label = "legacy",
        userPoolId = "us-east-1_Ah228JNHR",
        clientId = "15h5f3h4pm3nhpk69ovt3dugcq",
        clientSecret = "18vv7vtbl96rv6pkohsp3t5a6abhu584t8he2a14pa5r6gfhrmbd",
        identityPoolId = "us-east-1:a9d9f10a-b65d-488c-b5ea-3cbe2a56f9b9",
    )

    val SIGNIN_POOLS: List<CognitoPoolConfig> = listOf(POOL_CURRENT, POOL_LEGACY)

    fun poolByLabel(label: String): CognitoPoolConfig =
        SIGNIN_POOLS.firstOrNull { it.label == label } ?: POOL_CURRENT

    fun federationAttempts(pool: CognitoPoolConfig): List<FederationAttempt> = buildList {
        add(FederationAttempt(pool.label, pool.identityPoolId, pool.userPoolId))
        if (pool.label == "current") {
            // Mirrors the vendor app's IoT_Service logins-key fallback
            add(FederationAttempt("iot_service_key", POOL_CURRENT.identityPoolId, POOL_LEGACY.userPoolId))
        }
    }

    fun generateEphemeralKeyPair(random: SecureRandom = SecureRandom()): Pair<BigInteger, BigInteger> {
        while (true) {
            val bytes = ByteArray(128)
            random.nextBytes(bytes)
            val aPrivate = BigInteger(1, bytes).mod(N)
            val aPublic = G.modPow(aPrivate, N)
            if (aPublic.mod(N) != BigInteger.ZERO) {
                return aPrivate to aPublic
            }
        }
    }

    fun secretHash(username: String, clientId: String, clientSecret: String): String {
        val mac = hmacSha256(
            clientSecret.toByteArray(Charsets.UTF_8),
            (username + clientId).toByteArray(Charsets.UTF_8),
        )
        return Base64.getEncoder().encodeToString(mac)
    }

    /**
     * Cognito's required BigInteger hex padding: even length, and prefix "00" if top nibble >= 8.
     */
    fun padHex(value: BigInteger): String {
        var hex = value.toString(16).lowercase(Locale.US)
        if (hex.length % 2 != 0) {
            hex = "0$hex"
        } else if (hex[0] in "89abcdef") {
            hex = "00$hex"
        }
        return hex
    }

    /**
     * Cognito timestamp format: "Mon Jan 5 01:02:03 UTC 2026" (day MUST NOT be zero-padded).
     */
    fun formatCognitoTimestamp(epochMs: Long = System.currentTimeMillis()): String {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US)
        cal.timeInMillis = epochMs
        val weekdays = arrayOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
        val months = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        val wd = weekdays[cal.get(Calendar.DAY_OF_WEEK) - 1]
        val mo = months[cal.get(Calendar.MONTH)]
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val hh = cal.get(Calendar.HOUR_OF_DAY)
        val mm = cal.get(Calendar.MINUTE)
        val ss = cal.get(Calendar.SECOND)
        val yr = cal.get(Calendar.YEAR)
        return String.format(Locale.US, "%s %s %d %02d:%02d:%02d UTC %d", wd, mo, day, hh, mm, ss, yr)
    }

    fun computePasswordClaimSignature(
        poolId: String,
        userIdForSrp: String,
        password: String,
        saltHex: String,
        srpBHex: String,
        secretBlockBase64: String,
        aPrivate: BigInteger,
        aPublic: BigInteger,
        timestamp: String,
    ): String {
        val poolName = poolId.substringAfter("_")
        val salt = BigInteger(saltHex, 16)
        val bPublic = BigInteger(srpBHex, 16)

        val u = BigInteger(1, sha256(hexToBytes(padHex(aPublic) + padHex(bPublic))))
        require(u != BigInteger.ZERO) { "SRP u value is zero" }

        val innerHex = sha256("$poolName$userIdForSrp:$password".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val x = BigInteger(1, sha256(hexToBytes(padHex(salt) + innerHex)))

        val gx = G.modPow(x, N)
        val base = bPublic.subtract(K.multiply(gx)).mod(N)
        val exp = aPrivate.add(u.multiply(x))
        val s = base.modPow(exp, N)

        val prk = hmacSha256(hexToBytes(padHex(u)), hexToBytes(padHex(s)))
        val derivedKey = hmacSha256(prk, INFO + byteArrayOf(0x01)).copyOfRange(0, 16)

        val secretBlockBytes = Base64.getDecoder().decode(secretBlockBase64)
        val claimPayload = poolName.toByteArray(Charsets.UTF_8) +
            userIdForSrp.toByteArray(Charsets.UTF_8) +
            secretBlockBytes +
            timestamp.toByteArray(Charsets.UTF_8)

        val sig = hmacSha256(derivedKey, claimPayload)
        return Base64.getEncoder().encodeToString(sig)
    }

    fun extractJwtEmail(idToken: String, fallback: String): String = runCatching {
        val parts = idToken.split(".")
        if (parts.size < 2) return fallback
        val decoded = Base64.getUrlDecoder().decode(parts[1]).decodeToString()
        val match = Regex(""""email"\s*:\s*"([^"]+)"""").find(decoded)
        match?.groupValues?.getOrNull(1) ?: fallback
    }.getOrDefault(fallback)

    internal fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    internal fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    internal fun hexToBytes(hex: String): ByteArray {
        val clean = if (hex.length % 2 == 0) hex else "0$hex"
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
