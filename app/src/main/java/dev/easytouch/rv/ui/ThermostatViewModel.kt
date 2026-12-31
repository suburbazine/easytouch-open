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
import dev.easytouch.rv.protocol.ZoneStatus
import dev.easytouch.rv.sensors.AssignedBtSensor
import dev.easytouch.rv.sensors.BtSensorReading
import dev.easytouch.rv.sensors.ClimateAlert
import dev.easytouch.rv.sensors.DriftAlertConfig
import dev.easytouch.rv.sensors.OatAirflowConfig
import dev.easytouch.rv.sensors.ResolvedOutdoorTemp
import dev.easytouch.rv.sensors.SensorAutomationRule
import dev.easytouch.rv.sensors.SensorAutomationRuleStatus
import dev.easytouch.rv.sensors.SensorRole
import dev.easytouch.rv.sensors.VirtualZoneSnapshot
import dev.easytouch.rv.sensors.ZoneAutomationLock
import dev.easytouch.rv.sensors.ZoneOatSnapshot
import dev.easytouch.rv.sensors.ZoneVirtualControlConfig
import dev.easytouch.rv.transport.ActiveRoute
import dev.easytouch.rv.transport.AutoHeatDecision
import dev.easytouch.rv.transport.TransportSnapshot
import dev.easytouch.rv.transport.ZoneCycleTelemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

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
    val automationRuleStatuses: List<SensorAutomationRuleStatus> = emptyList(),
    val zoneAutomationLocks: Map<Int, ZoneAutomationLock> = emptyMap(),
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
    private val _snackbarEvents = Channel<String>(Channel.BUFFERED)
    val snackbarEvents: Flow<String> = _snackbarEvents.receiveAsFlow()
    private val _permRefreshTick = MutableStateFlow(0)

    @Volatile
    private var lastBlePermissionsGranted: Boolean = scanner.hasBlePermissions()

    private var scanJob: Job? = null
    private var diagnosticsPollJob: Job? = null
    private var scheduleJob: Job? = null
    private var wifiJob: Job? = null
    private var cloudAuthJob: Job? = null
    private val scheduleOpSeq = AtomicLong(0L)
    private val wifiOpSeq = AtomicLong(0L)
    private val cloudOpSeq = AtomicLong(0L)
    private val preferredHeatModeByZone = ConcurrentHashMap<Int, Int>()

    private fun postSnackbar(message: String) {
        _snackbarEvents.trySend(message)
    }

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
        combine(_scheduleDay, _scheduleBusy, _wifiSsids, _wifiBusy) { sd, sb, ss, wb ->
            arrayOf<Any?>(sd, sb, ss, wb)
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
        val automationStatuses: List<SensorAutomationRuleStatus>,
        val zoneAutomationLocks: Map<Int, ZoneAutomationLock>,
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
        combine(
            arbiter.automationStatuses,
            arbiter.zoneAutomationLocks,
        ) { st, locks -> st to locks },
    ) { left, right, autoPair ->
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
            automationStatuses = autoPair.first,
            zoneAutomationLocks = autoPair.second,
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
            automationRuleStatuses = tele.automationStatuses,
            zoneAutomationLocks = tele.zoneAutomationLocks,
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
            hasBlePermissions = scanner.hasBlePermissions(),
            isBluetoothEnabled = scanner.isBluetoothEnabled(),
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = run {
            val initialActive = repo.activeThermostat()
            val initialPrefs = repo.preferences.value
            val initialStatus = arbiter.liveStatus.value ?: initialActive?.lastStatus
            val initialSelectedZone = initialStatus?.zones?.let { zones ->
                if (_selectedZoneId.value in zones) _selectedZoneId.value else zones.keys.minOrNull() ?: 0
            } ?: _selectedZoneId.value
            ThermostatUiState(
                savedThermostats = repo.thermostats.value,
                activeThermostat = initialActive,
                preferences = initialPrefs,
                status = initialStatus,
                selectedZoneId = initialSelectedZone,
                zoneConfigs = arbiter.zoneConfigs.value,
                transport = arbiter.transportSnapshot.value,
                isSyncingCommand = arbiter.coalescer.isSyncing.value,
                extraData = arbiter.extraData.value,
                extraDataByZone = arbiter.extraDataByZone.value,
                cycleTelemetry = arbiter.cycleTracker.telemetry.value,
                autoHeatDecisions = arbiter.autoHeatDecisions.value,
                btSensorReadings = envScanner.readings.value,
                isSensorScannerActive = envScanner.isListening.value,
                virtualZoneSnapshots = arbiter.virtualSnapshots.value,
                automationRuleStatuses = arbiter.automationStatuses.value,
                zoneAutomationLocks = arbiter.zoneAutomationLocks.value,
                activeAlerts = arbiter.activeAlerts.value,
                zoneOatSnapshots = arbiter.zoneOatSnapshots.value,
                resolvedOutdoorByZone = arbiter.resolvedOutdoorByZone.value,
                mobSnapshot = arbiter.mobSnapshot.value,
                hasBleAdvertisePermission = scanner.hasAdvertisePermission(),
                mobAdvertiserSupported = app.mobAdvertiser.isSupported(),
                hasNotificationPermission = alertNotifier.hasNotificationPermission(),
                cloudSignedInEmail = _cloudEmail.value,
                logs = logger.entries.value,
                hasBlePermissions = scanner.hasBlePermissions(),
                isBluetoothEnabled = scanner.isBluetoothEnabled(),
            )
        },
    )

    init {
        if (repo.activeThermostat() != null && !arbiter.isSupervisorRunning()) {
            arbiter.startForActiveThermostat()
        }
        viewModelScope.launch {
            arbiter.mobBanner.collect { msg ->
                if (msg != null) {
                    postSnackbar(msg)
                    arbiter.consumeMobBanner()
                }
            }
        }
        viewModelScope.launch {
            arbiter.liveStatus.collect { status ->
                status?.zones?.forEach { (zId, z) ->
                    z.mode?.correspondingHeatMode()?.let { heatMode ->
                        preferredHeatModeByZone.putIfAbsent(zId, heatMode.code)
                    }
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
        val hadBle = lastBlePermissionsGranted
        val nowBle = scanner.hasBlePermissions()
        lastBlePermissionsGranted = nowBle
        _permRefreshTick.update { it + 1 }
        app.mobAdvertiser.retryPendingIfPermitted()
        arbiter.refreshMobContext()
        if (!hadBle && nowBle &&
            repo.activeThermostat() != null &&
            !arbiter.hasActiveConnection() &&
            !arbiter.isSupervisorRunning()
        ) {
            arbiter.startForActiveThermostat()
        }
    }

    fun onAppResumed() {
        val hadBle = lastBlePermissionsGranted
        val nowBle = scanner.hasBlePermissions()
        lastBlePermissionsGranted = nowBle
        _permRefreshTick.update { it + 1 }
        app.mobAdvertiser.retryPendingIfPermitted()
        arbiter.refreshMobContext()
        if (!hadBle && nowBle &&
            repo.activeThermostat() != null &&
            !arbiter.hasActiveConnection() &&
            !arbiter.isSupervisorRunning()
        ) {
            arbiter.startForActiveThermostat()
        }
    }

    fun onBluetoothStateChanged() {
        _permRefreshTick.update { it + 1 }
        arbiter.onBluetoothStateChanged()
        if (!scanner.isBluetoothEnabled()) {
            stopBleScan()
        }
    }

    fun updateOatAirflowConfig(transform: (OatAirflowConfig) -> OatAirflowConfig) {
        repo.updatePreferences { it.copy(oatAirflowConfig = transform(it.oatAirflowConfig)) }
        arbiter.reevaluateVirtualZonesNow()
    }

    fun triggerOatFanSweep(zoneId: Int) {
        arbiter.requestOatFanSweep(zoneId)
        postSnackbar("Sweeping Zone ${zoneId + 1} fan to flush OAT sensor…")
    }

    fun triggerOatFanSweepAll() {
        arbiter.requestOatFanSweepAll()
        postSnackbar("Queued sequential fan sweep across measured zones…")
    }

    fun cancelOatFanSweep() {
        arbiter.cancelOatFanSweep()
        postSnackbar("OAT fan sweep canceled; restored prior mode.")
    }

    // ── Thermostat Controls ─────────────────────────────────────────────────

    private fun currentLiveZoneAndStatus(): Triple<SavedThermostat?, ThermostatStatus, ZoneStatus>? {
        val active = repo.activeThermostat()
        val status = arbiter.liveStatus.value ?: active?.lastStatus ?: return null
        val sel = _selectedZoneId.value
        val zone = status.zones[sel] ?: status.zones.values.firstOrNull() ?: return null
        return Triple(active, status, zone)
    }

    private fun effectiveConfigFor(zoneId: Int, status: ThermostatStatus?, active: SavedThermostat?): ZoneConfig {
        val prefix = status?.modelPrefix?.ifBlank { active?.modelPrefix.orEmpty() }.orEmpty()
        return arbiter.zoneConfigs.value[zoneId]?.takeIf { it.isValid }
            ?: active?.cachedConfigs?.get(zoneId)?.takeIf { it.isValid }
            ?: ZoneConfig.fallbackFor(zoneId, prefix)
    }

    private fun clampAutoSetpoints(
        curHeat: Int,
        curCool: Int,
        heatDelta: Int,
        coolDelta: Int,
        cfg: ZoneConfig,
        deadband: Int,
    ): Pair<Int, Int> {
        val effDeadband = deadband.coerceAtMost((cfg.maxCoolF - cfg.minHeatF).coerceAtLeast(0))
        var nextHeat = (curHeat + heatDelta).coerceIn(cfg.minHeatF, cfg.maxHeatF)
        var nextCool = (curCool + coolDelta).coerceIn(cfg.minCoolF, cfg.maxCoolF)
        if (nextCool - nextHeat < effDeadband) {
            if (heatDelta != 0) {
                nextCool = (nextHeat + effDeadband).coerceIn(cfg.minCoolF, cfg.maxCoolF)
                nextHeat = (nextCool - effDeadband).coerceIn(cfg.minHeatF, cfg.maxHeatF)
            } else {
                nextHeat = (nextCool - effDeadband).coerceIn(cfg.minHeatF, cfg.maxHeatF)
                nextCool = (nextHeat + effDeadband).coerceIn(cfg.minCoolF, cfg.maxCoolF)
            }
        }
        return nextHeat to nextCool
    }

    private fun resetPerDeviceUiState() {
        scheduleOpSeq.incrementAndGet()
        scheduleJob?.cancel()
        scheduleJob = null
        _scheduleBusy.value = false
        _scheduleDay.value = null

        wifiOpSeq.incrementAndGet()
        wifiJob?.cancel()
        wifiJob = null
        _wifiBusy.value = false
        _wifiSsids.value = emptyList()

        preferredHeatModeByZone.clear()
        val nextZone = repo.activeThermostat()?.lastStatus?.sortedZoneIds?.firstOrNull() ?: 0
        _selectedZoneId.value = nextZone
        repo.updatePreferences { it.copy(activeZoneId = nextZone) }
    }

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
        val (active, status, zone) = currentLiveZoneAndStatus() ?: return
        val cfg = effectiveConfigFor(zone.zoneId, status, active)
        val category = zone.mode?.category ?: return

        // When Virtual BT Sensor control is active for this zone, adjust the virtual target atomically!
        if (active != null && active.virtualControlFor(zone.zoneId).enabled) {
            val minF = if (category == ModeCategory.HEAT) cfg.minHeatF else cfg.minCoolF
            val maxF = if (category == ModeCategory.HEAT) cfg.maxHeatF else cfg.maxCoolF
            updateZoneVirtualControl(zone.zoneId) { cur ->
                cur.copy(targetTempF = (cur.targetTempF + deltaF).coerceIn(minF, maxF))
            }
            return
        }

        when (category) {
            ModeCategory.COOL -> {
                val next = (zone.coolSp + deltaF).coerceIn(cfg.minCoolF, cfg.maxCoolF)
                if (next != zone.coolSp) arbiter.enqueueChange(zone.zoneId, mapOf("cool_sp" to next))
            }
            ModeCategory.HEAT -> {
                val next = (zone.heatSp + deltaF).coerceIn(cfg.minHeatF, cfg.maxHeatF)
                if (next != zone.heatSp) arbiter.enqueueChange(zone.zoneId, mapOf("heat_sp" to next))
            }
            ModeCategory.DRY -> {
                val next = (zone.drySp + deltaF).coerceIn(cfg.minCoolF, cfg.maxCoolF)
                if (next != zone.drySp) arbiter.enqueueChange(zone.zoneId, mapOf("dry_sp" to next))
            }
            else -> Unit
        }
    }

    fun adjustAutoCoolSetpoint(deltaF: Int) {
        val (active, status, zone) = currentLiveZoneAndStatus() ?: return
        val cfg = effectiveConfigFor(zone.zoneId, status, active)
        val deadband = repo.preferences.value.autoModeDeadbandF.coerceIn(EasyTouchConstants.AUTO_DEADBAND_F, 10)
        if (active != null && active.virtualControlFor(zone.zoneId).enabled) {
            updateZoneVirtualControl(zone.zoneId) { cur ->
                val (nextHeat, nextCool) = clampAutoSetpoints(
                    curHeat = cur.targetAutoHeatF,
                    curCool = cur.targetAutoCoolF,
                    heatDelta = 0,
                    coolDelta = deltaF,
                    cfg = cfg,
                    deadband = deadband,
                )
                cur.copy(targetAutoCoolF = nextCool, targetAutoHeatF = nextHeat)
            }
            return
        }
        val (nextHeat, nextCool) = clampAutoSetpoints(
            curHeat = zone.autoHeatSp,
            curCool = zone.autoCoolSp,
            heatDelta = 0,
            coolDelta = deltaF,
            cfg = cfg,
            deadband = deadband,
        )
        if (nextCool == zone.autoCoolSp && nextHeat == zone.autoHeatSp) return
        val changes = linkedMapOf<String, Any>("autoCool_sp" to nextCool)
        if (nextHeat != zone.autoHeatSp) {
            changes["autoHeat_sp"] = nextHeat
        }
        arbiter.enqueueChange(zone.zoneId, changes)
    }

    fun adjustAutoHeatSetpoint(deltaF: Int) {
        val (active, status, zone) = currentLiveZoneAndStatus() ?: return
        val cfg = effectiveConfigFor(zone.zoneId, status, active)
        val deadband = repo.preferences.value.autoModeDeadbandF.coerceIn(EasyTouchConstants.AUTO_DEADBAND_F, 10)
        if (active != null && active.virtualControlFor(zone.zoneId).enabled) {
            updateZoneVirtualControl(zone.zoneId) { cur ->
                val (nextHeat, nextCool) = clampAutoSetpoints(
                    curHeat = cur.targetAutoHeatF,
                    curCool = cur.targetAutoCoolF,
                    heatDelta = deltaF,
                    coolDelta = 0,
                    cfg = cfg,
                    deadband = deadband,
                )
                cur.copy(targetAutoHeatF = nextHeat, targetAutoCoolF = nextCool)
            }
            return
        }
        val (nextHeat, nextCool) = clampAutoSetpoints(
            curHeat = zone.autoHeatSp,
            curCool = zone.autoCoolSp,
            heatDelta = deltaF,
            coolDelta = 0,
            cfg = cfg,
            deadband = deadband,
        )
        if (nextHeat == zone.autoHeatSp && nextCool == zone.autoCoolSp) return
        val changes = linkedMapOf<String, Any>("autoHeat_sp" to nextHeat)
        if (nextCool != zone.autoCoolSp) {
            changes["autoCool_sp"] = nextCool
        }
        arbiter.enqueueChange(zone.zoneId, changes)
    }

    fun selectModeCategory(category: ModeCategory) {
        val (active, status, zone) = currentLiveZoneAndStatus() ?: return
        val cfg = effectiveConfigFor(zone.zoneId, status, active)

        if (category == ModeCategory.OFF) {
            // Zone Off only — never send system-wide power:0 here!
            val snoozed = arbiter.notifyUserManualControl(zone.zoneId, setOf("mode"))
            if (snoozed.isNotEmpty()) {
                postSnackbar("Manual Off — paused ${snoozed.joinToString()} for 15m")
            }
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
        if (status.systemPower == false) {
            changes["power"] = 1
        }
        val snoozed = arbiter.notifyUserManualControl(zone.zoneId, changes.keys)
        if (snoozed.isNotEmpty()) {
            postSnackbar("Manual mode — paused ${snoozed.joinToString()} for 15m")
        }
        arbiter.enqueueChange(zone.zoneId, changes, immediate = true)
    }

    fun selectHeatSource(heatMode: EasyTouchMode) {
        val (active, status, zone) = currentLiveZoneAndStatus() ?: return
        val cfg = effectiveConfigFor(zone.zoneId, status, active)
        preferredHeatModeByZone[zone.zoneId] = heatMode.code
        if (active != null && active.autoHeatCutoffFor(zone.zoneId).enabled) {
            updateZoneAutoHeatCutoff(zone.zoneId) { it.copy(enabled = false) }
            postSnackbar("Manual heat source picked — auto outdoor cutoff paused for ${active.zoneLabel(zone.zoneId)}")
        }

        val targetCode = if (zone.mode?.isAuto == true) {
            val autoVariant = heatMode.correspondingAutoMode()
            if (autoVariant != null && autoVariant.code in cfg.availableModes) autoVariant.code else heatMode.code
        } else {
            heatMode.code
        }
        val changes = linkedMapOf<String, Any>("mode" to targetCode)
        if (status.systemPower == false) changes["power"] = 1
        val snoozed = arbiter.notifyUserManualControl(zone.zoneId, changes.keys)
        if (snoozed.isNotEmpty()) {
            postSnackbar("Manual heat source — paused ${snoozed.joinToString()} for 15m")
        }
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
            postSnackbar(
                if (fetched.isNotEmpty()) {
                    "Loaded roof unit configuration for ${fetched.size} active zone(s)"
                } else {
                    "No roof unit config reply (check connection)"
                },
            )
        }
    }

    fun setDiagnosticsPollingActive(active: Boolean) {
        diagnosticsPollJob?.cancel()
        diagnosticsPollJob = null
        if (!active) return
        diagnosticsPollJob = viewModelScope.launch {
            var zoneCursor = 0
            while (isActive) {
                val route = arbiter.transportSnapshot.value.activeRoute
                val activeDevId = repo.activeThermostat()?.id
                if (route != ActiveRoute.NONE && activeDevId != null && !arbiter.coalescer.isSyncing.value) {
                    val zIds = arbiter.liveStatus.value?.sortedZoneIds
                        ?.takeIf { it.isNotEmpty() }
                        ?: listOf(_selectedZoneId.value)
                    val z = zIds[zoneCursor % zIds.size]
                    zoneCursor = (zoneCursor + 1) % zIds.size
                    if (repo.activeThermostat()?.id == activeDevId &&
                        arbiter.transportSnapshot.value.activeRoute != ActiveRoute.NONE
                    ) {
                        arbiter.fetchExtraData(z)
                    }
                }
                delay(10_000L)
            }
        }
    }

    fun resetCycleTelemetry() {
        arbiter.cycleTracker.reset()
        postSnackbar("Cycle & hysteresis telemetry reset")
    }

    // ── Passive BT Environment Sensors, Virtual Control & Drift Alerts ──────

    fun setSensorDiscoveryActive(active: Boolean) {
        val prefs = repo.preferences.value
        if (active) {
            envScanner.startListening(highDuty = true)
        } else if (prefs.assignedSensors.isNotEmpty() || prefs.mobConfig.enabled) {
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
        postSnackbar("Assigned ${sensor.customName} (${sensor.role.label})")
    }

    fun removeAssignedSensor(mac: String) {
        repo.updatePreferences { prefs ->
            prefs.copy(assignedSensors = prefs.assignedSensors.filterNot { it.mac.equals(mac, ignoreCase = true) })
        }
        arbiter.reevaluateVirtualZonesNow()
    }

    fun updateZoneVirtualControl(zoneId: Int, transform: (ZoneVirtualControlConfig) -> ZoneVirtualControlConfig) {
        val active = repo.activeThermostat() ?: return
        val status = arbiter.liveStatus.value ?: active.lastStatus
        val zone = status?.zones?.get(zoneId)
        var wasEnabled = false
        var finalConfig: ZoneVirtualControlConfig? = null

        repo.updateThermostat(active.id) { dev ->
            val existing = dev.virtualControlFor(zoneId)
            wasEnabled = existing.enabled
            val next = transform(existing)
            val initialized = if (!wasEnabled && next.enabled && zone != null) {
                // Seed virtual targets from current wall setpoints so enabling never jumps unexpectedly!
                next.copy(
                    targetTempF = zone.activeSingleSetpoint() ?: next.targetTempF,
                    targetAutoHeatF = zone.autoHeatSp,
                    targetAutoCoolF = zone.autoCoolSp,
                )
            } else {
                next
            }
            finalConfig = initialized
            val map = dev.zoneVirtualControl.toMutableMap()
            map[zoneId] = initialized
            dev.copy(zoneVirtualControl = map)
        }

        val updated = finalConfig ?: return
        // When disabling virtual control, cleanly restore user's true target back to the wall thermostat!
        if (wasEnabled && !updated.enabled && zone != null) {
            arbiter.virtualZoneController.reset(zoneId)
            val cfg = effectiveConfigFor(zoneId, status, active)
            val deadband = repo.preferences.value.autoModeDeadbandF.coerceIn(EasyTouchConstants.AUTO_DEADBAND_F, 10)
            val restoreKey = when (zone.mode?.category) {
                ModeCategory.COOL -> mapOf("cool_sp" to updated.targetTempF.coerceIn(cfg.minCoolF, cfg.maxCoolF))
                ModeCategory.HEAT -> mapOf("heat_sp" to updated.targetTempF.coerceIn(cfg.minHeatF, cfg.maxHeatF))
                ModeCategory.DRY -> mapOf("dry_sp" to updated.targetTempF.coerceIn(cfg.minCoolF, cfg.maxCoolF))
                ModeCategory.AUTO -> {
                    val (h, c) = clampAutoSetpoints(
                        curHeat = updated.targetAutoHeatF,
                        curCool = updated.targetAutoCoolF,
                        heatDelta = 0,
                        coolDelta = 0,
                        cfg = cfg,
                        deadband = deadband,
                    )
                    mapOf("autoHeat_sp" to h, "autoCool_sp" to c)
                }
                else -> emptyMap()
            }
            if (restoreKey.isNotEmpty()) arbiter.enqueueChange(zoneId, restoreKey, immediate = true)
        } else {
            arbiter.reevaluateVirtualZonesNow()
        }
    }

    fun upsertSensorAutomation(rule: SensorAutomationRule) {
        repo.updatePreferences { prefs ->
            val updated = prefs.sensorAutomations.filterNot { it.id == rule.id } + rule
            prefs.copy(sensorAutomations = updated)
        }
        if (rule.enabled && repo.preferences.value.assignedSensors.isNotEmpty()) {
            envScanner.startListening(highDuty = false)
        }
        arbiter.reevaluateVirtualZonesNow()
        postSnackbar("Saved automation: ${rule.name}")
    }

    fun setSensorAutomationEnabled(ruleId: String, enabled: Boolean) {
        repo.updatePreferences { prefs ->
            val updated = prefs.sensorAutomations.map { if (it.id == ruleId) it.copy(enabled = enabled) else it }
            prefs.copy(sensorAutomations = updated)
        }
        if (enabled) arbiter.resumeAutomationRule(ruleId) else arbiter.reevaluateVirtualZonesNow()
    }

    fun removeSensorAutomation(ruleId: String) {
        repo.updatePreferences { prefs ->
            prefs.copy(sensorAutomations = prefs.sensorAutomations.filterNot { it.id == ruleId })
        }
        arbiter.reevaluateVirtualZonesNow()
    }

    fun snoozeSensorAutomation(ruleId: String, minutes: Int = 15) {
        arbiter.snoozeAutomationRule(ruleId, minutes)
        postSnackbar("Paused automation for ${minutes}m")
    }

    fun resumeSensorAutomation(ruleId: String) {
        arbiter.resumeAutomationRule(ruleId)
        postSnackbar("Resumed automation")
    }

    fun updateDriftAlertConfig(transform: (DriftAlertConfig) -> DriftAlertConfig) {
        repo.updatePreferences { it.copy(driftAlertConfig = transform(it.driftAlertConfig)) }
        arbiter.reevaluateVirtualZonesNow()
    }

    fun dismissAlert(alertId: String) {
        arbiter.dismissAlert(alertId)
    }

    fun selectFanOption(option: FanEncoding.FanOption) {
        val (active, status, zone) = currentLiveZoneAndStatus() ?: return
        val cfg = effectiveConfigFor(zone.zoneId, status, active)
        val prefix = status.modelPrefix.ifBlank { active?.modelPrefix.orEmpty() }
        val changes = FanEncoding.buildFanChanges(zone.modeNum, cfg, prefix, option.rawValue)
        if (changes.isNotEmpty()) {
            val snoozed = arbiter.notifyUserManualControl(zone.zoneId, changes.keys)
            if (snoozed.isNotEmpty()) {
                postSnackbar("Manual fan — paused ${snoozed.joinToString()} for 15m")
            }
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
            mapOf("Schedule" to if (enabled) 1 else 0),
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
        postSnackbar("Alert limits updated ($ll°F – $ul°F)")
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
            postSnackbar("Grant Nearby Devices permission to scan for EasyTouch thermostats")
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
        val prevActiveId = repo.activeThermostat()?.id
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
        if (repo.activeThermostat()?.id != prevActiveId) {
            resetPerDeviceUiState()
        }
        arbiter.startForActiveThermostat()
        postSnackbar("Selected ${device.name}")
    }

    fun updateActiveBlePasscode(passcode: String) {
        val active = repo.activeThermostat() ?: return
        val mac = active.bleMac ?: active.id
        vault.setBlePasscode(mac, passcode)
        postSnackbar("Passcode saved — reconnecting…")
        arbiter.startForActiveThermostat()
    }

    fun selectSavedThermostat(id: String) {
        repo.updatePreferences { it.copy(activeThermostatId = id) }
        resetPerDeviceUiState()
        arbiter.startForActiveThermostat()
    }

    fun removeSavedThermostat(id: String) {
        val prevActiveId = repo.activeThermostat()?.id
        repo.removeThermostat(id)
        if (prevActiveId == id || repo.activeThermostat()?.id != prevActiveId) {
            resetPerDeviceUiState()
            arbiter.startForActiveThermostat()
        }
    }

    fun signInMicroAirCloud(email: String, password: String) {
        if (email.isBlank() || password.isBlank()) {
            _cloudMessage.value = "Enter both email and password."
            return
        }
        val prev = cloudAuthJob
        val opId = cloudOpSeq.incrementAndGet()
        _cloudBusy.value = true
        _cloudMessage.value = "Signing in via Cognito SRP & provisioning reusable IoT cert…"
        cloudAuthJob = viewModelScope.launch {
            try {
                prev?.cancelAndJoin()
                if (cloudOpSeq.get() != opId) return@launch
                val existing = vault.getCloudCredentials()
                val reuseCert = existing?.canonicalEmail.equals(email.trim(), ignoreCase = true)
                val result = app.awsClient.signInAndProvision(
                    email = email.trim(),
                    password = password,
                    existingCertPem = if (reuseCert) existing?.certPem.orEmpty() else "",
                    existingKeyPem = if (reuseCert) existing?.keyPem.orEmpty() else "",
                    existingCertId = if (reuseCert) existing?.certId.orEmpty() else "",
                )
                if (cloudOpSeq.get() != opId || !isActive) return@launch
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
                postSnackbar("Micro-Air Cloud linked (${result.devices.size} device(s))")
                arbiter.startForActiveThermostat()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.e(LogCategory.CLOUD, "Cloud sign-in failed: ${t.message}")
                if (cloudOpSeq.get() == opId) {
                    _cloudMessage.value = "Sign-in failed: ${t.message}"
                }
            } finally {
                if (cloudOpSeq.get() == opId) _cloudBusy.value = false
            }
        }
    }

    fun signOutCloud() {
        val prev = cloudAuthJob
        val opId = cloudOpSeq.incrementAndGet()
        _cloudBusy.value = true
        cloudAuthJob = viewModelScope.launch {
            try {
                prev?.cancelAndJoin()
                if (cloudOpSeq.get() != opId) return@launch
                app.cloudTransport.disconnect()
                vault.setCloudCredentials(null)
                _cloudEmail.value = null
                _cloudMessage.value = "Signed out of Micro-Air Cloud."
                arbiter.startForActiveThermostat()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.e(LogCategory.CLOUD, "Cloud sign-out failed: ${t.message}")
                if (cloudOpSeq.get() == opId) {
                    _cloudMessage.value = "Sign-out failed: ${t.message}"
                }
            } finally {
                if (cloudOpSeq.get() == opId) _cloudBusy.value = false
            }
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
            val z = currentLiveZoneAndStatus()?.third?.zoneId ?: _selectedZoneId.value
            val data = arbiter.fetchExtraData(z)
            if (data == null) postSnackbar("No ExtraData returned (check connection)")
        }
    }

    fun syncClockNow() {
        viewModelScope.launch {
            val ok = arbiter.syncClockAndLocation()
            postSnackbar(if (ok) "Thermostat clock & timezone synced" else "Clock sync failed")
        }
    }

    fun loadSchedule(dayIndex: Int) {
        val prev = scheduleJob
        val activeId = repo.activeThermostat()?.id
        val opId = scheduleOpSeq.incrementAndGet()
        _scheduleBusy.value = true
        scheduleJob = viewModelScope.launch {
            try {
                prev?.cancelAndJoin()
                if (scheduleOpSeq.get() != opId) return@launch
                val fetched = arbiter.fetchScheduleDay(dayIndex)
                if (scheduleOpSeq.get() == opId && repo.activeThermostat()?.id == activeId) {
                    _scheduleDay.value = fetched
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.e(LogCategory.APP, "Load schedule failed: ${t.message}")
                if (scheduleOpSeq.get() == opId) {
                    postSnackbar("Failed to load schedule")
                }
            } finally {
                if (scheduleOpSeq.get() == opId) _scheduleBusy.value = false
            }
        }
    }

    fun saveSchedule(dayIndex: Int, events: List<ScheduleEvent>) {
        if (_scheduleBusy.value || scheduleJob?.isActive == true) return
        val activeId = repo.activeThermostat()?.id
        val opId = scheduleOpSeq.incrementAndGet()
        _scheduleBusy.value = true
        scheduleJob = viewModelScope.launch {
            try {
                val ok = arbiter.saveScheduleDay(dayIndex, events)
                if (scheduleOpSeq.get() == opId && repo.activeThermostat()?.id == activeId) {
                    postSnackbar(if (ok) "Schedule saved to thermostat" else "Failed to save schedule")
                    if (ok) _scheduleDay.value = ScheduleDay(dayIndex, events)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.e(LogCategory.APP, "Save schedule failed: ${t.message}")
                if (scheduleOpSeq.get() == opId) {
                    postSnackbar("Failed to save schedule")
                }
            } finally {
                if (scheduleOpSeq.get() == opId) _scheduleBusy.value = false
            }
        }
    }

    fun scanThermostatWifi() {
        val prev = wifiJob
        val activeId = repo.activeThermostat()?.id
        val opId = wifiOpSeq.incrementAndGet()
        _wifiBusy.value = true
        wifiJob = viewModelScope.launch {
            try {
                prev?.cancelAndJoin()
                if (wifiOpSeq.get() != opId) return@launch
                val list = arbiter.scanWifiSsids()
                if (wifiOpSeq.get() == opId && repo.activeThermostat()?.id == activeId) {
                    _wifiSsids.value = list
                    if (list.isEmpty()) {
                        postSnackbar("No 2.4GHz networks found (requires active BLE connection)")
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.e(LogCategory.APP, "Wi-Fi scan failed: ${t.message}")
                if (wifiOpSeq.get() == opId) {
                    postSnackbar("Wi-Fi scan failed")
                }
            } finally {
                if (wifiOpSeq.get() == opId) _wifiBusy.value = false
            }
        }
    }

    fun provisionThermostatWifi(ssid: String, password: String) {
        viewModelScope.launch {
            val ok = arbiter.provisionWifi(ssid, password)
            postSnackbar(if (ok) "Sent Wi-Fi credentials for '$ssid'" else "Wi-Fi provisioning failed")
        }
    }

    fun rebootThermostat() {
        viewModelScope.launch {
            val ok = arbiter.sendReboot()
            postSnackbar(if (ok) "Thermostat reboot command sent" else "Reboot failed")
        }
    }

    fun calibrateThermostat() {
        viewModelScope.launch {
            val ok = arbiter.sendCalibrate()
            postSnackbar(if (ok) "Touchscreen calibration triggered on wall unit" else "Calibration command failed")
        }
    }

    fun clearLogs() = logger.clear()

    fun exportLogsText(): String = logger.exportPlainText()

    override fun onCleared() {
        super.onCleared()
        stopBleScan()
        diagnosticsPollJob?.cancel()
        scheduleJob?.cancel()
        wifiJob?.cancel()
        cloudAuthJob?.cancel()
    }
}
