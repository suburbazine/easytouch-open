package dev.easytouch.rv.cloud

import dev.easytouch.rv.data.CloudCredentialsRecord
import dev.easytouch.rv.data.LogCategory
import dev.easytouch.rv.data.ProtocolLogger
import dev.easytouch.rv.protocol.EasyTouchConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

class CloudAuthException(message: String) : Exception(message)

/**
 * Pure Kotlin HTTPS client for the Micro-Air EasyTouch RV AWS setup chain:
 *   1. Cognito USER_SRP_AUTH (tries current + legacy pools)
 *   2. Cognito Identity Federation (with IoT_Service logins-key fallback)
 *   3. DynamoDB User_Accounts GetItem -> Thing_list
 *   4. AWS IoT CreateKeysAndCertificate + AttachPolicy("MyAndroidPolicy") ONCE
 *
 * Unlike the official app, the minted mTLS certificate is persisted in Android Keystore
 * and reused indefinitely for MQTT/TLS — no re-minting or Cognito round-trips per launch.
 */
class MicroAirAwsClient(private val logger: ProtocolLogger) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun signInAndProvision(
        email: String,
        password: String,
        existingCertPem: String = "",
        existingKeyPem: String = "",
        existingCertId: String = "",
    ): CloudProvisionResult = withContext(Dispatchers.IO) {
        val trimmedEmail = email.trim()
        logger.i(LogCategory.CLOUD, "Starting Cognito SRP sign-in for $trimmedEmail")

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

    private fun signInAcrossPools(email: String, password: String): Pair<CognitoTokens, CognitoPoolConfig> {
        var lastErr: Throwable? = null
        for (pool in CognitoSrpAuth.SIGNIN_POOLS) {
            try {
                val tokens = srpSignIn(pool, email, password)
                return tokens to pool
            } catch (t: Throwable) {
                logger.w(LogCategory.CLOUD, "Pool '${pool.label}' sign-in rejected: ${t.message}")
                lastErr = t
            }
        }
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

        val challenge = initResp["ChallengeName"]?.jsonPrimitive?.contentOrNull
        if (challenge != "PASSWORD_VERIFIER") {
            throw CloudAuthException("Unexpected Cognito challenge: $challenge")
        }
        val params = initResp["ChallengeParameters"]?.jsonObject
            ?: throw CloudAuthException("Missing Cognito ChallengeParameters")

        val userIdForSrp = params["USER_ID_FOR_SRP"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val salt = params["SALT"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val srpB = params["SRP_B"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val secretBlock = params["SECRET_BLOCK"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val internalUsername = params["USERNAME"]?.jsonPrimitive?.contentOrNull ?: email
        val session = initResp["Session"]?.jsonPrimitive?.contentOrNull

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

        val result = authResp["AuthenticationResult"]?.jsonObject
            ?: throw CloudAuthException("Cognito rejected credentials")

        return CognitoTokens(
            idToken = result["IdToken"]?.jsonPrimitive?.contentOrNull
                ?: throw CloudAuthException("Missing IdToken"),
            accessToken = result["AccessToken"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            refreshToken = result["RefreshToken"]?.jsonPrimitive?.contentOrNull,
            expiresIn = result["ExpiresIn"]?.jsonPrimitive?.longOrNull ?: 3600L,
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
                val identityId = idResp["IdentityId"]?.jsonPrimitive?.contentOrNull
                    ?: throw CloudAuthException("Missing IdentityId")

                val credsResp = postAmzJson(
                    url = endpoint,
                    target = "AWSCognitoIdentityService.GetCredentialsForIdentity",
                    body = buildJsonObject {
                        put("IdentityId", identityId)
                        put("Logins", buildJsonObject { put(loginsKey, idToken) })
                    }.toString(),
                )
                val c = credsResp["Credentials"]?.jsonObject
                    ?: throw CloudAuthException("Missing federated Credentials")

                val creds = AwsTempCredentials(
                    accessKeyId = c["AccessKeyId"]?.jsonPrimitive?.contentOrNull
                        ?: throw CloudAuthException("Missing AccessKeyId"),
                    secretAccessKey = c["SecretKey"]?.jsonPrimitive?.contentOrNull
                        ?: throw CloudAuthException("Missing SecretKey"),
                    sessionToken = c["SessionToken"]?.jsonPrimitive?.contentOrNull
                        ?: throw CloudAuthException("Missing SessionToken"),
                )
                return creds to attempt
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
        val item = resp["Item"]?.jsonObject
            ?: throw CloudAuthException("No Micro-Air User_Accounts record found for $canonicalEmail")
        val rawThings = item[EasyTouchConstants.DYNAMODB_THINGS_ATTR]?.jsonObject?.get("S")
            ?.jsonPrimitive?.contentOrNull
            ?: return emptyList()

        val thingsObj = json.parseToJsonElement(rawThings).jsonObject
        val thingsArr = thingsObj["Things"] as? JsonArray ?: return emptyList()
        return thingsArr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val serial = obj["Serial_number"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val controlType = obj["Control_Type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val name = obj["Name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: "EasyTouch $serial"
            val fwRev = obj["FW_Rev"]?.jsonPrimitive?.contentOrNull.orEmpty()
            CloudThermostatInfo(controlType, serial, name, fwRev)
        }
    }

    private fun provisionCertificate(creds: AwsTempCredentials): Triple<String, String, String> {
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
        val certArn = created["certificateArn"]?.jsonPrimitive?.contentOrNull
            ?: throw CloudAuthException("AWS IoT did not return certificateArn")
        val certPem = created["certificatePem"]?.jsonPrimitive?.contentOrNull
            ?: throw CloudAuthException("AWS IoT did not return certificatePem")
        val certId = created["certificateId"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val keyPem = created["keyPair"]?.jsonObject?.get("PrivateKey")?.jsonPrimitive?.contentOrNull
            ?: throw CloudAuthException("AWS IoT did not return PrivateKey")

        // Attach MyAndroidPolicy to the new client certificate
        val attachBody = buildJsonObject { put("target", certArn) }.toString().toByteArray(Charsets.UTF_8)
        val attachUri = "/target-policies/${EasyTouchConstants.IOT_POLICY_NAME}"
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
        logger.i(LogCategory.CLOUD, "Provisioned and attached AWS IoT client certificate ($certId)")
        return Triple(certPem, keyPem, certId)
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
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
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
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        conn.disconnect()

        if (code !in 200..299) {
            val errMsg = runCatching {
                val obj = json.parseToJsonElement(text).jsonObject
                obj["message"]?.jsonPrimitive?.contentOrNull
                    ?: obj["Message"]?.jsonPrimitive?.contentOrNull
                    ?: obj["__type"]?.jsonPrimitive?.contentOrNull
            }.getOrNull() ?: "HTTP $code"
            throw CloudAuthException(errMsg)
        }
        if (text.isBlank()) return JsonObject(emptyMap())
        return try {
            json.parseToJsonElement(text).jsonObject
        } catch (t: Throwable) {
            throw IOException("Invalid JSON response from AWS: ${t.message}")
        }
    }
}
