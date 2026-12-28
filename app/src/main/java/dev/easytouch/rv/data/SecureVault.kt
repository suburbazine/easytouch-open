package dev.easytouch.rv.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@Serializable
private data class VaultPayload(
    val blePasscodes: Map<String, String> = emptyMap(),
    val cloudCredentials: CloudCredentialsRecord? = null,
)

/**
 * Hardware-backed Android Keystore (AES-256-GCM) vault for BLE passcodes,
 * Micro-Air account credentials, and the persisted AWS IoT mTLS client certificate.
 */
class SecureVault(context: Context) {
    private val vaultFile = File(context.filesDir, "easytouch_vault.bin")
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE,
        )
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun readPayload(): VaultPayload {
        if (!vaultFile.exists()) return VaultPayload()
        return runCatching {
            val raw = vaultFile.readBytes()
            if (raw.size <= IV_LENGTH) return VaultPayload()
            val iv = raw.copyOfRange(0, IV_LENGTH)
            val cipherText = raw.copyOfRange(IV_LENGTH, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            val plain = cipher.doFinal(cipherText).decodeToString()
            json.decodeFromString<VaultPayload>(plain)
        }.getOrDefault(VaultPayload())
    }

    private fun writePayload(payload: VaultPayload) {
        val plain = json.encodeToString(payload).encodeToByteArray()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val cipherText = cipher.doFinal(plain)
        val combined = ByteArray(iv.size + cipherText.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(cipherText, 0, combined, iv.size, cipherText.size)
        val tmp = File(vaultFile.parentFile, "${vaultFile.name}.tmp")
        tmp.writeBytes(combined)
        tmp.renameTo(vaultFile)
    }

    fun getBlePasscode(macOrId: String): String = synchronized(lock) {
        val key = macOrId.uppercase()
        val payload = readPayload()
        payload.blePasscodes[key]
            ?: payload.cloudCredentials?.password
            ?: ""
    }

    fun setBlePasscode(macOrId: String, passcode: String) = synchronized(lock) {
        val current = readPayload()
        val updated = current.blePasscodes.toMutableMap()
        val key = macOrId.uppercase()
        if (passcode.isEmpty()) updated.remove(key) else updated[key] = passcode
        writePayload(current.copy(blePasscodes = updated))
    }

    fun getCloudCredentials(): CloudCredentialsRecord? = synchronized(lock) {
        readPayload().cloudCredentials
    }

    fun setCloudCredentials(creds: CloudCredentialsRecord?) = synchronized(lock) {
        val current = readPayload()
        writePayload(current.copy(cloudCredentials = creds))
    }

    fun clearAll() = synchronized(lock) {
        if (vaultFile.exists()) vaultFile.delete()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "easytouch_open_vault_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12
        private const val GCM_TAG_BITS = 128
    }
}
