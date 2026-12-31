package dev.easytouch.rv.transport

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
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
import dev.easytouch.rv.protocol.HvacActiveState
import dev.easytouch.rv.protocol.ModeCategory
import dev.easytouch.rv.protocol.ScheduleDay
import dev.easytouch.rv.protocol.ScheduleEvent
import dev.easytouch.rv.protocol.ThermostatStatus
import dev.easytouch.rv.protocol.ZoneConfig
import dev.easytouch.rv.sensors.BtEnvSensorScanner
import dev.easytouch.rv.sensors.ClimateAlert
import dev.easytouch.rv.sensors.ClimateAlertNotifier
import dev.easytouch.rv.sensors.OatAirflowTracker
import dev.easytouch.rv.sensors.OatFanSweepCoordinator
import dev.easytouch.rv.sensors.OatSweepAction
import dev.easytouch.rv.sensors.ResolvedOutdoorTemp
import dev.easytouch.rv.sensors.SensorAutomationController
import dev.easytouch.rv.sensors.SensorAutomationRuleStatus
import dev.easytouch.rv.sensors.SensorRole
import dev.easytouch.rv.sensors.VirtualZoneController
import dev.easytouch.rv.sensors.VirtualZoneSnapshot
import dev.easytouch.rv.sensors.ZoneAutomationLock
import dev.easytouch.rv.sensors.ZoneDriftMonitor
import dev.easytouch.rv.sensors.ZoneOatSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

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
    val sensorAutomationController = SensorAutomationController()
    val driftMonitor = ZoneDriftMonitor()
    val oatTracker = OatAirflowTracker()
    val oatSweepCoordinator = OatFanSweepCoordinator()
    val mobCoordinator = MobCoordinator()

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

    private val _mobSnapshot = MutableStateFlow(MobSnapshot())
    val mobSnapshot: StateFlow<MobSnapshot> = _mobSnapshot.asStateFlow()

    private val _mobBanner = MutableStateFlow<String?>(null)
    val mobBanner: StateFlow<String?> = _mobBanner.asStateFlow()

    // Lifecycle, evaluation, MOB, and timer synchronization primitives
    private val lifecycleMutex = Mutex()
    private val evalMutex = Mutex()
    private val mobActionLock = Any()
    private val timerLock = Any()
    private val supervisorGeneration = AtomicLong(0L)
    private val dismissedAlertTimestamps = ConcurrentHashMap<String, Long>()

    @Volatile private var activeDeviceId: String? = repository.activeThermostat()?.id
    @Volatile private var lastSupervisorDeviceId: String? = null
    @Volatile private var connectedBleMac: String? = null
    @Volatile private var connectedCloudTopic: String? = null
    @Volatile private var supervisorStarting: Boolean = false
    @Volatile private var pausedInBackground: Boolean = false
    @Volatile private var activeConnectionStartedAtMs: Long? = null
    @Volatile private var lastActiveRouteForConnClock: ActiveRoute = ActiveRoute.NONE

    private var supervisorJob: Job? = null
    private var backgroundGraceJob: Job? = null
    private var sweepTimerJob: Job? = null
    private var mobTickJob: Job? = null
    private var postWriteRefreshJob: Job? = null

    // Query actual ProcessLifecycleOwner state so headless cold-starts (Widget / Tile / Broadcast)
    // do not falsely start background BLE scanning & 1s MOB ticks with isForeground=true.
    @Volatile
    private var isForeground: Boolean = runCatching {
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }.getOrDefault(false)

    val coalescer = CommandCoalescer(
        scope = scope,
        onDispatch = { zoneId, _, json ->
            val route = effectiveRoute()
            val ok = sendRawChange(json)
            if (ok) {
                logger.i(LogCategory.ARBITER, "Applied Change for zone $zoneId via $route")
            } else {
                logger.w(LogCategory.ARBITER, "Change failed for zone $zoneId; refreshing actual state")
            }
            // Schedule post-write refresh in a separate tracked job outside coalescer's dispatch
            // so rapid follow-up taps never cancel the write or stall/cancel the refresh.
            schedulePostWriteRefresh(delayMs = if (ok) 1_400L else 250L)
            ok
        },
    )

    init {
        bleTransport.onAdaptiveNoResponseDetected = { mac ->
            scope.launch {
                val active = repository.activeThermostat()
                if (active != null && active.bleMac.equals(mac, ignoreCase = true)) {
                    repository.updateThermostat(active.id) { it.copy(preferNoResponseWrite = true) }
                }
            }
        }
        cloudTransport.onAsyncStatusReceived = { incoming ->
            val expectedId = activeDeviceId
            scope.launch {
                acceptIncomingStatus(incoming, expectedDeviceId = expectedId)
            }
        }
        envSensorScanner?.onMobBeaconReceived = { frame, rssi ->
            runMobTransition { mobCoordinator.onBeaconReceived(frame, rssi) }
        }
        scope.launch {
            bleTransport.state.collect {
                updateSnapshotFromStates()
                refreshMobContext()
            }
        }
        scope.launch {
            cloudTransport.state.collect {
                updateSnapshotFromStates()
            }
        }
        refreshMobContext()
    }

    fun isBleConnectedPrimary(): Boolean = bleTransport.state.value.isConnected

    fun isSupervisorRunning(): Boolean = (supervisorJob?.isActive == true) || supervisorStarting

    fun hasActiveConnection(): Boolean =
        bleTransport.state.value.isConnected || cloudTransport.state.value is CloudConnectionState.Connected

    /**
     * Reacts immediately to Android system Bluetooth OFF/ON changes:
     * - When BT turns OFF while BLE is active, disconnects BLE right away so AUTO mode fails over
     *   to Cloud MQTT immediately instead of stalling for missed poll timeouts.
     * - When BT turns ON while foregrounded, retries MOB advertising and restarts the supervisor
     *   if currently disconnected or stuck in `BluetoothOff`.
     */
    fun onBluetoothStateChanged() {
        refreshMobContext()
        scope.launch {
            val btOn = bleTransport.isBluetoothEnabled()
            if (!btOn) {
                lifecycleMutex.withLock {
                    if (bleTransport.state.value.isConnected || bleTransport.state.value is BleConnectionState.Connecting) {
                        bleTransport.disconnect("Bluetooth turned off")
                        connectedBleMac = null
                    }
                    updateSnapshotFromStates()
                }
            } else {
                mobAdvertiser?.retryPendingIfPermitted()
                val shouldKick = isForeground &&
                    !pausedInBackground &&
                    repository.activeThermostat() != null &&
                    (!isSupervisorRunning() || bleTransport.state.value is BleConnectionState.BluetoothOff || !bleTransport.state.value.isConnected)
                if (shouldKick && repository.preferences.value.transportPreference != TransportPreference.CLOUD_ONLY) {
                    startForActiveThermostat()
                } else {
                    updateSnapshotFromStates()
                }
            }
        }
    }

    private fun effectiveRoute(): ActiveRoute = when {
        bleTransport.state.value.isConnected -> ActiveRoute.BLE
        cloudTransport.state.value is CloudConnectionState.Connected -> ActiveRoute.CLOUD
        else -> ActiveRoute.NONE
    }

    fun consumeMobBanner() {
        _mobBanner.value = null
    }

    fun refreshMobContext() {
        val prefs = repository.preferences.value
        val active = repository.activeThermostat()
        val key = active?.bleMac?.takeIf { it.isNotBlank() } ?: active?.serial.orEmpty()
        val anyVirtualActive = active?.zoneVirtualControl?.values?.any { it.enabled } == true
        val bleConnected = bleTransport.state.value.isConnected
        runMobTransition {
            mobCoordinator.updateContext(
                newConfig = prefs.mobConfig,
                thermostatKey = key,
                isBleConnected = bleConnected,
                isVirtualControlActive = anyVirtualActive,
                isAppForeground = isForeground,
            )
        }
        val allowBackgroundMob = isForeground || bleConnected
        if (prefs.mobConfig.enabled && allowBackgroundMob) {
            envSensorScanner?.setAssignedSensorMacs(prefs.assignedSensors.map { it.mac })
            envSensorScanner?.startListening(highDuty = false)
            ensureMobTickRunning()
        } else {
            stopMobTick()
        }
    }

    fun mobRequestPrimaryControl() {
        runMobTransition { mobCoordinator.requestPrimaryControl() }
        if (repository.preferences.value.mobConfig.enabled) {
            ensureMobTickRunning()
        }
    }

    fun mobCancelHandoffRequest() {
        runMobTransition { mobCoordinator.cancelHandoffRequest() }
    }

    fun mobStayPrimary() {
        runMobTransition { mobCoordinator.stayPrimary() }
    }

    fun mobYieldNow() {
        runMobTransition { mobCoordinator.yieldNow(autoExpired = false) }
    }

    private fun ensureMobTickRunning() {
        synchronized(timerLock) {
            if (mobTickJob?.isActive == true) return
            mobTickJob = scope.launch {
                while (isActive && repository.preferences.value.mobConfig.enabled) {
                    delay(1_000L)
                    runMobTransition { mobCoordinator.tick() }
                }
            }
        }
    }

    private fun stopMobTick() {
        synchronized(timerLock) {
            mobTickJob?.cancel()
            mobTickJob = null
        }
    }

    /**
     * Executes a [MobCoordinator] transition and all immediate synchronous side effects
     * (advertiser updates, notifications, snapshot/banner updates) atomically under
     * [mobActionLock] so concurrent callers can never apply beacons or notifications out of order.
     */
    private fun runMobTransition(transition: () -> List<MobAction>) {
        val asyncActions = mutableListOf<MobAction>()
        synchronized(mobActionLock) {
            val actions = transition()
            _mobSnapshot.value = mobCoordinator.snapshot()
            for (action in actions) {
                when (action) {
                    is MobAction.StartAdvertising -> mobAdvertiser?.startAdvertising(action.frame)
                    MobAction.StopAdvertising -> mobAdvertiser?.stopAdvertising()
                    is MobAction.NotifyIncomingChallenge -> {
                        logger.i(
                            LogCategory.ARBITER,
                            "MOB handoff challenge from ${action.challenge.challengerName} (${action.challenge.timeoutSec}s)",
                        )
                        alertNotifier?.showMobHandoffChallenge(action.challenge)
                    }
                    MobAction.DismissChallengeNotification -> alertNotifier?.cancelMobHandoffChallenge()
                    is MobAction.Banner -> _mobBanner.value = action.message
                    is MobAction.ReleaseThermostatBle,
                    is MobAction.AssumePrimaryBle -> asyncActions += action
                }
            }
        }
        for (action in asyncActions) {
            when (action) {
                is MobAction.ReleaseThermostatBle -> handleMobReleaseBle(action.reason)
                is MobAction.AssumePrimaryBle -> {
                    logger.i(LogCategory.ARBITER, "MOB assuming Primary BLE: ${action.reason}")
                    startForActiveThermostat()
                }
                else -> Unit
            }
        }
    }

    private fun handleMobReleaseBle(reason: String) {
        logger.i(LogCategory.ARBITER, "MOB releasing thermostat BLE: $reason")
        val gen = supervisorGeneration.incrementAndGet()
        scope.launch {
            lifecycleMutex.withLock {
                if (supervisorGeneration.get() != gen) return@withLock
                val prevJob = supervisorJob
                supervisorJob = null
                supervisorStarting = false
                prevJob?.cancelAndJoin()

                cancelSweepAndRestoreBeforeDisconnect()
                restoreAutomationZonesBeforeDisconnect()
                restoreIdleVirtualZonesBeforeDisconnect()
                withTimeoutOrNull(2_500L) { coalescer.flushNow() }
                coalescer.cancelAll()
                cancelPostWriteRefresh()

                bleTransport.disconnect(reason)
                connectedBleMac = null
                val prefs = repository.preferences.value
                if (!isForeground && prefs.assignedSensors.isEmpty() && !prefs.mobConfig.enabled) {
                    envSensorScanner?.stopListening()
                }
                updateSnapshotFromStates()

                // Resume supervisor cleanly only if still allowed & not superseded
                val dev = repository.activeThermostat()
                val allowResume = isForeground || !prefs.politeBleRelease
                if (allowResume && dev != null && !pausedInBackground && supervisorGeneration.get() == gen) {
                    supervisorJob = scope.launch { runSupervisorLoop(dev.id) }
                }
            }
            refreshMobContext()
        }
    }

    private suspend fun cancelSweepAndRestoreBeforeDisconnect() {
        cancelSweepTimer()
        val restore = evalMutex.withLock {
            oatSweepCoordinator.cancelActive()
        }
        if (restore != null && effectiveRoute() != ActiveRoute.NONE) {
            logger.i(LogCategory.ARBITER, "Restoring prior mode on Z${restore.zoneId + 1} before disconnect (canceled active OAT sweep)")
            sendRawChange(EasyTouchCodec.buildChange(restore.zoneId, restore.changes))
        }
    }

    private suspend fun restoreAutomationZonesBeforeDisconnect() {
        val activeDev = repository.activeThermostat() ?: return
        val curStatus = _liveStatus.value ?: return
        if (effectiveRoute() == ActiveRoute.NONE) return
        val modelPrefix = curStatus.modelPrefix.ifBlank { activeDev.modelPrefix }
        val restores = evalMutex.withLock {
            sensorAutomationController.buildDisconnectRestoreChanges(
                status = curStatus,
                zoneConfigs = _zoneConfigs.value,
                modelPrefix = modelPrefix,
            )
        }
        for ((zId, changes) in restores) {
            if (changes.isNotEmpty()) {
                logger.i(LogCategory.ARBITER, "Restoring sensor automation override $changes on Z${zId + 1} before release")
                sendRawChange(EasyTouchCodec.buildChange(zId, changes))
            }
        }
        _zoneAutomationLocks.value = emptyMap()
    }

    private suspend fun restoreIdleVirtualZonesBeforeDisconnect() {
        val activeDev = repository.activeThermostat() ?: return
        val curStatus = _liveStatus.value ?: return
        if (effectiveRoute() == ActiveRoute.NONE) return
        for ((zId, z) in curStatus.zones) {
            val vCfg = activeDev.virtualControlFor(zId)
            if (!vCfg.enabled) continue
            val state = z.activeState(curStatus.systemPower)
            val isRunningCycle = state == HvacActiveState.HEATING || state == HvacActiveState.COOLING
            if (isRunningCycle) {
                logger.i(
                    LogCategory.ARBITER,
                    "Z${zId + 1} actively $state; leaving current wall SP intact on release to avoid short-cycling",
                )
                continue
            }
            val restore = virtualZoneController.buildRestoreTargetChanges(z, vCfg)
            if (restore.isNotEmpty()) {
                logger.i(LogCategory.ARBITER, "Restoring true target $restore on idle Z${zId + 1} before release")
                sendRawChange(EasyTouchCodec.buildChange(zId, restore))
            }
        }
    }

    fun startForActiveThermostat() {
        val gen = supervisorGeneration.incrementAndGet()
        pausedInBackground = false
        cancelBackgroundGraceJob()

        val device = repository.activeThermostat()
        val prevDeviceId = activeDeviceId
        val deviceChanged = device?.id != prevDeviceId
        activeDeviceId = device?.id

        if (deviceChanged || device == null) {
            _liveStatus.value = device?.lastStatus
            _zoneConfigs.value = device?.cachedConfigs.orEmpty()
            _extraData.value = null
            _extraDataByZone.value = emptyMap()
            _autoHeatDecisions.value = emptyMap()
            _virtualSnapshots.value = emptyMap()
            _automationStatuses.value = emptyList()
            _zoneAutomationLocks.value = emptyMap()
            _activeAlerts.value = emptyList()
            _zoneOatSnapshots.value = emptyMap()
            _resolvedOutdoorByZone.value = emptyMap()
            dismissedAlertTimestamps.clear()
            activeConnectionStartedAtMs = null
            cycleTracker.reset()
            virtualZoneController.reset()
            sensorAutomationController.reset()
            driftMonitor.reset()
            autoHeatController.reset()
            oatTracker.reset()
            oatSweepCoordinator.reset()
            cancelSweepTimer()
        }
        coalescer.cancelAll()
        cancelPostWriteRefresh()

        if (device == null) {
            supervisorStarting = false
            _transportSnapshot.value = TransportSnapshot(
                statusLine = "No thermostat configured",
                detailHint = "Scan over Bluetooth or sign in to Micro-Air Cloud to begin.",
            )
        } else {
            supervisorStarting = true
        }

        scope.launch {
            try {
                lifecycleMutex.withLock {
                    if (supervisorGeneration.get() != gen) return@withLock

                    // Always cancel & join prior supervisor loop before mutating transports
                    val prevJob = supervisorJob
                    supervisorJob = null
                    prevJob?.cancelAndJoin()

                    if (supervisorGeneration.get() != gen) return@withLock

                    val curDevice = repository.activeThermostat()
                    val prefs = repository.preferences.value
                    val pref = prefs.transportPreference

                    if (curDevice == null) {
                        cancelSweepTimer()
                        oatSweepCoordinator.reset()
                        coalescer.cancelAll()
                        bleTransport.disconnect("no active thermostat")
                        cloudTransport.disconnect()
                        activeDeviceId = null
                        lastSupervisorDeviceId = null
                        connectedBleMac = null
                        connectedCloudTopic = null
                        _transportSnapshot.value = TransportSnapshot(
                            statusLine = "No thermostat configured",
                            detailHint = "Scan over Bluetooth or sign in to Micro-Air Cloud to begin.",
                        )
                        return@withLock
                    }

                    activeDeviceId = curDevice.id
                    val sessionDeviceChanged = deviceChanged ||
                        (lastSupervisorDeviceId != null && lastSupervisorDeviceId != curDevice.id)
                    val wantBle = !curDevice.bleMac.isNullOrBlank() && pref != TransportPreference.CLOUD_ONLY
                    val wantCloud = !curDevice.cloudTopic.isNullOrBlank() && pref != TransportPreference.BLE_ONLY
                    val bleMacChanged = connectedBleMac != null &&
                        !connectedBleMac.equals(curDevice.bleMac, ignoreCase = true)
                    val cloudTopicChanged = connectedCloudTopic != null &&
                        connectedCloudTopic != curDevice.cloudTopic

                    // Explicitly disconnect any transport disallowed by preference or belonging to a previous device!
                    if (!wantBle || bleMacChanged || sessionDeviceChanged) {
                        if (bleTransport.state.value.isConnected || bleMacChanged || !wantBle || sessionDeviceChanged) {
                            bleTransport.disconnect(
                                when {
                                    !wantBle -> "transport preference $pref"
                                    sessionDeviceChanged || bleMacChanged -> "switched thermostat"
                                    else -> "reconnect"
                                },
                            )
                            connectedBleMac = null
                        }
                    }
                    if (!wantCloud || cloudTopicChanged || sessionDeviceChanged) {
                        if (cloudTransport.state.value !is CloudConnectionState.Disconnected || cloudTopicChanged || !wantCloud || sessionDeviceChanged) {
                            cloudTransport.disconnect()
                            connectedCloudTopic = null
                        }
                    }

                    if (supervisorGeneration.get() != gen) return@withLock

                    lastSupervisorDeviceId = curDevice.id
                    updateSnapshotFromStates()
                    supervisorJob = scope.launch {
                        runSupervisorLoop(curDevice.id)
                    }
                }
            } finally {
                if (supervisorGeneration.get() == gen) {
                    supervisorStarting = false
                }
            }
            refreshMobContext()
        }
    }

    fun onAppForeground() {
        isForeground = true
        pausedInBackground = false
        cancelBackgroundGraceJob()
        virtualZoneController.markWarmupStart()
        sensorAutomationController.markWarmupStart()
        refreshMobContext()
        val device = repository.activeThermostat() ?: return
        if (!isSupervisorRunning()) {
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
        synchronized(timerLock) {
            backgroundGraceJob?.cancel()
            backgroundGraceJob = scope.launch {
                if (graceSec > 0) {
                    logger.d(LogCategory.ARBITER, "Backgrounded — releasing BLE slot in ${graceSec}s")
                    delay(graceSec * 1_000L)
                }
                if (isForeground || !isActive) return@launch

                val gen = supervisorGeneration.incrementAndGet()
                lifecycleMutex.withLock {
                    // Re-verify foreground + cancellation AFTER acquiring lifecycleMutex!
                    if (isForeground || !currentCoroutineContext().isActive || supervisorGeneration.get() != gen) {
                        return@withLock
                    }

                    // 1. Cancel any active OAT fan sweep & restore prior mode so fan never stays stuck ON
                    cancelSweepAndRestoreBeforeDisconnect()

                    // 2. Restore sensor automation fan/mode overrides cleanly before releasing BLE/Cloud
                    restoreAutomationZonesBeforeDisconnect()

                    // 3. Restore virtual BT offsets back to true targets ONLY for idle zones
                    restoreIdleVirtualZonesBeforeDisconnect()

                    // 3. Flush queued user edits cleanly before releasing BLE/Cloud
                    withTimeoutOrNull(3_000L) { coalescer.flushNow() }
                    coalescer.cancelAll()
                    cancelPostWriteRefresh()

                    // Re-check foreground again in case user returned while flushing/restoring!
                    if (isForeground || !currentCoroutineContext().isActive || supervisorGeneration.get() != gen) {
                        return@withLock
                    }

                    logger.i(LogCategory.ARBITER, "Polite BLE release: closing BLE session while backgrounded")
                    pausedInBackground = true
                    supervisorStarting = false
                    val prevJob = supervisorJob
                    supervisorJob = null
                    prevJob?.cancelAndJoin()
                    bleTransport.disconnect("polite background release")
                    cloudTransport.disconnect()
                    connectedBleMac = null
                    connectedCloudTopic = null
                    mobAdvertiser?.stopAdvertising()
                    envSensorScanner?.stopListening()
                    updateSnapshotFromStates()
                }
            }
        }
    }

    private fun cancelBackgroundGraceJob() {
        synchronized(timerLock) {
            backgroundGraceJob?.cancel()
            backgroundGraceJob = null
        }
    }

    fun enqueueChange(zoneId: Int, changes: Map<String, Any>, immediate: Boolean = false) {
        coalescer.enqueue(zoneId, changes, immediate)
        // Push immediate optimistic UI update
        val base = _liveStatus.value ?: repository.activeThermostat()?.lastStatus
        _liveStatus.value = coalescer.applyOptimisticOverlay(base)
    }

    private fun schedulePostWriteRefresh(delayMs: Long) {
        synchronized(timerLock) {
            postWriteRefreshJob?.cancel()
            postWriteRefreshJob = scope.launch {
                if (delayMs > 0L) delay(delayMs)
                refreshNow(forceBypassSettle = true)
            }
        }
    }

    private fun cancelPostWriteRefresh() {
        synchronized(timerLock) {
            postWriteRefreshJob?.cancel()
            postWriteRefreshJob = null
        }
    }

    suspend fun refreshNow(forceBypassSettle: Boolean = false) {
        refreshNowInternal(forceBypassSettle)
    }

    private suspend fun refreshNowInternal(forceBypassSettle: Boolean): Boolean {
        val expectedId = activeDeviceId
        val status = when (effectiveRoute()) {
            ActiveRoute.BLE -> bleTransport.fetchStatus()
            ActiveRoute.CLOUD -> cloudTransport.fetchStatus()
            ActiveRoute.NONE -> null
        }
        if (status != null) {
            acceptIncomingStatus(status, expectedDeviceId = expectedId, bypassSettle = forceBypassSettle)
            return true
        }
        return false
    }

    suspend fun fetchExtraData(zoneId: Int): ExtraData? {
        val reqDeviceId = activeDeviceId
        val data = when (effectiveRoute()) {
            ActiveRoute.BLE -> bleTransport.fetchExtraData(zoneId)
            ActiveRoute.CLOUD -> cloudTransport.fetchExtraData(zoneId)
            ActiveRoute.NONE -> null
        }
        if (data != null) {
            if (reqDeviceId != null && activeDeviceId != reqDeviceId) {
                return data
            }
            _extraData.value = data
            _extraDataByZone.update { it + (zoneId to data) }
            evalMutex.withLock {
                if (reqDeviceId != null && activeDeviceId != reqDeviceId) return@withLock
                val oatCfg = repository.preferences.value.oatAirflowConfig
                _zoneOatSnapshots.value = oatTracker.recordExtraData(
                    extra = data,
                    config = oatCfg,
                    activeSweepZoneId = oatSweepCoordinator.activeZoneId,
                    activeSweepRemainingSec = oatSweepCoordinator.remainingSeconds(),
                )
                _liveStatus.value?.let { st -> updateResolvedOutdoorLocked(st) }
            }
        }
        return data
    }

    suspend fun refreshAllRoofConfigs(): Map<Int, ZoneConfig> {
        val device = repository.activeThermostat() ?: return emptyMap()
        val reqDeviceId = device.id
        val allZones = (0 until EasyTouchConstants.MAX_CONFIG_ZONES).toList()
        val fetched = when (effectiveRoute()) {
            ActiveRoute.BLE -> bleTransport.fetchZoneConfigs(allZones)
            ActiveRoute.CLOUD -> cloudTransport.fetchZoneConfigs(allZones)
            ActiveRoute.NONE -> emptyMap()
        }
        if (fetched.isNotEmpty() && activeDeviceId == reqDeviceId) {
            _zoneConfigs.update { it + fetched }
            repository.updateThermostat(reqDeviceId) { it.copy(cachedConfigs = it.cachedConfigs + fetched) }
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

    private suspend fun CoroutineScope.runSupervisorLoop(deviceId: String) {
        var bleBackoffMs = 1_500L
        var consecutiveMissed = 0

        while (isActive) {
            val device = repository.thermostats.value.firstOrNull { it.id == deviceId } ?: break
            val prefs = repository.preferences.value
            val cloudCreds = vault.getCloudCredentials()
            val canBle = !device.bleMac.isNullOrBlank() && prefs.transportPreference != TransportPreference.CLOUD_ONLY
            val canCloud = !device.cloudTopic.isNullOrBlank() &&
                cloudCreds != null &&
                cloudCreds.certPem.isNotBlank() &&
                prefs.transportPreference != TransportPreference.BLE_ONLY

            // Enforce preference cleanliness if toggled dynamically
            if (!canBle && bleTransport.state.value.isConnected) {
                bleTransport.disconnect("transport preference ${prefs.transportPreference}")
                connectedBleMac = null
            }
            if (!canCloud && cloudTransport.state.value !is CloudConnectionState.Disconnected) {
                cloudTransport.disconnect()
                connectedCloudTopic = null
            }

            // 1) Local-first BLE attempt (respecting MOB Mode primary lease!)
            val bleMac = device.bleMac
            if (mobCoordinator.shouldAutoRequestNow()) {
                mobRequestPrimaryControl()
            }
            val deferToMobPrimary = mobCoordinator.shouldDeferBleToPrimary()
            if (deferToMobPrimary && !canCloud) {
                updateSnapshotFromStates()
                val snap = mobCoordinator.snapshot()
                _transportSnapshot.update {
                    it.copy(
                        activeRoute = ActiveRoute.NONE,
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
                    connectedBleMac = bleMac.uppercase()
                    // Immediately tear down Cloud MQTT when BLE connects in AUTO mode (no dual-session leak!)
                    if (cloudTransport.state.value !is CloudConnectionState.Disconnected) {
                        logger.i(LogCategory.ARBITER, "BLE connected in AUTO mode — closing Cloud MQTT session")
                        cloudTransport.disconnect()
                        connectedCloudTopic = null
                    }
                    updateSnapshotFromStates()
                    consecutiveMissed = 0
                    val firstStatus = bleTransport.fetchStatus(syncClock = prefs.autoSyncClockOnConnect)
                    if (bleTransport.state.value is BleConnectionState.AuthFailed) {
                        updateSnapshotFromStates()
                        return
                    }
                    if (firstStatus != null) {
                        bleBackoffMs = 1_500L
                        acceptIncomingStatus(firstStatus, expectedDeviceId = deviceId, bypassSettle = true)
                        ensureConfigsLoaded(device, viaBle = true, knownZones = firstStatus.sortedZoneIds)
                    }

                    // Active BLE polling loop
                    while (isActive && bleTransport.state.value.isConnected) {
                        val currentPref = repository.preferences.value.transportPreference
                        if (currentPref == TransportPreference.CLOUD_ONLY) {
                            bleTransport.disconnect("switched to Cloud-Only")
                            connectedBleMac = null
                            break
                        }
                        delay(repository.preferences.value.blePollSeconds.coerceIn(3, 60) * 1_000L)
                        if (!isActive || !bleTransport.state.value.isConnected) break
                        val polled = bleTransport.fetchStatus()
                        if (polled != null) {
                            consecutiveMissed = 0
                            bleBackoffMs = 1_500L
                            acceptIncomingStatus(polled, expectedDeviceId = deviceId)
                        } else {
                            consecutiveMissed++
                            logger.w(LogCategory.ARBITER, "BLE missed status ($consecutiveMissed/3)")
                            if (consecutiveMissed >= 3) {
                                bleTransport.disconnect("3 consecutive unanswered status polls")
                                connectedBleMac = null
                                break
                            }
                        }
                    }
                } else if (bleTransport.state.value is BleConnectionState.AuthFailed) {
                    // Halt auto-retry loop until user corrects passcode!
                    updateSnapshotFromStates()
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
            if (canCloud && !cloudTopic.isNullOrBlank() && isActive) {
                logger.i(LogCategory.ARBITER, "Routing via AWS IoT Cloud MQTT ($cloudTopic)")
                val alreadyConnectedSameTopic = cloudTransport.state.value is CloudConnectionState.Connected &&
                    connectedCloudTopic == cloudTopic
                val cloudOk = if (alreadyConnectedSameTopic) {
                    true
                } else {
                    cloudTransport.connect(
                        certPem = cloudCreds.certPem,
                        keyPem = cloudCreds.keyPem,
                        topic = cloudTopic,
                        canonicalEmail = cloudCreds.canonicalEmail,
                        knownModelPrefix = device.modelPrefix,
                    )
                }
                if (cloudOk) {
                    connectedCloudTopic = cloudTopic
                    updateSnapshotFromStates()
                    val firstStatus = cloudTransport.fetchStatus()
                    if (firstStatus != null) {
                        acceptIncomingStatus(firstStatus, expectedDeviceId = deviceId, bypassSettle = true)
                        ensureConfigsLoaded(device, viaBle = false, knownZones = firstStatus.sortedZoneIds)
                    }
                    var cloudCycles = 0
                    while (isActive && cloudTransport.state.value is CloudConnectionState.Connected) {
                        val currentPref = repository.preferences.value.transportPreference
                        if (currentPref == TransportPreference.BLE_ONLY) {
                            cloudTransport.disconnect()
                            connectedCloudTopic = null
                            break
                        }
                        delay(repository.preferences.value.cloudPollSeconds.coerceIn(15, 300) * 1_000L)
                        if (!isActive || cloudTransport.state.value !is CloudConnectionState.Connected) break
                        val polled = cloudTransport.fetchStatus()
                        if (polled != null) acceptIncomingStatus(polled, expectedDeviceId = deviceId)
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

            updateSnapshotFromStates()
            delay(bleBackoffMs)
            bleBackoffMs = (bleBackoffMs * 2).coerceAtMost(15_000L)
        }
    }

    private suspend fun ensureConfigsLoaded(
        device: SavedThermostat,
        viaBle: Boolean,
        knownZones: List<Int>,
    ) {
        val reqDeviceId = device.id
        val targets = if (knownZones.isNotEmpty()) knownZones else (0 until EasyTouchConstants.MAX_CONFIG_ZONES).toList()
        val missing = targets.filter { it !in _zoneConfigs.value }
        if (missing.isEmpty()) return

        val fetched = if (viaBle) {
            bleTransport.fetchZoneConfigs(missing)
        } else {
            cloudTransport.fetchZoneConfigs(missing)
        }
        if (fetched.isNotEmpty() && activeDeviceId == reqDeviceId) {
            _zoneConfigs.update { it + fetched }
            repository.updateThermostat(reqDeviceId) { it.copy(cachedConfigs = it.cachedConfigs + fetched) }
            logger.i(LogCategory.ARBITER, "Loaded capabilities for zones ${fetched.keys.sorted()}")
        }
    }

    private suspend fun acceptIncomingStatus(
        status: ThermostatStatus,
        expectedDeviceId: String? = null,
        bypassSettle: Boolean = false,
    ) = evalMutex.withLock {
        val device = repository.activeThermostat() ?: return@withLock
        if (expectedDeviceId != null && device.id != expectedDeviceId) {
            logger.d(LogCategory.ARBITER, "Ignoring status for superseded thermostat $expectedDeviceId (active=${device.id})")
            return@withLock
        }
        if (device.serial.isNotBlank() && status.serial.isNotBlank() &&
            !device.serial.equals(status.serial, ignoreCase = true)
        ) {
            logger.w(LogCategory.ARBITER, "Ignoring cross-device status serial=${status.serial} (active=${device.serial})")
            return@withLock
        }

        // Suppress stale in-flight polls BEFORE persisting lastStatus or publishing to widgets!
        if (!bypassSettle && coalescer.shouldIgnoreStaleStatus()) {
            logger.d(LogCategory.ARBITER, "Suppressing in-flight poll during post-change settle window")
            return@withLock
        }

        // Update _liveStatus BEFORE calling onStatusPublished so widgets/tiles observe the latest state!
        val overlaid = coalescer.applyOptimisticOverlay(status)
        _liveStatus.value = overlaid
        _transportSnapshot.update { it.copy(lastSyncedAtMs = status.receivedAtMs) }

        // Debounced async IO persistence so frequent BLE/MQTT polls never block Main/Binder threads
        repository.updateThermostatStatus(device.id) {
            it.copy(
                serial = status.serial.ifBlank { it.serial },
                modelPrefix = status.modelPrefix.ifBlank { it.modelPrefix },
                lastStatus = status,
            )
        }
        onStatusPublished(device, overlaid ?: status)

        // Ensure activeConnectionStartedAtMs is initialized before evaluating sensor offline timers
        if (effectiveRoute() != ActiveRoute.NONE && activeConnectionStartedAtMs == null) {
            activeConnectionStartedAtMs = System.currentTimeMillis()
        }

        cycleTracker.record(status)
        val oatCfg = repository.preferences.value.oatAirflowConfig
        _zoneOatSnapshots.value = oatTracker.recordStatus(
            status = status,
            config = oatCfg,
            activeSweepZoneId = oatSweepCoordinator.activeZoneId,
            activeSweepRemainingSec = oatSweepCoordinator.remainingSeconds(),
        )
        val zoneLocks = evaluateSensorAutomationsLocked(device, status)
        tickOatSweepLocked(device, status, lockedZoneIds = zoneLocks.keys)
        updateResolvedOutdoorLocked(status)
        evaluateBtSensorsAndAlertsLocked(device, status, zoneLocks = zoneLocks)
        evaluateAutoHeatCutoffLocked(device, status)
    }

    fun requestOatFanSweep(zoneId: Int) {
        oatSweepCoordinator.requestSweep(zoneId)
        scope.launch {
            evalMutex.withLock {
                val device = repository.activeThermostat() ?: return@withLock
                val status = _liveStatus.value ?: return@withLock
                tickOatSweepLocked(device, status)
            }
        }
    }

    fun requestOatFanSweepAll() {
        val status = _liveStatus.value ?: return
        oatSweepCoordinator.requestSweepAll(status.sortedZoneIds)
        scope.launch {
            evalMutex.withLock {
                val device = repository.activeThermostat() ?: return@withLock
                val curStatus = _liveStatus.value ?: return@withLock
                tickOatSweepLocked(device, curStatus)
            }
        }
    }

    fun cancelOatFanSweep() {
        cancelSweepTimer()
        scope.launch {
            evalMutex.withLock {
                val restore = oatSweepCoordinator.cancelActive()
                if (restore != null) {
                    logger.i(LogCategory.ARBITER, "OAT fan sweep canceled on Z${restore.zoneId + 1}; restoring prior mode")
                    enqueueChange(restore.zoneId, restore.changes, immediate = true)
                }
                _liveStatus.value?.let { st ->
                    _zoneOatSnapshots.value = oatTracker.snapshots(repository.preferences.value.oatAirflowConfig)
                    updateResolvedOutdoorLocked(st)
                }
            }
        }
    }

    private fun tickOatSweepLocked(
        device: SavedThermostat,
        status: ThermostatStatus,
        lockedZoneIds: Set<Int> = _zoneAutomationLocks.value.keys,
    ) {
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
            lockedZoneIds = lockedZoneIds,
        )
        when (action) {
            is OatSweepAction.StartSweep -> {
                logger.i(LogCategory.ARBITER, "Starting ${action.durationSec}s OAT fan sweep on Z${action.zoneId + 1}")
                enqueueChange(action.zoneId, action.changes, immediate = true)
                ensureSweepCountdownRunning()
            }
            is OatSweepAction.RestoreAfterSweep -> {
                logger.i(
                    LogCategory.ARBITER,
                    "Completed OAT fan sweep on Z${action.zoneId + 1} (captured ${action.capturedOatF}°F); restoring prior mode",
                )
                enqueueChange(action.zoneId, action.changes, immediate = true)
                if (oatSweepCoordinator.activeZoneId == null) {
                    cancelSweepTimer()
                }
            }
            is OatSweepAction.AbortedByUser -> {
                logger.i(LogCategory.ARBITER, "OAT fan sweep on Z${action.zoneId + 1} yielded to user mode change")
                cancelSweepTimer()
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
        synchronized(timerLock) {
            if (sweepTimerJob?.isActive == true) return
            sweepTimerJob = scope.launch {
                while (isActive && oatSweepCoordinator.activeZoneId != null) {
                    delay(3_000L)
                    if (!isActive || oatSweepCoordinator.activeZoneId == null) break
                    if (effectiveRoute() == ActiveRoute.NONE) {
                        // Do not spin forever if disconnected
                        break
                    }
                    evalMutex.withLock {
                        val st = _liveStatus.value ?: return@withLock
                        _zoneOatSnapshots.value = oatTracker.snapshots(
                            config = repository.preferences.value.oatAirflowConfig,
                            activeSweepZoneId = oatSweepCoordinator.activeZoneId,
                            activeSweepRemainingSec = oatSweepCoordinator.remainingSeconds(),
                        )
                        updateResolvedOutdoorLocked(st)
                    }
                    if (oatSweepCoordinator.remainingSeconds() <= 0L) {
                        // refreshNowInternal() already invokes acceptIncomingStatus -> tickOatSweepLocked;
                        // only fall back to ticking directly if the poll returned null!
                        val refreshed = refreshNowInternal(forceBypassSettle = true)
                        if (!refreshed) {
                            evalMutex.withLock {
                                val dev = repository.activeThermostat() ?: return@withLock
                                val st = _liveStatus.value ?: return@withLock
                                tickOatSweepLocked(dev, st)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun cancelSweepTimer() {
        synchronized(timerLock) {
            sweepTimerJob?.cancel()
            sweepTimerJob = null
        }
    }

    fun dismissAlert(alertId: String) {
        driftMonitor.dismiss(alertId)
        dismissedAlertTimestamps[alertId] = System.currentTimeMillis()
        _activeAlerts.update { list -> list.filterNot { it.id == alertId } }
    }

    fun snoozeAutomationRule(ruleId: String, minutes: Int = 15) {
        sensorAutomationController.snoozeRule(ruleId, minutes)
        reevaluateVirtualZonesNow()
    }

    fun resumeAutomationRule(ruleId: String) {
        sensorAutomationController.resumeRule(ruleId)
        reevaluateVirtualZonesNow()
    }

    fun notifyUserManualControl(zoneId: Int, changedKeys: Set<String>): List<String> {
        val rules = repository.preferences.value.sensorAutomations
        val snoozed = sensorAutomationController.notifyUserManualOverride(zoneId, changedKeys, rules)
        if (snoozed.isNotEmpty()) {
            logger.i(LogCategory.ARBITER, "Manual change on Z${zoneId + 1} auto-paused automation(s): ${snoozed.joinToString()}")
            reevaluateVirtualZonesNow()
        }
        return snoozed
    }

    fun reevaluateVirtualZonesNow() {
        scope.launch {
            evalMutex.withLock {
                val device = repository.activeThermostat() ?: return@withLock
                val status = _liveStatus.value ?: return@withLock
                _zoneOatSnapshots.value = oatTracker.snapshots(
                    config = repository.preferences.value.oatAirflowConfig,
                    activeSweepZoneId = oatSweepCoordinator.activeZoneId,
                    activeSweepRemainingSec = oatSweepCoordinator.remainingSeconds(),
                )
                val zoneLocks = evaluateSensorAutomationsLocked(device, status)
                updateResolvedOutdoorLocked(status)
                evaluateBtSensorsAndAlertsLocked(device, status, zoneLocks = zoneLocks)
                evaluateAutoHeatCutoffLocked(device, status)
            }
        }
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

    private fun updateResolvedOutdoorLocked(status: ThermostatStatus) {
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

    private fun evaluateSensorAutomationsLocked(
        device: SavedThermostat,
        status: ThermostatStatus,
    ): Map<Int, ZoneAutomationLock> {
        val prefs = repository.preferences.value
        val readings = envSensorScanner?.readings?.value.orEmpty()
        val staleMs = prefs.driftAlertConfig.staleSensorMinutes.coerceIn(1, 60) * 60_000L
        val modelPrefix = status.modelPrefix.ifBlank { device.modelPrefix }
        val connected = effectiveRoute() != ActiveRoute.NONE
        val connStart = if (connected) activeConnectionStartedAtMs else null

        val out = sensorAutomationController.evaluate(
            status = status,
            zoneConfigs = _zoneConfigs.value,
            modelPrefix = modelPrefix,
            rules = prefs.sensorAutomations,
            assignedSensors = prefs.assignedSensors,
            readingsByMac = readings,
            staleTimeoutMs = staleMs,
            useCelsius = prefs.useCelsius,
            radonUsePciL = prefs.driftAlertConfig.radonUsePciL,
            isThermostatConnected = connected,
            activeConnectionStartedAtMs = connStart,
        )
        _automationStatuses.value = out.ruleStatuses
        _zoneAutomationLocks.value = out.zoneLocks

        if (connected) {
            for ((zoneId, changes) in out.changesByZone) {
                if (changes.isNotEmpty()) {
                    val desc = out.zoneLocks[zoneId]?.summary ?: "Restore prior state"
                    logger.i(LogCategory.ARBITER, "Sensor automation Z${zoneId + 1} -> $changes ($desc)")
                    enqueueChange(zoneId, changes, immediate = true)
                }
            }
        }
        return out.zoneLocks
    }

    private fun evaluateBtSensorsAndAlertsLocked(
        device: SavedThermostat,
        status: ThermostatStatus,
        zoneLocks: Map<Int, ZoneAutomationLock> = _zoneAutomationLocks.value,
    ) {
        val evalStartedMs = System.currentTimeMillis()
        val prefs = repository.preferences.value
        val readings = envSensorScanner?.readings?.value.orEmpty()
        val alertCfg = prefs.driftAlertConfig
        val staleMs = alertCfg.staleSensorMinutes.coerceIn(1, 60) * 60_000L
        val resolvedByZone = _resolvedOutdoorByZone.value
        val modelPrefix = status.modelPrefix.ifBlank { device.modelPrefix }
        val connected = effectiveRoute() != ActiveRoute.NONE
        val connStart = if (connected) activeConnectionStartedAtMs else null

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
                systemPower = status.systemPower,
                autoModeDeadbandF = prefs.autoModeDeadbandF,
                isThermostatConnected = connected,
                activeConnectionStartedAtMs = connStart,
                automationLock = zoneLocks[zoneId],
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
            val isAutoMode = z.mode?.category == ModeCategory.AUTO
            val targetTemp = if (vCfg.enabled) {
                when (z.mode?.category) {
                    ModeCategory.AUTO ->
                        if (measuredTemp >= vCfg.targetAutoCoolF) vCfg.targetAutoCoolF.toDouble()
                        else vCfg.targetAutoHeatF.toDouble()
                    else -> vCfg.targetTempF.toDouble()
                }
            } else {
                z.activeSingleSetpoint()?.toDouble()
            }
            val targetAutoHeatF = if (isAutoMode) {
                if (vCfg.enabled) vCfg.targetAutoHeatF.toDouble() else z.autoHeatSp.toDouble()
            } else null
            val targetAutoCoolF = if (isAutoMode) {
                if (vCfg.enabled) vCfg.targetAutoCoolF.toDouble() else z.autoCoolSp.toDouble()
            } else null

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
                targetAutoHeatF = targetAutoHeatF,
                targetAutoCoolF = targetAutoCoolF,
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

        // Clear dismissed timestamps only for alerts that resolved BEFORE this evaluation began;
        // never resurrect an alert dismissed concurrently by the user on Main thread!
        val rawAlertIds = allAlerts.map { it.id }.toSet()
        dismissedAlertTimestamps.entries.removeIf { (id, dismissedAt) ->
            id !in rawAlertIds && dismissedAt < evalStartedMs
        }
        val filteredAlerts = allAlerts.filterNot { dismissedAlertTimestamps.containsKey(it.id) }

        _virtualSnapshots.value = nextVirtuals
        _activeAlerts.update { filteredAlerts.filterNot { a -> dismissedAlertTimestamps.containsKey(a.id) } }
        if (filteredAlerts.isNotEmpty()) {
            alertNotifier?.notifyAlerts(filteredAlerts)
        }
    }

    private fun evaluateAutoHeatCutoffLocked(device: SavedThermostat, status: ThermostatStatus) {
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

    private fun updateSnapshotFromStates() {
        _transportSnapshot.update { cur ->
            if (activeDeviceId == null && repository.activeThermostat() == null) {
                return@update TransportSnapshot(
                    statusLine = "No thermostat configured",
                    detailHint = "Scan over Bluetooth or sign in to Micro-Air Cloud to begin.",
                )
            }

            // Always read live states directly inside .update {} so preempted collectors can
            // never overwrite a newer transport state!
            val bleState = bleTransport.state.value
            val cloudState = cloudTransport.state.value

            val route = when {
                bleState.isConnected -> ActiveRoute.BLE
                cloudState is CloudConnectionState.Connected -> ActiveRoute.CLOUD
                else -> ActiveRoute.NONE
            }

            // Track active thermostat connection start time so sensor offline duration
            // is strictly computed from the active connection window (reset on connect or route handoff)
            if (route != ActiveRoute.NONE) {
                if (activeConnectionStartedAtMs == null || lastActiveRouteForConnClock != route) {
                    activeConnectionStartedAtMs = System.currentTimeMillis()
                }
            } else {
                activeConnectionStartedAtMs = null
            }
            lastActiveRouteForConnClock = route

            if (pausedInBackground && route == ActiveRoute.NONE) {
                return@update cur.copy(
                    activeRoute = ActiveRoute.NONE,
                    bleState = bleState,
                    cloudState = cloudState,
                    statusLine = "Paused in background (BLE released)",
                    detailHint = null,
                    isConnecting = false,
                    requiresPasscodePrompt = false,
                )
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
        supervisorGeneration.incrementAndGet()
        val graceJob = synchronized(timerLock) {
            backgroundGraceJob.also { backgroundGraceJob = null }
        }
        graceJob?.cancelAndJoin()
        cancelPostWriteRefresh()
        cancelSweepTimer()
        stopMobTick()
        lifecycleMutex.withLock {
            supervisorStarting = false
            lastSupervisorDeviceId = null
            val prevJob = supervisorJob
            supervisorJob = null
            prevJob?.cancelAndJoin()
            coalescer.cancelAll()
            mobAdvertiser?.stopAdvertising()
            alertNotifier?.cancelMobHandoffChallenge()
            envSensorScanner?.stopListening()
            bleTransport.disconnect("shutdown")
            cloudTransport.disconnect()
            connectedBleMac = null
            connectedCloudTopic = null
            repository.flushPendingWrites()
            updateSnapshotFromStates()
        }
    }
}
