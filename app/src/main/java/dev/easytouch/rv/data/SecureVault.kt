package dev.easytouch.rv.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.core.util.AtomicFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException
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
 *
 * Hardened against transient Android Keystore / Direct Boot failures:
 * - Caches decrypted payload in memory under [lock] so reads don't hammer Keystore Binder IPC.
 * - Strictly distinguishes "vault absent on disk" from "Keystore/decrypt error" — never wipes
 *   existing encrypted credentials or regenerates [KEY_ALIAS] while a vault file exists on disk.
 * - Persists durably via [AtomicFile] (`fd.sync()` + `.bak` recovery) and validates GCM IV length.
 */
class SecureVault(context: Context) {
    private val vaultFile = File(context.filesDir, "easytouch_vault.bin")
    private val vaultBackupFile = File(context.filesDir, "easytouch_vault.bin.bak")
    private val atomicFile = AtomicFile(vaultFile)
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    private var cachedPayload: VaultPayload? = null
    private var cacheLoaded: Boolean = false

    private fun hasVaultOnDiskLocked(): Boolean =
        vaultFile.exists() || vaultBackupFile.exists()

    private fun getExistingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return keyStore.getKey(KEY_ALIAS, null) as? SecretKey
    }

    private fun getOrCreateKeyForWriteLocked(): SecretKey {
        getExistingKey()?.let { return it }

        // Never regenerate KEY_ALIAS if an encrypted vault already exists on disk — a transient
        // Keystore hiccup returning null would otherwise permanently strand existing ciphertext!
        if (hasVaultOnDiskLocked()) {
            throw IllegalStateException("Keystore key '$KEY_ALIAS' unavailable while encrypted vault exists on disk")
        }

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

    /**
     * Loads and caches [VaultPayload] under [lock].
     * Returns `null` on Keystore/IO/decrypt failure (preserving the on-disk file so writes refuse
     * to overwrite existing credentials with an empty payload).
     */
    private fun readPayloadLocked(): VaultPayload? {
        if (cacheLoaded) return cachedPayload

        val raw: ByteArray = try {
            atomicFile.readFully()
        } catch (_: FileNotFoundException) {
            val empty = VaultPayload()
            cachedPayload = empty
            cacheLoaded = true
            return empty
        } catch (t: Throwable) {
            Log.e(TAG, "Failed reading vault file; preserving on-disk data", t)
            return null
        }

        if (raw.size <= IV_LENGTH) {
            Log.e(TAG, "Vault file truncated (${raw.size}B); refusing to wipe existing vault")
            return null
        }

        return try {
            val key = getExistingKey() ?: run {
                Log.e(TAG, "Keystore key '$KEY_ALIAS' unavailable during read; preserving vault on disk")
                return null
            }
            val iv = raw.copyOfRange(0, IV_LENGTH)
            val cipherText = raw.copyOfRange(IV_LENGTH, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            val plain = cipher.doFinal(cipherText).decodeToString()
            val parsed = json.decodeFromString<VaultPayload>(plain)
            cachedPayload = parsed
            cacheLoaded = true
            parsed
        } catch (t: Throwable) {
            Log.e(TAG, "Keystore/decrypt failure reading vault; preserving existing encrypted data", t)
            null
        }
    }

    private fun writePayloadLocked(payload: VaultPayload): Boolean {
        return try {
            val plain = json.encodeToString(payload).encodeToByteArray()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKeyForWriteLocked())
            val iv = cipher.iv
            if (iv == null || iv.size != IV_LENGTH) {
                Log.e(TAG, "Unexpected AES-GCM IV length: ${iv?.size} (expected $IV_LENGTH); aborting vault write")
                return false
            }
            val cipherText = cipher.doFinal(plain)
            val combined = ByteArray(iv.size + cipherText.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(cipherText, 0, combined, iv.size, cipherText.size)

            val fos = atomicFile.startWrite()
            try {
                fos.write(combined)
                atomicFile.finishWrite(fos)
                true
            } catch (t: Throwable) {
                atomicFile.failWrite(fos)
                throw t
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed writing encrypted vault: ${t.message}", t)
            false
        }
    }

    fun getBlePasscode(macOrId: String): String = synchronized(lock) {
        val key = macOrId.uppercase()
        val payload = readPayloadLocked() ?: return@synchronized ""
        payload.blePasscodes[key]
            ?: payload.cloudCredentials?.password
            ?: ""
    }

    fun setBlePasscode(macOrId: String, passcode: String) = synchronized(lock) {
        val current = readPayloadLocked() ?: run {
            Log.e(TAG, "Aborting setBlePasscode: vault unreadable (refusing to overwrite existing credentials)")
            return@synchronized
        }
        val updated = current.blePasscodes.toMutableMap()
        val key = macOrId.uppercase()
        if (passcode.isEmpty()) updated.remove(key) else updated[key] = passcode
        val next = current.copy(blePasscodes = updated)
        if (writePayloadLocked(next)) {
            cachedPayload = next
            cacheLoaded = true
        }
    }

    fun getCloudCredentials(): CloudCredentialsRecord? = synchronized(lock) {
        readPayloadLocked()?.cloudCredentials
    }

    fun setCloudCredentials(creds: CloudCredentialsRecord?) = synchronized(lock) {
        val current = readPayloadLocked() ?: run {
            Log.e(TAG, "Aborting setCloudCredentials: vault unreadable (refusing to overwrite existing credentials)")
            return@synchronized
        }
        val next = current.copy(cloudCredentials = creds)
        if (writePayloadLocked(next)) {
            cachedPayload = next
            cacheLoaded = true
        }
    }

    fun clearAll() = synchronized(lock) {
        atomicFile.delete()
        cachedPayload = VaultPayload()
        cacheLoaded = true
    }

    companion object {
        private const val TAG = "EasyTouchVault"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "easytouch_open_vault_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12
        private const val GCM_TAG_BITS = 128
    }
}
