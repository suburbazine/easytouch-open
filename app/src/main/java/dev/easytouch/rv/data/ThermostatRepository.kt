package dev.easytouch.rv.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Atomic JSON-backed repository for Android: saved thermostats, cached last status,
 * custom zone names, fuel profiles, hysteresis/virtual configs, and app preferences.
 */
class ThermostatRepository(context: Context) {
    private val stateFile = File(context.filesDir, "easytouch_state.json")
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
        encodeDefaults = true
    }
    private val lock = Any()

    private val initial = loadFromDisk()
    private val _thermostats = MutableStateFlow(initial.thermostats)
    val thermostats: StateFlow<List<SavedThermostat>> = _thermostats.asStateFlow()

    private val _preferences = MutableStateFlow(initial.preferences)
    val preferences: StateFlow<AppPreferences> = _preferences.asStateFlow()

    private fun loadFromDisk(): PersistedAppState {
        if (!stateFile.exists()) return PersistedAppState()
        return runCatching {
            json.decodeFromString<PersistedAppState>(stateFile.readText())
        }.getOrDefault(PersistedAppState())
    }

    private fun persistLocked(thermostats: List<SavedThermostat>, prefs: AppPreferences) {
        runCatching {
            val encoded = json.encodeToString(PersistedAppState(thermostats, prefs))
            val tmp = File(stateFile.parentFile, "${stateFile.name}.tmp")
            tmp.writeText(encoded)
            tmp.renameTo(stateFile)
        }
    }

    fun activeThermostat(): SavedThermostat? {
        val list = _thermostats.value
        val activeId = _preferences.value.activeThermostatId
        return list.firstOrNull { it.id == activeId } ?: list.firstOrNull()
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
        } else {
            _preferences.value
        }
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
        } else {
            _preferences.value
        }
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
