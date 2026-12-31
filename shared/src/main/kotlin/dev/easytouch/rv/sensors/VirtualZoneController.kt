package dev.easytouch.rv.sensors

import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.FanEncoding
import dev.easytouch.rv.protocol.ModeCategory
import dev.easytouch.rv.protocol.ZoneConfig
import dev.easytouch.rv.protocol.ZoneStatus

enum class VirtualDemandState(val label: String) {
    INACTIVE("Inactive"),
    SATISFIED("Holding"),
    CALLING_COOL("Calling Cool"),
    CALLING_HEAT("Calling Heat"),
    STALE_FALLBACK("Sensor Stale (Wall Fallback)"),
}

data class VirtualZoneSnapshot(
    val zoneId: Int,
    val remoteTempF: Double?,
    val remoteHumidity: Double?,
    val effectiveTempF: Double?,
    val exteriorTempF: Double?,
    val co2Ppm: Int? = null,
    val radonBqM3: Int? = null,
    val pressureHpa: Double? = null,
    val activeGapF: Double,
    val demandState: VirtualDemandState,
    val commandedWallSpF: Int?,
    val dynamicFanLabel: String?,
    val sensorCount: Int,
    val isStale: Boolean,
    val summary: String,
) {
    val radonPciL: Double? get() = radonBqM3?.let { it / 37.0 }
}

data class VirtualControlOutput(
    val snapshot: VirtualZoneSnapshot,
    val changesToSend: Map<String, Any> = emptyMap(),
)

/**
 * Closed-loop virtual thermostat controller allowing passive BLE environment sensors
 * to drive EasyTouch RV zones with:
 *  1. Effective temperature regulation (optional Steadman/Heat-Index humidity compensation)
 *  2. Exterior-based dynamic hysteresis (wider in mild weather, tighter in extreme heat/cold)
 *  3. Bounded wall-thermostat setpoint compensation (hard +/-maxWallOffsetF safety clamp)
 *  4. Dynamic cooling output (staged roof fan modulation based on thermal error & humidity)
 *  5. Automatic stale-sensor fallback back to the wall thermostat if BT sensors go silent.
 */
class VirtualZoneController(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private enum class ActiveBand { NONE, COOLING, HEATING }

    private val lock = Any()
    private val callingByZone = mutableMapOf<Int, Boolean>()
    private val activeBandByZone = mutableMapOf<Int, ActiveBand>()
    private val lastTransitionMsByZone = mutableMapOf<Int, Long>()
    private val lastFanStageMsByZone = mutableMapOf<Int, Long>()
    private val lastCommandMsByZone = mutableMapOf<Int, Long>()
    private val warmupStartMsByZone = mutableMapOf<Int, Long>()
    private var lastWarmupMarkMs: Long? = null

    fun markWarmupStart() = synchronized(lock) {
        val now = clockMs()
        lastWarmupMarkMs = now
        warmupStartMsByZone.keys.forEach { warmupStartMsByZone[it] = now }
    }

    fun evaluate(
        zone: ZoneStatus,
        zoneConfig: ZoneConfig,
        modelPrefix: String,
        virtualCfg: ZoneVirtualControlConfig,
        zoneReadings: List<BtSensorReading>,
        exteriorTempF: Double?,
        staleTimeoutMs: Long = 5 * 60_000L,
        exteriorOatStagnant: Boolean = false,
        systemPower: Boolean? = null,
        autoModeDeadbandF: Int = EasyTouchConstants.AUTO_DEADBAND_F,
        isThermostatConnected: Boolean = true,
        activeConnectionStartedAtMs: Long? = null,
        automationLock: ZoneAutomationLock? = null,
    ): VirtualControlOutput = synchronized(lock) {
        val now = clockMs()
        val deadband = autoModeDeadbandF.coerceIn(1, 10)
        val freshReadings = zoneReadings.filter { (now - it.timestampMs) <= staleTimeoutMs && !it.smartHomeDisabledHint }
        val aggregatedTempF = aggregateTemps(freshReadings, virtualCfg.aggregation)
        val aggregatedHum = freshReadings.mapNotNull { it.humidityPercent }.takeIf { it.isNotEmpty() }?.average()
        val aggregatedCo2 = freshReadings.mapNotNull { it.co2Ppm }.maxOrNull()
        val aggregatedRadon = freshReadings.mapNotNull { it.radonBqM3 }.maxOrNull()
        val aggregatedPres = freshReadings.mapNotNull { it.pressureHpa }.takeIf { it.isNotEmpty() }?.average()
        val effTempF = aggregatedTempF?.let {
            if (virtualCfg.useEffectiveTemp) ThermalMath.effectiveTempF(it, aggregatedHum) else it
        }

        // Sensor offline duration is strictly counted from active thermostat connection time
        // so reconnecting or foregrounding never fires false "BT Sensor Offline" alerts!
        val connectionElapsedMs = activeConnectionStartedAtMs?.let { (now - it).coerceAtLeast(0L) }
        val withinConnectionGrace = !isThermostatConnected ||
            (connectionElapsedMs != null && connectionElapsedMs < staleTimeoutMs)

        if (!virtualCfg.enabled) {
            callingByZone.remove(zone.zoneId)
            activeBandByZone.remove(zone.zoneId)
            lastTransitionMsByZone.remove(zone.zoneId)
            return VirtualControlOutput(
                snapshot = VirtualZoneSnapshot(
                    zoneId = zone.zoneId,
                    remoteTempF = aggregatedTempF,
                    remoteHumidity = aggregatedHum,
                    effectiveTempF = effTempF,
                    exteriorTempF = exteriorTempF,
                    co2Ppm = aggregatedCo2,
                    radonBqM3 = aggregatedRadon,
                    pressureHpa = aggregatedPres,
                    activeGapF = virtualCfg.mildGapF,
                    demandState = VirtualDemandState.INACTIVE,
                    commandedWallSpF = null,
                    dynamicFanLabel = null,
                    sensorCount = freshReadings.size,
                    isStale = !withinConnectionGrace && zoneReadings.isNotEmpty() && freshReadings.isEmpty(),
                    summary = "Monitoring only",
                ),
            )
        }

        // Honor global systemPower == false: never advance cycle timers or send wall writes while Off!
        if (systemPower == false) {
            callingByZone.remove(zone.zoneId)
            activeBandByZone.remove(zone.zoneId)
            lastTransitionMsByZone.remove(zone.zoneId)
            return VirtualControlOutput(
                snapshot = VirtualZoneSnapshot(
                    zoneId = zone.zoneId,
                    remoteTempF = aggregatedTempF,
                    remoteHumidity = aggregatedHum,
                    effectiveTempF = effTempF,
                    exteriorTempF = exteriorTempF,
                    co2Ppm = aggregatedCo2,
                    radonBqM3 = aggregatedRadon,
                    pressureHpa = aggregatedPres,
                    activeGapF = virtualCfg.mildGapF,
                    demandState = VirtualDemandState.INACTIVE,
                    commandedWallSpF = null,
                    dynamicFanLabel = null,
                    sensorCount = freshReadings.size,
                    isStale = false,
                    summary = "System is Off",
                ),
                changesToSend = emptyMap(),
            )
        }

        // Yield cleanly when a Sensor Automation rule currently owns this zone's HVAC mode
        if (automationLock?.ownsMode == true) {
            callingByZone.remove(zone.zoneId)
            activeBandByZone.remove(zone.zoneId)
            lastTransitionMsByZone.remove(zone.zoneId)
            return VirtualControlOutput(
                snapshot = VirtualZoneSnapshot(
                    zoneId = zone.zoneId,
                    remoteTempF = aggregatedTempF,
                    remoteHumidity = aggregatedHum,
                    effectiveTempF = effTempF,
                    exteriorTempF = exteriorTempF,
                    co2Ppm = aggregatedCo2,
                    radonBqM3 = aggregatedRadon,
                    pressureHpa = aggregatedPres,
                    activeGapF = virtualCfg.mildGapF,
                    demandState = VirtualDemandState.INACTIVE,
                    commandedWallSpF = null,
                    dynamicFanLabel = null,
                    sensorCount = freshReadings.size,
                    isStale = false,
                    summary = "Paused · ${automationLock.summary}",
                ),
                changesToSend = emptyMap(),
            )
        }

        // Stale-sensor safety fallback: restore true target to wall unit and pause control!
        // Only declare a sensor offline after the full staleTimeoutMs has elapsed DURING an active
        // thermostat connection (plus the 60s legacy startup warmup fallback when connection time
        // is not supplied), preventing false "BT Sensor Offline" alerts right after connecting.
        if (effTempF == null) {
            if (!isThermostatConnected) {
                return VirtualControlOutput(
                    snapshot = VirtualZoneSnapshot(
                        zoneId = zone.zoneId,
                        remoteTempF = null,
                        remoteHumidity = aggregatedHum,
                        effectiveTempF = null,
                        exteriorTempF = exteriorTempF,
                        co2Ppm = aggregatedCo2,
                        radonBqM3 = aggregatedRadon,
                        pressureHpa = aggregatedPres,
                        activeGapF = virtualCfg.mildGapF,
                        demandState = VirtualDemandState.INACTIVE,
                        commandedWallSpF = null,
                        dynamicFanLabel = null,
                        sensorCount = 0,
                        isStale = false,
                        summary = "Waiting for thermostat link…",
                    ),
                    changesToSend = emptyMap(),
                )
            }
            val warmupStart = warmupStartMsByZone.getOrPut(zone.zoneId) { lastWarmupMarkMs ?: now }
            val hasPostWarmupReading = zoneReadings.any { it.timestampMs >= warmupStart }
            val inLegacyStartupWarmup = activeConnectionStartedAtMs == null &&
                freshReadings.isEmpty() &&
                !hasPostWarmupReading &&
                warmupStart > Long.MIN_VALUE / 4 &&
                (now - warmupStart) in 0L until STARTUP_WARMUP_GRACE_MS
            val inConnectionWarmup = connectionElapsedMs != null && connectionElapsedMs < staleTimeoutMs
            if (inConnectionWarmup || inLegacyStartupWarmup) {
                return VirtualControlOutput(
                    snapshot = VirtualZoneSnapshot(
                        zoneId = zone.zoneId,
                        remoteTempF = null,
                        remoteHumidity = aggregatedHum,
                        effectiveTempF = null,
                        exteriorTempF = exteriorTempF,
                        co2Ppm = aggregatedCo2,
                        radonBqM3 = aggregatedRadon,
                        pressureHpa = aggregatedPres,
                        activeGapF = virtualCfg.mildGapF,
                        demandState = VirtualDemandState.INACTIVE,
                        commandedWallSpF = null,
                        dynamicFanLabel = null,
                        sensorCount = 0,
                        isStale = false,
                        summary = "Waiting for BT sensor beacon…",
                    ),
                    changesToSend = emptyMap(),
                )
            }
            callingByZone.remove(zone.zoneId)
            activeBandByZone.remove(zone.zoneId)
            lastTransitionMsByZone.remove(zone.zoneId)
            val lastCmd = lastCommandMsByZone[zone.zoneId]
            val canSendRestore = lastCmd == null || (now - lastCmd) >= MIN_CMD_INTERVAL_MS
            val restoreChanges = if (canSendRestore) {
                buildRestoreTargetChanges(zone, virtualCfg, zoneConfig, deadband)
            } else {
                emptyMap()
            }
            if (restoreChanges.isNotEmpty()) {
                lastCommandMsByZone[zone.zoneId] = now
            }
            return VirtualControlOutput(
                snapshot = VirtualZoneSnapshot(
                    zoneId = zone.zoneId,
                    remoteTempF = null,
                    remoteHumidity = aggregatedHum,
                    effectiveTempF = null,
                    exteriorTempF = exteriorTempF,
                    co2Ppm = aggregatedCo2,
                    radonBqM3 = aggregatedRadon,
                    pressureHpa = aggregatedPres,
                    activeGapF = virtualCfg.mildGapF,
                    demandState = VirtualDemandState.STALE_FALLBACK,
                    commandedWallSpF = null,
                    dynamicFanLabel = null,
                    sensorCount = freshReadings.size,
                    isStale = true,
                    summary = if (freshReadings.isNotEmpty()) "Sensor has no temp — wall sensor active" else "BT sensor silent — restored wall target",
                ),
                changesToSend = restoreChanges,
            )
        }

        // Clear startup warmup grace once a post-warmup reading has arrived (or no explicit warmup pending)
        val existingWarmup = warmupStartMsByZone[zone.zoneId] ?: lastWarmupMarkMs
        if (existingWarmup == null ||
            existingWarmup <= Long.MIN_VALUE / 4 ||
            freshReadings.any { it.timestampMs >= existingWarmup } ||
            (now - existingWarmup) >= STARTUP_WARMUP_GRACE_MS
        ) {
            warmupStartMsByZone[zone.zoneId] = Long.MIN_VALUE / 2
        } else {
            warmupStartMsByZone[zone.zoneId] = existingWarmup
        }

        val modeCat = zone.mode?.category ?: ModeCategory.OFF
        if (modeCat == ModeCategory.OFF || modeCat == ModeCategory.FAN) {
            callingByZone[zone.zoneId] = false
            activeBandByZone[zone.zoneId] = ActiveBand.NONE
            lastTransitionMsByZone.remove(zone.zoneId)
            return VirtualControlOutput(
                snapshot = VirtualZoneSnapshot(
                    zoneId = zone.zoneId,
                    remoteTempF = aggregatedTempF,
                    remoteHumidity = aggregatedHum,
                    effectiveTempF = effTempF,
                    exteriorTempF = exteriorTempF,
                    co2Ppm = aggregatedCo2,
                    radonBqM3 = aggregatedRadon,
                    pressureHpa = aggregatedPres,
                    activeGapF = virtualCfg.mildGapF,
                    demandState = VirtualDemandState.INACTIVE,
                    commandedWallSpF = null,
                    dynamicFanLabel = null,
                    sensorCount = freshReadings.size,
                    isStale = false,
                    summary = "Zone is ${zone.mode?.shortName ?: "Off"}",
                ),
            )
        }

        // Guard against corrupt/faulted wall indoor sensor sentinels (e.g. 255) driving extreme SP shifts
        if (!EasyTouchConstants.isValidTempF(zone.insideTempF)) {
            callingByZone.remove(zone.zoneId)
            activeBandByZone.remove(zone.zoneId)
            lastTransitionMsByZone.remove(zone.zoneId)
            return VirtualControlOutput(
                snapshot = VirtualZoneSnapshot(
                    zoneId = zone.zoneId,
                    remoteTempF = aggregatedTempF,
                    remoteHumidity = aggregatedHum,
                    effectiveTempF = effTempF,
                    exteriorTempF = exteriorTempF,
                    co2Ppm = aggregatedCo2,
                    radonBqM3 = aggregatedRadon,
                    pressureHpa = aggregatedPres,
                    activeGapF = virtualCfg.mildGapF,
                    demandState = VirtualDemandState.INACTIVE,
                    commandedWallSpF = null,
                    dynamicFanLabel = null,
                    sensorCount = freshReadings.size,
                    isStale = false,
                    summary = "Wall indoor sensor fault — holding commands",
                ),
                changesToSend = emptyMap(),
            )
        }

        val prevBand = activeBandByZone[zone.zoneId] ?: ActiveBand.NONE
        val wasCalling = callingByZone[zone.zoneId] == true

        // Determine active thermal band without dropping out mid-hysteresis in AUTO mode
        val band: ActiveBand = when (modeCat) {
            ModeCategory.COOL, ModeCategory.DRY -> ActiveBand.COOLING
            ModeCategory.HEAT -> ActiveBand.HEATING
            ModeCategory.AUTO -> {
                val coolGap = ThermalMath.exteriorAdjustedHysteresisF(
                    targetTempF = virtualCfg.targetAutoCoolF.toDouble(),
                    exteriorTempF = exteriorTempF,
                    isCooling = true,
                    mildGapF = virtualCfg.mildGapF,
                    extremeGapF = virtualCfg.extremeGapF,
                    enabled = virtualCfg.exteriorHysteresisEnabled,
                )
                val heatGap = ThermalMath.exteriorAdjustedHysteresisF(
                    targetTempF = virtualCfg.targetAutoHeatF.toDouble(),
                    exteriorTempF = exteriorTempF,
                    isCooling = false,
                    mildGapF = virtualCfg.mildGapF,
                    extremeGapF = virtualCfg.extremeGapF,
                    enabled = virtualCfg.exteriorHysteresisEnabled,
                )
                when {
                    // Stay in active heating/cooling band through its full hysteresis shutoff threshold
                    prevBand == ActiveBand.HEATING && wasCalling -> ActiveBand.HEATING
                    prevBand == ActiveBand.COOLING && wasCalling -> ActiveBand.COOLING
                    effTempF >= virtualCfg.targetAutoCoolF + coolGap / 2.0 -> ActiveBand.COOLING
                    effTempF <= virtualCfg.targetAutoHeatF - heatGap / 2.0 -> ActiveBand.HEATING
                    else -> ActiveBand.NONE
                }
            }
            else -> ActiveBand.NONE
        }

        val isCooling = band == ActiveBand.COOLING
        val isHeating = band == ActiveBand.HEATING

        val targetF = when (modeCat) {
            ModeCategory.AUTO -> when (band) {
                ActiveBand.COOLING -> virtualCfg.targetAutoCoolF
                ActiveBand.HEATING -> virtualCfg.targetAutoHeatF
                ActiveBand.NONE -> ((virtualCfg.targetAutoHeatF + virtualCfg.targetAutoCoolF) / 2)
            }
            else -> virtualCfg.targetTempF
        }

        val dynamicGap = ThermalMath.exteriorAdjustedHysteresisF(
            targetTempF = targetF.toDouble(),
            exteriorTempF = exteriorTempF,
            isCooling = isCooling,
            mildGapF = virtualCfg.mildGapF,
            extremeGapF = virtualCfg.extremeGapF,
            enabled = virtualCfg.exteriorHysteresisEnabled,
        )
        val halfGap = dynamicGap / 2.0

        val rawNowCalling: Boolean = when (band) {
            ActiveBand.COOLING -> when {
                effTempF >= targetF + halfGap -> true
                effTempF <= targetF - halfGap -> false
                else -> wasCalling && prevBand == ActiveBand.COOLING
            }
            ActiveBand.HEATING -> when {
                effTempF <= targetF - halfGap -> true
                effTempF >= targetF + halfGap -> false
                else -> wasCalling && prevBand == ActiveBand.HEATING
            }
            ActiveBand.NONE -> false
        }

        // Reset transition timer on direct COOLING <-> HEATING band/mode flips so Min-On/Min-Off
        // from the old mode never fires the opposite HVAC plant!
        val bandFlipped = prevBand != ActiveBand.NONE && band != ActiveBand.NONE && prevBand != band
        if (bandFlipped) {
            lastTransitionMsByZone.remove(zone.zoneId)
        }
        val wasCallingSameBand = wasCalling && prevBand == band

        // Anti-short-cycle guard: enforce minimum ON time and minimum OFF rest time
        // unless temperature has deviated by >= 3.0°F beyond target (safety override).
        val minOnMs = virtualCfg.minCycleOnMinutes.coerceIn(0, 30) * 60_000L
        val minOffMs = virtualCfg.minCycleOffMinutes.coerceIn(0, 30) * 60_000L
        val lastTransition = lastTransitionMsByZone[zone.zoneId]
        var dwellHoldNote: String? = null
        val nowCalling: Boolean = when {
            wasCallingSameBand && !rawNowCalling && lastTransition != null && (now - lastTransition) < minOnMs -> {
                val overshoot = if (isCooling) (targetF - effTempF) else (effTempF - targetF)
                if (overshoot >= 3.0) {
                    false
                } else {
                    val remSec = ((minOnMs - (now - lastTransition)) / 1_000L).coerceAtLeast(1L)
                    dwellHoldNote = "Min-On ${remSec}s"
                    true
                }
            }
            !wasCallingSameBand && rawNowCalling && lastTransition != null && (now - lastTransition) < minOffMs -> {
                val excursion = if (isCooling) (effTempF - targetF) else (targetF - effTempF)
                if (excursion >= 3.0) {
                    true
                } else {
                    val remSec = ((minOffMs - (now - lastTransition)) / 1_000L).coerceAtLeast(1L)
                    dwellHoldNote = "Min-Off ${remSec}s"
                    false
                }
            }
            else -> rawNowCalling
        }
        if (nowCalling != wasCallingSameBand || (nowCalling && lastTransition == null)) {
            lastTransitionMsByZone[zone.zoneId] = now
        }
        callingByZone[zone.zoneId] = nowCalling
        // In AUTO mode, once satisfied (!nowCalling), release activeBand back to NONE so both bands are guarded
        activeBandByZone[zone.zoneId] = if (modeCat == ModeCategory.AUTO && !nowCalling) ActiveBand.NONE else band

        val wallTemp = zone.insideTempF
        val maxOff = virtualCfg.maxWallOffsetF.coerceIn(2, 10)
        val changes = linkedMapOf<String, Any>()
        var desiredWallSp: Int? = null
        var dynamicFanLabel: String? = null

        val lastCmd = lastCommandMsByZone[zone.zoneId]
        val canSendCommand = lastCmd == null || (now - lastCmd) >= MIN_CMD_INTERVAL_MS

        if (modeCat == ModeCategory.AUTO) {
            val hwMinCool = minOf(zoneConfig.minCoolF, zoneConfig.maxCoolF)
            val hwMaxCool = maxOf(zoneConfig.minCoolF, zoneConfig.maxCoolF)
            val hwMinHeat = minOf(zoneConfig.minHeatF, zoneConfig.maxHeatF)
            val hwMaxHeat = maxOf(zoneConfig.minHeatF, zoneConfig.maxHeatF)

            val clampedCoolTarget = virtualCfg.targetAutoCoolF.coerceIn(hwMinCool, hwMaxCool)
            val clampedHeatTarget = virtualCfg.targetAutoHeatF.coerceIn(hwMinHeat, hwMaxHeat)

            val coolSafeMin = (clampedCoolTarget - maxOff).coerceAtLeast(hwMinCool)
            val coolSafeMax = maxOf(coolSafeMin, (clampedCoolTarget + maxOff).coerceAtMost(hwMaxCool))
            val heatSafeMin = (clampedHeatTarget - maxOff).coerceAtLeast(hwMinHeat)
            val heatSafeMax = maxOf(heatSafeMin, (clampedHeatTarget + maxOff).coerceAtMost(hwMaxHeat))

            val candCool: Int
            val candHeat: Int
            val preferCool: Boolean

            when {
                isCooling && nowCalling -> {
                    val alreadyCallCool = zone.autoCoolSp in coolSafeMin..minOf(clampedCoolTarget, wallTemp - 2)
                    candCool = if (alreadyCallCool) {
                        zone.autoCoolSp
                    } else {
                        minOf(clampedCoolTarget, wallTemp - 4).coerceIn(coolSafeMin, coolSafeMax)
                    }
                    // Guard opposite heat band so cold hallway wall cannot fire heat while cooling
                    val alreadyHoldHeat = zone.autoHeatSp in heatSafeMin..minOf(clampedHeatTarget, wallTemp - 2)
                    candHeat = if (alreadyHoldHeat) {
                        zone.autoHeatSp
                    } else {
                        minOf(clampedHeatTarget, wallTemp - 3).coerceIn(heatSafeMin, heatSafeMax)
                    }
                    preferCool = true
                }
                isHeating && nowCalling -> {
                    val alreadyCallHeat = zone.autoHeatSp in maxOf(clampedHeatTarget, wallTemp + 2)..heatSafeMax
                    candHeat = if (alreadyCallHeat) {
                        zone.autoHeatSp
                    } else {
                        maxOf(clampedHeatTarget, wallTemp + 4).coerceIn(heatSafeMin, heatSafeMax)
                    }
                    // Guard opposite cool band so hot hallway wall cannot fire A/C while heating
                    val alreadyHoldCool = zone.autoCoolSp in maxOf(clampedCoolTarget, wallTemp + 2)..coolSafeMax
                    candCool = if (alreadyHoldCool) {
                        zone.autoCoolSp
                    } else {
                        maxOf(clampedCoolTarget, wallTemp + 3).coerceIn(coolSafeMin, coolSafeMax)
                    }
                    preferCool = false
                }
                else -> {
                    // Satisfied in AUTO mode: guard BOTH autoHeat_sp and autoCool_sp against wall drift!
                    val alreadyHoldHeat = zone.autoHeatSp in heatSafeMin..minOf(clampedHeatTarget, wallTemp - 2)
                    candHeat = if (alreadyHoldHeat) {
                        zone.autoHeatSp
                    } else {
                        minOf(clampedHeatTarget, wallTemp - 3).coerceIn(heatSafeMin, heatSafeMax)
                    }
                    val alreadyHoldCool = zone.autoCoolSp in maxOf(clampedCoolTarget, wallTemp + 2)..coolSafeMax
                    candCool = if (alreadyHoldCool) {
                        zone.autoCoolSp
                    } else {
                        maxOf(clampedCoolTarget, wallTemp + 3).coerceIn(coolSafeMin, coolSafeMax)
                    }
                    preferCool = prevBand == ActiveBand.COOLING
                }
            }

            val (finalHeat, finalCool) = clampAutoPair(
                rawHeat = candHeat,
                rawCool = candCool,
                zoneConfig = zoneConfig,
                deadbandF = deadband,
                preferCool = preferCool,
            )

            desiredWallSp = when {
                isCooling && nowCalling -> finalCool
                isHeating && nowCalling -> finalHeat
                prevBand == ActiveBand.COOLING -> finalCool
                prevBand == ActiveBand.HEATING -> finalHeat
                else -> null
            }

            if (canSendCommand) {
                if (finalHeat != zone.autoHeatSp) {
                    changes["autoHeat_sp"] = finalHeat
                }
                if (finalCool != zone.autoCoolSp) {
                    changes["autoCool_sp"] = finalCool
                }
            }

            if (virtualCfg.dynamicCoolingFan && isCooling && nowCalling && automationLock?.ownsFan != true) {
                val fanChange = computeDynamicCoolingFan(
                    zone = zone,
                    zoneConfig = zoneConfig,
                    modelPrefix = modelPrefix,
                    errorF = effTempF - clampedCoolTarget,
                    exteriorTempF = exteriorTempF,
                    humidityPercent = aggregatedHum,
                    nowMs = now,
                )
                if (fanChange != null) {
                    dynamicFanLabel = fanChange.second
                    if (fanChange.first != null) {
                        changes.putAll(fanChange.first!!)
                    }
                }
            }
        } else if (isCooling) {
            val spKey = if (modeCat == ModeCategory.DRY) "dry_sp" else "cool_sp"
            val currentHwSp = if (modeCat == ModeCategory.DRY) zone.drySp else zone.coolSp
            val hwMinCool = minOf(zoneConfig.minCoolF, zoneConfig.maxCoolF)
            val hwMaxCool = maxOf(zoneConfig.minCoolF, zoneConfig.maxCoolF)
            val clampedTarget = targetF.coerceIn(hwMinCool, hwMaxCool)
            val safeMin = (clampedTarget - maxOff).coerceAtLeast(hwMinCool)
            val safeMax = maxOf(safeMin, (clampedTarget + maxOff).coerceAtMost(hwMaxCool))
            // Avoid mid-cycle 1°F setpoint thrashing: hold currentHwSp if it already maintains the desired call/stop margin!
            val alreadySatisfiesCall = nowCalling && currentHwSp in safeMin..minOf(clampedTarget, wallTemp - 2)
            val alreadySatisfiesHold = !nowCalling && currentHwSp in maxOf(clampedTarget, wallTemp + 2)..safeMax
            desiredWallSp = when {
                alreadySatisfiesCall || alreadySatisfiesHold -> currentHwSp
                nowCalling -> minOf(clampedTarget, wallTemp - 4).coerceIn(safeMin, safeMax)
                else -> maxOf(clampedTarget, wallTemp + 3).coerceIn(safeMin, safeMax)
            }
            if (canSendCommand && desiredWallSp != currentHwSp) {
                changes[spKey] = desiredWallSp
            }

            // Dynamic Cooling Output: modulate roof fan speed by demand & humidity!
            if (virtualCfg.dynamicCoolingFan && nowCalling && modeCat != ModeCategory.DRY && automationLock?.ownsFan != true) {
                val fanChange = computeDynamicCoolingFan(
                    zone = zone,
                    zoneConfig = zoneConfig,
                    modelPrefix = modelPrefix,
                    errorF = effTempF - clampedTarget,
                    exteriorTempF = exteriorTempF,
                    humidityPercent = aggregatedHum,
                    nowMs = now,
                )
                if (fanChange != null) {
                    dynamicFanLabel = fanChange.second
                    if (fanChange.first != null) {
                        changes.putAll(fanChange.first!!)
                    }
                }
            }
        } else if (isHeating) {
            val spKey = "heat_sp"
            val currentHwSp = zone.heatSp
            val hwMinHeat = minOf(zoneConfig.minHeatF, zoneConfig.maxHeatF)
            val hwMaxHeat = maxOf(zoneConfig.minHeatF, zoneConfig.maxHeatF)
            val clampedTarget = targetF.coerceIn(hwMinHeat, hwMaxHeat)
            val safeMin = (clampedTarget - maxOff).coerceAtLeast(hwMinHeat)
            val safeMax = maxOf(safeMin, (clampedTarget + maxOff).coerceAtMost(hwMaxHeat))
            // Avoid mid-cycle 1°F setpoint thrashing: hold currentHwSp if it already maintains >= +2°F heating cushion!
            val alreadySatisfiesCall = nowCalling && currentHwSp in maxOf(clampedTarget, wallTemp + 2)..safeMax
            val alreadySatisfiesHold = !nowCalling && currentHwSp in safeMin..minOf(clampedTarget, wallTemp - 2)
            desiredWallSp = when {
                alreadySatisfiesCall || alreadySatisfiesHold -> currentHwSp
                nowCalling -> maxOf(clampedTarget, wallTemp + 4).coerceIn(safeMin, safeMax)
                else -> minOf(clampedTarget, wallTemp - 3).coerceIn(safeMin, safeMax)
            }
            if (canSendCommand && desiredWallSp != currentHwSp) {
                changes[spKey] = desiredWallSp
            }
        }

        if (changes.isNotEmpty()) {
            lastCommandMsByZone[zone.zoneId] = now
        }

        val demandState = when {
            nowCalling && isCooling -> VirtualDemandState.CALLING_COOL
            nowCalling && isHeating -> VirtualDemandState.CALLING_HEAT
            else -> VirtualDemandState.SATISFIED
        }

        val summary = buildString {
            append(demandState.label)
            append(" · Gap ")
            append(String.format("%.1f°F", dynamicGap))
            if (dwellHoldNote != null) append(" · $dwellHoldNote")
            if (exteriorOatStagnant && virtualCfg.exteriorHysteresisEnabled) append(" (OAT stagnant)")
            if (desiredWallSp != null) append(" · Wall SP ${desiredWallSp}°F")
            if (automationLock?.ownsFan == true) {
                append(" · Fan held by Automation")
            } else if (dynamicFanLabel != null) {
                append(" · Fan $dynamicFanLabel")
            }
        }

        return VirtualControlOutput(
            snapshot = VirtualZoneSnapshot(
                zoneId = zone.zoneId,
                remoteTempF = aggregatedTempF,
                remoteHumidity = aggregatedHum,
                effectiveTempF = effTempF,
                exteriorTempF = exteriorTempF,
                co2Ppm = aggregatedCo2,
                radonBqM3 = aggregatedRadon,
                pressureHpa = aggregatedPres,
                activeGapF = dynamicGap,
                demandState = demandState,
                commandedWallSpF = desiredWallSp,
                dynamicFanLabel = dynamicFanLabel,
                sensorCount = freshReadings.size,
                isStale = false,
                summary = summary,
            ),
            changesToSend = changes,
        )
    }

    /**
     * Build wall-thermostat setpoint changes that cleanly restore the user's true virtual targets
     * clamped to hardware bounds and respecting AUTO mode deadband
     * (used on stale-sensor fallback, disable, or polite BLE background disconnect).
     */
    fun buildRestoreTargetChanges(
        zone: ZoneStatus,
        cfg: ZoneVirtualControlConfig,
        zoneConfig: ZoneConfig? = null,
        autoModeDeadbandF: Int = EasyTouchConstants.AUTO_DEADBAND_F,
    ): Map<String, Any> {
        val minCool = zoneConfig?.let { minOf(it.minCoolF, it.maxCoolF) } ?: EasyTouchConstants.DEFAULT_MIN_COOL_F
        val maxCool = zoneConfig?.let { maxOf(it.minCoolF, it.maxCoolF) } ?: EasyTouchConstants.DEFAULT_MAX_COOL_F
        val minHeat = zoneConfig?.let { minOf(it.minHeatF, it.maxHeatF) } ?: EasyTouchConstants.DEFAULT_MIN_HEAT_F
        val maxHeat = zoneConfig?.let { maxOf(it.minHeatF, it.maxHeatF) } ?: EasyTouchConstants.DEFAULT_MAX_HEAT_F
        return when (zone.mode?.category) {
            ModeCategory.COOL -> {
                val target = cfg.targetTempF.coerceIn(minCool, maxCool)
                if (zone.coolSp != target) mapOf("cool_sp" to target) else emptyMap()
            }
            ModeCategory.HEAT -> {
                val target = cfg.targetTempF.coerceIn(minHeat, maxHeat)
                if (zone.heatSp != target) mapOf("heat_sp" to target) else emptyMap()
            }
            ModeCategory.DRY -> {
                val target = cfg.targetTempF.coerceIn(minCool, maxCool)
                if (zone.drySp != target) mapOf("dry_sp" to target) else emptyMap()
            }
            ModeCategory.AUTO -> {
                val (restoredHeat, restoredCool) = clampAutoPair(
                    rawHeat = cfg.targetAutoHeatF,
                    rawCool = cfg.targetAutoCoolF,
                    zoneConfig = zoneConfig,
                    deadbandF = autoModeDeadbandF,
                    preferCool = null,
                )
                buildMap {
                    if (zone.autoHeatSp != restoredHeat) put("autoHeat_sp", restoredHeat)
                    if (zone.autoCoolSp != restoredCool) put("autoCool_sp", restoredCool)
                }
            }
            else -> emptyMap()
        }
    }

    private fun clampAutoPair(
        rawHeat: Int,
        rawCool: Int,
        zoneConfig: ZoneConfig?,
        deadbandF: Int,
        preferCool: Boolean?,
    ): Pair<Int, Int> {
        val db = deadbandF.coerceIn(1, 10)
        val minH = zoneConfig?.let { minOf(it.minHeatF, it.maxHeatF) } ?: EasyTouchConstants.DEFAULT_MIN_HEAT_F
        val maxH = zoneConfig?.let { maxOf(it.minHeatF, it.maxHeatF) } ?: EasyTouchConstants.DEFAULT_MAX_HEAT_F
        val minC = zoneConfig?.let { minOf(it.minCoolF, it.maxCoolF) } ?: EasyTouchConstants.DEFAULT_MIN_COOL_F
        val maxC = zoneConfig?.let { maxOf(it.minCoolF, it.maxCoolF) } ?: EasyTouchConstants.DEFAULT_MAX_COOL_F

        var h = rawHeat.coerceIn(minH, maxH)
        var c = rawCool.coerceIn(minC, maxC)
        if (c - h < db) {
            when (preferCool) {
                true -> {
                    h = (c - db).coerceAtLeast(minH)
                    if (c - h < db) {
                        c = (h + db).coerceAtMost(maxC)
                    }
                }
                false, null -> {
                    c = (h + db).coerceAtMost(maxC)
                    if (c - h < db) {
                        h = (c - db).coerceAtLeast(minH)
                    }
                }
            }
        }
        return h to c
    }

    /**
     * Modulates cooling blower speed based on thermal demand + outdoor heat load:
     *  - High load (error >= 3.0°F or extreme sun >= 98°F with error >= 1.5°F) -> High
     *  - Medium load (error >= 1.2°F) -> Medium (on 3-speed units) or High (2-speed)
     *  - Maintenance / dehumidify (error < 1.2°F) -> Low (quiet + colder coil = higher latent removal)
     * Prefers Cycled fan variants when the roof board supports them, else continuous manual speed.
     */
    private fun computeDynamicCoolingFan(
        zone: ZoneStatus,
        zoneConfig: ZoneConfig,
        modelPrefix: String,
        errorF: Double,
        exteriorTempF: Double?,
        humidityPercent: Double?,
        nowMs: Long,
    ): Pair<Map<String, Any>?, String>? {
        if (FanEncoding.fanChangeKeyForMode(zone.modeNum, modelPrefix) == null) return null
        val fa = zoneConfig.faForMode(zone.modeNum, modelPrefix)
        if (fa == 0 || (fa and FanEncoding.FA_FIXED_SPEED) != 0) return null
        val maxSpeeds = (fa and FanEncoding.SPEED_MASK).coerceAtLeast(1)
        if (maxSpeeds <= 1) return null

        val useCycled = (fa and FanEncoding.FA_ALLOW_CYCLED) != 0
        val desiredSpeed: Int = when {
            errorF >= 3.0 || ((exteriorTempF ?: 0.0) >= 98.0 && errorF >= 1.5) -> maxSpeeds
            errorF >= 1.2 -> if (maxSpeeds >= 3) 2 else maxSpeeds
            (humidityPercent ?: 0.0) >= 62.0 -> 1 // Low speed maximizes coil dehumidification
            else -> 1
        }
        val rawValue = FanEncoding.sanitizeForWrite(
            if (useCycled) (FanEncoding.FAN_CYCLED or desiredSpeed) else desiredSpeed,
        )
        val label = FanEncoding.describeFanValue(rawValue, maxSpeeds)

        val currentFanRaw = FanEncoding.fanStatusValueForMode(zone, modelPrefix)
        val lastFan = lastFanStageMsByZone[zone.zoneId]
        val dwellOk = lastFan == null || (nowMs - lastFan) >= FAN_STAGE_DWELL_MS
        if (currentFanRaw != null && FanEncoding.sanitizeForWrite(currentFanRaw) == rawValue) {
            return null to label
        }
        return if (dwellOk) {
            lastFanStageMsByZone[zone.zoneId] = nowMs
            FanEncoding.buildFanChanges(zone.modeNum, zoneConfig, modelPrefix, rawValue) to label
        } else {
            null to label
        }
    }

    fun aggregateTemps(readings: List<BtSensorReading>, mode: MultiSensorAggregation): Double? {
        val temps = readings.mapNotNull { it.tempF }
        if (temps.isEmpty()) return null
        return when (mode) {
            MultiSensorAggregation.AVERAGE -> temps.average()
            MultiSensorAggregation.MAX -> temps.max()
            MultiSensorAggregation.MIN -> temps.min()
        }
    }

    fun reset(zoneId: Int? = null) = synchronized(lock) {
        if (zoneId == null) {
            callingByZone.clear()
            activeBandByZone.clear()
            lastTransitionMsByZone.clear()
            lastFanStageMsByZone.clear()
            lastCommandMsByZone.clear()
            warmupStartMsByZone.clear()
            lastWarmupMarkMs = null
        } else {
            callingByZone.remove(zoneId)
            activeBandByZone.remove(zoneId)
            lastTransitionMsByZone.remove(zoneId)
            lastFanStageMsByZone.remove(zoneId)
            lastCommandMsByZone.remove(zoneId)
            warmupStartMsByZone.remove(zoneId)
        }
    }

    companion object {
        private const val MIN_CMD_INTERVAL_MS = 20_000L
        private const val FAN_STAGE_DWELL_MS = 3 * 60_000L
        private const val STARTUP_WARMUP_GRACE_MS = 60_000L
    }
}
