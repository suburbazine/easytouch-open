package dev.easytouch.rv.desktop

import dev.easytouch.rv.cloud.CloudConnectionState
import dev.easytouch.rv.cloud.CloudMqttTransport
import dev.easytouch.rv.cloud.MicroAirAwsClient
import dev.easytouch.rv.data.AppPreferences
import dev.easytouch.rv.data.LogCategory
import dev.easytouch.rv.data.ProtocolLogEntry
import dev.easytouch.rv.data.ProtocolLogger
import dev.easytouch.rv.data.SavedThermostat
import dev.easytouch.rv.data.TransportPreference
import dev.easytouch.rv.mob.MobPeerInfo
import dev.easytouch.rv.protocol.AutoHeatCutoffConfig
import dev.easytouch.rv.protocol.EasyTouchCodec
import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.EasyTouchMode
import dev.easytouch.rv.protocol.ExtraData
import dev.easytouch.rv.protocol.FurnaceProfile
import dev.easytouch.rv.protocol.ModeCategory
import dev.easytouch.rv.protocol.ThermostatStatus
import dev.easytouch.rv.protocol.ZoneConfig
import dev.easytouch.rv.sensors.AssignedBtSensor
import dev.easytouch.rv.sensors.BtSensorReading
import dev.easytouch.rv.sensors.ClimateAlert
import dev.easytouch.rv.sensors.DriftAlertConfig
import dev.easytouch.rv.sensors.OatAirflowConfig
import dev.easytouch.rv.sensors.OatAirflowTracker
import dev.easytouch.rv.sensors.OatFanSweepCoordinator
import dev.easytouch.rv.sensors.OatSweepAction
import dev.easytouch.rv.sensors.ResolvedOutdoorTemp
import dev.easytouch.rv.sensors.SensorRole
import dev.easytouch.rv.sensors.VirtualZoneController
import dev.easytouch.rv.sensors.VirtualZoneSnapshot
import dev.easytouch.rv.sensors.ZoneDriftMonitor
import dev.easytouch.rv.sensors.ZoneOatSnapshot
import dev.easytouch.rv.sensors.ZoneVirtualControlConfig
import dev.easytouch.rv.transport.AutoHeatDecision
import dev.easytouch.rv.transport.AutoHeatSourceController
import dev.easytouch.rv.transport.CommandCoalescer
import dev.easytouch.rv.transport.CycleTelemetryTracker
import dev.easytouch.rv.transport.ZoneCycleTelemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class DesktopActiveTransport(val label: String) {
    NONE("Offline"),
    BLE("BLE Local"),
    CLOUD("AWS Cloud"),
}

class DesktopController(
    val storage: DesktopStorage = DesktopStorage(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val logger = ProtocolLogger()
    private val awsClient = MicroAirAwsClient(logger)
    private val cloudTransport = CloudMqttTransport(logger)
    val bleBridge = DesktopBleBridge(scope, logger)

    private val cycleTracker = CycleTelemetryTracker()
    private val autoHeatController = AutoHeatSourceController()
    private val virtualZoneController = VirtualZoneController()
    private val driftMonitor = ZoneDriftMonitor()
    private val oatTracker = OatAirflowTracker()
    private val oatSweepCoordinator = OatFanSweepCoordinator()

    val thermostats: StateFlow<List<SavedThermostat>> = storage.thermostats
    val preferences: StateFlow<AppPreferences> = storage.preferences
    val cloudState: StateFlow<CloudConnectionState> = cloudTransport.state
    val bleAvailability: StateFlow<DesktopBleAvailability> = bleBridge.availability
    val bleConnected: StateFlow<Boolean> = bleBridge.connected
    val bleAuthFailed: StateFlow<Boolean> = bleBridge.authFailed
    val sensorReadings: StateFlow<Map<String, BtSensorReading>> = bleBridge.sensorReadings
    val sensorScanActive: StateFlow<Boolean> = bleBridge.sensorScanActive
    val mobPrimaryPeer: StateFlow<MobPeerInfo?> = bleBridge.mobPrimaryPeer
    val cycleTelemetry: StateFlow<Map<Int, ZoneCycleTelemetry>> = cycleTracker.telemetry
    val logs: StateFlow<List<ProtocolLogEntry>> = logger.entries

    private val _activeTransport = MutableStateFlow(DesktopActiveTransport.NONE)
    val activeTransport: StateFlow<DesktopActiveTransport> = _activeTransport.asStateFlow()

    private val _rawStatus = MutableStateFlow<ThermostatStatus?>(null)
    private val _optimisticTick = MutableStateFlow(0L)

    private val coalescer = CommandCoalescer(
        scope = scope,
        onDispatch = { _, _, json -> dispatchChangeJson(json) },
    )
    val isSyncing: StateFlow<Boolean> = coalescer.isSyncing

    val liveStatus: StateFlow<ThermostatStatus?> = combine(_rawStatus, _optimisticTick) { base, _ ->
        coalescer.applyOptimisticOverlay(base)
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private val _zoneConfigs = MutableStateFlow<Map<Int, ZoneConfig>>(emptyMap())
    val zoneConfigs: StateFlow<Map<Int, ZoneConfig>> = _zoneConfigs.asStateFlow()

    private val _extraDataByZone = MutableStateFlow<Map<Int, ExtraData>>(emptyMap())
    val extraDataByZone: StateFlow<Map<Int, ExtraData>> = _extraDataByZone.asStateFlow()

    private val _autoHeatDecisions = MutableStateFlow<Map<Int, AutoHeatDecision>>(emptyMap())
    val autoHeatDecisions: StateFlow<Map<Int, AutoHeatDecision>> = _autoHeatDecisions.asStateFlow()

    private val _virtualSnapshots = MutableStateFlow<Map<Int, VirtualZoneSnapshot>>(emptyMap())
    val virtualSnapshots: StateFlow<Map<Int, VirtualZoneSnapshot>> = _virtualSnapshots.asStateFlow()

    private val _activeAlerts = MutableStateFlow<List<ClimateAlert>>(emptyList())
    val activeAlerts: StateFlow<List<ClimateAlert>> = _activeAlerts.asStateFlow()

    private val _zoneOatSnapshots = MutableStateFlow<Map<Int, ZoneOatSnapshot>>(emptyMap())
    val zoneOatSnapshots: StateFlow<Map<Int, ZoneOatSnapshot>> = _zoneOatSnapshots.asStateFlow()

    private val _resolvedOutdoorByZone = MutableStateFlow<Map<Int, ResolvedOutdoorTemp>>(emptyMap())
    val resolvedOutdoorByZone: StateFlow<Map<Int, ResolvedOutdoorTemp>> = _resolvedOutdoorByZone.asStateFlow()

    private val _discoveredBle = MutableStateFlow<List<DesktopDiscoveredBle>>(emptyList())
    val discoveredBle: StateFlow<List<DesktopDiscoveredBle>> = _discoveredBle.asStateFlow()

    private val _isScanningBle = MutableStateFlow(false)
    val isScanningBle: StateFlow<Boolean> = _isScanningBle.asStateFlow()

    private val _cloudSignInBusy = MutableStateFlow(false)
    val cloudSignInBusy: StateFlow<Boolean> = _cloudSignInBusy.asStateFlow()

    private val _cloudError = MutableStateFlow<String?>(null)
    val cloudError: StateFlow<String?> = _cloudError.asStateFlow()

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    private var connectionJob: Job? = null
    private var sensorLoopJob: Job? = null

    fun start() {
        logger.i(LogCategory.APP, "EasyTouch Open Desktop initialized (${System.getProperty("os.name")})")
        cloudTransport.onAsyncStatusReceived = { st -> onNewStatus(st) }
        bleBridge.startIfAvailable()

        storage.activeThermostat()?.let { active ->
            _rawStatus.value = active.lastStatus
            _zoneConfigs.value = active.cachedConfigs
            connectActiveThermostat()
        }

        // Periodic virtual control + drift evaluation every 10s
        sensorLoopJob = scope.launch {
            while (isActive) {
                delay(10_000L)
                evaluateSmartFeatures()
            }
        }
    }

    fun showBanner(msg: String) {
        _bannerMessage.value = msg
    }

    fun clearBanner() {
        _bannerMessage.value = null
    }

    fun cloudAccountEmail(): String? = storage.getCloudCredentials()?.email

    fun selectThermostat(id: String) {
        storage.updatePreferences { it.copy(activeThermostatId = id, activeZoneId = 0) }
        val dev = storage.activeThermostat()
        _rawStatus.value = dev?.lastStatus
        _zoneConfigs.value = dev?.cachedConfigs.orEmpty()
        _extraDataByZone.value = emptyMap()
        cycleTracker.reset()
        virtualZoneController.reset()
        driftMonitor.reset()
        connectActiveThermostat()
    }

    fun selectZone(zoneId: Int) {
        storage.updatePreferences { it.copy(activeZoneId = zoneId) }
    }

    fun connectActiveThermostat() {
        connectionJob?.cancel()
        val dev = storage.activeThermostat() ?: run {
            _activeTransport.value = DesktopActiveTransport.NONE
            return
        }
        connectionJob = scope.launch(Dispatchers.IO) {
            // Brief grace wait on launch if BLE bridge is still probing Python/bleak
            var waitChecks = 0
            while (bleAvailability.value is DesktopBleAvailability.Checking && waitChecks < 15) {
                delay(200L)
                waitChecks++
            }

            while (isActive) {
                val currentDev = storage.activeThermostat() ?: break
                if (currentDev.id != dev.id) break
                val pref = preferences.value.transportPreference

                val bleReady = bleAvailability.value is DesktopBleAvailability.Ready &&
                    !currentDev.bleMac.isNullOrBlank() &&
                    pref != TransportPreference.CLOUD_ONLY

                var usedBle = false
                if (bleReady) {
                    if (!bleBridge.connected.value) {
                        val mac = currentDev.bleMac!!
                        val passcode = storage.getBlePasscode(mac)
                        logger.i(LogCategory.ARBITER, "Trying Desktop BLE connect to $mac")
                        val ok = bleBridge.connect(
                            mac = mac,
                            passcode = passcode,
                            preferNoResponse = currentDev.preferNoResponseWrite,
                            prefix = currentDev.modelPrefix,
                        )
                        if (ok) {
                            _activeTransport.value = DesktopActiveTransport.BLE
                            usedBle = true
                            fetchConfigsViaBle(currentDev)
                        } else if (bleBridge.authFailed.value) {
                            showBanner("BLE passcode rejected — update passcode in Devices tab.")
                        }
                    } else {
                        _activeTransport.value = DesktopActiveTransport.BLE
                        usedBle = true
                    }

                    if (usedBle) {
                        val st = bleBridge.fetchStatus(storage.getCloudCredentials()?.canonicalEmail)
                        if (st != null) {
                            onNewStatus(st)
                            evaluateSmartFeatures()
                        } else {
                            bleBridge.disconnect()
                            usedBle = false
                        }
                    }
                }

                if (!usedBle && pref != TransportPreference.BLE_ONLY) {
                    val creds = storage.getCloudCredentials()
                    val topic = currentDev.cloudTopic
                    if (creds != null && !topic.isNullOrBlank()) {
                        val ok = cloudTransport.connect(
                            certPem = creds.certPem,
                            keyPem = creds.keyPem,
                            topic = topic,
                            canonicalEmail = creds.canonicalEmail,
                            knownModelPrefix = currentDev.modelPrefix,
                        )
                        if (ok) {
                            _activeTransport.value = DesktopActiveTransport.CLOUD
                            if (_zoneConfigs.value.isEmpty()) {
                                val cfgs = cloudTransport.fetchZoneConfigs()
                                if (cfgs.isNotEmpty()) {
                                    _zoneConfigs.value = cfgs
                                    storage.updateThermostat(currentDev.id) { it.copy(cachedConfigs = cfgs) }
                                }
                            }
                            val st = cloudTransport.fetchStatus()
                            if (st != null) {
                                onNewStatus(st)
                                evaluateSmartFeatures()
                            }
                        } else {
                            _activeTransport.value = DesktopActiveTransport.NONE
                        }
                    } else {
                        _activeTransport.value = DesktopActiveTransport.NONE
                    }
                }

                val intervalSec = when (_activeTransport.value) {
                    DesktopActiveTransport.BLE -> preferences.value.blePollSeconds.coerceIn(3, 60)
                    DesktopActiveTransport.CLOUD -> preferences.value.cloudPollSeconds.coerceIn(10, 120)
                    DesktopActiveTransport.NONE -> 10
                }
                delay(intervalSec * 1_000L)
            }
        }
    }

    private suspend fun fetchConfigsViaBle(dev: SavedThermostat) {
        if (_zoneConfigs.value.isNotEmpty()) return
        val cfgs = bleBridge.fetchZoneConfigs()
        if (cfgs.isNotEmpty()) {
            _zoneConfigs.value = cfgs
            storage.updateThermostat(dev.id) { it.copy(cachedConfigs = cfgs) }
        }
    }

    private fun onNewStatus(st: ThermostatStatus) {
        if (coalescer.shouldIgnoreStaleStatus()) return
        _rawStatus.value = st
        cycleTracker.record(st)
        _zoneOatSnapshots.value = oatTracker.recordStatus(
            status = st,
            config = preferences.value.oatAirflowConfig,
            activeSweepZoneId = oatSweepCoordinator.activeZoneId,
            activeSweepRemainingSec = oatSweepCoordinator.remainingSeconds(),
        )
        storage.activeThermostat()?.let { active ->
            storage.updateThermostat(active.id) {
                it.copy(
                    serial = st.serial.ifBlank { it.serial },
                    modelPrefix = st.modelPrefix.ifBlank { it.modelPrefix },
                    lastStatus = st,
                )
            }
        }
    }

    private suspend fun dispatchChangeJson(json: String): Boolean {
        return when (_activeTransport.value) {
            DesktopActiveTransport.BLE -> {
                val ok = bleBridge.sendChangeJson(json)
                if (ok) {
                    delay(400L)
                    bleBridge.fetchStatus(storage.getCloudCredentials()?.canonicalEmail)?.let {
                        _rawStatus.value = it
                        cycleTracker.record(it)
                    }
                }
                ok
            }
            DesktopActiveTransport.CLOUD -> cloudTransport.sendChangeJson(json)
            DesktopActiveTransport.NONE -> {
                showBanner("Thermostat offline — sign in to Cloud or connect BLE in Devices.")
                false
            }
        }
    }

    private fun enqueueChange(zoneId: Int, changes: Map<String, Any>, immediate: Boolean = false) {
        coalescer.enqueue(zoneId, changes, immediate)
        _optimisticTick.value = System.nanoTime()
    }

    fun setSystemPower(on: Boolean) = enqueueChange(0, mapOf("power" to if (on) 1 else 0), immediate = true)
    fun setAwayMode(away: Boolean) = enqueueChange(0, mapOf("hA" to if (away) 1 else 0), immediate = true)
    fun setScheduleEnabled(enabled: Boolean) {
        scope.launch(Dispatchers.IO) {
            dispatchChangeJson(EasyTouchCodec.buildScheduleToggle(enabled))
        }
    }

    fun setMode(zoneId: Int, mode: EasyTouchMode) {
        enqueueChange(zoneId, mapOf("mode" to mode.code), immediate = true)
    }

    fun adjustCoolSp(zoneId: Int, delta: Int) {
        val z = liveStatus.value?.zones?.get(zoneId) ?: return
        val cfg = configFor(zoneId)
        val next = (z.coolSp + delta).coerceIn(cfg.minCoolF, cfg.maxCoolF)
        enqueueChange(zoneId, mapOf("cool_sp" to next))
    }

    fun adjustHeatSp(zoneId: Int, delta: Int) {
        val z = liveStatus.value?.zones?.get(zoneId) ?: return
        val cfg = configFor(zoneId)
        val next = (z.heatSp + delta).coerceIn(cfg.minHeatF, cfg.maxHeatF)
        enqueueChange(zoneId, mapOf("heat_sp" to next))
    }

    fun adjustDrySp(zoneId: Int, delta: Int) {
        val z = liveStatus.value?.zones?.get(zoneId) ?: return
        val cfg = configFor(zoneId)
        val next = (z.drySp + delta).coerceIn(cfg.minCoolF, cfg.maxCoolF)
        enqueueChange(zoneId, mapOf("dry_sp" to next))
    }

    fun adjustAutoSp(zoneId: Int, heatDelta: Int = 0, coolDelta: Int = 0) {
        val z = liveStatus.value?.zones?.get(zoneId) ?: return
        val cfg = configFor(zoneId)
        val deadband = preferences.value.autoModeDeadbandF.coerceIn(1, 10)
        var nextHeat = (z.autoHeatSp + heatDelta).coerceIn(cfg.minHeatF, cfg.maxHeatF)
        var nextCool = (z.autoCoolSp + coolDelta).coerceIn(cfg.minCoolF, cfg.maxCoolF)
        if (nextCool - nextHeat < deadband) {
            if (heatDelta != 0) {
                nextCool = (nextHeat + deadband).coerceAtMost(cfg.maxCoolF)
                nextHeat = (nextCool - deadband).coerceAtLeast(cfg.minHeatF)
            } else {
                nextHeat = (nextCool - deadband).coerceAtLeast(cfg.minHeatF)
                nextCool = (nextHeat + deadband).coerceAtMost(cfg.maxCoolF)
            }
        }
        enqueueChange(zoneId, mapOf("autoHeat_sp" to nextHeat, "autoCool_sp" to nextCool))
    }

    fun setFanRaw(zoneId: Int, fanKey: String, rawValue: Int) {
        val z = liveStatus.value?.zones?.get(zoneId)
        val changes = if (z != null) {
            val active = storage.activeThermostat()
            val prefix = liveStatus.value?.modelPrefix?.ifBlank { active?.modelPrefix.orEmpty() }.orEmpty()
            dev.easytouch.rv.protocol.FanEncoding.buildFanChanges(z.modeNum, configFor(zoneId), prefix, rawValue)
        } else {
            mapOf(fanKey to dev.easytouch.rv.protocol.FanEncoding.sanitizeForWrite(rawValue))
        }
        if (changes.isNotEmpty()) {
            enqueueChange(zoneId, changes, immediate = true)
        }
    }

    fun configFor(zoneId: Int): ZoneConfig {
        val active = storage.activeThermostat()
        val prefix = liveStatus.value?.modelPrefix?.ifBlank { active?.modelPrefix.orEmpty() }
            ?: active?.modelPrefix.orEmpty()
        return _zoneConfigs.value[zoneId]
            ?: active?.cachedConfigs?.get(zoneId)
            ?: ZoneConfig.fallbackFor(zoneId, prefix)
    }

    // ── Cloud Auth & Device Setup ───────────────────────────────────────────

    fun signInCloud(email: String, password: String) {
        if (email.isBlank() || password.isBlank()) {
            _cloudError.value = "Enter your Micro-Air account email and password."
            return
        }
        scope.launch(Dispatchers.IO) {
            _cloudSignInBusy.value = true
            _cloudError.value = null
            try {
                val existing = storage.getCloudCredentials()
                val sameUser = existing != null && existing.email.equals(email.trim(), ignoreCase = true)
                val result = awsClient.signInAndProvision(
                    email = email.trim(),
                    password = password,
                    existingCertPem = if (sameUser) existing.certPem else "",
                    existingKeyPem = if (sameUser) existing.keyPem else "",
                    existingCertId = if (sameUser) existing.certId else "",
                )
                storage.setCloudCredentials(result.credentialsRecord)
                var firstId: String? = null
                for (d in result.devices) {
                    val saved = SavedThermostat(
                        id = "cloud:${d.serial}",
                        displayName = d.name,
                        serial = d.serial,
                        modelPrefix = d.modelPrefix,
                        controlType = d.controlType,
                        cloudTopic = d.topic,
                    )
                    storage.upsertThermostat(saved, makeActive = firstId == null && storage.activeThermostat() == null)
                    if (firstId == null) firstId = saved.id
                }
                showBanner("Signed in — synced ${result.devices.size} thermostat(s) with persistent mTLS cert.")
                connectActiveThermostat()
            } catch (t: Throwable) {
                logger.e(LogCategory.CLOUD, "Cloud sign-in failed: ${t.message}")
                _cloudError.value = t.message ?: "Cloud sign-in failed"
            } finally {
                _cloudSignInBusy.value = false
            }
        }
    }

    fun signOutCloud() {
        scope.launch(Dispatchers.IO) {
            cloudTransport.disconnect()
            storage.setCloudCredentials(null)
            showBanner("Signed out of Micro-Air Cloud.")
            connectActiveThermostat()
        }
    }

    fun scanBleThermostats() {
        scope.launch(Dispatchers.IO) {
            _isScanningBle.value = true
            try {
                val found = bleBridge.scanThermostats(timeoutSec = 6)
                _discoveredBle.value = found
                if (found.isEmpty()) showBanner("No EasyTouch BLE thermostats found nearby.")
            } finally {
                _isScanningBle.value = false
            }
        }
    }

    fun addBleThermostat(dev: DesktopDiscoveredBle, passcode: String) {
        if (passcode.isNotBlank()) {
            storage.setBlePasscode(dev.mac, passcode)
        }
        storage.upsertThermostat(
            SavedThermostat(
                id = dev.mac.uppercase(),
                displayName = dev.name.ifBlank { "EasyTouch ${dev.serial}" },
                bleMac = dev.mac.uppercase(),
                bleAdvertisedName = dev.name,
                serial = dev.serial,
                modelPrefix = dev.modelPrefix,
            ),
            makeActive = true,
        )
        showBanner("Added ${dev.name} — connecting via local BLE.")
        connectActiveThermostat()
    }

    fun saveBlePasscode(mac: String, passcode: String) {
        storage.setBlePasscode(mac, passcode)
        showBanner("Saved BLE passcode for $mac — reconnecting.")
        connectActiveThermostat()
    }

    fun removeThermostat(id: String) {
        storage.removeThermostat(id)
        connectActiveThermostat()
    }

    // ── Smart Features: BT Env Sensors, Virtual Control, Auto Heat, Drift ───

    fun toggleSensorScan() {
        if (sensorScanActive.value) bleBridge.stopSensorScan() else bleBridge.startSensorScan()
    }

    fun assignSensor(sensor: AssignedBtSensor) {
        storage.updatePreferences { prefs ->
            val filtered = prefs.assignedSensors.filterNot { it.mac.equals(sensor.mac, ignoreCase = true) }
            prefs.copy(assignedSensors = filtered + sensor)
        }
        scope.launch(Dispatchers.IO) { evaluateSmartFeatures() }
    }

    fun removeAssignedSensor(mac: String) {
        storage.updatePreferences { prefs ->
            prefs.copy(assignedSensors = prefs.assignedSensors.filterNot { it.mac.equals(mac, ignoreCase = true) })
        }
        scope.launch(Dispatchers.IO) { evaluateSmartFeatures() }
    }

    fun updateVirtualControl(zoneId: Int, cfg: ZoneVirtualControlConfig) {
        val active = storage.activeThermostat() ?: return
        storage.updateThermostat(active.id) { dev ->
            dev.copy(zoneVirtualControl = dev.zoneVirtualControl + (zoneId to cfg))
        }
        if (!cfg.enabled) virtualZoneController.reset(zoneId)
        scope.launch(Dispatchers.IO) { evaluateSmartFeatures() }
    }

    fun updateDriftAlertConfig(cfg: DriftAlertConfig) {
        storage.updatePreferences { it.copy(driftAlertConfig = cfg) }
        scope.launch(Dispatchers.IO) { evaluateSmartFeatures() }
    }

    fun dismissAlert(alertId: String) {
        driftMonitor.dismiss(alertId)
        _activeAlerts.value = _activeAlerts.value.filterNot { it.id == alertId }
    }

    fun updateOatAirflowConfig(transform: (OatAirflowConfig) -> OatAirflowConfig) {
        storage.updatePreferences { it.copy(oatAirflowConfig = transform(it.oatAirflowConfig)) }
        scope.launch(Dispatchers.IO) { evaluateSmartFeatures() }
    }

    fun triggerOatFanSweep(zoneId: Int) {
        oatSweepCoordinator.requestSweep(zoneId)
        showBanner("Sweeping Zone ${zoneId + 1} fan to flush stagnant OAT air…")
        scope.launch(Dispatchers.IO) { evaluateSmartFeatures() }
    }

    fun triggerOatFanSweepAll() {
        val status = liveStatus.value ?: return
        oatSweepCoordinator.requestSweepAll(status.sortedZoneIds)
        showBanner("Queued sequential fan sweep across measured zones…")
        scope.launch(Dispatchers.IO) { evaluateSmartFeatures() }
    }

    fun cancelOatFanSweep() {
        val restore = oatSweepCoordinator.cancelActive()
        if (restore != null) {
            enqueueChange(restore.zoneId, restore.changes, immediate = true)
            showBanner("Canceled OAT fan sweep on Zone ${restore.zoneId + 1}; restored prior mode.")
        }
        scope.launch(Dispatchers.IO) { evaluateSmartFeatures() }
    }

    private suspend fun evaluateSmartFeatures() {
        val active = storage.activeThermostat() ?: return
        val status = liveStatus.value ?: return
        val prefs = preferences.value
        val readingsMap = sensorReadings.value
        val now = System.currentTimeMillis()
        val staleMs = prefs.driftAlertConfig.staleSensorMinutes.coerceIn(1, 60) * 60_000L
        val oatCfg = prefs.oatAirflowConfig

        // Exterior BT sensor overrides thermostat OAT if fresh (no fan sweep needed)
        val exteriorBtTemps = prefs.assignedSensors
            .filter { it.role == SensorRole.EXTERIOR }
            .mapNotNull { assigned ->
                val r = readingsMap[assigned.mac.uppercase()] ?: return@mapNotNull null
                if ((now - r.timestampMs) > staleMs) return@mapNotNull null
                r.tempF?.plus(assigned.tempOffsetF)
            }
        val btExteriorTempF: Double? = exteriorBtTemps.takeIf { it.isNotEmpty() }?.average()

        // Tick per-zone OAT fan sweep state machine
        val modelPrefix = status.modelPrefix.ifBlank { active.modelPrefix }
        if (_activeTransport.value != DesktopActiveTransport.NONE) {
            val action = oatSweepCoordinator.tick(
                status = status,
                zoneConfigs = _zoneConfigs.value,
                modelPrefix = modelPrefix,
                oatSnapshots = _zoneOatSnapshots.value,
                config = oatCfg,
                hasBtExterior = btExteriorTempF != null,
            )
            when (action) {
                is OatSweepAction.StartSweep -> {
                    logger.i(LogCategory.ARBITER, "Starting ${action.durationSec}s OAT fan sweep on Z${action.zoneId + 1}")
                    enqueueChange(action.zoneId, action.changes, immediate = true)
                }
                is OatSweepAction.RestoreAfterSweep -> {
                    logger.i(LogCategory.ARBITER, "Completed OAT fan sweep on Z${action.zoneId + 1} (${action.capturedOatF}°F); restoring mode")
                    enqueueChange(action.zoneId, action.changes, immediate = true)
                }
                is OatSweepAction.AbortedByUser -> {
                    logger.i(LogCategory.ARBITER, "OAT fan sweep on Z${action.zoneId + 1} yielded to manual change")
                }
                is OatSweepAction.SkippedAlreadyActive -> {
                    logger.i(LogCategory.ARBITER, action.reason)
                    showBanner(action.reason)
                }
                null -> Unit
            }
        }

        val activeSweepZ = oatSweepCoordinator.activeZoneId
        val sweepRem = oatSweepCoordinator.remainingSeconds()
        _zoneOatSnapshots.value = oatTracker.snapshots(oatCfg, activeSweepZ, sweepRem)

        val nextResolvedOutdoor = linkedMapOf<Int, ResolvedOutdoorTemp>()
        val nextSnapshots = linkedMapOf<Int, VirtualZoneSnapshot>()
        val nextAutoDecisions = linkedMapOf<Int, AutoHeatDecision>()
        val allAlerts = mutableListOf<ClimateAlert>()

        for ((zoneId, zone) in status.zones) {
            val resolvedOutdoor = oatTracker.resolveForZone(
                zoneId = zoneId,
                status = status,
                btExteriorTempF = btExteriorTempF,
                config = oatCfg,
                activeSweepZoneId = activeSweepZ,
                activeSweepRemainingSec = sweepRem,
            )
            nextResolvedOutdoor[zoneId] = resolvedOutdoor

            val zCfg = configFor(zoneId)
            val vCfg = active.virtualControlFor(zoneId)
            val assignedForZone = prefs.assignedSensors.filter {
                it.role == SensorRole.ZONE_CONTROL && it.zoneId == zoneId
            }
            val zoneReadings = assignedForZone.mapNotNull { a ->
                val raw = readingsMap[a.mac.uppercase()] ?: return@mapNotNull null
                raw.copy(tempF = raw.tempF?.plus(a.tempOffsetF))
            }

            val vOut = virtualZoneController.evaluate(
                zone = zone,
                zoneConfig = zCfg,
                modelPrefix = modelPrefix,
                virtualCfg = vCfg,
                zoneReadings = zoneReadings,
                exteriorTempF = resolvedOutdoor.tempF,
                staleTimeoutMs = staleMs,
                exteriorOatStagnant = resolvedOutdoor.isStagnant,
            )
            nextSnapshots[zoneId] = vOut.snapshot
            if (vOut.changesToSend.isNotEmpty() && _activeTransport.value != DesktopActiveTransport.NONE) {
                enqueueChange(zoneId, vOut.changesToSend, immediate = true)
            }

            val cutoffCfg = active.autoHeatCutoffFor(zoneId)
            val heatDecision = autoHeatController.evaluate(
                status = status,
                zone = zone,
                zoneConfig = zCfg,
                cutoffConfig = cutoffCfg,
                furnaceProfile = active.furnaceProfileFor(zoneId),
                outdoorReading = resolvedOutdoor,
            )
            if (heatDecision != null) {
                nextAutoDecisions[zoneId] = heatDecision
                val recMode = heatDecision.recommendedModeCode
                if (recMode != null && _activeTransport.value != DesktopActiveTransport.NONE) {
                    enqueueChange(zoneId, mapOf("mode" to recMode), immediate = true)
                }
            }

            val measuredTemp = vOut.snapshot.remoteTempF ?: zone.insideTempF.toDouble()
            val targetTemp: Double? = when {
                vCfg.enabled -> when (zone.mode?.category) {
                    ModeCategory.AUTO -> ((vCfg.targetAutoHeatF + vCfg.targetAutoCoolF) / 2.0)
                    else -> vCfg.targetTempF.toDouble()
                }
                else -> zone.activeSingleSetpoint()?.toDouble()
            }
            allAlerts += driftMonitor.evaluateZone(
                zone = zone,
                zoneName = active.zoneLabel(zoneId),
                systemPower = status.systemPower,
                measuredTempF = measuredTemp,
                measuredHumidity = vOut.snapshot.remoteHumidity,
                co2Ppm = vOut.snapshot.co2Ppm,
                radonBqM3 = vOut.snapshot.radonBqM3,
                targetTempF = targetTemp,
                sensorStale = vCfg.enabled && vOut.snapshot.isStale,
                config = prefs.driftAlertConfig,
            )
        }

        _resolvedOutdoorByZone.value = nextResolvedOutdoor
        _virtualSnapshots.value = nextSnapshots
        _autoHeatDecisions.value = nextAutoDecisions
        _activeAlerts.value = allAlerts
    }

    // ── Fuel Profiles, Tools & Diagnostics ──────────────────────────────────

    fun updateDefaultFurnaceProfile(profile: FurnaceProfile) {
        val active = storage.activeThermostat() ?: return
        storage.updateThermostat(active.id) { it.copy(defaultFurnaceProfile = profile) }
    }

    fun updateZoneFurnaceProfile(zoneId: Int, profile: FurnaceProfile?) {
        val active = storage.activeThermostat() ?: return
        storage.updateThermostat(active.id) { dev ->
            val next = dev.zoneFurnaceProfiles.toMutableMap()
            if (profile == null) next.remove(zoneId) else next[zoneId] = profile
            dev.copy(zoneFurnaceProfiles = next)
        }
    }

    fun updateAutoHeatCutoff(zoneId: Int, cfg: AutoHeatCutoffConfig) {
        val active = storage.activeThermostat() ?: return
        storage.updateThermostat(active.id) { dev ->
            dev.copy(zoneAutoHeatCutoff = dev.zoneAutoHeatCutoff + (zoneId to cfg))
        }
        autoHeatController.clearDwell(zoneId)
        scope.launch(Dispatchers.IO) { evaluateSmartFeatures() }
    }

    fun renameZone(zoneId: Int, newName: String) {
        val active = storage.activeThermostat() ?: return
        storage.updateThermostat(active.id) { dev ->
            val next = dev.customZoneNames.toMutableMap()
            if (newName.isBlank()) next.remove(zoneId) else next[zoneId] = newName.trim()
            dev.copy(customZoneNames = next)
        }
    }

    fun updatePreferences(transform: (AppPreferences) -> AppPreferences) {
        val prevTransport = preferences.value.transportPreference
        storage.updatePreferences(transform)
        if (preferences.value.transportPreference != prevTransport) {
            connectActiveThermostat()
        }
    }

    fun refreshExtraData(zoneId: Int) {
        scope.launch(Dispatchers.IO) {
            val extra = when (_activeTransport.value) {
                DesktopActiveTransport.BLE -> bleBridge.fetchExtraData(zoneId)
                DesktopActiveTransport.CLOUD -> cloudTransport.fetchExtraData(zoneId)
                DesktopActiveTransport.NONE -> null
            }
            if (extra != null) {
                _extraDataByZone.value = _extraDataByZone.value + (zoneId to extra)
                _zoneOatSnapshots.value = oatTracker.recordExtraData(
                    extra = extra,
                    config = preferences.value.oatAirflowConfig,
                    activeSweepZoneId = oatSweepCoordinator.activeZoneId,
                    activeSweepRemainingSec = oatSweepCoordinator.remainingSeconds(),
                )
                showBanner("Refreshed roof-unit ExtraData for Zone ${zoneId + 1}.")
            } else {
                showBanner("No ExtraData returned for Zone ${zoneId + 1}.")
            }
        }
    }

    fun refreshStatusNow() {
        scope.launch(Dispatchers.IO) {
            val st = when (_activeTransport.value) {
                DesktopActiveTransport.BLE -> bleBridge.fetchStatus(storage.getCloudCredentials()?.canonicalEmail)
                DesktopActiveTransport.CLOUD -> cloudTransport.fetchStatus()
                DesktopActiveTransport.NONE -> null
            }
            if (st != null) {
                _rawStatus.value = st
                cycleTracker.record(st)
                evaluateSmartFeatures()
            } else {
                connectActiveThermostat()
            }
        }
    }

    fun syncClockNow() {
        refreshStatusNow()
        showBanner("Requested live status & clock sync.")
    }

    fun rebootThermostat() {
        scope.launch(Dispatchers.IO) {
            val ok = dispatchChangeJson(EasyTouchCodec.buildReboot())
            showBanner(if (ok) "Sent reboot command to thermostat." else "Reboot command failed (offline).")
        }
    }

    fun calibrateTouchscreen() {
        scope.launch(Dispatchers.IO) {
            val ok = dispatchChangeJson(EasyTouchCodec.buildCalibrate())
            showBanner(if (ok) "Triggered touchscreen calibration on wall unit." else "Calibration failed (offline).")
        }
    }

    fun clearLogs() = logger.clear()
    fun exportLogsText(): String = logger.exportPlainText()

    fun shutdown() {
        connectionJob?.cancel()
        sensorLoopJob?.cancel()
        bleBridge.shutdown()
        runCatching {
            kotlinx.coroutines.runBlocking { cloudTransport.disconnect() }
        }
        scope.cancel()
    }
}
