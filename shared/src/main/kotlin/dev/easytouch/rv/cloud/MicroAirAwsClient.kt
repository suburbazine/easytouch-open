package dev.easytouch.rv.cloud

import dev.easytouch.rv.data.CloudCredentialsRecord
import dev.easytouch.rv.data.LogCategory
import dev.easytouch.rv.data.ProtocolLogger
import dev.easytouch.rv.protocol.EasyTouchConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class CloudThermostatInfo(
    val controlType: String,
    val serial: String,
    val name: String,
    val fwRev: String,
) {
    val topic: String get() = "$controlType $serial"
    val modelPrefix: String get() = EasyTouchConstants.modelPrefixFromSerial(serial)
}

data class CloudProvisionResult(
    val credentialsRecord: CloudCredentialsRecord,
    val devices: List<CloudThermostatInfo>,
)

open class CloudAuthException(message: String) : Exception(message)

/**
 * Pure Kotlin HTTPS client for the Micro-Air EasyTouch RV AWS setup chain:
 *   1. Cognito USER_SRP_AUTH (tries current pool; falls back to legacy pool only on UserNotFoundException)
 *   2. Cognito Identity Federation (with IoT_Service logins-key fallback)
 *   3. DynamoDB User_Accounts GetItem -> Thing_list
 *   4. AWS IoT CreateKeysAndCertificate + AttachPolicy("MyAndroidPolicy") ONCE
 *
 * Unlike the official app, the minted mTLS certificate is persisted in Android Keystore / Desktop Vault
 * and reused indefinitely for MQTT/TLS — no re-minting or Cognito round-trips per launch.
 */
class MicroAirAwsClient(private val logger: ProtocolLogger) {
    private class AwsHttpException(
        val statusCode: Int,
        val awsErrorType: String?,
        message: String,
    ) : CloudAuthException(message)

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val provisionMutex = Mutex()

    private fun JsonElement?.asStrOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull
    private fun JsonElement?.asLongOrNull(): Long? = (this as? JsonPrimitive)?.longOrNull

    suspend fun signInAndProvision(
        email: String,
        password: String,
        existingCertPem: String = "",
        existingKeyPem: String = "",
        existingCertId: String = "",
    ): CloudProvisionResult = provisionMutex.withLock {
        withContext(Dispatchers.IO) {
            val trimmedEmail = email.trim()
            logger.i(LogCategory.CLOUD, "Starting Cognito SRP sign-in for ${maskEmail(trimmedEmail)}")

            val (tokens, pool) = signInAcrossPools(trimmedEmail, password)
            val canonicalEmail = CognitoSrpAuth.extractJwtEmail(tokens.idToken, trimmedEmail)
            logger.i(LogCategory.CLOUD, "Cognito sign-in succeeded via '${pool.label}' pool")

            val (awsCreds, fed) = federate(tokens.idToken, pool)
            logger.i(LogCategory.CLOUD, "Cognito federation succeeded via '${fed.label}'")

            val devices = listDevices(awsCreds, canonicalEmail)
            logger.i(LogCategory.CLOUD, "DynamoDB returned ${devices.size} thermostat(s)")

            val (certPem, keyPem, certId) = if (existingCertPem.isNotBlank() && existingKeyPem.isNotBlank()) {
                logger.i(LogCategory.CLOUD, "Reusing persisted AWS IoT client certificate")
                Triple(existingCertPem, existingKeyPem, existingCertId)
            } else {
                provisionCertificate(awsCreds)
            }

            val record = CloudCredentialsRecord(
                email = trimmedEmail,
                canonicalEmail = canonicalEmail,
                password = password,
                poolLabel = pool.label,
                federationLabel = fed.label,
                certPem = certPem,
                keyPem = keyPem,
                certId = certId,
                refreshToken = tokens.refreshToken.orEmpty(),
            )
            CloudProvisionResult(credentialsRecord = record, devices = devices)
        }
    }

    private fun signInAcrossPools(email: String, password: String): Pair<CognitoTokens, CognitoPoolConfig> {
        var lastErr: Throwable? = null
        for ((index, pool) in CognitoSrpAuth.SIGNIN_POOLS.withIndex()) {
            try {
                val tokens = srpSignIn(pool, email, password)
                return tokens to pool
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.w(LogCategory.CLOUD, "Pool '${pool.label}' sign-in rejected: ${t.message}")
                lastErr = t
                val isUserNotFound = (t as? AwsHttpException)?.awsErrorType?.contains("UserNotFoundException", ignoreCase = true) == true ||
                    t.message?.contains("User does not exist", ignoreCase = true) == true
                val hasNextPool = index < CognitoSrpAuth.SIGNIN_POOLS.lastIndex
                // Only fall back to legacy pool when user truly does not exist in current pool;
                // never mask NotAuthorizedException / network errors with legacy pool errors!
                if (!isUserNotFound || !hasNextPool) {
                    break
                }
            }
        }
        if (lastErr is CloudAuthException) throw lastErr
        throw CloudAuthException(lastErr?.message ?: "Cognito sign-in failed")
    }

    private fun srpSignIn(pool: CognitoPoolConfig, email: String, password: String): CognitoTokens {
        val (aPrivate, aPublic) = CognitoSrpAuth.generateEphemeralKeyPair()
        val initBody = buildJsonObject {
            put("ClientId", pool.clientId)
            put("AuthFlow", "USER_SRP_AUTH")
            put("AuthParameters", buildJsonObject {
                put("USERNAME", email)
                put("SRP_A", aPublic.toString(16))
                if (pool.clientSecret.isNotEmpty()) {
                    put("SECRET_HASH", CognitoSrpAuth.secretHash(email, pool.clientId, pool.clientSecret))
                }
            })
        }.toString()

        val initResp = postAmzJson(
            url = "https://cognito-idp.${EasyTouchConstants.AWS_REGION}.amazonaws.com/",
            target = "AWSCognitoIdentityProviderService.InitiateAuth",
            body = initBody,
        )

        val challenge = initResp["ChallengeName"].asStrOrNull()
        if (challenge != "PASSWORD_VERIFIER") {
            throw CloudAuthException("Unexpected Cognito challenge: $challenge")
        }
        val params = initResp["ChallengeParameters"] as? JsonObject
            ?: throw CloudAuthException("Missing Cognito ChallengeParameters")

        val userIdForSrp = params["USER_ID_FOR_SRP"].asStrOrNull().orEmpty()
        val salt = params["SALT"].asStrOrNull().orEmpty()
        val srpB = params["SRP_B"].asStrOrNull().orEmpty()
        val secretBlock = params["SECRET_BLOCK"].asStrOrNull().orEmpty()
        val internalUsername = params["USERNAME"].asStrOrNull() ?: email
        val session = initResp["Session"].asStrOrNull()

        val timestamp = CognitoSrpAuth.formatCognitoTimestamp()
        val signature = CognitoSrpAuth.computePasswordClaimSignature(
            poolId = pool.userPoolId,
            userIdForSrp = userIdForSrp,
            password = password,
            saltHex = salt,
            srpBHex = srpB,
            secretBlockBase64 = secretBlock,
            aPrivate = aPrivate,
            aPublic = aPublic,
            timestamp = timestamp,
        )

        val challengeBody = buildJsonObject {
            put("ClientId", pool.clientId)
            put("ChallengeName", "PASSWORD_VERIFIER")
            if (!session.isNullOrBlank()) put("Session", session)
            put("ChallengeResponses", buildJsonObject {
                put("USERNAME", internalUsername)
                put("PASSWORD_CLAIM_SECRET_BLOCK", secretBlock)
                put("TIMESTAMP", timestamp)
                put("PASSWORD_CLAIM_SIGNATURE", signature)
                if (pool.clientSecret.isNotEmpty()) {
                    put("SECRET_HASH", CognitoSrpAuth.secretHash(internalUsername, pool.clientId, pool.clientSecret))
                }
            })
        }.toString()

        val authResp = postAmzJson(
            url = "https://cognito-idp.${EasyTouchConstants.AWS_REGION}.amazonaws.com/",
            target = "AWSCognitoIdentityProviderService.RespondToAuthChallenge",
            body = challengeBody,
        )

        val result = authResp["AuthenticationResult"] as? JsonObject
            ?: throw CloudAuthException("Cognito rejected credentials")

        return CognitoTokens(
            idToken = result["IdToken"].asStrOrNull()
                ?: throw CloudAuthException("Missing IdToken"),
            accessToken = result["AccessToken"].asStrOrNull().orEmpty(),
            refreshToken = result["RefreshToken"].asStrOrNull(),
            expiresIn = result["ExpiresIn"].asLongOrNull() ?: 3600L,
        )
    }

    private fun federate(idToken: String, pool: CognitoPoolConfig): Pair<AwsTempCredentials, FederationAttempt> {
        val endpoint = "https://cognito-identity.${EasyTouchConstants.AWS_REGION}.amazonaws.com/"
        var lastErr: Throwable? = null

        for (attempt in CognitoSrpAuth.federationAttempts(pool)) {
            try {
                val loginsKey = "cognito-idp.${EasyTouchConstants.AWS_REGION}.amazonaws.com/${attempt.loginsPoolId}"
                val idResp = postAmzJson(
                    url = endpoint,
                    target = "AWSCognitoIdentityService.GetId",
                    body = buildJsonObject {
                        put("IdentityPoolId", attempt.identityPoolId)
                        put("Logins", buildJsonObject { put(loginsKey, idToken) })
                    }.toString(),
                )
                val identityId = idResp["IdentityId"].asStrOrNull()
                    ?: throw CloudAuthException("Missing IdentityId")

                val credsResp = postAmzJson(
                    url = endpoint,
                    target = "AWSCognitoIdentityService.GetCredentialsForIdentity",
                    body = buildJsonObject {
                        put("IdentityId", identityId)
                        put("Logins", buildJsonObject { put(loginsKey, idToken) })
                    }.toString(),
                )
                val c = credsResp["Credentials"] as? JsonObject
                    ?: throw CloudAuthException("Missing federated Credentials")

                val creds = AwsTempCredentials(
                    accessKeyId = c["AccessKeyId"].asStrOrNull()
                        ?: throw CloudAuthException("Missing AccessKeyId"),
                    secretAccessKey = c["SecretKey"].asStrOrNull()
                        ?: throw CloudAuthException("Missing SecretKey"),
                    sessionToken = c["SessionToken"].asStrOrNull()
                        ?: throw CloudAuthException("Missing SessionToken"),
                )
                return creds to attempt
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.d(LogCategory.CLOUD, "Federation '${attempt.label}' failed: ${t.message}")
                lastErr = t
            }
        }
        throw CloudAuthException(lastErr?.message ?: "Cognito Identity federation failed")
    }

    private fun listDevices(creds: AwsTempCredentials, canonicalEmail: String): List<CloudThermostatInfo> {
        val host = "dynamodb.${EasyTouchConstants.AWS_REGION}.amazonaws.com"
        val body = buildJsonObject {
            put("TableName", EasyTouchConstants.DYNAMODB_TABLE)
            put("ConsistentRead", true)
            put("Key", buildJsonObject {
                put(EasyTouchConstants.DYNAMODB_KEY, buildJsonObject {
                    put("S", canonicalEmail)
                })
            })
        }.toString()
        val payload = body.toByteArray(Charsets.UTF_8)
        val headers = AwsSigV4.signHeaders(
            method = "POST",
            host = host,
            canonicalUri = "/",
            service = "dynamodb",
            region = EasyTouchConstants.AWS_REGION,
            credentials = creds,
            payload = payload,
            extraHeaders = mapOf(
                "Content-Type" to "application/x-amz-json-1.0",
                "X-Amz-Target" to "DynamoDB_20120810.GetItem",
            ),
        )
        val resp = httpRequest("POST", "https://$host/", headers, payload)
        val item = resp["Item"] as? JsonObject
            ?: throw CloudAuthException("No Micro-Air User_Accounts record found for ${maskEmail(canonicalEmail)}")
        val rawThings = (item[EasyTouchConstants.DYNAMODB_THINGS_ATTR] as? JsonObject)
            ?.get("S")
            .asStrOrNull()
            ?: return emptyList()

        val thingsObj = runCatching { json.parseToJsonElement(rawThings).jsonObject }
            .getOrElse { err ->
                throw CloudAuthException("Malformed Micro-Air Thing_list payload: ${err.message}")
            }
        val thingsArr = thingsObj["Things"] as? JsonArray ?: return emptyList()
        return thingsArr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val serial = obj["Serial_number"].asStrOrNull()?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val controlType = obj["Control_Type"].asStrOrNull().orEmpty()
            val name = obj["Name"].asStrOrNull()?.takeIf { it.isNotBlank() }
                ?: "EasyTouch $serial"
            val fwRev = obj["FW_Rev"].asStrOrNull().orEmpty()
            CloudThermostatInfo(controlType, serial, name, fwRev)
        }
    }

    private suspend fun provisionCertificate(creds: AwsTempCredentials): Triple<String, String, String> {
        val host = "iot.${EasyTouchConstants.AWS_REGION}.amazonaws.com"
        val emptyPayload = ByteArray(0)
        val createHeaders = AwsSigV4.signHeaders(
            method = "POST",
            host = host,
            canonicalUri = "/keys-and-certificate",
            canonicalQueryString = "setAsActive=true",
            service = "iot",
            region = EasyTouchConstants.AWS_REGION,
            credentials = creds,
            payload = emptyPayload,
        )

        val created = httpRequest(
            method = "POST",
            url = "https://$host/keys-and-certificate?setAsActive=true",
            headers = createHeaders,
            payload = emptyPayload,
        )
        val certArn = created["certificateArn"].asStrOrNull()
            ?: throw CloudAuthException("AWS IoT did not return certificateArn")
        val certPem = created["certificatePem"].asStrOrNull()
            ?: throw CloudAuthException("AWS IoT did not return certificatePem")
        val certId = created["certificateId"].asStrOrNull().orEmpty()
        val keyPem = (created["keyPair"] as? JsonObject)?.get("PrivateKey").asStrOrNull()
            ?: throw CloudAuthException("AWS IoT did not return PrivateKey")

        // Attach MyAndroidPolicy to the new client certificate (retry once on transient failure;
        // deactivate & delete the minted cert on persistent failure so no orphaned active cert leaks!)
        val attachBody = buildJsonObject { put("target", certArn) }.toString().toByteArray(Charsets.UTF_8)
        val attachUri = "/target-policies/${EasyTouchConstants.IOT_POLICY_NAME}"
        var attachErr: Throwable? = null
        for (attempt in 1..2) {
            try {
                val attachHeaders = AwsSigV4.signHeaders(
                    method = "PUT",
                    host = host,
                    canonicalUri = attachUri,
                    service = "iot",
                    region = EasyTouchConstants.AWS_REGION,
                    credentials = creds,
                    payload = attachBody,
                    extraHeaders = mapOf("Content-Type" to "application/json"),
                )
                httpRequest("PUT", "https://$host$attachUri", attachHeaders, attachBody)
                attachErr = null
                break
            } catch (ce: CancellationException) {
                withContext(NonCancellable) {
                    cleanupOrphanedCertificate(host, creds, certId)
                }
                throw ce
            } catch (t: Throwable) {
                attachErr = t
                if (attempt == 1) {
                    logger.w(LogCategory.CLOUD, "AWS IoT AttachPolicy attempt 1 failed (${t.message}); retrying")
                    delay(500L)
                }
            }
        }
        if (attachErr != null) {
            logger.e(LogCategory.CLOUD, "AWS IoT AttachPolicy failed after retry; cleaning up certificate $certId")
            withContext(NonCancellable) {
                cleanupOrphanedCertificate(host, creds, certId)
            }
            if (attachErr is CloudAuthException) throw attachErr
            throw CloudAuthException(attachErr.message ?: "Failed to attach AWS IoT policy")
        }

        logger.i(LogCategory.CLOUD, "Provisioned and attached AWS IoT client certificate ($certId)")
        return Triple(certPem, keyPem, certId)
    }

    private fun cleanupOrphanedCertificate(host: String, creds: AwsTempCredentials, certId: String) {
        if (certId.isBlank()) return
        val empty = ByteArray(0)
        val certUri = "/certificates/$certId"
        runCatching {
            val deactivateHeaders = AwsSigV4.signHeaders(
                method = "PUT",
                host = host,
                canonicalUri = certUri,
                canonicalQueryString = "newStatus=INACTIVE",
                service = "iot",
                region = EasyTouchConstants.AWS_REGION,
                credentials = creds,
                payload = empty,
            )
            httpRequest("PUT", "https://$host$certUri?newStatus=INACTIVE", deactivateHeaders, empty)
        }.onFailure { err ->
            logger.w(LogCategory.CLOUD, "Best-effort cert deactivate failed ($certId): ${err.message}")
        }
        runCatching {
            val deleteHeaders = AwsSigV4.signHeaders(
                method = "DELETE",
                host = host,
                canonicalUri = certUri,
                service = "iot",
                region = EasyTouchConstants.AWS_REGION,
                credentials = creds,
                payload = empty,
            )
            httpRequest("DELETE", "https://$host$certUri", deleteHeaders, empty)
        }.onFailure { err ->
            logger.w(LogCategory.CLOUD, "Best-effort cert delete failed ($certId): ${err.message}")
        }
    }

    private fun postAmzJson(url: String, target: String, body: String): JsonObject {
        val payload = body.toByteArray(Charsets.UTF_8)
        val headers = mapOf(
            "Content-Type" to "application/x-amz-json-1.1",
            "X-Amz-Target" to target,
        )
        return httpRequest("POST", url, headers, payload)
    }

    private fun httpRequest(
        method: String,
        url: String,
        headers: Map<String, String>,
        payload: ByteArray,
    ): JsonObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.apply {
                requestMethod = method
                connectTimeout = 12_000
                readTimeout = 15_000
                doInput = true
                for ((k, v) in headers) setRequestProperty(k, v)
                if (method == "POST" || method == "PUT") {
                    doOutput = true
                    if (payload.isNotEmpty()) {
                        outputStream.use { it.write(payload) }
                    } else {
                        outputStream.close()
                    }
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

            if (code !in 200..299) {
                val parsed = runCatching {
                    val obj = json.parseToJsonElement(text).jsonObject
                    val errType = obj["__type"].asStrOrNull()
                    val errMsg = obj["message"].asStrOrNull()
                        ?: obj["Message"].asStrOrNull()
                        ?: errType
                    errType to errMsg
                }.getOrNull()
                throw AwsHttpException(
                    statusCode = code,
                    awsErrorType = parsed?.first,
                    message = parsed?.second ?: "HTTP $code",
                )
            }
            if (text.isBlank()) return JsonObject(emptyMap())
            try {
                json.parseToJsonElement(text).jsonObject
            } catch (t: Throwable) {
                throw IOException("Invalid JSON response from AWS: ${t.message}", t)
            }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun maskEmail(email: String): String {
        val trimmed = email.trim()
        val atIdx = trimmed.indexOf('@')
        if (atIdx <= 0) return "***"
        return "${trimmed.first()}***${trimmed.substring(atIdx)}"
    }
}
