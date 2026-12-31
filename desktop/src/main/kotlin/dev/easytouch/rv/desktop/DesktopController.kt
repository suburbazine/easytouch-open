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
import dev.easytouch.rv.sensors.SensorAutomationController
import dev.easytouch.rv.sensors.SensorAutomationRule
import dev.easytouch.rv.sensors.SensorAutomationRuleStatus
import dev.easytouch.rv.sensors.SensorRole
import dev.easytouch.rv.sensors.VirtualZoneController
import dev.easytouch.rv.sensors.VirtualZoneSnapshot
import dev.easytouch.rv.sensors.ZoneAutomationLock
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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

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
    private val sensorAutomationController = SensorAutomationController()
    private val driftMonitor = ZoneDriftMonitor()
    private val oatTracker = OatAirflowTracker()
    private val oatSweepCoordinator = OatFanSweepCoordinator()

    private val reconnectMutex = Mutex()
    private val evalMutex = Mutex()
    private val evalPending = AtomicBoolean(false)
    private val dismissedAlertIds = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var activeCloudTopic: String? = null
    @Volatile private var activeConnectionStartedAtMs: Long? = null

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

    private val _cloudSignedInEmail = MutableStateFlow<String?>(storage.getCloudCredentials()?.email)
    val cloudSignedInEmail: StateFlow<String?> = _cloudSignedInEmail.asStateFlow()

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

    private val _automationStatuses = MutableStateFlow<List<SensorAutomationRuleStatus>>(emptyList())
    val automationStatuses: StateFlow<List<SensorAutomationRuleStatus>> = _automationStatuses.asStateFlow()

    private val _zoneAutomationLocks = MutableStateFlow<Map<Int, ZoneAutomationLock>>(emptyMap())
    val zoneAutomationLocks: StateFlow<Map<Int, ZoneAutomationLock>> = _zoneAutomationLocks.asStateFlow()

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
        storage.onError = { msg -> logger.e(LogCategory.APP, msg) }
        logger.i(LogCategory.APP, "EasyTouch Open Desktop initialized (${System.getProperty("os.name")})")
        _cloudSignedInEmail.value = storage.getCloudCredentials()?.email
        cloudTransport.onAsyncStatusReceived = { st ->
            val active = storage.activeThermostat()
            val pref = preferences.value.transportPreference
            if (active != null &&
                !active.cloudTopic.isNullOrBlank() &&
                active.cloudTopic == activeCloudTopic &&
                pref != TransportPreference.BLE_ONLY &&
                _activeTransport.value == DesktopActiveTransport.CLOUD
            ) {
                onNewStatus(st, expectedDeviceId = active.id)
                requestEvaluateSmartFeatures()
            }
        }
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

    fun cloudAccountEmail(): String? = _cloudSignedInEmail.value

    private fun currentEffectiveStatus(): ThermostatStatus? =
        coalescer.applyOptimisticOverlay(_rawStatus.value)

    private fun setActiveTransport(next: DesktopActiveTransport) {
        if (next != DesktopActiveTransport.NONE) {
            if (activeConnectionStartedAtMs == null) {
                activeConnectionStartedAtMs = System.currentTimeMillis()
            }
        } else {
            activeConnectionStartedAtMs = null
        }
        _activeTransport.value = next
    }

    private fun resetPerThermostatUiState(dev: SavedThermostat?) {
        coalescer.cancelAll()
        _rawStatus.value = dev?.lastStatus
        _zoneConfigs.value = dev?.cachedConfigs.orEmpty()
        _extraDataByZone.value = emptyMap()
        _autoHeatDecisions.value = emptyMap()
        _virtualSnapshots.value = emptyMap()
        _automationStatuses.value = emptyList()
        _zoneAutomationLocks.value = emptyMap()
        _activeAlerts.value = emptyList()
        _zoneOatSnapshots.value = emptyMap()
        _resolvedOutdoorByZone.value = emptyMap()
        dismissedAlertIds.clear()
        activeConnectionStartedAtMs = null
        cycleTracker.reset()
        sensorAutomationController.reset()
        oatTracker.reset()
        oatSweepCoordinator.reset()
    }

    fun selectThermostat(id: String) {
        storage.updatePreferences { it.copy(activeThermostatId = id, activeZoneId = 0) }
        val dev = storage.activeThermostat()
        resetPerThermostatUiState(dev)
        connectActiveThermostat(resetSmartControllers = true)
    }

    fun selectZone(zoneId: Int) {
        storage.updatePreferences { it.copy(activeZoneId = zoneId) }
    }

    fun connectActiveThermostat(
        forceBleReconnect: Boolean = false,
        resetSmartControllers: Boolean = false,
    ) {
        scope.launch(Dispatchers.IO) {
            reconnectActiveThermostatLocked(
                forceBleReconnect = forceBleReconnect,
                resetSmartControllers = resetSmartControllers,
            )
        }
    }

    private suspend fun reconnectActiveThermostatLocked(
        forceBleReconnect: Boolean,
        resetSmartControllers: Boolean,
    ) {
        reconnectMutex.withLock {
            // Cancel pending edits and wait for any previous supervisor loop to fully stop
            coalescer.cancelAll()
            val prevJob = connectionJob
            connectionJob = null
            prevJob?.cancelAndJoin()

            if (resetSmartControllers) {
                evalMutex.withLock {
                    autoHeatController.reset()
                    virtualZoneController.reset()
                    sensorAutomationController.reset()
                    driftMonitor.reset()
                    oatTracker.reset()
                    oatSweepCoordinator.reset()
                }
            }

            val dev = storage.activeThermostat()
            val pref = preferences.value.transportPreference

            if (dev == null) {
                if (bleBridge.connected.value || bleBridge.connectedMac != null) {
                    bleBridge.disconnect()
                }
                if (activeCloudTopic != null || cloudTransport.state.value !is CloudConnectionState.Disconnected) {
                    cloudTransport.disconnect()
                    activeCloudTopic = null
                }
                setActiveTransport(DesktopActiveTransport.NONE)
                return@withLock
            }

            val targetMac = dev.bleMac?.uppercase()
            val currentBleMac = bleBridge.connectedMac?.uppercase()
            val bleDisallowed = pref == TransportPreference.CLOUD_ONLY || targetMac.isNullOrBlank()
            val bleMacChanged = currentBleMac != null && currentBleMac != targetMac
            if (bleDisallowed || bleMacChanged || forceBleReconnect) {
                if (bleBridge.connected.value || currentBleMac != null) {
                    bleBridge.disconnect()
                }
            }

            val targetTopic = dev.cloudTopic
            val creds = storage.getCloudCredentials()
            val cloudDisallowed = pref == TransportPreference.BLE_ONLY || targetTopic.isNullOrBlank() || creds == null
            val cloudTopicChanged = activeCloudTopic != null && activeCloudTopic != targetTopic
            if (cloudDisallowed || cloudTopicChanged) {
                cloudTransport.disconnect()
                activeCloudTopic = null
            }

            if (_activeTransport.value == DesktopActiveTransport.BLE && !bleBridge.connected.value) {
                setActiveTransport(DesktopActiveTransport.NONE)
            }
            if (_activeTransport.value == DesktopActiveTransport.CLOUD && activeCloudTopic == null) {
                setActiveTransport(DesktopActiveTransport.NONE)
            }

            connectionJob = scope.launch(Dispatchers.IO) {
                runConnectionSupervisor(dev.id)
            }
        }
    }

    private suspend fun CoroutineScope.runConnectionSupervisor(expectedDevId: String) {
        // Brief grace wait on launch if BLE bridge is still probing Python/bleak
        var waitChecks = 0
        while (isActive && bleAvailability.value is DesktopBleAvailability.Checking && waitChecks < 15) {
            delay(200L)
            waitChecks++
        }

        while (isActive) {
            val currentDev = storage.activeThermostat() ?: break
            if (currentDev.id != expectedDevId) break
            val pref = preferences.value.transportPreference
            val targetMac = currentDev.bleMac?.uppercase()

            val bleReady = bleAvailability.value is DesktopBleAvailability.Ready &&
                !targetMac.isNullOrBlank() &&
                pref != TransportPreference.CLOUD_ONLY

            if (!bleReady && (bleBridge.connected.value || bleBridge.connectedMac != null)) {
                bleBridge.disconnect()
            }

            var usedBle = false
            if (bleReady && targetMac != null) {
                if (bleBridge.connected.value && bleBridge.connectedMac?.uppercase() != targetMac) {
                    bleBridge.disconnect()
                }
                if (!bleBridge.connected.value) {
                    val mac = targetMac
                    val passcode = storage.getBlePasscode(mac)
                    logger.i(LogCategory.ARBITER, "Trying Desktop BLE connect to $mac")
                    val ok = bleBridge.connect(
                        mac = mac,
                        passcode = passcode,
                        preferNoResponse = currentDev.preferNoResponseWrite,
                        prefix = currentDev.modelPrefix,
                    )
                    if (ok) {
                        // Release cloud MQTT connection whenever local BLE takes over (AUTO mode)
                        if (activeCloudTopic != null || cloudTransport.state.value !is CloudConnectionState.Disconnected) {
                            cloudTransport.disconnect()
                            activeCloudTopic = null
                        }
                        setActiveTransport(DesktopActiveTransport.BLE)
                        usedBle = true
                        fetchConfigsViaBle(currentDev)
                    } else if (bleBridge.authFailed.value) {
                        showBanner("BLE passcode rejected — update passcode in Devices tab.")
                    }
                } else {
                    if (activeCloudTopic != null || cloudTransport.state.value !is CloudConnectionState.Disconnected) {
                        cloudTransport.disconnect()
                        activeCloudTopic = null
                    }
                    setActiveTransport(DesktopActiveTransport.BLE)
                    usedBle = true
                }

                if (usedBle) {
                    val st = bleBridge.fetchStatus(storage.getCloudCredentials()?.canonicalEmail)
                    if (st != null) {
                        onNewStatus(st, expectedDeviceId = expectedDevId)
                        evaluateSmartFeatures()
                    } else {
                        bleBridge.disconnect()
                        usedBle = false
                        if (_activeTransport.value == DesktopActiveTransport.BLE) {
                            setActiveTransport(DesktopActiveTransport.NONE)
                        }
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
                        activeCloudTopic = topic
                        setActiveTransport(DesktopActiveTransport.CLOUD)
                        if (_zoneConfigs.value.isEmpty()) {
                            val cfgs = cloudTransport.fetchZoneConfigs()
                            if (cfgs.isNotEmpty() && storage.activeThermostat()?.id == expectedDevId) {
                                _zoneConfigs.value = cfgs
                                storage.updateThermostat(currentDev.id) { it.copy(cachedConfigs = cfgs) }
                            }
                        }
                        val st = cloudTransport.fetchStatus()
                        if (st != null) {
                            onNewStatus(st, expectedDeviceId = expectedDevId)
                            evaluateSmartFeatures()
                        }
                    } else {
                        setActiveTransport(DesktopActiveTransport.NONE)
                    }
                } else {
                    if (activeCloudTopic != null) {
                        cloudTransport.disconnect()
                        activeCloudTopic = null
                    }
                    setActiveTransport(DesktopActiveTransport.NONE)
                }
            } else if (!usedBle && pref == TransportPreference.BLE_ONLY) {
                if (activeCloudTopic != null) {
                    cloudTransport.disconnect()
                    activeCloudTopic = null
                }
                setActiveTransport(DesktopActiveTransport.NONE)
            }

            val intervalSec = when (_activeTransport.value) {
                DesktopActiveTransport.BLE -> preferences.value.blePollSeconds.coerceIn(3, 60)
                DesktopActiveTransport.CLOUD -> preferences.value.cloudPollSeconds.coerceIn(10, 120)
                DesktopActiveTransport.NONE -> 10
            }
            delay(intervalSec * 1_000L)
        }
    }

    private suspend fun fetchConfigsViaBle(dev: SavedThermostat) {
        if (_zoneConfigs.value.isNotEmpty()) return
        val cfgs = bleBridge.fetchZoneConfigs()
        if (cfgs.isNotEmpty() && storage.activeThermostat()?.id == dev.id) {
            _zoneConfigs.value = cfgs
            storage.updateThermostat(dev.id) { it.copy(cachedConfigs = cfgs) }
        }
    }

    private fun onNewStatus(
        st: ThermostatStatus,
        forceBypassSettle: Boolean = false,
        expectedDeviceId: String? = null,
    ) {
        if (!forceBypassSettle && coalescer.shouldIgnoreStaleStatus()) return
        val active = storage.activeThermostat() ?: return
        if (expectedDeviceId != null && active.id != expectedDeviceId) return
        if (active.serial.isNotBlank() && st.serial.isNotBlank() && !active.serial.equals(st.serial, ignoreCase = true)) {
            logger.w(LogCategory.ARBITER, "Ignoring status for SN ${st.serial} while active device is SN ${active.serial}")
            return
        }
        _rawStatus.value = st
        cycleTracker.record(st)
        _zoneOatSnapshots.value = oatTracker.recordStatus(
            status = st,
            config = preferences.value.oatAirflowConfig,
            activeSweepZoneId = oatSweepCoordinator.activeZoneId,
            activeSweepRemainingSec = oatSweepCoordinator.remainingSeconds(),
        )
        storage.updateThermostat(active.id) {
            it.copy(
                serial = st.serial.ifBlank { it.serial },
                modelPrefix = st.modelPrefix.ifBlank { it.modelPrefix },
                lastStatus = st,
            )
        }
    }

    private suspend fun dispatchChangeJson(json: String): Boolean {
        val expectedId = storage.activeThermostat()?.id
        return when (_activeTransport.value) {
            DesktopActiveTransport.BLE -> {
                val ok = bleBridge.sendChangeJson(json)
                if (ok) {
                    delay(1_400L)
                    bleBridge.fetchStatus(storage.getCloudCredentials()?.canonicalEmail)?.let { st ->
                        onNewStatus(st, forceBypassSettle = true, expectedDeviceId = expectedId)
                    }
                }
                ok
            }
            DesktopActiveTransport.CLOUD -> {
                val beforeMs = _rawStatus.value?.receivedAtMs ?: 0L
                val ok = cloudTransport.sendChangeJson(json)
                if (ok && (_rawStatus.value?.receivedAtMs ?: 0L) <= beforeMs) {
                    delay(200L)
                    cloudTransport.fetchStatus(timeoutMs = 8_000L)?.let { st ->
                        onNewStatus(st, forceBypassSettle = true, expectedDeviceId = expectedId)
                    }
                }
                ok
            }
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
        enqueueChange(0, mapOf("Schedule" to if (enabled) 1 else 0), immediate = true)
    }

    fun setMode(zoneId: Int, mode: EasyTouchMode) {
        val changes = linkedMapOf<String, Any>("mode" to mode.code)
        if (mode != EasyTouchMode.OFF && mode != EasyTouchMode.ZONE_OFF && currentEffectiveStatus()?.systemPower == false) {
            changes["power"] = 1
        }
        val snoozed = sensorAutomationController.notifyUserManualOverride(zoneId, changes.keys, preferences.value.sensorAutomations)
        if (snoozed.isNotEmpty()) {
            showBanner("Manual mode — paused ${snoozed.joinToString()} for 15m")
            requestEvaluateSmartFeatures()
        }
        enqueueChange(zoneId, changes, immediate = true)
    }

    fun adjustCoolSp(zoneId: Int, delta: Int) {
        val active = storage.activeThermostat()
        val vCfg = active?.virtualControlFor(zoneId)
        val cfg = configFor(zoneId)
        if (active != null && vCfg != null && vCfg.enabled) {
            updateVirtualControl(zoneId) { cur ->
                val next = (cur.targetTempF + delta).coerceIn(cfg.minCoolF, cfg.maxCoolF)
                cur.copy(targetTempF = next)
            }
            return
        }
        val z = currentEffectiveStatus()?.zones?.get(zoneId) ?: return
        val next = (z.coolSp + delta).coerceIn(cfg.minCoolF, cfg.maxCoolF)
        enqueueChange(zoneId, mapOf("cool_sp" to next))
    }

    fun adjustHeatSp(zoneId: Int, delta: Int) {
        val active = storage.activeThermostat()
        val vCfg = active?.virtualControlFor(zoneId)
        val cfg = configFor(zoneId)
        if (active != null && vCfg != null && vCfg.enabled) {
            updateVirtualControl(zoneId) { cur ->
                val next = (cur.targetTempF + delta).coerceIn(cfg.minHeatF, cfg.maxHeatF)
                cur.copy(targetTempF = next)
            }
            return
        }
        val z = currentEffectiveStatus()?.zones?.get(zoneId) ?: return
        val next = (z.heatSp + delta).coerceIn(cfg.minHeatF, cfg.maxHeatF)
        enqueueChange(zoneId, mapOf("heat_sp" to next))
    }

    fun adjustDrySp(zoneId: Int, delta: Int) {
        val active = storage.activeThermostat()
        val vCfg = active?.virtualControlFor(zoneId)
        val cfg = configFor(zoneId)
        if (active != null && vCfg != null && vCfg.enabled) {
            updateVirtualControl(zoneId) { cur ->
                val next = (cur.targetTempF + delta).coerceIn(cfg.minCoolF, cfg.maxCoolF)
                cur.copy(targetTempF = next)
            }
            return
        }
        val z = currentEffectiveStatus()?.zones?.get(zoneId) ?: return
        val next = (z.drySp + delta).coerceIn(cfg.minCoolF, cfg.maxCoolF)
        enqueueChange(zoneId, mapOf("dry_sp" to next))
    }

    fun adjustAutoSp(zoneId: Int, heatDelta: Int = 0, coolDelta: Int = 0) {
        val cfg = configFor(zoneId)
        val deadband = preferences.value.autoModeDeadbandF.coerceIn(1, 10)
        val active = storage.activeThermostat()
        val vCfg = active?.virtualControlFor(zoneId)
        if (active != null && vCfg != null && vCfg.enabled) {
            updateVirtualControl(zoneId) { cur ->
                var nextHeat = (cur.targetAutoHeatF + heatDelta).coerceIn(cfg.minHeatF, cfg.maxHeatF)
                var nextCool = (cur.targetAutoCoolF + coolDelta).coerceIn(cfg.minCoolF, cfg.maxCoolF)
                if (nextCool - nextHeat < deadband) {
                    if (heatDelta != 0) {
                        nextCool = (nextHeat + deadband).coerceAtMost(cfg.maxCoolF)
                        nextHeat = (nextCool - deadband).coerceAtLeast(cfg.minHeatF)
                    } else {
                        nextHeat = (nextCool - deadband).coerceAtLeast(cfg.minHeatF)
                        nextCool = (nextHeat + deadband).coerceAtMost(cfg.maxCoolF)
                    }
                }
                cur.copy(targetAutoHeatF = nextHeat, targetAutoCoolF = nextCool)
            }
            return
        }
        val z = currentEffectiveStatus()?.zones?.get(zoneId) ?: return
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
        val status = currentEffectiveStatus()
        val z = status?.zones?.get(zoneId)
        val changes = if (z != null) {
            val active = storage.activeThermostat()
            val prefix = status?.modelPrefix?.ifBlank { active?.modelPrefix.orEmpty() }
                ?: active?.modelPrefix.orEmpty()
            dev.easytouch.rv.protocol.FanEncoding.buildFanChanges(z.modeNum, configFor(zoneId), prefix, rawValue)
        } else {
            mapOf(fanKey to dev.easytouch.rv.protocol.FanEncoding.sanitizeForWrite(rawValue))
        }
        if (changes.isNotEmpty()) {
            val snoozed = sensorAutomationController.notifyUserManualOverride(zoneId, changes.keys, preferences.value.sensorAutomations)
            if (snoozed.isNotEmpty()) {
                showBanner("Manual fan — paused ${snoozed.joinToString()} for 15m")
                requestEvaluateSmartFeatures()
            }
            enqueueChange(zoneId, changes, immediate = true)
        }
    }

    fun configFor(zoneId: Int): ZoneConfig {
        val active = storage.activeThermostat()
        val prefix = currentEffectiveStatus()?.modelPrefix?.ifBlank { active?.modelPrefix.orEmpty() }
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
                val prevActiveId = storage.activeThermostat()?.id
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
                _cloudSignedInEmail.value = result.credentialsRecord.email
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
                val newActive = storage.activeThermostat()
                val switched = newActive?.id != prevActiveId
                if (switched) {
                    resetPerThermostatUiState(newActive)
                }
                showBanner("Signed in — synced ${result.devices.size} thermostat(s) with persistent mTLS cert.")
                connectActiveThermostat(resetSmartControllers = switched)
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
            activeCloudTopic = null
            runCatching { storage.setCloudCredentials(null) }
                .onFailure { logger.e(LogCategory.CLOUD, "Failed clearing cloud credentials: ${it.message}") }
            _cloudSignedInEmail.value = null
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
            val savedOk = runCatching { storage.setBlePasscode(dev.mac, passcode); true }
                .onFailure {
                    logger.e(LogCategory.BLE, "Failed saving BLE passcode: ${it.message}")
                    showBanner("Failed saving BLE passcode: ${it.message}")
                }.getOrDefault(false)
            if (!savedOk) return
        }
        val prevActiveId = storage.activeThermostat()?.id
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
        val nextActive = storage.activeThermostat()
        val switched = nextActive?.id != prevActiveId
        if (switched) {
            resetPerThermostatUiState(nextActive)
        }
        showBanner("Added ${dev.name} — connecting via local BLE.")
        connectActiveThermostat(forceBleReconnect = true, resetSmartControllers = switched)
    }

    fun saveBlePasscode(mac: String, passcode: String) {
        val ok = runCatching { storage.setBlePasscode(mac, passcode); true }
            .onFailure {
                logger.e(LogCategory.BLE, "Failed saving BLE passcode: ${it.message}")
                showBanner("Failed saving BLE passcode: ${it.message}")
            }.getOrDefault(false)
        if (!ok) return
        showBanner("Saved BLE passcode for $mac — reconnecting.")
        connectActiveThermostat(forceBleReconnect = true)
    }

    fun removeThermostat(id: String) {
        val prevActiveId = storage.activeThermostat()?.id
        storage.removeThermostat(id)
        val nextActive = storage.activeThermostat()
        if (nextActive?.id != prevActiveId) {
            resetPerThermostatUiState(nextActive)
            connectActiveThermostat(resetSmartControllers = true)
        }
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
        requestEvaluateSmartFeatures()
    }

    fun removeAssignedSensor(mac: String) {
        storage.updatePreferences { prefs ->
            prefs.copy(assignedSensors = prefs.assignedSensors.filterNot { it.mac.equals(mac, ignoreCase = true) })
        }
        requestEvaluateSmartFeatures()
    }

    fun updateVirtualControl(zoneId: Int, cfg: ZoneVirtualControlConfig) =
        updateVirtualControl(zoneId) { cfg }

    fun updateVirtualControl(zoneId: Int, transform: (ZoneVirtualControlConfig) -> ZoneVirtualControlConfig) {
        val active = storage.activeThermostat() ?: return
        val zoneSnapshot = currentEffectiveStatus()?.zones?.get(zoneId)
        var wasEnabled = false
        var finalCfg: ZoneVirtualControlConfig? = null
        storage.updateThermostat(active.id) { dev ->
            val cur = dev.virtualControlFor(zoneId)
            wasEnabled = cur.enabled
            val next = transform(cur)
            val initialized = if (!wasEnabled && next.enabled && zoneSnapshot != null) {
                // Seed virtual targets from current wall setpoints so enabling never jumps unexpectedly
                next.copy(
                    targetTempF = zoneSnapshot.activeSingleSetpoint() ?: next.targetTempF,
                    targetAutoHeatF = zoneSnapshot.autoHeatSp,
                    targetAutoCoolF = zoneSnapshot.autoCoolSp,
                )
            } else {
                next
            }
            finalCfg = initialized
            dev.copy(zoneVirtualControl = dev.zoneVirtualControl + (zoneId to initialized))
        }
        val applied = finalCfg ?: return
        if (wasEnabled && !applied.enabled) {
            scope.launch(Dispatchers.IO) {
                evalMutex.withLock {
                    virtualZoneController.reset(zoneId)
                }
                val z = currentEffectiveStatus()?.zones?.get(zoneId)
                if (z != null) {
                    val restore = virtualZoneController.buildRestoreTargetChanges(z, applied)
                    if (restore.isNotEmpty() && _activeTransport.value != DesktopActiveTransport.NONE) {
                        enqueueChange(zoneId, restore, immediate = true)
                    }
                }
                evaluateSmartFeatures()
            }
        } else {
            requestEvaluateSmartFeatures()
        }
    }

    fun upsertSensorAutomation(rule: SensorAutomationRule) {
        storage.updatePreferences { prefs ->
            val updated = prefs.sensorAutomations.filterNot { it.id == rule.id } + rule
            prefs.copy(sensorAutomations = updated)
        }
        requestEvaluateSmartFeatures()
    }

    fun setSensorAutomationEnabled(ruleId: String, enabled: Boolean) {
        storage.updatePreferences { prefs ->
            prefs.copy(sensorAutomations = prefs.sensorAutomations.map { if (it.id == ruleId) it.copy(enabled = enabled) else it })
        }
        if (enabled) sensorAutomationController.resumeRule(ruleId)
        requestEvaluateSmartFeatures()
    }

    fun removeSensorAutomation(ruleId: String) {
        storage.updatePreferences { prefs ->
            prefs.copy(sensorAutomations = prefs.sensorAutomations.filterNot { it.id == ruleId })
        }
        requestEvaluateSmartFeatures()
    }

    fun snoozeSensorAutomation(ruleId: String, minutes: Int = 15) {
        sensorAutomationController.snoozeRule(ruleId, minutes)
        showBanner("Paused automation for ${minutes}m")
        requestEvaluateSmartFeatures()
    }

    fun resumeSensorAutomation(ruleId: String) {
        sensorAutomationController.resumeRule(ruleId)
        showBanner("Resumed automation")
        requestEvaluateSmartFeatures()
    }

    fun updateDriftAlertConfig(cfg: DriftAlertConfig) {
        storage.updatePreferences { it.copy(driftAlertConfig = cfg) }
        requestEvaluateSmartFeatures()
    }

    fun dismissAlert(alertId: String) {
        dismissedAlertIds.add(alertId)
        _activeAlerts.update { list -> list.filterNot { it.id == alertId } }
        scope.launch(Dispatchers.IO) {
            evalMutex.withLock {
                driftMonitor.dismiss(alertId)
            }
            _activeAlerts.update { list -> list.filterNot { it.id == alertId } }
        }
    }

    fun updateOatAirflowConfig(transform: (OatAirflowConfig) -> OatAirflowConfig) {
        storage.updatePreferences { it.copy(oatAirflowConfig = transform(it.oatAirflowConfig)) }
        requestEvaluateSmartFeatures()
    }

    fun triggerOatFanSweep(zoneId: Int) {
        oatSweepCoordinator.requestSweep(zoneId)
        showBanner("Sweeping Zone ${zoneId + 1} fan to flush stagnant OAT air…")
        requestEvaluateSmartFeatures()
    }

    fun triggerOatFanSweepAll() {
        val status = currentEffectiveStatus() ?: return
        oatSweepCoordinator.requestSweepAll(status.sortedZoneIds)
        showBanner("Queued sequential fan sweep across measured zones…")
        requestEvaluateSmartFeatures()
    }

    fun cancelOatFanSweep() {
        val restore = oatSweepCoordinator.cancelActive()
        if (restore != null) {
            enqueueChange(restore.zoneId, restore.changes, immediate = true)
            showBanner("Canceled OAT fan sweep on Zone ${restore.zoneId + 1}; restored prior mode.")
        }
        requestEvaluateSmartFeatures()
    }

    private fun requestEvaluateSmartFeatures() {
        evalPending.set(true)
        scope.launch(Dispatchers.IO) {
            evaluateSmartFeatures()
        }
    }

    private suspend fun evaluateSmartFeatures() {
        if (!evalMutex.tryLock()) {
            evalPending.set(true)
            return
        }
        try {
            do {
                evalPending.set(false)
                evaluateSmartFeaturesLocked()
            } while (evalPending.getAndSet(false))
        } finally {
            evalMutex.unlock()
        }
    }

    private fun evaluateSmartFeaturesLocked() {
        val active = storage.activeThermostat() ?: return
        val status = currentEffectiveStatus() ?: return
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

        val connected = _activeTransport.value != DesktopActiveTransport.NONE
        val connStart = if (connected) activeConnectionStartedAtMs else null
        val modelPrefix = status.modelPrefix.ifBlank { active.modelPrefix }

        // Evaluate sensor automations first so VirtualZoneController and OAT sweeps yield cleanly
        val autoOut = sensorAutomationController.evaluate(
            status = status,
            zoneConfigs = _zoneConfigs.value,
            modelPrefix = modelPrefix,
            rules = prefs.sensorAutomations,
            assignedSensors = prefs.assignedSensors,
            readingsByMac = readingsMap,
            staleTimeoutMs = staleMs,
            useCelsius = prefs.useCelsius,
            radonUsePciL = prefs.driftAlertConfig.radonUsePciL,
            isThermostatConnected = connected,
            activeConnectionStartedAtMs = connStart,
        )
        _automationStatuses.value = autoOut.ruleStatuses
        _zoneAutomationLocks.value = autoOut.zoneLocks
        if (connected) {
            for ((zId, changes) in autoOut.changesByZone) {
                if (changes.isNotEmpty()) {
                    val desc = autoOut.zoneLocks[zId]?.summary ?: "Restore prior state"
                    logger.i(LogCategory.ARBITER, "Sensor automation Z${zId + 1} -> $changes ($desc)")
                    enqueueChange(zId, changes, immediate = true)
                }
            }
        }

        // Tick per-zone OAT fan sweep state machine
        if (connected) {
            val action = oatSweepCoordinator.tick(
                status = status,
                zoneConfigs = _zoneConfigs.value,
                modelPrefix = modelPrefix,
                oatSnapshots = _zoneOatSnapshots.value,
                config = oatCfg,
                hasBtExterior = btExteriorTempF != null,
                lockedZoneIds = autoOut.zoneLocks.keys,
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
                systemPower = status.systemPower,
                autoModeDeadbandF = prefs.autoModeDeadbandF,
                isThermostatConnected = connected,
                activeConnectionStartedAtMs = connStart,
                automationLock = autoOut.zoneLocks[zoneId],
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
            val modeCat = zone.mode?.category
            val targetTemp: Double? = when {
                modeCat == ModeCategory.AUTO -> null
                vCfg.enabled -> vCfg.targetTempF.toDouble()
                else -> zone.activeSingleSetpoint()?.toDouble()
            }
            val targetAutoHeatF: Double? = if (modeCat == ModeCategory.AUTO) {
                (if (vCfg.enabled) vCfg.targetAutoHeatF else zone.autoHeatSp).toDouble()
            } else null
            val targetAutoCoolF: Double? = if (modeCat == ModeCategory.AUTO) {
                (if (vCfg.enabled) vCfg.targetAutoCoolF else zone.autoCoolSp).toDouble()
            } else null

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
                targetAutoHeatF = targetAutoHeatF,
                targetAutoCoolF = targetAutoCoolF,
            )
        }

        // Guard against thermostat switch occurring during evaluation
        if (storage.activeThermostat()?.id != active.id) return

        val activeIds = allAlerts.map { it.id }.toSet()
        dismissedAlertIds.retainAll(activeIds)
        for (id in dismissedAlertIds) {
            driftMonitor.dismiss(id)
        }

        _resolvedOutdoorByZone.value = nextResolvedOutdoor
        _virtualSnapshots.value = nextSnapshots
        _autoHeatDecisions.value = nextAutoDecisions
        _activeAlerts.update { allAlerts.filterNot { it.id in dismissedAlertIds } }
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

    fun updateAutoHeatCutoff(zoneId: Int, cfg: AutoHeatCutoffConfig) =
        updateAutoHeatCutoff(zoneId) { cfg }

    fun updateAutoHeatCutoff(zoneId: Int, transform: (AutoHeatCutoffConfig) -> AutoHeatCutoffConfig) {
        val active = storage.activeThermostat() ?: return
        storage.updateThermostat(active.id) { dev ->
            val next = transform(dev.autoHeatCutoffFor(zoneId))
            dev.copy(zoneAutoHeatCutoff = dev.zoneAutoHeatCutoff + (zoneId to next))
        }
        scope.launch(Dispatchers.IO) {
            evalMutex.withLock {
                autoHeatController.clearDwell(zoneId)
            }
            evaluateSmartFeatures()
        }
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
            val expectedId = storage.activeThermostat()?.id
            val extra = when (_activeTransport.value) {
                DesktopActiveTransport.BLE -> bleBridge.fetchExtraData(zoneId)
                DesktopActiveTransport.CLOUD -> cloudTransport.fetchExtraData(zoneId)
                DesktopActiveTransport.NONE -> null
            }
            if (extra != null && storage.activeThermostat()?.id == expectedId) {
                _extraDataByZone.update { it + (zoneId to extra) }
                _zoneOatSnapshots.value = oatTracker.recordExtraData(
                    extra = extra,
                    config = preferences.value.oatAirflowConfig,
                    activeSweepZoneId = oatSweepCoordinator.activeZoneId,
                    activeSweepRemainingSec = oatSweepCoordinator.remainingSeconds(),
                )
                showBanner("Refreshed roof-unit ExtraData for Zone ${zoneId + 1}.")
            } else if (extra == null) {
                showBanner("No ExtraData returned for Zone ${zoneId + 1}.")
            }
        }
    }

    fun refreshStatusNow() {
        scope.launch(Dispatchers.IO) {
            val expectedId = storage.activeThermostat()?.id
            val transport = _activeTransport.value
            if (transport == DesktopActiveTransport.NONE) {
                connectActiveThermostat()
                return@launch
            }
            val st = when (transport) {
                DesktopActiveTransport.BLE -> bleBridge.fetchStatus(storage.getCloudCredentials()?.canonicalEmail)
                DesktopActiveTransport.CLOUD -> cloudTransport.fetchStatus()
                DesktopActiveTransport.NONE -> null
            }
            if (st != null) {
                onNewStatus(st, forceBypassSettle = true, expectedDeviceId = expectedId)
                evaluateSmartFeatures()
            } else {
                logger.w(LogCategory.ARBITER, "Manual refresh returned no status on $transport; keeping supervisor loop active")
                showBanner("Status refresh timed out — supervisor will retry automatically.")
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
        coalescer.cancelAll()
        connectionJob?.cancel()
        sensorLoopJob?.cancel()
        bleBridge.shutdown()
        runCatching {
            kotlinx.coroutines.runBlocking { cloudTransport.disconnect() }
        }
        activeCloudTopic = null
        scope.cancel()
    }
}
