package dev.easytouch.rv.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.easytouch.rv.EasyTouchApp
import dev.easytouch.rv.ble.DiscoveredEasyTouch
import dev.easytouch.rv.data.AppPreferences
import dev.easytouch.rv.data.LogCategory
import dev.easytouch.rv.data.ProtocolLogEntry
import dev.easytouch.rv.data.SavedThermostat
import dev.easytouch.rv.data.TransportPreference
import dev.easytouch.rv.mob.MobConfig
import dev.easytouch.rv.mob.MobSnapshot
import dev.easytouch.rv.protocol.AutoHeatCutoffConfig
import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.EasyTouchMode
import dev.easytouch.rv.protocol.ExtraData
import dev.easytouch.rv.protocol.FanEncoding
import dev.easytouch.rv.protocol.FurnaceFuelType
import dev.easytouch.rv.protocol.FurnaceProfile
import dev.easytouch.rv.protocol.FurnaceSystemStyle
import dev.easytouch.rv.protocol.ModeCategory
import dev.easytouch.rv.protocol.ScheduleDay
import dev.easytouch.rv.protocol.ScheduleEvent
import dev.easytouch.rv.protocol.ThermostatStatus
import dev.easytouch.rv.protocol.ZoneConfig
import dev.easytouch.rv.sensors.AssignedBtSensor
import dev.easytouch.rv.sensors.BtSensorReading
import dev.easytouch.rv.sensors.ClimateAlert
import dev.easytouch.rv.sensors.DriftAlertConfig
import dev.easytouch.rv.sensors.OatAirflowConfig
import dev.easytouch.rv.sensors.ResolvedOutdoorTemp
import dev.easytouch.rv.sensors.SensorRole
import dev.easytouch.rv.sensors.VirtualZoneSnapshot
import dev.easytouch.rv.sensors.ZoneOatSnapshot
import dev.easytouch.rv.sensors.ZoneVirtualControlConfig
import dev.easytouch.rv.transport.AutoHeatDecision
import dev.easytouch.rv.transport.TransportSnapshot
import dev.easytouch.rv.transport.ZoneCycleTelemetry
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ThermostatUiState(
    val savedThermostats: List<SavedThermostat> = emptyList(),
    val activeThermostat: SavedThermostat? = null,
    val preferences: AppPreferences = AppPreferences(),
    val status: ThermostatStatus? = null,
    val selectedZoneId: Int = 0,
    val zoneConfigs: Map<Int, ZoneConfig> = emptyMap(),
    val transport: TransportSnapshot = TransportSnapshot(),
    val isSyncingCommand: Boolean = false,
    val extraData: ExtraData? = null,
    val extraDataByZone: Map<Int, ExtraData> = emptyMap(),
    val cycleTelemetry: Map<Int, ZoneCycleTelemetry> = emptyMap(),
    val autoHeatDecisions: Map<Int, AutoHeatDecision> = emptyMap(),
    val btSensorReadings: Map<String, BtSensorReading> = emptyMap(),
    val isSensorScannerActive: Boolean = false,
    val virtualZoneSnapshots: Map<Int, VirtualZoneSnapshot> = emptyMap(),
    val activeAlerts: List<ClimateAlert> = emptyList(),
    val zoneOatSnapshots: Map<Int, ZoneOatSnapshot> = emptyMap(),
    val resolvedOutdoorByZone: Map<Int, ResolvedOutdoorTemp> = emptyMap(),
    val mobSnapshot: MobSnapshot = MobSnapshot(),
    val hasBleAdvertisePermission: Boolean = true,
    val mobAdvertiserSupported: Boolean = true,
    val hasNotificationPermission: Boolean = true,
    val isScanningBle: Boolean = false,
    val discoveredBleDevices: List<DiscoveredEasyTouch> = emptyList(),
    val cloudSignInBusy: Boolean = false,
    val cloudSignInMessage: String? = null,
    val cloudSignedInEmail: String? = null,
    val logs: List<ProtocolLogEntry> = emptyList(),
    val loadedSchedule: ScheduleDay? = null,
    val scheduleBusy: Boolean = false,
    val scannedWifiSsids: List<String> = emptyList(),
    val wifiScanBusy: Boolean = false,
    val snackbarMessage: String? = null,
    val hasBlePermissions: Boolean = false,
    val isBluetoothEnabled: Boolean = false,
) {
    val activeZoneStatus get() = status?.zones?.get(selectedZoneId)
        ?: status?.zones?.values?.firstOrNull()

    val effectiveZoneConfig: ZoneConfig
        get() {
            val zId = activeZoneStatus?.zoneId ?: selectedZoneId
            val prefix = status?.modelPrefix?.ifBlank { activeThermostat?.modelPrefix.orEmpty() }.orEmpty()
            return zoneConfigs[zId]?.takeIf { it.isValid }
                ?: ZoneConfig.fallbackFor(zId, prefix)
        }

    val activeFurnaceProfile: FurnaceProfile
        get() {
            val zId = activeZoneStatus?.zoneId ?: selectedZoneId
            return activeThermostat?.furnaceProfileFor(zId) ?: FurnaceProfile()
        }
}

class ThermostatViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as EasyTouchApp
    private val repo = app.repository
    private val vault = app.vault
    private val arbiter = app.arbiter
    private val scanner = app.bleScanner
    private val envScanner = app.envSensorScanner
    private val alertNotifier = app.alertNotifier
    private val logger = app.logger

    private val _selectedZoneId = MutableStateFlow(repo.preferences.value.activeZoneId)
    private val _isScanningBle = MutableStateFlow(false)
    private val _discoveredBle = MutableStateFlow<List<DiscoveredEasyTouch>>(emptyList())
    private val _cloudBusy = MutableStateFlow(false)
    private val _cloudMessage = MutableStateFlow<String?>(null)
    private val _cloudEmail = MutableStateFlow(vault.getCloudCredentials()?.canonicalEmail)
    private val _scheduleDay = MutableStateFlow<ScheduleDay?>(null)
    private val _scheduleBusy = MutableStateFlow(false)
    private val _wifiSsids = MutableStateFlow<List<String>>(emptyList())
    private val _wifiBusy = MutableStateFlow(false)
    private val _snackbar = MutableStateFlow<String?>(null)
    private val _permRefreshTick = MutableStateFlow(0)

    private var scanJob: Job? = null
    private var diagnosticsPollJob: Job? = null
    private val preferredHeatModeByZone = mutableMapOf<Int, Int>()

    private data class CoreBundle(
        val saved: List<SavedThermostat>,
        val prefs: AppPreferences,
        val status: ThermostatStatus?,
        val configs: Map<Int, ZoneConfig>,
        val transport: TransportSnapshot,
    )

    private data class AuxBundle(
        val selectedZone: Int,
        val syncing: Boolean,
        val extra: ExtraData?,
        val scanning: Boolean,
        val discovered: List<DiscoveredEasyTouch>,
    )

    private data class ToolsBundle(
        val cloudBusy: Boolean,
        val cloudMsg: String?,
        val cloudEmail: String?,
        val logs: List<ProtocolLogEntry>,
        val schedule: ScheduleDay?,
        val scheduleBusy: Boolean,
        val ssids: List<String>,
        val wifiBusy: Boolean,
        val snackbar: String?,
        val permTick: Int,
    )

    private val coreFlow = combine(
        repo.thermostats,
        repo.preferences,
        arbiter.liveStatus,
        arbiter.zoneConfigs,
        arbiter.transportSnapshot,
    ) { saved, prefs, status, configs, transport ->
        CoreBundle(saved, prefs, status, configs, transport)
    }

    private val auxFlow = combine(
        _selectedZoneId,
        arbiter.coalescer.isSyncing,
        arbiter.extraData,
        _isScanningBle,
        _discoveredBle,
    ) { zone, syncing, extra, scanning, discovered ->
        AuxBundle(zone, syncing, extra, scanning, discovered)
    }

    private val toolsFlow = combine(
        combine(_cloudBusy, _cloudMessage, _cloudEmail, logger.entries) { cb, cm, ce, logs ->
            arrayOf<Any?>(cb, cm, ce, logs)
        },
        combine(_scheduleDay, _scheduleBusy, _wifiSsids, _wifiBusy, _snackbar) { sd, sb, ss, wb, sn ->
            arrayOf<Any?>(sd, sb, ss, wb, sn)
        },
        _permRefreshTick,
    ) { a, b, tick ->
        @Suppress("UNCHECKED_CAST")
        ToolsBundle(
            cloudBusy = a[0] as Boolean,
            cloudMsg = a[1] as String?,
            cloudEmail = a[2] as String?,
            logs = a[3] as List<ProtocolLogEntry>,
            schedule = b[0] as ScheduleDay?,
            scheduleBusy = b[1] as Boolean,
            ssids = b[2] as List<String>,
            wifiBusy = b[3] as Boolean,
            snackbar = b[4] as String?,
            permTick = tick,
        )
    }

    private data class TelemetryBundle(
        val extraByZone: Map<Int, ExtraData>,
        val cycles: Map<Int, ZoneCycleTelemetry>,
        val autoDecisions: Map<Int, AutoHeatDecision>,
        val btSensors: Map<String, BtSensorReading>,
        val sensorScanActive: Boolean,
        val virtuals: Map<Int, VirtualZoneSnapshot>,
        val alerts: List<ClimateAlert>,
        val zoneOats: Map<Int, ZoneOatSnapshot>,
        val resolvedOutdoors: Map<Int, ResolvedOutdoorTemp>,
        val mob: MobSnapshot,
    )

    private val telemetryFlow = combine(
        combine(
            arbiter.extraDataByZone,
            arbiter.cycleTracker.telemetry,
            arbiter.autoHeatDecisions,
            arbiter.zoneOatSnapshots,
            arbiter.resolvedOutdoorByZone,
        ) { a, b, c, d, e -> arrayOf<Any>(a, b, c, d, e) },
        combine(
            envScanner.readings,
            envScanner.isListening,
            arbiter.virtualSnapshots,
            arbiter.activeAlerts,
            arbiter.mobSnapshot,
        ) { r, l, v, al, mob -> arrayOf<Any>(r, l, v, al, mob) },
    ) { left, right ->
        @Suppress("UNCHECKED_CAST")
        TelemetryBundle(
            extraByZone = left[0] as Map<Int, ExtraData>,
            cycles = left[1] as Map<Int, ZoneCycleTelemetry>,
            autoDecisions = left[2] as Map<Int, AutoHeatDecision>,
            zoneOats = left[3] as Map<Int, ZoneOatSnapshot>,
            resolvedOutdoors = left[4] as Map<Int, ResolvedOutdoorTemp>,
            btSensors = right[0] as Map<String, BtSensorReading>,
            sensorScanActive = right[1] as Boolean,
            virtuals = right[2] as Map<Int, VirtualZoneSnapshot>,
            alerts = right[3] as List<ClimateAlert>,
            mob = right[4] as MobSnapshot,
        )
    }

    val uiState: StateFlow<ThermostatUiState> = combine(coreFlow, auxFlow, toolsFlow, telemetryFlow) { core, aux, tools, tele ->
        val active = core.saved.firstOrNull { it.id == core.prefs.activeThermostatId }
            ?: core.saved.firstOrNull()
        val validZoneId = core.status?.zones?.let { zones ->
            if (aux.selectedZone in zones) aux.selectedZone else zones.keys.minOrNull() ?: 0
        } ?: aux.selectedZone

        ThermostatUiState(
            savedThermostats = core.saved,
            activeThermostat = active,
            preferences = core.prefs,
            status = core.status,
            selectedZoneId = validZoneId,
            zoneConfigs = core.configs,
            transport = core.transport,
            isSyncingCommand = aux.syncing,
            extraData = aux.extra,
            extraDataByZone = tele.extraByZone,
            cycleTelemetry = tele.cycles,
            autoHeatDecisions = tele.autoDecisions,
            btSensorReadings = tele.btSensors,
            isSensorScannerActive = tele.sensorScanActive,
            virtualZoneSnapshots = tele.virtuals,
            activeAlerts = tele.alerts,
            zoneOatSnapshots = tele.zoneOats,
            resolvedOutdoorByZone = tele.resolvedOutdoors,
            mobSnapshot = tele.mob,
            hasBleAdvertisePermission = scanner.hasAdvertisePermission(),
            mobAdvertiserSupported = app.mobAdvertiser.isSupported(),
            hasNotificationPermission = alertNotifier.hasNotificationPermission(),
            isScanningBle = aux.scanning,
            discoveredBleDevices = aux.discovered,
            cloudSignInBusy = tools.cloudBusy,
            cloudSignInMessage = tools.cloudMsg,
            cloudSignedInEmail = tools.cloudEmail,
            logs = tools.logs,
            loadedSchedule = tools.schedule,
            scheduleBusy = tools.scheduleBusy,
            scannedWifiSsids = tools.ssids,
            wifiScanBusy = tools.wifiBusy,
            snackbarMessage = tools.snackbar,
            hasBlePermissions = scanner.hasBlePermissions(),
            isBluetoothEnabled = scanner.isBluetoothEnabled(),
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ThermostatUiState(
            savedThermostats = repo.thermostats.value,
            activeThermostat = repo.activeThermostat(),
            preferences = repo.preferences.value,
            status = repo.activeThermostat()?.lastStatus,
            hasBlePermissions = scanner.hasBlePermissions(),
            isBluetoothEnabled = scanner.isBluetoothEnabled(),
        ),
    )

    init {
        if (repo.activeThermostat() != null && !arbiter.isSupervisorRunning()) {
            arbiter.startForActiveThermostat()
        }
        viewModelScope.launch {
            arbiter.mobBanner.collect { msg ->
                if (msg != null) {
                    _snackbar.value = msg
                    arbiter.consumeMobBanner()
                }
            }
        }
    }

    fun updateMobConfig(transform: (MobConfig) -> MobConfig) {
        repo.updatePreferences { prefs ->
            prefs.copy(mobConfig = transform(prefs.mobConfig))
        }
        arbiter.refreshMobContext()
    }

    fun mobRequestPrimary() = arbiter.mobRequestPrimaryControl()
    fun mobCancelRequest() = arbiter.mobCancelHandoffRequest()
    fun mobStayPrimary() = arbiter.mobStayPrimary()
    fun mobYieldNow() = arbiter.mobYieldNow()

    fun requiredBlePermissions(): Array<String> = scanner.requiredPermissions()

    fun onPermissionsUpdated() {
        _permRefreshTick.value++
        app.mobAdvertiser.retryPendingIfPermitted()
        arbiter.refreshMobContext()
        if (scanner.hasBlePermissions() && repo.activeThermostat() != null && !arbiter.isBleConnectedPrimary()) {
            arbiter.startForActiveThermostat()
        }
    }

    fun consumeSnackbar() {
        _snackbar.value = null
    }

    fun updateOatAirflowConfig(transform: (OatAirflowConfig) -> OatAirflowConfig) {
        repo.updatePreferences { it.copy(oatAirflowConfig = transform(it.oatAirflowConfig)) }
        arbiter.reevaluateVirtualZonesNow()
    }

    fun triggerOatFanSweep(zoneId: Int) {
        arbiter.requestOatFanSweep(zoneId)
        _snackbar.value = "Sweeping Zone ${zoneId + 1} fan to flush OAT sensor…"
    }

    fun triggerOatFanSweepAll() {
        arbiter.requestOatFanSweepAll()
        _snackbar.value = "Queued sequential fan sweep across measured zones…"
    }

    fun cancelOatFanSweep() {
        arbiter.cancelOatFanSweep()
        _snackbar.value = "OAT fan sweep canceled; restored prior mode."
    }

    // ── Thermostat Controls ─────────────────────────────────────────────────

    fun selectZone(zoneId: Int) {
        _selectedZoneId.value = zoneId
        repo.updatePreferences { it.copy(activeZoneId = zoneId) }
    }

    fun renameZone(zoneId: Int, newName: String) {
        val active = repo.activeThermostat() ?: return
        repo.updateThermostat(active.id) { dev ->
            val map = dev.customZoneNames.toMutableMap()
            val cleaned = newName.trim()
            if (cleaned.isEmpty()) map.remove(zoneId) else map[zoneId] = cleaned
            dev.copy(customZoneNames = map)
        }
    }

    fun adjustSingleSetpoint(deltaF: Int) {
        val st = uiState.value
        val zone = st.activeZoneStatus ?: return
        val cfg = st.effectiveZoneConfig
        val active = st.activeThermostat
        val category = zone.mode?.category ?: return

        // When Virtual BT Sensor control is active for this zone, adjust the virtual target directly!
        val vCfg = active?.virtualControlFor(zone.zoneId)
        if (active != null && vCfg != null && vCfg.enabled) {
            val minF = if (category == ModeCategory.HEAT) cfg.minHeatF else cfg.minCoolF
            val maxF = if (category == ModeCategory.HEAT) cfg.maxHeatF else cfg.maxCoolF
            val next = (vCfg.targetTempF + deltaF).coerceIn(minF, maxF)
            updateZoneVirtualControl(zone.zoneId) { it.copy(targetTempF = next) }
            return
        }

        when (category) {
            ModeCategory.COOL -> {
                val next = (zone.coolSp + deltaF).coerceIn(cfg.minCoolF, cfg.maxCoolF)
                arbiter.enqueueChange(zone.zoneId, mapOf("cool_sp" to next))
            }
            ModeCategory.HEAT -> {
                val next = (zone.heatSp + deltaF).coerceIn(cfg.minHeatF, cfg.maxHeatF)
                arbiter.enqueueChange(zone.zoneId, mapOf("heat_sp" to next))
            }
            ModeCategory.DRY -> {
                val next = (zone.drySp + deltaF).coerceIn(cfg.minCoolF, cfg.maxCoolF)
                arbiter.enqueueChange(zone.zoneId, mapOf("dry_sp" to next))
            }
            else -> Unit
        }
    }

    fun adjustAutoCoolSetpoint(deltaF: Int) {
        val st = uiState.value
        val zone = st.activeZoneStatus ?: return
        val cfg = st.effectiveZoneConfig
        val active = st.activeThermostat
        val deadband = st.preferences.autoModeDeadbandF.coerceIn(EasyTouchConstants.AUTO_DEADBAND_F, 10)
        val vCfg = active?.virtualControlFor(zone.zoneId)
        if (active != null && vCfg != null && vCfg.enabled) {
            val nextCool = (vCfg.targetAutoCoolF + deltaF).coerceIn(cfg.minCoolF, cfg.maxCoolF)
            val nextHeat = if (vCfg.targetAutoHeatF > nextCool - deadband) {
                (nextCool - deadband).coerceAtLeast(cfg.minHeatF)
            } else vCfg.targetAutoHeatF
            updateZoneVirtualControl(zone.zoneId) { it.copy(targetAutoCoolF = nextCool, targetAutoHeatF = nextHeat) }
            return
        }
        val nextCool = (zone.autoCoolSp + deltaF).coerceIn(cfg.minCoolF, cfg.maxCoolF)
        val changes = linkedMapOf<String, Any>("autoCool_sp" to nextCool)
        if (zone.autoHeatSp > nextCool - deadband) {
            changes["autoHeat_sp"] = (nextCool - deadband).coerceAtLeast(cfg.minHeatF)
        }
        arbiter.enqueueChange(zone.zoneId, changes)
    }

    fun adjustAutoHeatSetpoint(deltaF: Int) {
        val st = uiState.value
        val zone = st.activeZoneStatus ?: return
        val cfg = st.effectiveZoneConfig
        val active = st.activeThermostat
        val deadband = st.preferences.autoModeDeadbandF.coerceIn(EasyTouchConstants.AUTO_DEADBAND_F, 10)
        val vCfg = active?.virtualControlFor(zone.zoneId)
        if (active != null && vCfg != null && vCfg.enabled) {
            val nextHeat = (vCfg.targetAutoHeatF + deltaF).coerceIn(cfg.minHeatF, cfg.maxHeatF)
            val nextCool = if (vCfg.targetAutoCoolF < nextHeat + deadband) {
                (nextHeat + deadband).coerceAtMost(cfg.maxCoolF)
            } else vCfg.targetAutoCoolF
            updateZoneVirtualControl(zone.zoneId) { it.copy(targetAutoHeatF = nextHeat, targetAutoCoolF = nextCool) }
            return
        }
        val nextHeat = (zone.autoHeatSp + deltaF).coerceIn(cfg.minHeatF, cfg.maxHeatF)
        val changes = linkedMapOf<String, Any>("autoHeat_sp" to nextHeat)
        if (zone.autoCoolSp < nextHeat + deadband) {
            changes["autoCool_sp"] = (nextHeat + deadband).coerceAtMost(cfg.maxCoolF)
        }
        arbiter.enqueueChange(zone.zoneId, changes)
    }

    fun selectModeCategory(category: ModeCategory) {
        val st = uiState.value
        val zone = st.activeZoneStatus ?: return
        val cfg = st.effectiveZoneConfig
        val status = st.status

        if (category == ModeCategory.OFF) {
            // Zone Off only — never send system-wide power:0 here!
            arbiter.enqueueChange(zone.zoneId, mapOf("mode" to EasyTouchMode.OFF.code), immediate = true)
            return
        }

        val targetModeCode: Int = when (category) {
            ModeCategory.FAN -> EasyTouchMode.FAN_ONLY.code
            ModeCategory.COOL -> EasyTouchMode.COOL.code
            ModeCategory.DRY -> EasyTouchMode.DRY.code
            ModeCategory.HEAT -> {
                val cur = zone.mode?.correspondingHeatMode()
                val pref = preferredHeatModeByZone[zone.zoneId]?.let(EasyTouchMode::fromCode)
                when {
                    cur != null && cur.code in cfg.availableModes -> cur.code
                    pref != null && pref.code in cfg.availableModes -> pref.code
                    else -> cfg.heatModes().firstOrNull()?.code ?: EasyTouchMode.FURNACE.code
                }
            }
            ModeCategory.AUTO -> {
                val curAuto = zone.mode?.correspondingAutoMode()
                val prefAuto = preferredHeatModeByZone[zone.zoneId]?.let(EasyTouchMode::fromCode)?.correspondingAutoMode()
                when {
                    curAuto != null && curAuto.code in cfg.availableModes -> curAuto.code
                    prefAuto != null && prefAuto.code in cfg.availableModes -> prefAuto.code
                    else -> cfg.autoModes().firstOrNull()?.code ?: EasyTouchMode.AUTO_FURNACE.code
                }
            }
            ModeCategory.OFF -> EasyTouchMode.OFF.code
        }

        val changes = linkedMapOf<String, Any>("mode" to targetModeCode)
        // Only send global power:1 if system power is currently OFF
        if (status?.systemPower == false) {
            changes["power"] = 1
        }
        arbiter.enqueueChange(zone.zoneId, changes, immediate = true)
    }

    fun selectHeatSource(heatMode: EasyTouchMode) {
        val st = uiState.value
        val zone = st.activeZoneStatus ?: return
        val cfg = st.effectiveZoneConfig
        preferredHeatModeByZone[zone.zoneId] = heatMode.code
        val active = repo.activeThermostat()
        if (active != null && active.autoHeatCutoffFor(zone.zoneId).enabled) {
            updateZoneAutoHeatCutoff(zone.zoneId) { it.copy(enabled = false) }
            _snackbar.value = "Manual heat source picked — auto outdoor cutoff paused for ${active.zoneLabel(zone.zoneId)}"
        }

        val targetCode = if (zone.mode?.isAuto == true) {
            val autoVariant = heatMode.correspondingAutoMode()
            if (autoVariant != null && autoVariant.code in cfg.availableModes) autoVariant.code else heatMode.code
        } else {
            heatMode.code
        }
        val changes = linkedMapOf<String, Any>("mode" to targetCode)
        if (st.status?.systemPower == false) changes["power"] = 1
        arbiter.enqueueChange(zone.zoneId, changes, immediate = true)
    }

    // ── Furnace Fuel Profile & Hysteresis Controls ──────────────────────────

    fun setDefaultFurnaceProfile(fuel: FurnaceFuelType, style: FurnaceSystemStyle) {
        val active = repo.activeThermostat() ?: return
        repo.updateThermostat(active.id) {
            it.copy(defaultFurnaceProfile = FurnaceProfile(fuel, style))
        }
    }

    fun setZoneFurnaceProfile(zoneId: Int, profile: FurnaceProfile?) {
        val active = repo.activeThermostat() ?: return
        repo.updateThermostat(active.id) { dev ->
            val updated = dev.zoneFurnaceProfiles.toMutableMap()
            if (profile == null) updated.remove(zoneId) else updated[zoneId] = profile
            dev.copy(zoneFurnaceProfiles = updated)
        }
    }

    fun updateZoneAutoHeatCutoff(zoneId: Int, transform: (AutoHeatCutoffConfig) -> AutoHeatCutoffConfig) {
        val active = repo.activeThermostat() ?: return
        repo.updateThermostat(active.id) { dev ->
            val updated = dev.zoneAutoHeatCutoff.toMutableMap()
            updated[zoneId] = transform(dev.autoHeatCutoffFor(zoneId))
            dev.copy(zoneAutoHeatCutoff = updated)
        }
        arbiter.autoHeatController.clearDwell(zoneId)
    }

    fun setAutoModeDeadband(deadbandF: Int) {
        val clamped = deadbandF.coerceIn(EasyTouchConstants.AUTO_DEADBAND_F, 10)
        repo.updatePreferences { it.copy(autoModeDeadbandF = clamped) }
    }

    fun refreshRoofUnitConfigs() {
        viewModelScope.launch {
            val fetched = arbiter.refreshAllRoofConfigs()
            _snackbar.value = if (fetched.isNotEmpty()) {
                "Loaded roof unit configuration for ${fetched.size} active zone(s)"
            } else {
                "No roof unit config reply (check connection)"
            }
        }
    }

    fun setDiagnosticsPollingActive(active: Boolean) {
        diagnosticsPollJob?.cancel()
        diagnosticsPollJob = null
        if (!active) return
        diagnosticsPollJob = viewModelScope.launch {
            while (isActive) {
                val zIds = uiState.value.status?.sortedZoneIds ?: listOf(uiState.value.selectedZoneId)
                for (z in zIds) {
                    arbiter.fetchExtraData(z)
                }
                delay(6_000L)
            }
        }
    }

    fun resetCycleTelemetry() {
        arbiter.cycleTracker.reset()
        _snackbar.value = "Cycle & hysteresis telemetry reset"
    }

    // ── Passive BT Environment Sensors, Virtual Control & Drift Alerts ──────

    fun setSensorDiscoveryActive(active: Boolean) {
        if (active) {
            envScanner.startListening(highDuty = true)
        } else if (repo.preferences.value.assignedSensors.isNotEmpty()) {
            envScanner.startListening(highDuty = false)
        } else {
            envScanner.stopListening()
        }
    }

    fun upsertAssignedSensor(sensor: AssignedBtSensor) {
        repo.updatePreferences { prefs ->
            val updated = prefs.assignedSensors
                .filterNot { it.mac.equals(sensor.mac, ignoreCase = true) } + sensor
            prefs.copy(assignedSensors = updated)
        }
        envScanner.startListening(highDuty = false)
        arbiter.reevaluateVirtualZonesNow()
        _snackbar.value = "Assigned ${sensor.customName} (${sensor.role.label})"
    }

    fun removeAssignedSensor(mac: String) {
        repo.updatePreferences { prefs ->
            prefs.copy(assignedSensors = prefs.assignedSensors.filterNot { it.mac.equals(mac, ignoreCase = true) })
        }
        arbiter.reevaluateVirtualZonesNow()
    }

    fun updateZoneVirtualControl(zoneId: Int, transform: (ZoneVirtualControlConfig) -> ZoneVirtualControlConfig) {
        val active = repo.activeThermostat() ?: return
        val zone = uiState.value.status?.zones?.get(zoneId)
        val wasEnabled = active.virtualControlFor(zoneId).enabled
        val next = transform(active.virtualControlFor(zoneId))
        val initialized = if (!wasEnabled && next.enabled && zone != null) {
            // Seed virtual targets from current wall setpoints so enabling never jumps unexpectedly!
            next.copy(
                targetTempF = zone.activeSingleSetpoint() ?: next.targetTempF,
                targetAutoHeatF = zone.autoHeatSp,
                targetAutoCoolF = zone.autoCoolSp,
            )
        } else next

        repo.updateThermostat(active.id) { dev ->
            val map = dev.zoneVirtualControl.toMutableMap()
            map[zoneId] = initialized
            dev.copy(zoneVirtualControl = map)
        }
        // When disabling virtual control, cleanly restore user's true target back to the wall thermostat!
        if (wasEnabled && !initialized.enabled && zone != null) {
            arbiter.virtualZoneController.reset(zoneId)
            val restoreKey = when (zone.mode?.category) {
                ModeCategory.COOL -> mapOf("cool_sp" to initialized.targetTempF)
                ModeCategory.HEAT -> mapOf("heat_sp" to initialized.targetTempF)
                ModeCategory.DRY -> mapOf("dry_sp" to initialized.targetTempF)
                ModeCategory.AUTO -> mapOf("autoHeat_sp" to initialized.targetAutoHeatF, "autoCool_sp" to initialized.targetAutoCoolF)
                else -> emptyMap()
            }
            if (restoreKey.isNotEmpty()) arbiter.enqueueChange(zoneId, restoreKey, immediate = true)
        } else {
            arbiter.reevaluateVirtualZonesNow()
        }
    }

    fun updateDriftAlertConfig(transform: (DriftAlertConfig) -> DriftAlertConfig) {
        repo.updatePreferences { it.copy(driftAlertConfig = transform(it.driftAlertConfig)) }
        arbiter.reevaluateVirtualZonesNow()
    }

    fun dismissAlert(alertId: String) {
        arbiter.dismissAlert(alertId)
    }

    fun selectFanOption(option: FanEncoding.FanOption) {
        val st = uiState.value
        val zone = st.activeZoneStatus ?: return
        val cfg = st.effectiveZoneConfig
        val prefix = st.status?.modelPrefix?.ifBlank { st.activeThermostat?.modelPrefix.orEmpty() }.orEmpty()
        val changes = FanEncoding.buildFanChanges(zone.modeNum, cfg, prefix, option.rawValue)
        if (changes.isNotEmpty()) {
            arbiter.enqueueChange(zone.zoneId, changes, immediate = true)
        }
    }

    fun setSystemPower(on: Boolean) {
        arbiter.enqueueChange(0, mapOf("power" to if (on) 1 else 0), immediate = true)
    }

    fun setAwayMode(away: Boolean) {
        arbiter.enqueueChange(0, mapOf("hA" to if (away) 1 else 0), immediate = true)
    }

    fun setScheduleEnabled(enabled: Boolean) {
        arbiter.enqueueChange(
            0,
            mapOf("Schedule" to if (enabled) 1 else 0, "clockFlags" to if (enabled) 2 else 0),
            immediate = true,
        )
    }

    fun saveAlertLimits(push: Boolean, upperF: Int, lowerF: Int) {
        val ul = upperF.coerceIn(42, 110)
        val ll = lowerF.coerceIn(40, ul - 2)
        arbiter.enqueueChange(
            0,
            mapOf("push" to if (push) 1 else 0, "alertUL" to ul, "alertLL" to ll),
            immediate = true,
        )
        _snackbar.value = "Alert limits updated ($ll°F – $ul°F)"
    }

    // ── Connection, BLE Scanning & Cloud Setup ──────────────────────────────

    fun reconnectNow() {
        arbiter.startForActiveThermostat()
    }

    fun refreshNow() {
        viewModelScope.launch { arbiter.refreshNow(forceBypassSettle = true) }
    }

    fun startBleScan() {
        if (!scanner.hasBlePermissions()) {
            _snackbar.value = "Grant Nearby Devices permission to scan for EasyTouch thermostats"
            return
        }
        scanJob?.cancel()
        _discoveredBle.value = emptyList()
        _isScanningBle.value = true
        scanJob = viewModelScope.launch {
            try {
                scanner.scanDevices().collect { list ->
                    _discoveredBle.value = list
                }
            } finally {
                _isScanningBle.value = false
            }
        }
    }

    fun stopBleScan() {
        scanJob?.cancel()
        scanJob = null
        _isScanningBle.value = false
    }

    fun addOrSelectBleThermostat(device: DiscoveredEasyTouch, passcode: String) {
        stopBleScan()
        if (passcode.isNotEmpty()) {
            vault.setBlePasscode(device.mac, passcode)
        }
        val saved = SavedThermostat(
            id = device.mac.uppercase(),
            displayName = device.name,
            bleMac = device.mac.uppercase(),
            bleAdvertisedName = device.name,
            serial = device.serial,
            modelPrefix = device.modelPrefix,
        )
        repo.upsertThermostat(saved, makeActive = true)
        arbiter.startForActiveThermostat()
        _snackbar.value = "Selected ${device.name}"
    }

    fun updateActiveBlePasscode(passcode: String) {
        val active = repo.activeThermostat() ?: return
        val mac = active.bleMac ?: active.id
        vault.setBlePasscode(mac, passcode)
        _snackbar.value = "Passcode saved — reconnecting…"
        arbiter.startForActiveThermostat()
    }

    fun selectSavedThermostat(id: String) {
        repo.updatePreferences { it.copy(activeThermostatId = id) }
        arbiter.startForActiveThermostat()
    }

    fun removeSavedThermostat(id: String) {
        repo.removeThermostat(id)
        arbiter.startForActiveThermostat()
    }

    fun signInMicroAirCloud(email: String, password: String) {
        if (email.isBlank() || password.isBlank()) {
            _cloudMessage.value = "Enter both email and password."
            return
        }
        viewModelScope.launch {
            _cloudBusy.value = true
            _cloudMessage.value = "Signing in via Cognito SRP & provisioning reusable IoT cert…"
            try {
                val existing = vault.getCloudCredentials()
                val reuseCert = existing?.canonicalEmail.equals(email.trim(), ignoreCase = true)
                val result = app.awsClient.signInAndProvision(
                    email = email.trim(),
                    password = password,
                    existingCertPem = if (reuseCert) existing?.certPem.orEmpty() else "",
                    existingKeyPem = if (reuseCert) existing?.keyPem.orEmpty() else "",
                    existingCertId = if (reuseCert) existing?.certId.orEmpty() else "",
                )
                vault.setCloudCredentials(result.credentialsRecord)
                _cloudEmail.value = result.credentialsRecord.canonicalEmail

                for (dev in result.devices) {
                    repo.upsertThermostat(
                        SavedThermostat(
                            id = "cloud:${dev.serial}",
                            displayName = dev.name,
                            serial = dev.serial,
                            modelPrefix = dev.modelPrefix,
                            controlType = dev.controlType,
                            cloudTopic = dev.topic,
                        ),
                        makeActive = repo.activeThermostat() == null,
                    )
                }
                _cloudMessage.value = "Connected! Synced ${result.devices.size} thermostat(s) with persistent mTLS cert."
                _snackbar.value = "Micro-Air Cloud linked (${result.devices.size} device(s))"
                arbiter.startForActiveThermostat()
            } catch (t: Throwable) {
                logger.e(LogCategory.CLOUD, "Cloud sign-in failed: ${t.message}")
                _cloudMessage.value = "Sign-in failed: ${t.message}"
            } finally {
                _cloudBusy.value = false
            }
        }
    }

    fun signOutCloud() {
        viewModelScope.launch {
            app.cloudTransport.disconnect()
            vault.setCloudCredentials(null)
            _cloudEmail.value = null
            _cloudMessage.value = "Signed out of Micro-Air Cloud."
            arbiter.startForActiveThermostat()
        }
    }

    // ── Preferences & Tools ─────────────────────────────────────────────────

    fun setTransportPreference(pref: TransportPreference) {
        repo.updatePreferences { it.copy(transportPreference = pref) }
        arbiter.startForActiveThermostat()
    }

    fun updatePreferences(transform: (AppPreferences) -> AppPreferences) {
        repo.updatePreferences(transform)
    }

    fun setAdaptiveNoResponseOverride(enabled: Boolean) {
        val active = repo.activeThermostat() ?: return
        repo.updateThermostat(active.id) { it.copy(preferNoResponseWrite = enabled) }
        arbiter.startForActiveThermostat()
    }

    fun fetchExtraData() {
        viewModelScope.launch {
            val z = uiState.value.activeZoneStatus?.zoneId ?: 0
            val data = arbiter.fetchExtraData(z)
            if (data == null) _snackbar.value = "No ExtraData returned (check connection)"
        }
    }

    fun syncClockNow() {
        viewModelScope.launch {
            val ok = arbiter.syncClockAndLocation()
            _snackbar.value = if (ok) "Thermostat clock & timezone synced" else "Clock sync failed"
        }
    }

    fun loadSchedule(dayIndex: Int) {
        viewModelScope.launch {
            _scheduleBusy.value = true
            _scheduleDay.value = arbiter.fetchScheduleDay(dayIndex)
            _scheduleBusy.value = false
        }
    }

    fun saveSchedule(dayIndex: Int, events: List<ScheduleEvent>) {
        viewModelScope.launch {
            _scheduleBusy.value = true
            val ok = arbiter.saveScheduleDay(dayIndex, events)
            _scheduleBusy.value = false
            _snackbar.value = if (ok) "Schedule saved to thermostat" else "Failed to save schedule"
            if (ok) _scheduleDay.value = ScheduleDay(dayIndex, events)
        }
    }

    fun scanThermostatWifi() {
        viewModelScope.launch {
            _wifiBusy.value = true
            val list = arbiter.scanWifiSsids()
            _wifiSsids.value = list
            _wifiBusy.value = false
            if (list.isEmpty()) {
                _snackbar.value = "No 2.4GHz networks found (requires active BLE connection)"
            }
        }
    }

    fun provisionThermostatWifi(ssid: String, password: String) {
        viewModelScope.launch {
            val ok = arbiter.provisionWifi(ssid, password)
            _snackbar.value = if (ok) "Sent Wi-Fi credentials for '$ssid'" else "Wi-Fi provisioning failed"
        }
    }

    fun rebootThermostat() {
        viewModelScope.launch {
            val ok = arbiter.sendReboot()
            _snackbar.value = if (ok) "Thermostat reboot command sent" else "Reboot failed"
        }
    }

    fun calibrateThermostat() {
        viewModelScope.launch {
            val ok = arbiter.sendCalibrate()
            _snackbar.value = if (ok) "Touchscreen calibration triggered on wall unit" else "Calibration command failed"
        }
    }

    fun clearLogs() = logger.clear()

    fun exportLogsText(): String = logger.exportPlainText()

    override fun onCleared() {
        super.onCleared()
        stopBleScan()
        diagnosticsPollJob?.cancel()
    }
}
