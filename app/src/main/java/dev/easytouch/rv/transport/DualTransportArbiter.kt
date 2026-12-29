package dev.easytouch.rv.transport

import dev.easytouch.rv.ble.BleConnectionState
import dev.easytouch.rv.ble.BleThermostatTransport
import dev.easytouch.rv.cloud.CloudConnectionState
import dev.easytouch.rv.cloud.CloudMqttTransport
import dev.easytouch.rv.data.LogCategory
import dev.easytouch.rv.data.ProtocolLogger
import dev.easytouch.rv.data.SavedThermostat
import dev.easytouch.rv.data.SecureVault
import dev.easytouch.rv.data.ThermostatRepository
import dev.easytouch.rv.data.TransportPreference
import dev.easytouch.rv.mob.MobAction
import dev.easytouch.rv.mob.MobBleAdvertiser
import dev.easytouch.rv.mob.MobCoordinator
import dev.easytouch.rv.mob.MobSnapshot
import dev.easytouch.rv.protocol.EasyTouchCodec
import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.ExtraData
import dev.easytouch.rv.protocol.ScheduleDay
import dev.easytouch.rv.protocol.ScheduleEvent
import dev.easytouch.rv.protocol.ThermostatStatus
import dev.easytouch.rv.protocol.ZoneConfig
import dev.easytouch.rv.sensors.BtEnvSensorScanner
import dev.easytouch.rv.sensors.BtSensorReading
import dev.easytouch.rv.sensors.ClimateAlert
import dev.easytouch.rv.sensors.ClimateAlertNotifier
import dev.easytouch.rv.sensors.OatAirflowTracker
import dev.easytouch.rv.sensors.OatFanSweepCoordinator
import dev.easytouch.rv.sensors.OatSweepAction
import dev.easytouch.rv.sensors.ResolvedOutdoorTemp
import dev.easytouch.rv.sensors.SensorRole
import dev.easytouch.rv.sensors.VirtualZoneController
import dev.easytouch.rv.sensors.VirtualZoneSnapshot
import dev.easytouch.rv.sensors.ZoneDriftMonitor
import dev.easytouch.rv.sensors.ZoneOatSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class ActiveRoute(val label: String) {
    NONE("Disconnected"),
    BLE("Bluetooth"),
    CLOUD("Cloud Wi-Fi"),
}

data class TransportSnapshot(
    val activeRoute: ActiveRoute = ActiveRoute.NONE,
    val bleState: BleConnectionState = BleConnectionState.Idle,
    val cloudState: CloudConnectionState = CloudConnectionState.Disconnected,
    val statusLine: String = "Idle",
    val detailHint: String? = null,
    val lastSyncedAtMs: Long? = null,
    val isConnecting: Boolean = false,
    val requiresPasscodePrompt: Boolean = false,
)

/**
 * Local-first dual-transport coordinator that makes BLE + Cloud completely seamless:
 * - Zero-login BLE works immediately with no cloud account.
 * - In AUTO mode: connects over BLE when within range; automatically fails over to
 *   persisted mTLS AWS IoT MQTT when out of range, BLE is busy (e.g. Home Assistant),
 *   or Bluetooth is off.
 * - Polite BLE release: automatically closes the single-central BLE link after a short
 *   grace period in the background so partner phones / Home Assistant are never locked out.
 */
class DualTransportArbiter(
    private val scope: CoroutineScope,
    private val repository: ThermostatRepository,
    private val vault: SecureVault,
    val bleTransport: BleThermostatTransport,
    val cloudTransport: CloudMqttTransport,
    private val envSensorScanner: BtEnvSensorScanner? = null,
    private val mobAdvertiser: MobBleAdvertiser? = null,
    private val alertNotifier: ClimateAlertNotifier? = null,
    private val logger: ProtocolLogger,
    private val onStatusPublished: (SavedThermostat, ThermostatStatus) -> Unit = { _, _ -> },
) {
    private val _transportSnapshot = MutableStateFlow(TransportSnapshot())
    val transportSnapshot: StateFlow<TransportSnapshot> = _transportSnapshot.asStateFlow()

    private val _liveStatus = MutableStateFlow<ThermostatStatus?>(repository.activeThermostat()?.lastStatus)
    val liveStatus: StateFlow<ThermostatStatus?> = _liveStatus.asStateFlow()

    private val _zoneConfigs = MutableStateFlow<Map<Int, ZoneConfig>>(
        repository.activeThermostat()?.cachedConfigs.orEmpty(),
    )
    val zoneConfigs: StateFlow<Map<Int, ZoneConfig>> = _zoneConfigs.asStateFlow()

    private val _extraData = MutableStateFlow<ExtraData?>(null)
    val extraData: StateFlow<ExtraData?> = _extraData.asStateFlow()

    private val _extraDataByZone = MutableStateFlow<Map<Int, ExtraData>>(emptyMap())
    val extraDataByZone: StateFlow<Map<Int, ExtraData>> = _extraDataByZone.asStateFlow()

    val cycleTracker = CycleTelemetryTracker()
    val autoHeatController = AutoHeatSourceController()
    val virtualZoneController = VirtualZoneController()
    val driftMonitor = ZoneDriftMonitor()
    val oatTracker = OatAirflowTracker()
    val oatSweepCoordinator = OatFanSweepCoordinator()
    val mobCoordinator = MobCoordinator()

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

    private val _mobSnapshot = MutableStateFlow(MobSnapshot())
    val mobSnapshot: StateFlow<MobSnapshot> = _mobSnapshot.asStateFlow()

    private val _mobBanner = MutableStateFlow<String?>(null)
    val mobBanner: StateFlow<String?> = _mobBanner.asStateFlow()

    private var supervisorJob: Job? = null
    private var backgroundGraceJob: Job? = null
    private var sweepTimerJob: Job? = null
    private var mobTickJob: Job? = null
    @Volatile private var isForeground: Boolean = true

    val coalescer = CommandCoalescer(
        scope = scope,
        onDispatch = { zoneId, _, json ->
            val ok = sendRawChange(json)
            if (ok) {
                logger.i(LogCategory.ARBITER, "Applied Change for zone $zoneId via ${_transportSnapshot.value.activeRoute}")
                delay(1_400)
                refreshNow(forceBypassSettle = true)
            } else {
                logger.w(LogCategory.ARBITER, "Change failed for zone $zoneId; refreshing actual state")
                refreshNow(forceBypassSettle = true)
            }
            ok
        },
    )

    init {
        bleTransport.onAdaptiveNoResponseDetected = { mac ->
            val active = repository.activeThermostat()
            if (active != null && active.bleMac.equals(mac, ignoreCase = true)) {
                repository.updateThermostat(active.id) { it.copy(preferNoResponseWrite = true) }
            }
        }
        cloudTransport.onAsyncStatusReceived = { incoming ->
            acceptIncomingStatus(incoming)
        }
        envSensorScanner?.onMobBeaconReceived = { frame, rssi ->
            handleMobActions(mobCoordinator.onBeaconReceived(frame, rssi))
        }
        scope.launch {
            bleTransport.state.collect { bleState ->
                updateSnapshotFromStates(bleState = bleState)
                refreshMobContext()
            }
        }
        scope.launch {
            cloudTransport.state.collect { cloudState ->
                updateSnapshotFromStates(cloudState = cloudState)
            }
        }
        refreshMobContext()
    }

    fun isBleConnectedPrimary(): Boolean = bleTransport.state.value.isConnected

    fun isSupervisorRunning(): Boolean = supervisorJob?.isActive == true

    private fun effectiveRoute(): ActiveRoute = when {
        bleTransport.state.value.isConnected -> ActiveRoute.BLE
        cloudTransport.state.value is CloudConnectionState.Connected -> ActiveRoute.CLOUD
        else -> _transportSnapshot.value.activeRoute
    }

    fun consumeMobBanner() {
        _mobBanner.value = null
    }

    fun refreshMobContext() {
        val prefs = repository.preferences.value
        val active = repository.activeThermostat()
        val key = active?.bleMac?.takeIf { it.isNotBlank() } ?: active?.serial.orEmpty()
        val anyVirtualActive = active?.zoneVirtualControl?.values?.any { it.enabled } == true
        val actions = mobCoordinator.updateContext(
            newConfig = prefs.mobConfig,
            thermostatKey = key,
            isBleConnected = bleTransport.state.value.isConnected,
            isVirtualControlActive = anyVirtualActive,
            isAppForeground = isForeground,
        )
        handleMobActions(actions)
        if (prefs.mobConfig.enabled) {
            envSensorScanner?.startListening(highDuty = false)
            ensureMobTickRunning()
        } else {
            mobTickJob?.cancel()
            mobTickJob = null
        }
    }

    fun mobRequestPrimaryControl() {
        handleMobActions(mobCoordinator.requestPrimaryControl())
        ensureMobTickRunning()
    }

    fun mobCancelHandoffRequest() {
        handleMobActions(mobCoordinator.cancelHandoffRequest())
    }

    fun mobStayPrimary() {
        handleMobActions(mobCoordinator.stayPrimary())
    }

    fun mobYieldNow() {
        handleMobActions(mobCoordinator.yieldNow(autoExpired = false))
    }

    private fun ensureMobTickRunning() {
        if (mobTickJob?.isActive == true) return
        mobTickJob = scope.launch {
            while (isActive && repository.preferences.value.mobConfig.enabled) {
                delay(1_000L)
                handleMobActions(mobCoordinator.tick())
            }
        }
    }

    private fun handleMobActions(actions: List<MobAction>) {
        _mobSnapshot.value = mobCoordinator.snapshot()
        for (action in actions) {
            when (action) {
                is MobAction.StartAdvertising -> mobAdvertiser?.startAdvertising(action.frame)
                MobAction.StopAdvertising -> mobAdvertiser?.stopAdvertising()
                is MobAction.NotifyIncomingChallenge -> {
                    logger.i(LogCategory.ARBITER, "MOB handoff challenge from ${action.challenge.challengerName} (${action.challenge.timeoutSec}s)")
                    alertNotifier?.showMobHandoffChallenge(action.challenge)
                }
                MobAction.DismissChallengeNotification -> alertNotifier?.cancelMobHandoffChallenge()
                is MobAction.ReleaseThermostatBle -> {
                    logger.i(LogCategory.ARBITER, "MOB releasing thermostat BLE: ${action.reason}")
                    scope.launch {
                        supervisorJob?.cancel()
                        supervisorJob = null
                        restoreIdleVirtualZonesBeforeDisconnect()
                        bleTransport.disconnect(action.reason)
                        if (!isForeground && repository.preferences.value.assignedSensors.isEmpty()) {
                            envSensorScanner?.stopListening()
                        }
                        setRoute(ActiveRoute.NONE)
                        // Resume supervisor so Cloud fallback or post-yield Standby stays clean
                        val dev = repository.activeThermostat()
                        if (dev != null) {
                            supervisorJob = scope.launch { runSupervisorLoop(dev.id) }
                        }
                    }
                }
                is MobAction.AssumePrimaryBle -> {
                    logger.i(LogCategory.ARBITER, "MOB assuming Primary BLE: ${action.reason}")
                    startForActiveThermostat()
                }
                is MobAction.Banner -> _mobBanner.value = action.message
            }
        }
    }

    private suspend fun restoreIdleVirtualZonesBeforeDisconnect() {
        val activeDev = repository.activeThermostat() ?: return
        val curStatus = _liveStatus.value ?: return
        if (effectiveRoute() == ActiveRoute.NONE) return
        for ((zId, z) in curStatus.zones) {
            val vCfg = activeDev.virtualControlFor(zId)
            if (!vCfg.enabled) continue
            val state = z.activeState(curStatus.systemPower)
            val isRunningCycle = state == dev.easytouch.rv.protocol.HvacActiveState.HEATING ||
                state == dev.easytouch.rv.protocol.HvacActiveState.COOLING
            if (isRunningCycle) continue
            val restore = virtualZoneController.buildRestoreTargetChanges(z, vCfg)
            if (restore.isNotEmpty()) {
                sendRawChange(EasyTouchCodec.buildChange(zId, restore))
            }
        }
    }

    fun startForActiveThermostat() {
        val device = repository.activeThermostat()
        _liveStatus.value = device?.lastStatus
        _zoneConfigs.value = device?.cachedConfigs.orEmpty()
        _extraData.value = null
        _extraDataByZone.value = emptyMap()
        _autoHeatDecisions.value = emptyMap()
        _virtualSnapshots.value = emptyMap()
        _activeAlerts.value = emptyList()
        cycleTracker.reset()
        virtualZoneController.reset()
        driftMonitor.reset()
        coalescer.cancelAll()

        supervisorJob?.cancel()
        if (device == null) {
            _transportSnapshot.value = TransportSnapshot(
                statusLine = "No thermostat configured",
                detailHint = "Scan over Bluetooth or sign in to Micro-Air Cloud to begin.",
            )
            return
        }

        supervisorJob = scope.launch {
            runSupervisorLoop(device.id)
        }
    }

    fun onAppForeground() {
        isForeground = true
        backgroundGraceJob?.cancel()
        backgroundGraceJob = null
        virtualZoneController.markWarmupStart()
        refreshMobContext()
        val device = repository.activeThermostat() ?: return
        if (supervisorJob == null || supervisorJob?.isActive != true) {
            logger.i(LogCategory.ARBITER, "App foregrounded — resuming thermostat connection")
            startForActiveThermostat()
        }
    }

    fun onAppBackground() {
        isForeground = false
        refreshMobContext()
        val prefs = repository.preferences.value
        if (!prefs.politeBleRelease) return
        val graceSec = prefs.politeReleaseGraceSeconds.coerceAtLeast(0)
        backgroundGraceJob?.cancel()
        backgroundGraceJob = scope.launch {
            if (graceSec > 0) {
                logger.d(LogCategory.ARBITER, "Backgrounded — releasing BLE slot in ${graceSec}s")
                delay(graceSec * 1_000L)
            }
            if (!isForeground) {
                // Before releasing BLE in the background, restore virtual BT offsets back to true
                // targets ONLY for idle zones — never chop off an actively running Heating/Cooling
                // cycle mid-burn (which causes short-cycling when the user briefly leaves the app!).
                val activeDev = repository.activeThermostat()
                val curStatus = _liveStatus.value
                if (activeDev != null && curStatus != null && effectiveRoute() != ActiveRoute.NONE) {
                    for ((zId, z) in curStatus.zones) {
                        val vCfg = activeDev.virtualControlFor(zId)
                        if (!vCfg.enabled) continue
                        val state = z.activeState(curStatus.systemPower)
                        val isRunningCycle = state == dev.easytouch.rv.protocol.HvacActiveState.HEATING ||
                            state == dev.easytouch.rv.protocol.HvacActiveState.COOLING
                        if (isRunningCycle) {
                            logger.i(LogCategory.ARBITER, "Z${zId + 1} actively $state; leaving current wall SP intact on background release to avoid short-cycling")
                            continue
                        }
                        val restore = virtualZoneController.buildRestoreTargetChanges(z, vCfg)
                        if (restore.isNotEmpty()) {
                            logger.i(LogCategory.ARBITER, "Restoring true target $restore on idle Z${zId + 1} before background BLE release")
                            sendRawChange(EasyTouchCodec.buildChange(zId, restore))
                        }
                    }
                }
                logger.i(LogCategory.ARBITER, "Polite BLE release: closing BLE session while backgrounded")
                supervisorJob?.cancel()
                supervisorJob = null
                bleTransport.disconnect("polite background release")
                cloudTransport.disconnect()
                mobAdvertiser?.stopAdvertising()
                envSensorScanner?.stopListening()
                _transportSnapshot.update {
                    it.copy(
                        activeRoute = ActiveRoute.NONE,
                        statusLine = "Paused in background (BLE released)",
                        isConnecting = false,
                    )
                }
            }
        }
    }

    fun enqueueChange(zoneId: Int, changes: Map<String, Any>, immediate: Boolean = false) {
        coalescer.enqueue(zoneId, changes, immediate)
        // Push immediate optimistic UI update
        _liveStatus.value = coalescer.applyOptimisticOverlay(
            repository.activeThermostat()?.lastStatus ?: _liveStatus.value,
        )
    }

    suspend fun refreshNow(forceBypassSettle: Boolean = false) {
        val status = when (effectiveRoute()) {
            ActiveRoute.BLE -> bleTransport.fetchStatus()
            ActiveRoute.CLOUD -> cloudTransport.fetchStatus()
            ActiveRoute.NONE -> null
        }
        if (status != null) {
            acceptIncomingStatus(status, bypassSettle = forceBypassSettle)
        }
    }

    suspend fun fetchExtraData(zoneId: Int): ExtraData? {
        val data = when (effectiveRoute()) {
            ActiveRoute.BLE -> bleTransport.fetchExtraData(zoneId)
            ActiveRoute.CLOUD -> cloudTransport.fetchExtraData(zoneId)
            ActiveRoute.NONE -> null
        }
        if (data != null) {
            _extraData.value = data
            _extraDataByZone.value = _extraDataByZone.value + (zoneId to data)
            val oatCfg = repository.preferences.value.oatAirflowConfig
            _zoneOatSnapshots.value = oatTracker.recordExtraData(
                extra = data,
                config = oatCfg,
                activeSweepZoneId = oatSweepCoordinator.activeZoneId,
                activeSweepRemainingSec = oatSweepCoordinator.remainingSeconds(),
            )
            _liveStatus.value?.let { st -> updateResolvedOutdoor(st) }
        }
        return data
    }

    suspend fun refreshAllRoofConfigs(): Map<Int, ZoneConfig> {
        val device = repository.activeThermostat() ?: return emptyMap()
        val allZones = (0 until EasyTouchConstants.MAX_CONFIG_ZONES).toList()
        val fetched = when (effectiveRoute()) {
            ActiveRoute.BLE -> bleTransport.fetchZoneConfigs(allZones)
            ActiveRoute.CLOUD -> cloudTransport.fetchZoneConfigs(allZones)
            ActiveRoute.NONE -> emptyMap()
        }
        if (fetched.isNotEmpty()) {
            val merged = _zoneConfigs.value + fetched
            _zoneConfigs.value = merged
            repository.updateThermostat(device.id) { it.copy(cachedConfigs = merged) }
            logger.i(LogCategory.ARBITER, "Refreshed roof unit configs for zones ${fetched.keys.sorted()}")
        }
        return fetched
    }

    suspend fun syncClockAndLocation(lat: String? = null, lon: String? = null): Boolean {
        return when (effectiveRoute()) {
            ActiveRoute.BLE -> bleTransport.fetchStatus(syncClock = true) != null
            ActiveRoute.CLOUD -> {
                val email = vault.getCloudCredentials()?.canonicalEmail
                val cmd = EasyTouchCodec.buildGetStatus(zone = 0, email = email, lat = lat, lon = lon)
                cloudTransport.sendChangeJson(cmd)
            }
            ActiveRoute.NONE -> false
        }
    }

    suspend fun fetchScheduleDay(dayIndex: Int): ScheduleDay? = when (effectiveRoute()) {
        ActiveRoute.BLE -> bleTransport.fetchScheduleDay(dayIndex)
        ActiveRoute.CLOUD -> cloudTransport.fetchScheduleDay(dayIndex)
        ActiveRoute.NONE -> null
    }

    suspend fun saveScheduleDay(dayIndex: Int, events: List<ScheduleEvent>): Boolean =
        when (effectiveRoute()) {
            ActiveRoute.BLE -> bleTransport.saveScheduleDay(dayIndex, events)
            ActiveRoute.CLOUD -> cloudTransport.saveScheduleDay(dayIndex, events)
            ActiveRoute.NONE -> false
        }

    suspend fun scanWifiSsids(): List<String> =
        if (effectiveRoute() == ActiveRoute.BLE) bleTransport.scanWifiSsids() else emptyList()

    suspend fun provisionWifi(ssid: String, password: String): Boolean =
        sendRawChange(EasyTouchCodec.buildWifiProvision(ssid, password))

    suspend fun sendReboot(): Boolean = sendRawChange(EasyTouchCodec.buildReboot())

    suspend fun sendCalibrate(): Boolean = sendRawChange(EasyTouchCodec.buildCalibrate())

    private suspend fun sendRawChange(json: String): Boolean {
        val route = effectiveRoute()
        return when (route) {
            ActiveRoute.BLE -> bleTransport.sendChangeJson(json)
            ActiveRoute.CLOUD -> cloudTransport.sendChangeJson(json)
            ActiveRoute.NONE -> {
                logger.w(LogCategory.ARBITER, "Change dropped (no active BLE/Cloud transport): $json")
                false
            }
        }
    }

    private suspend fun runSupervisorLoop(deviceId: String) {
        var bleBackoffMs = 1_500L
        var consecutiveMissed = 0

        while (scope.isActive) {
            val device = repository.thermostats.value.firstOrNull { it.id == deviceId } ?: break
            val prefs = repository.preferences.value
            val cloudCreds = vault.getCloudCredentials()
            val canBle = !device.bleMac.isNullOrBlank() && prefs.transportPreference != TransportPreference.CLOUD_ONLY
            val canCloud = !device.cloudTopic.isNullOrBlank() &&
                cloudCreds != null &&
                cloudCreds.certPem.isNotBlank() &&
                prefs.transportPreference != TransportPreference.BLE_ONLY

            // 1) Local-first BLE attempt (respecting MOB Mode primary lease!)
            val bleMac = device.bleMac
            if (mobCoordinator.shouldAutoRequestNow()) {
                mobRequestPrimaryControl()
            }
            val deferToMobPrimary = mobCoordinator.shouldDeferBleToPrimary()
            if (deferToMobPrimary && !canCloud) {
                setRoute(ActiveRoute.NONE)
                val snap = mobCoordinator.snapshot()
                _transportSnapshot.update {
                    it.copy(
                        statusLine = snap.statusLine,
                        detailHint = "Tap Take Control to request handoff from active operator",
                        isConnecting = snap.role == dev.easytouch.rv.mob.MobRole.REQUESTING_HANDOFF,
                    )
                }
                delay(2_000L)
                continue
            }
            if (canBle && !bleMac.isNullOrBlank() && !deferToMobPrimary) {
                val blePass = vault.getBlePasscode(bleMac)
                val email = cloudCreds?.canonicalEmail
                val connected = bleTransport.connect(
                    mac = bleMac,
                    passcode = blePass,
                    preferNoResponse = device.preferNoResponseWrite,
                    knownModelPrefix = device.modelPrefix,
                    email = email,
                    scanTimeoutMs = if (canCloud) 2_800L else 4_500L,
                    maxAttempts = if (canCloud) 2 else 3,
                )

                if (connected) {
                    setRoute(ActiveRoute.BLE)
                    consecutiveMissed = 0
                    val firstStatus = bleTransport.fetchStatus(syncClock = prefs.autoSyncClockOnConnect)
                    if (bleTransport.state.value is BleConnectionState.AuthFailed) {
                        setRoute(ActiveRoute.NONE)
                        return
                    }
                    if (firstStatus != null) {
                        bleBackoffMs = 1_500L
                        acceptIncomingStatus(firstStatus, bypassSettle = true)
                        ensureConfigsLoaded(device, viaBle = true, knownZones = firstStatus.sortedZoneIds)
                    }

                    // Active BLE polling loop
                    while (scope.isActive && bleTransport.state.value.isConnected) {
                        val currentPref = repository.preferences.value.transportPreference
                        if (currentPref == TransportPreference.CLOUD_ONLY) {
                            bleTransport.disconnect("switched to Cloud-Only")
                            break
                        }
                        delay(repository.preferences.value.blePollSeconds.coerceIn(3, 60) * 1_000L)
                        if (!bleTransport.state.value.isConnected) break
                        val polled = bleTransport.fetchStatus()
                        if (polled != null) {
                            consecutiveMissed = 0
                            bleBackoffMs = 1_500L
                            acceptIncomingStatus(polled)
                        } else {
                            consecutiveMissed++
                            logger.w(LogCategory.ARBITER, "BLE missed status ($consecutiveMissed/3)")
                            if (consecutiveMissed >= 3) {
                                bleTransport.disconnect("3 consecutive unanswered status polls")
                                break
                            }
                        }
                    }
                } else if (bleTransport.state.value is BleConnectionState.AuthFailed) {
                    // Halt auto-retry loop until user corrects passcode!
                    setRoute(ActiveRoute.NONE)
                    return
                } else if (
                    bleTransport.state.value is BleConnectionState.BusyByOtherClient &&
                    prefs.mobConfig.enabled &&
                    prefs.mobConfig.autoRequestOnBusy &&
                    mobCoordinator.snapshot().activePrimary != null
                ) {
                    mobRequestPrimaryControl()
                }
            }

            // 2) Seamless Cloud MQTT fallback (or Cloud-Only mode)
            val cloudTopic = device.cloudTopic
            if (canCloud && !cloudTopic.isNullOrBlank() && scope.isActive) {
                logger.i(LogCategory.ARBITER, "Routing via AWS IoT Cloud MQTT ($cloudTopic)")
                val cloudOk = cloudTransport.connect(
                    certPem = cloudCreds.certPem,
                    keyPem = cloudCreds.keyPem,
                    topic = cloudTopic,
                    canonicalEmail = cloudCreds.canonicalEmail,
                    knownModelPrefix = device.modelPrefix,
                )
                if (cloudOk) {
                    setRoute(ActiveRoute.CLOUD)
                    val firstStatus = cloudTransport.fetchStatus()
                    if (firstStatus != null) {
                        acceptIncomingStatus(firstStatus, bypassSettle = true)
                        ensureConfigsLoaded(device, viaBle = false, knownZones = firstStatus.sortedZoneIds)
                    }
                    var cloudCycles = 0
                    while (scope.isActive && cloudTransport.state.value is CloudConnectionState.Connected) {
                        val currentPref = repository.preferences.value.transportPreference
                        if (currentPref == TransportPreference.BLE_ONLY) {
                            cloudTransport.disconnect()
                            break
                        }
                        delay(repository.preferences.value.cloudPollSeconds.coerceIn(15, 300) * 1_000L)
                        val polled = cloudTransport.fetchStatus()
                        if (polled != null) acceptIncomingStatus(polled)
                        cloudCycles++
                        // In AUTO mode, periodically re-check BLE every ~4 minutes in case user walked back into RV
                        if (canBle && currentPref == TransportPreference.AUTO && cloudCycles >= 8) {
                            logger.d(LogCategory.ARBITER, "Periodic local-first BLE proximity re-check")
                            break
                        }
                    }
                    continue
                }
            }

            setRoute(ActiveRoute.NONE)
            delay(bleBackoffMs)
            bleBackoffMs = (bleBackoffMs * 2).coerceAtMost(15_000L)
        }
    }

    private suspend fun ensureConfigsLoaded(
        device: SavedThermostat,
        viaBle: Boolean,
        knownZones: List<Int>,
    ) {
        val currentConfigs = _zoneConfigs.value
        val targets = if (knownZones.isNotEmpty()) knownZones else (0 until EasyTouchConstants.MAX_CONFIG_ZONES).toList()
        val missing = targets.filter { it !in currentConfigs }
        if (missing.isEmpty()) return

        val fetched = if (viaBle) {
            bleTransport.fetchZoneConfigs(missing)
        } else {
            cloudTransport.fetchZoneConfigs(missing)
        }
        if (fetched.isNotEmpty()) {
            val merged = currentConfigs + fetched
            _zoneConfigs.value = merged
            repository.updateThermostat(device.id) { it.copy(cachedConfigs = merged) }
            logger.i(LogCategory.ARBITER, "Loaded capabilities for zones ${fetched.keys.sorted()}")
        }
    }

    private fun acceptIncomingStatus(status: ThermostatStatus, bypassSettle: Boolean = false) {
        val device = repository.activeThermostat()
        if (device != null) {
            repository.updateThermostat(device.id) {
                it.copy(
                    serial = status.serial.ifBlank { it.serial },
                    modelPrefix = status.modelPrefix.ifBlank { it.modelPrefix },
                    lastStatus = status,
                )
            }
            onStatusPublished(device, status)
        }
        if (!bypassSettle && coalescer.shouldIgnoreStaleStatus()) {
            logger.d(LogCategory.ARBITER, "Suppressing in-flight poll during post-change settle window")
            return
        }
        _liveStatus.value = coalescer.applyOptimisticOverlay(status)
        _transportSnapshot.update { it.copy(lastSyncedAtMs = status.receivedAtMs) }
        cycleTracker.record(status)
        val oatCfg = repository.preferences.value.oatAirflowConfig
        _zoneOatSnapshots.value = oatTracker.recordStatus(
            status = status,
            config = oatCfg,
            activeSweepZoneId = oatSweepCoordinator.activeZoneId,
            activeSweepRemainingSec = oatSweepCoordinator.remainingSeconds(),
        )
        if (device != null) {
            tickOatSweep(device, status)
            updateResolvedOutdoor(status)
            evaluateBtSensorsAndAlerts(device, status)
            evaluateAutoHeatCutoff(device, status)
        }
    }

    fun requestOatFanSweep(zoneId: Int) {
        oatSweepCoordinator.requestSweep(zoneId)
        val device = repository.activeThermostat() ?: return
        val status = _liveStatus.value ?: return
        tickOatSweep(device, status)
    }

    fun requestOatFanSweepAll() {
        val status = _liveStatus.value ?: return
        oatSweepCoordinator.requestSweepAll(status.sortedZoneIds)
        val device = repository.activeThermostat() ?: return
        tickOatSweep(device, status)
    }

    fun cancelOatFanSweep() {
        sweepTimerJob?.cancel()
        sweepTimerJob = null
        val restore = oatSweepCoordinator.cancelActive()
        if (restore != null) {
            logger.i(LogCategory.ARBITER, "OAT fan sweep canceled on Z${restore.zoneId + 1}; restoring prior mode")
            enqueueChange(restore.zoneId, restore.changes, immediate = true)
        }
        _liveStatus.value?.let { st ->
            _zoneOatSnapshots.value = oatTracker.snapshots(repository.preferences.value.oatAirflowConfig)
            updateResolvedOutdoor(st)
        }
    }

    private fun tickOatSweep(device: SavedThermostat, status: ThermostatStatus) {
        if (effectiveRoute() == ActiveRoute.NONE) return
        val prefs = repository.preferences.value
        val hasBtExt = resolveBtExteriorTempF() != null
        val modelPrefix = status.modelPrefix.ifBlank { device.modelPrefix }
        val action = oatSweepCoordinator.tick(
            status = status,
            zoneConfigs = _zoneConfigs.value,
            modelPrefix = modelPrefix,
            oatSnapshots = _zoneOatSnapshots.value,
            config = prefs.oatAirflowConfig,
            hasBtExterior = hasBtExt,
        )
        when (action) {
            is OatSweepAction.StartSweep -> {
                logger.i(LogCategory.ARBITER, "Starting ${action.durationSec}s OAT fan sweep on Z${action.zoneId + 1}")
                enqueueChange(action.zoneId, action.changes, immediate = true)
                ensureSweepCountdownRunning()
            }
            is OatSweepAction.RestoreAfterSweep -> {
                logger.i(LogCategory.ARBITER, "Completed OAT fan sweep on Z${action.zoneId + 1} (captured ${action.capturedOatF}°F); restoring prior mode")
                enqueueChange(action.zoneId, action.changes, immediate = true)
                // If additional zones were queued (Sweep All), schedule next tick shortly after restore
                if (oatSweepCoordinator.activeZoneId == null) {
                    sweepTimerJob?.cancel()
                    sweepTimerJob = null
                }
            }
            is OatSweepAction.AbortedByUser -> {
                logger.i(LogCategory.ARBITER, "OAT fan sweep on Z${action.zoneId + 1} yielded to user mode change")
                sweepTimerJob?.cancel()
                sweepTimerJob = null
            }
            is OatSweepAction.SkippedAlreadyActive -> {
                logger.i(LogCategory.ARBITER, action.reason)
                _mobBanner.value = action.reason
            }
            null -> if (oatSweepCoordinator.activeZoneId != null) ensureSweepCountdownRunning()
        }
        _zoneOatSnapshots.value = oatTracker.snapshots(
            config = prefs.oatAirflowConfig,
            activeSweepZoneId = oatSweepCoordinator.activeZoneId,
            activeSweepRemainingSec = oatSweepCoordinator.remainingSeconds(),
        )
    }

    private fun ensureSweepCountdownRunning() {
        if (sweepTimerJob?.isActive == true) return
        sweepTimerJob = scope.launch {
            while (isActive && oatSweepCoordinator.activeZoneId != null) {
                delay(3_000L)
                val dev = repository.activeThermostat() ?: break
                val st = _liveStatus.value ?: break
                _zoneOatSnapshots.value = oatTracker.snapshots(
                    config = repository.preferences.value.oatAirflowConfig,
                    activeSweepZoneId = oatSweepCoordinator.activeZoneId,
                    activeSweepRemainingSec = oatSweepCoordinator.remainingSeconds(),
                )
                updateResolvedOutdoor(st)
                if (oatSweepCoordinator.remainingSeconds() <= 0L) {
                    refreshNow(forceBypassSettle = true)
                    tickOatSweep(dev, _liveStatus.value ?: st)
                }
            }
        }
    }

    fun dismissAlert(alertId: String) {
        driftMonitor.dismiss(alertId)
        _activeAlerts.value = _activeAlerts.value.filterNot { it.id == alertId }
    }

    fun reevaluateVirtualZonesNow() {
        val device = repository.activeThermostat() ?: return
        val status = _liveStatus.value ?: return
        _zoneOatSnapshots.value = oatTracker.snapshots(
            config = repository.preferences.value.oatAirflowConfig,
            activeSweepZoneId = oatSweepCoordinator.activeZoneId,
            activeSweepRemainingSec = oatSweepCoordinator.remainingSeconds(),
        )
        updateResolvedOutdoor(status)
        evaluateBtSensorsAndAlerts(device, status)
        evaluateAutoHeatCutoff(device, status)
    }

    private fun resolveBtExteriorTempF(): Double? {
        val prefs = repository.preferences.value
        val readings = envSensorScanner?.readings?.value.orEmpty()
        val staleMs = prefs.driftAlertConfig.staleSensorMinutes.coerceIn(1, 60) * 60_000L
        val now = System.currentTimeMillis()
        val extTemps = prefs.assignedSensors
            .filter { it.role == SensorRole.EXTERIOR }
            .mapNotNull { assigned ->
                val r = readings[assigned.mac.uppercase()] ?: return@mapNotNull null
                if (now - r.timestampMs > staleMs || r.smartHomeDisabledHint) return@mapNotNull null
                r.tempF?.plus(assigned.tempOffsetF)
            }
        return extTemps.takeIf { it.isNotEmpty() }?.average()
    }

    private fun updateResolvedOutdoor(status: ThermostatStatus) {
        val oatCfg = repository.preferences.value.oatAirflowConfig
        val btExt = resolveBtExteriorTempF()
        val activeSweepZ = oatSweepCoordinator.activeZoneId
        val sweepRem = oatSweepCoordinator.remainingSeconds()
        val map = linkedMapOf<Int, ResolvedOutdoorTemp>()
        for (zId in status.sortedZoneIds) {
            map[zId] = oatTracker.resolveForZone(
                zoneId = zId,
                status = status,
                btExteriorTempF = btExt,
                config = oatCfg,
                activeSweepZoneId = activeSweepZ,
                activeSweepRemainingSec = sweepRem,
            )
        }
        _resolvedOutdoorByZone.value = map
    }

    private fun evaluateBtSensorsAndAlerts(device: SavedThermostat, status: ThermostatStatus) {
        val prefs = repository.preferences.value
        val readings = envSensorScanner?.readings?.value.orEmpty()
        val alertCfg = prefs.driftAlertConfig
        val staleMs = alertCfg.staleSensorMinutes.coerceIn(1, 60) * 60_000L
        val resolvedByZone = _resolvedOutdoorByZone.value
        val modelPrefix = status.modelPrefix.ifBlank { device.modelPrefix }

        val nextVirtuals = linkedMapOf<Int, VirtualZoneSnapshot>()
        val allAlerts = mutableListOf<ClimateAlert>()

        for ((zoneId, z) in status.zones) {
            val resolvedOutdoor = resolvedByZone[zoneId]
            val assignedForZone = prefs.assignedSensors.filter {
                it.role == SensorRole.ZONE_CONTROL && it.zoneId == zoneId
            }
            val zoneReadings = assignedForZone.mapNotNull { assigned ->
                val raw = readings[assigned.mac.uppercase()] ?: return@mapNotNull null
                raw.copy(tempF = raw.tempF?.plus(assigned.tempOffsetF))
            }
            val vCfg = device.virtualControlFor(zoneId)
            val zCfg = _zoneConfigs.value[zoneId]?.takeIf { it.isValid }
                ?: ZoneConfig.fallbackFor(zoneId, modelPrefix)

            val vOut = virtualZoneController.evaluate(
                zone = z,
                zoneConfig = zCfg,
                modelPrefix = modelPrefix,
                virtualCfg = vCfg,
                zoneReadings = zoneReadings,
                exteriorTempF = resolvedOutdoor?.tempF,
                staleTimeoutMs = staleMs,
                exteriorOatStagnant = resolvedOutdoor?.isStagnant == true,
            )
            if (assignedForZone.isNotEmpty() || vCfg.enabled) {
                nextVirtuals[zoneId] = vOut.snapshot
            }
            if (vOut.changesToSend.isNotEmpty() && effectiveRoute() != ActiveRoute.NONE) {
                logger.i(
                    LogCategory.ARBITER,
                    "Virtual zone Z${zoneId + 1} -> ${vOut.changesToSend} (${vOut.snapshot.summary})",
                )
                enqueueChange(zoneId, vOut.changesToSend, immediate = true)
            }

            val measuredTemp = vOut.snapshot.remoteTempF ?: z.insideTempF.toDouble()
            val targetTemp = if (vCfg.enabled) {
                when (z.mode?.category) {
                    dev.easytouch.rv.protocol.ModeCategory.AUTO ->
                        if (measuredTemp >= vCfg.targetAutoCoolF) vCfg.targetAutoCoolF.toDouble()
                        else vCfg.targetAutoHeatF.toDouble()
                    else -> vCfg.targetTempF.toDouble()
                }
            } else {
                z.activeSingleSetpoint()?.toDouble()
            }

            allAlerts += driftMonitor.evaluateZone(
                zone = z,
                zoneName = device.zoneLabel(zoneId),
                systemPower = status.systemPower,
                measuredTempF = measuredTemp,
                measuredHumidity = vOut.snapshot.remoteHumidity,
                co2Ppm = vOut.snapshot.co2Ppm,
                radonBqM3 = vOut.snapshot.radonBqM3,
                targetTempF = targetTemp,
                sensorStale = vCfg.enabled && vOut.snapshot.isStale,
                config = alertCfg,
            )
        }

        // Also check Monitor-Only Aranet sensors for CO2 / Radon air-quality alerts!
        val nowMs = System.currentTimeMillis()
        for (assigned in prefs.assignedSensors.filter { it.role == SensorRole.MONITOR_ONLY }) {
            val r = readings[assigned.mac.uppercase()] ?: continue
            if (nowMs - r.timestampMs > staleMs || r.smartHomeDisabledHint) continue
            r.co2Ppm?.let { co2 ->
                if (alertCfg.enabled && co2 >= alertCfg.highCo2Ppm) {
                    val critical = co2 >= alertCfg.criticalCo2Ppm
                    allAlerts += ClimateAlert(
                        id = "co2_mon_${assigned.mac}",
                        kind = dev.easytouch.rv.sensors.DriftAlertKind.HIGH_CO2,
                        severity = if (critical) dev.easytouch.rv.sensors.AlertSeverity.CRITICAL else dev.easytouch.rv.sensors.AlertSeverity.WARNING,
                        zoneId = null,
                        title = "${assigned.customName}: CO₂ $co2 ppm",
                        message = "CO₂ above ${if (critical) alertCfg.criticalCo2Ppm else alertCfg.highCo2Ppm} ppm. Crack a vent for fresh air.",
                        detectedAtMs = nowMs,
                    )
                }
            }
            r.radonBqM3?.let { radon ->
                if (alertCfg.enabled && radon >= alertCfg.radonWarningBqM3) {
                    val critical = radon >= alertCfg.radonCriticalBqM3
                    val readingStr = if (alertCfg.radonUsePciL) {
                        String.format("%.2f pCi/L (%d Bq/m³)", radon / 37.0, radon)
                    } else "$radon Bq/m³"
                    allAlerts += ClimateAlert(
                        id = "radon_mon_${assigned.mac}",
                        kind = dev.easytouch.rv.sensors.DriftAlertKind.HIGH_RADON,
                        severity = if (critical) dev.easytouch.rv.sensors.AlertSeverity.CRITICAL else dev.easytouch.rv.sensors.AlertSeverity.WARNING,
                        zoneId = null,
                        title = "${assigned.customName}: Elevated Radon",
                        message = "Radon reading $readingStr. Increase fresh-air ventilation.",
                        detectedAtMs = nowMs,
                    )
                }
            }
        }

        _virtualSnapshots.value = nextVirtuals
        _activeAlerts.value = allAlerts
        if (allAlerts.isNotEmpty()) {
            alertNotifier?.notifyAlerts(allAlerts)
        }
    }

    private fun evaluateAutoHeatCutoff(device: SavedThermostat, status: ThermostatStatus) {
        val decisions = linkedMapOf<Int, AutoHeatDecision>()
        val resolvedByZone = _resolvedOutdoorByZone.value
        for ((zoneId, z) in status.zones) {
            val cutoffCfg = device.autoHeatCutoffFor(zoneId)
            if (!cutoffCfg.enabled) continue
            val zoneCfg = _zoneConfigs.value[zoneId]?.takeIf { it.isValid }
                ?: ZoneConfig.fallbackFor(zoneId, status.modelPrefix.ifBlank { device.modelPrefix })
            val profile = device.furnaceProfileFor(zoneId)
            val decision = autoHeatController.evaluate(
                status = status,
                zone = z,
                zoneConfig = zoneCfg,
                cutoffConfig = cutoffCfg,
                furnaceProfile = profile,
                outdoorReading = resolvedByZone[zoneId],
            )
            if (decision != null) {
                decisions[zoneId] = decision
                val targetMode = decision.recommendedModeCode
                if (targetMode != null) {
                    logger.i(
                        LogCategory.ARBITER,
                        "Auto heat changeover Z${zoneId + 1} -> mode $targetMode (${decision.reason})",
                    )
                    val changes = linkedMapOf<String, Any>("mode" to targetMode)
                    if (status.systemPower == false) changes["power"] = 1
                    enqueueChange(zoneId, changes, immediate = true)
                }
            }
        }
        _autoHeatDecisions.value = decisions
    }

    private fun setRoute(route: ActiveRoute) {
        _transportSnapshot.update { it.copy(activeRoute = route) }
        updateSnapshotFromStates()
    }

    private fun updateSnapshotFromStates(
        bleState: BleConnectionState = bleTransport.state.value,
        cloudState: CloudConnectionState = cloudTransport.state.value,
    ) {
        _transportSnapshot.update { cur ->
            val route = when {
                bleState.isConnected -> ActiveRoute.BLE
                cloudState is CloudConnectionState.Connected -> ActiveRoute.CLOUD
                cur.activeRoute == ActiveRoute.BLE && !bleState.isConnected -> ActiveRoute.NONE
                cur.activeRoute == ActiveRoute.CLOUD && cloudState !is CloudConnectionState.Connected -> ActiveRoute.NONE
                else -> cur.activeRoute
            }
            val statusLine: String
            val hint: String?
            val isConnecting: Boolean
            val needsPass: Boolean

            when (route) {
                ActiveRoute.BLE -> {
                    statusLine = bleState.shortLabel()
                    hint = if (bleState is BleConnectionState.Connected) {
                        "MTU ${bleState.mtu} · ${if (bleState.writeNoResponse) "NoResp" else "Ack"} · ${if (bleState.notifyEnabled) "Notify" else "ReadPoll"}"
                    } else null
                    isConnecting = !bleState.isConnected
                    needsPass = false
                }
                ActiveRoute.CLOUD -> {
                    statusLine = when (cloudState) {
                        CloudConnectionState.Connected -> "Cloud · Wi-Fi"
                        CloudConnectionState.Connecting -> "Cloud Connecting…"
                        is CloudConnectionState.Error -> "Cloud Error"
                        else -> "Cloud Offline"
                    }
                    hint = when {
                        bleState is BleConnectionState.BusyByOtherClient -> "Using Cloud (BLE busy by another client)"
                        bleState is BleConnectionState.OutOfRange -> "Using Cloud (out of BLE range)"
                        cloudState is CloudConnectionState.Error -> cloudState.detail
                        else -> "Persistent mTLS AWS IoT"
                    }
                    isConnecting = cloudState is CloudConnectionState.Connecting
                    needsPass = false
                }
                ActiveRoute.NONE -> {
                    statusLine = when {
                        bleState !is BleConnectionState.Idle -> bleState.shortLabel()
                        cloudState is CloudConnectionState.Connecting -> "Cloud Connecting…"
                        cloudState is CloudConnectionState.Error -> "Cloud Error"
                        else -> "Disconnected"
                    }
                    hint = when (bleState) {
                        is BleConnectionState.AuthFailed -> bleState.message
                        is BleConnectionState.BusyByOtherClient -> bleState.detail
                        is BleConnectionState.OutOfRange -> bleState.detail
                        is BleConnectionState.Error -> bleState.detail
                        BleConnectionState.PermissionRequired -> "Grant Nearby Devices permission (no Location needed)"
                        BleConnectionState.BluetoothOff -> "Enable Bluetooth or use Cloud Wi-Fi"
                        else -> (cloudState as? CloudConnectionState.Error)?.detail
                    }
                    isConnecting = bleState is BleConnectionState.Scanning ||
                        bleState is BleConnectionState.Connecting ||
                        bleState is BleConnectionState.Negotiating ||
                        bleState is BleConnectionState.Authenticating ||
                        cloudState is CloudConnectionState.Connecting
                    needsPass = bleState is BleConnectionState.AuthFailed
                }
            }

            cur.copy(
                activeRoute = route,
                bleState = bleState,
                cloudState = cloudState,
                statusLine = statusLine,
                detailHint = hint,
                isConnecting = isConnecting,
                requiresPasscodePrompt = needsPass,
            )
        }
    }

    suspend fun shutdown() {
        supervisorJob?.cancel()
        backgroundGraceJob?.cancel()
        sweepTimerJob?.cancel()
        mobTickJob?.cancel()
        mobAdvertiser?.stopAdvertising()
        alertNotifier?.cancelMobHandoffChallenge()
        coalescer.cancelAll()
        bleTransport.disconnect("shutdown")
        cloudTransport.disconnect()
    }
}
