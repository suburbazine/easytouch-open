package dev.easytouch.rv.data

import android.content.Context
import android.util.Log
import androidx.core.util.AtomicFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException

/**
 * Atomic JSON-backed repository for Android: saved thermostats, cached last status,
 * custom zone names, fuel profiles, hysteresis/virtual configs, and app preferences.
 *
 * Uses [AtomicFile] (`fd.sync()` + `.bak` recovery) for crash-safe persistence and offloads
 * disk writes onto [Dispatchers.IO] (with debounced persistence for high-frequency `lastStatus`
 * polls) so Main and BLE Binder threads never stall on flash I/O.
 */
class ThermostatRepository(context: Context) {
    private val stateFile = File(context.filesDir, "easytouch_state.json")
    private val atomicFile = AtomicFile(stateFile)
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
        encodeDefaults = true
    }
    private val lock = Any()
    private val diskWriteLock = Any()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var statusPersistJob: Job? = null
    private var dirtyRevision: Long = 0L
    private var writtenRevision: Long = 0L

    private val initial = loadFromDisk()
    private val _thermostats = MutableStateFlow(initial.thermostats)
    val thermostats: StateFlow<List<SavedThermostat>> = _thermostats.asStateFlow()

    private val _preferences = MutableStateFlow(initial.preferences)
    val preferences: StateFlow<AppPreferences> = _preferences.asStateFlow()

    private fun loadFromDisk(): PersistedAppState {
        val raw = try {
            atomicFile.readFully()
        } catch (_: FileNotFoundException) {
            return PersistedAppState()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed reading persisted state file", t)
            return PersistedAppState()
        }
        return try {
            json.decodeFromString<PersistedAppState>(raw.decodeToString())
        } catch (t: Throwable) {
            Log.e(TAG, "Failed decoding persisted state JSON", t)
            PersistedAppState()
        }
    }

    private fun scheduleImmediatePersistLocked() {
        dirtyRevision++
        statusPersistJob?.cancel()
        statusPersistJob = null
        ioScope.launch {
            flushPendingWrites()
        }
    }

    private fun scheduleDebouncedStatusPersistLocked() {
        dirtyRevision++
        if (statusPersistJob?.isActive == true) return
        statusPersistJob = ioScope.launch {
            delay(STATUS_PERSIST_DEBOUNCE_MS)
            flushPendingWrites()
        }
    }

    /**
     * Offloads a debounced persistence of the latest in-memory state (used for frequent
     * `lastStatus` polls so BLE/MQTT/Main threads never block on disk I/O).
     */
    fun persistStatusAsync() = synchronized(lock) {
        scheduleDebouncedStatusPersistLocked()
    }

    /**
     * Synchronously flushes any dirty in-memory state to disk via [AtomicFile].
     * Always serializes under [diskWriteLock] and snapshots the latest revision under [lock]
     * so older IO jobs can never overwrite newer mutations.
     */
    fun flushPendingWrites() {
        synchronized(diskWriteLock) {
            val (targetRev, snapshot) = synchronized(lock) {
                if (dirtyRevision <= writtenRevision) return
                dirtyRevision to PersistedAppState(_thermostats.value, _preferences.value)
            }
            val ok = writeSnapshotAtomically(snapshot)
            if (ok) {
                synchronized(lock) {
                    if (targetRev > writtenRevision) writtenRevision = targetRev
                }
            }
        }
    }

    private fun writeSnapshotAtomically(state: PersistedAppState): Boolean {
        return try {
            val bytes = json.encodeToString(state).toByteArray(Charsets.UTF_8)
            val fos = atomicFile.startWrite()
            try {
                fos.write(bytes)
                atomicFile.finishWrite(fos)
                true
            } catch (t: Throwable) {
                atomicFile.failWrite(fos)
                throw t
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed persisting repository state atomically: ${t.message}", t)
            false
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
        var previousId: String? = null
        val merged = if (idx >= 0) {
            val old = current[idx]
            previousId = old.id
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

        val curActiveId = _preferences.value.activeThermostatId
        val activeIdRenamed = previousId != null && curActiveId == previousId && previousId != merged.id
        val nextPrefs = if (makeActive || curActiveId == null || activeIdRenamed) {
            _preferences.value.copy(activeThermostatId = merged.id)
        } else {
            _preferences.value
        }
        _thermostats.value = current
        _preferences.value = nextPrefs
        scheduleImmediatePersistLocked()
    }

    fun updateThermostat(id: String, transform: (SavedThermostat) -> SavedThermostat) = synchronized(lock) {
        val current = _thermostats.value.toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized
        current[idx] = transform(current[idx])
        _thermostats.value = current
        scheduleImmediatePersistLocked()
    }

    /**
     * Updates cached live telemetry (`lastStatus` / `serial` / `modelPrefix`) in memory
     * immediately and persists asynchronously with debouncing onto [Dispatchers.IO].
     */
    fun updateThermostatStatus(id: String, transform: (SavedThermostat) -> SavedThermostat) = synchronized(lock) {
        val current = _thermostats.value.toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized
        current[idx] = transform(current[idx])
        _thermostats.value = current
        scheduleDebouncedStatusPersistLocked()
    }

    fun removeThermostat(id: String) = synchronized(lock) {
        val current = _thermostats.value.filterNot { it.id == id }
        val nextPrefs = if (_preferences.value.activeThermostatId == id) {
            _preferences.value.copy(activeThermostatId = current.firstOrNull()?.id)
        } else {
            _preferences.value
        }
        _thermostats.value = current
        _preferences.value = nextPrefs
        scheduleImmediatePersistLocked()
    }

    fun updatePreferences(transform: (AppPreferences) -> AppPreferences) = synchronized(lock) {
        val next = transform(_preferences.value)
        _preferences.value = next
        scheduleImmediatePersistLocked()
    }

    companion object {
        private const val TAG = "EasyTouchRepo"
        private const val STATUS_PERSIST_DEBOUNCE_MS = 2_500L
    }
}
