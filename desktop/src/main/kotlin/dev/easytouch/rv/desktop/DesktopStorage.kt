package dev.easytouch.rv.desktop

import dev.easytouch.rv.data.AppPreferences
import dev.easytouch.rv.data.CloudCredentialsRecord
import dev.easytouch.rv.data.PersistedAppState
import dev.easytouch.rv.data.SavedThermostat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
private data class DesktopVaultPayload(
    val blePasscodes: Map<String, String> = emptyMap(),
    val cloudCredentials: CloudCredentialsRecord? = null,
)

/**
 * Cross-platform desktop state & AES-256-GCM encrypted vault stored in ~/.easytouch-open/
 * with atomic temp-file replacement and owner-only file permissions (0600 on macOS/Linux).
 */
class DesktopStorage(
    baseDir: File = File(System.getProperty("user.home"), ".easytouch-open"),
) {
    private val stateFile = File(baseDir, "state.json")
    private val vaultFile = File(baseDir, "vault.bin")
    private val keyFile = File(baseDir, ".vault.key")

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val lock = Any()
    private val isPosixFs: Boolean = runCatching {
        FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
    }.getOrDefault(false)

    @Volatile
    var onError: ((String) -> Unit)? = null

    init {
        baseDir.mkdirs()
    }

    private val initial = loadState()
    private val _thermostats = MutableStateFlow(initial.thermostats)
    val thermostats: StateFlow<List<SavedThermostat>> = _thermostats.asStateFlow()

    private val _preferences = MutableStateFlow(initial.preferences)
    val preferences: StateFlow<AppPreferences> = _preferences.asStateFlow()

    private fun logError(message: String, t: Throwable? = null) {
        val full = if (t != null) "$message: ${t.javaClass.simpleName}: ${t.message}" else message
        System.err.println("[DesktopStorage] $full")
        onError?.invoke(full)
    }

    private fun restrictPermissions(file: File) {
        if (isPosixFs) {
            runCatching {
                val perms = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
                Files.setPosixFilePermissions(file.toPath(), perms)
            }
        } else {
            runCatching {
                file.setReadable(false, false)
                file.setReadable(true, true)
                file.setWritable(false, false)
                file.setWritable(true, true)
            }
        }
    }

    private fun atomicWriteBytes(target: File, data: ByteArray, ownerOnly: Boolean) {
        val parent = target.parentFile ?: File(".")
        parent.mkdirs()
        val tmpPath = if (ownerOnly && isPosixFs) {
            val attr = PosixFilePermissions.asFileAttribute(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
            Files.createTempFile(parent.toPath(), ".${target.name}.", ".tmp", attr)
        } else {
            Files.createTempFile(parent.toPath(), ".${target.name}.", ".tmp")
        }
        try {
            if (ownerOnly) {
                restrictPermissions(tmpPath.toFile())
            }
            Files.write(tmpPath, data)
            if (ownerOnly) {
                restrictPermissions(tmpPath.toFile())
            }
            try {
                Files.move(
                    tmpPath,
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmpPath, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: UnsupportedOperationException) {
                Files.move(tmpPath, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: IOException) {
                Files.move(tmpPath, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmpPath) }
            throw t
        }
    }

    private fun getOrCreateAesKey(): SecretKeySpec {
        if (keyFile.exists()) {
            val existing = keyFile.readBytes()
            if (existing.size == 32) {
                return SecretKeySpec(existing, "AES")
            }
            if (vaultFile.exists() && vaultFile.length() > 0L) {
                throw IllegalStateException(
                    "Refusing to overwrite invalid .vault.key (${existing.size} bytes) while vault.bin exists",
                )
            }
        } else if (vaultFile.exists() && vaultFile.length() > 0L) {
            throw IllegalStateException(
                "Refusing to generate a fresh .vault.key while vault.bin already exists",
            )
        }
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        atomicWriteBytes(keyFile, key, ownerOnly = true)
        return SecretKeySpec(key, "AES")
    }

    private fun readVault(): DesktopVaultPayload {
        if (!vaultFile.exists()) return DesktopVaultPayload()
        return runCatching {
            val raw = vaultFile.readBytes()
            if (raw.size <= 12) return DesktopVaultPayload()
            val iv = raw.copyOfRange(0, 12)
            val ct = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateAesKey(), GCMParameterSpec(128, iv))
            json.decodeFromString<DesktopVaultPayload>(cipher.doFinal(ct).decodeToString())
        }.onFailure {
            logError("Failed to read/decrypt vault.bin", it)
        }.getOrDefault(DesktopVaultPayload())
    }

    private fun writeVault(payload: DesktopVaultPayload) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateAesKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(json.encodeToString(payload).encodeToByteArray())
        val combined = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ct, 0, combined, iv.size, ct.size)
        atomicWriteBytes(vaultFile, combined, ownerOnly = true)
    }

    fun getBlePasscode(macOrId: String): String = synchronized(lock) {
        val v = readVault()
        v.blePasscodes[macOrId.uppercase()] ?: v.cloudCredentials?.password ?: ""
    }

    fun setBlePasscode(macOrId: String, passcode: String) = synchronized(lock) {
        val cur = readVault()
        val map = cur.blePasscodes.toMutableMap()
        if (passcode.isEmpty()) map.remove(macOrId.uppercase()) else map[macOrId.uppercase()] = passcode
        writeVault(cur.copy(blePasscodes = map))
    }

    fun getCloudCredentials(): CloudCredentialsRecord? = synchronized(lock) { readVault().cloudCredentials }

    fun setCloudCredentials(creds: CloudCredentialsRecord?) = synchronized(lock) {
        writeVault(readVault().copy(cloudCredentials = creds))
    }

    private fun loadState(): PersistedAppState {
        if (!stateFile.exists()) return PersistedAppState()
        return runCatching { json.decodeFromString<PersistedAppState>(stateFile.readText()) }
            .onFailure { logError("Failed to load state.json", it) }
            .getOrDefault(PersistedAppState())
    }

    private fun persistLocked(thermostats: List<SavedThermostat>, prefs: AppPreferences) {
        runCatching {
            val payload = json.encodeToString(PersistedAppState(thermostats, prefs)).encodeToByteArray()
            atomicWriteBytes(stateFile, payload, ownerOnly = false)
        }.onFailure {
            logError("Failed to persist state.json", it)
        }
    }

    fun activeThermostat(): SavedThermostat? = synchronized(lock) {
        val list = _thermostats.value
        val activeId = _preferences.value.activeThermostatId
        list.firstOrNull { it.id == activeId } ?: list.firstOrNull()
    }

    fun upsertThermostat(device: SavedThermostat, makeActive: Boolean = false) = synchronized(lock) {
        val current = _thermostats.value.toMutableList()
        val idx = current.indexOfFirst { existing ->
            existing.id == device.id ||
                (device.bleMac != null && existing.bleMac.equals(device.bleMac, ignoreCase = true)) ||
                (device.serial.isNotEmpty() && existing.serial == device.serial)
        }
        val merged = if (idx >= 0) {
            val old = current[idx]
            old.copy(
                id = device.bleMac?.uppercase() ?: old.bleMac?.uppercase() ?: device.id,
                displayName = device.displayName.ifBlank { old.displayName },
                bleMac = device.bleMac?.uppercase() ?: old.bleMac,
                bleAdvertisedName = device.bleAdvertisedName ?: old.bleAdvertisedName,
                serial = device.serial.ifBlank { old.serial },
                modelPrefix = device.modelPrefix.ifBlank { old.modelPrefix },
                controlType = device.controlType.ifBlank { old.controlType },
                cloudTopic = device.cloudTopic ?: old.cloudTopic,
                preferNoResponseWrite = device.preferNoResponseWrite || old.preferNoResponseWrite,
                customZoneNames = old.customZoneNames + device.customZoneNames,
                defaultFurnaceProfile = old.defaultFurnaceProfile,
                zoneFurnaceProfiles = old.zoneFurnaceProfiles + device.zoneFurnaceProfiles,
                zoneAutoHeatCutoff = old.zoneAutoHeatCutoff + device.zoneAutoHeatCutoff,
                zoneVirtualControl = old.zoneVirtualControl + device.zoneVirtualControl,
                cachedConfigs = old.cachedConfigs + device.cachedConfigs,
                lastStatus = device.lastStatus ?: old.lastStatus,
            ).also { current[idx] = it }
        } else {
            current.add(device)
            device
        }
        val nextPrefs = if (makeActive || _preferences.value.activeThermostatId == null) {
            _preferences.value.copy(activeThermostatId = merged.id)
        } else _preferences.value
        _thermostats.value = current
        _preferences.value = nextPrefs
        persistLocked(current, nextPrefs)
    }

    fun updateThermostat(id: String, transform: (SavedThermostat) -> SavedThermostat) = synchronized(lock) {
        val current = _thermostats.value.toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized
        current[idx] = transform(current[idx])
        _thermostats.value = current
        persistLocked(current, _preferences.value)
    }

    fun removeThermostat(id: String) = synchronized(lock) {
        val current = _thermostats.value.filterNot { it.id == id }
        val nextPrefs = if (_preferences.value.activeThermostatId == id) {
            _preferences.value.copy(activeThermostatId = current.firstOrNull()?.id)
        } else _preferences.value
        _thermostats.value = current
        _preferences.value = nextPrefs
        persistLocked(current, nextPrefs)
    }

    fun updatePreferences(transform: (AppPreferences) -> AppPreferences) = synchronized(lock) {
        val next = transform(_preferences.value)
        _preferences.value = next
        persistLocked(_thermostats.value, next)
    }
}
