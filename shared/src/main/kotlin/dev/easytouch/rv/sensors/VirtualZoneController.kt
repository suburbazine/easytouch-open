package dev.easytouch.rv.sensors

import dev.easytouch.rv.protocol.EasyTouchMode
import dev.easytouch.rv.protocol.FanEncoding
import dev.easytouch.rv.protocol.HvacActiveState
import dev.easytouch.rv.protocol.ModeCategory
import dev.easytouch.rv.protocol.ZoneConfig
import dev.easytouch.rv.protocol.ZoneStatus
import kotlin.math.abs
import kotlin.math.roundToInt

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

    private val callingByZone = mutableMapOf<Int, Boolean>()
    private val activeBandByZone = mutableMapOf<Int, ActiveBand>()
    private val lastTransitionMsByZone = mutableMapOf<Int, Long>()
    private val lastFanStageMsByZone = mutableMapOf<Int, Long>()
    private val lastCommandMsByZone = mutableMapOf<Int, Long>()
    private val warmupStartMsByZone = mutableMapOf<Int, Long>()

    fun markWarmupStart() {
        val now = clockMs()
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
    ): VirtualControlOutput {
        val now = clockMs()
        val freshReadings = zoneReadings.filter { (now - it.timestampMs) <= staleTimeoutMs && !it.smartHomeDisabledHint }
        val aggregatedTempF = aggregateTemps(freshReadings, virtualCfg.aggregation)
        val aggregatedHum = freshReadings.mapNotNull { it.humidityPercent }.takeIf { it.isNotEmpty() }?.average()
        val aggregatedCo2 = freshReadings.mapNotNull { it.co2Ppm }.maxOrNull()
        val aggregatedRadon = freshReadings.mapNotNull { it.radonBqM3 }.maxOrNull()
        val aggregatedPres = freshReadings.mapNotNull { it.pressureHpa }.takeIf { it.isNotEmpty() }?.average()
        val effTempF = aggregatedTempF?.let {
            if (virtualCfg.useEffectiveTemp) ThermalMath.effectiveTempF(it, aggregatedHum) else it
        }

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
                    isStale = zoneReadings.isNotEmpty() && freshReadings.isEmpty(),
                    summary = "Monitoring only",
                ),
            )
        }

        // Stale-sensor safety fallback: restore true target to wall unit and pause control!
        // During the first 60s after app launch/foreground, passive BLE sensors (e.g. Aranet) may
        // not have emitted their first advertisement yet — hold wall SP untouched during warmup
        // so an active heat/cool cycle is never prematurely chopped off!
        if (effTempF == null) {
            val warmupStart = warmupStartMsByZone.getOrPut(zone.zoneId) { now }
            val inStartupWarmup = zoneReadings.isEmpty() && (now - warmupStart) < STARTUP_WARMUP_GRACE_MS
            if (inStartupWarmup) {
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
            val restoreChanges = buildRestoreTargetChanges(zone, virtualCfg)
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
        // Once a fresh reading has arrived, clear startup warmup grace for this zone
        warmupStartMsByZone[zone.zoneId] = Long.MIN_VALUE / 2

        val modeCat = zone.mode?.category ?: ModeCategory.OFF
        if (modeCat == ModeCategory.OFF || modeCat == ModeCategory.FAN) {
            callingByZone[zone.zoneId] = false
            activeBandByZone[zone.zoneId] = ActiveBand.NONE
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

        val prevBand = activeBandByZone[zone.zoneId] ?: ActiveBand.NONE
        val wasCalling = callingByZone[zone.zoneId] == true

        // Determine active thermal band without dropping out mid-hysteresis in AUTO mode!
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
                    // Inside deadband: keep whichever band we were last managing so shutoff SP can finish
                    prevBand != ActiveBand.NONE -> prevBand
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

        // Anti-short-cycle guard: enforce minimum ON time and minimum OFF rest time
        // unless temperature has deviated by >= 3.0°F beyond target (safety override).
        val minOnMs = virtualCfg.minCycleOnMinutes.coerceIn(0, 30) * 60_000L
        val minOffMs = virtualCfg.minCycleOffMinutes.coerceIn(0, 30) * 60_000L
        val lastTransition = lastTransitionMsByZone[zone.zoneId]
        var dwellHoldNote: String? = null
        val nowCalling: Boolean = when {
            wasCalling && !rawNowCalling && lastTransition != null && (now - lastTransition) < minOnMs -> {
                val overshoot = if (isCooling) (targetF - effTempF) else (effTempF - targetF)
                if (overshoot >= 3.0) {
                    false
                } else {
                    val remSec = ((minOnMs - (now - lastTransition)) / 1_000L).coerceAtLeast(1L)
                    dwellHoldNote = "Min-On ${remSec}s"
                    true
                }
            }
            !wasCalling && rawNowCalling && lastTransition != null && (now - lastTransition) < minOffMs -> {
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
        if (nowCalling != wasCalling || (nowCalling && lastTransition == null)) {
            lastTransitionMsByZone[zone.zoneId] = now
        }
        callingByZone[zone.zoneId] = nowCalling
        activeBandByZone[zone.zoneId] = band

        val wallTemp = zone.insideTempF
        val maxOff = virtualCfg.maxWallOffsetF.coerceIn(2, 10)
        val changes = linkedMapOf<String, Any>()
        var desiredWallSp: Int? = null
        var dynamicFanLabel: String? = null

        val canSendCommand = (now - (lastCommandMsByZone[zone.zoneId] ?: 0L)) >= MIN_CMD_INTERVAL_MS

        if (isCooling) {
            val spKey = when (modeCat) {
                ModeCategory.DRY -> "dry_sp"
                ModeCategory.AUTO -> "autoCool_sp"
                else -> "cool_sp"
            }
            val currentHwSp = when (modeCat) {
                ModeCategory.DRY -> zone.drySp
                ModeCategory.AUTO -> zone.autoCoolSp
                else -> zone.coolSp
            }
            val safeMin = (targetF - maxOff).coerceAtLeast(zoneConfig.minCoolF)
            val safeMax = (targetF + maxOff).coerceAtMost(zoneConfig.maxCoolF)
            // Avoid mid-cycle 1°F setpoint thrashing: hold currentHwSp if it already maintains the desired call/stop margin!
            val alreadySatisfiesCall = nowCalling && currentHwSp in safeMin..minOf(targetF, wallTemp - 2)
            val alreadySatisfiesHold = !nowCalling && currentHwSp in maxOf(targetF, wallTemp + 2)..safeMax
            desiredWallSp = when {
                alreadySatisfiesCall || alreadySatisfiesHold -> currentHwSp
                nowCalling -> minOf(targetF, wallTemp - 4).coerceIn(safeMin, safeMax)
                else -> maxOf(targetF, wallTemp + 3).coerceIn(safeMin, safeMax)
            }
            if (canSendCommand && desiredWallSp != currentHwSp) {
                changes[spKey] = desiredWallSp
                if (modeCat == ModeCategory.AUTO && zone.autoHeatSp > desiredWallSp - 2) {
                    changes["autoHeat_sp"] = (desiredWallSp - 2).coerceAtLeast(zoneConfig.minHeatF)
                }
            }

            // Dynamic Cooling Output: modulate roof fan speed by demand & humidity!
            if (virtualCfg.dynamicCoolingFan && nowCalling && modeCat != ModeCategory.DRY) {
                val fanChange = computeDynamicCoolingFan(
                    zone = zone,
                    zoneConfig = zoneConfig,
                    modelPrefix = modelPrefix,
                    errorF = effTempF - targetF,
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
            val spKey = if (modeCat == ModeCategory.AUTO) "autoHeat_sp" else "heat_sp"
            val currentHwSp = if (modeCat == ModeCategory.AUTO) zone.autoHeatSp else zone.heatSp
            val safeMin = (targetF - maxOff).coerceAtLeast(zoneConfig.minHeatF)
            val safeMax = (targetF + maxOff).coerceAtMost(zoneConfig.maxHeatF)
            // Avoid mid-cycle 1°F setpoint thrashing: hold currentHwSp if it already maintains >= +2°F heating cushion!
            val alreadySatisfiesCall = nowCalling && currentHwSp in maxOf(targetF, wallTemp + 2)..safeMax
            val alreadySatisfiesHold = !nowCalling && currentHwSp in safeMin..minOf(targetF, wallTemp - 2)
            desiredWallSp = when {
                alreadySatisfiesCall || alreadySatisfiesHold -> currentHwSp
                nowCalling -> maxOf(targetF, wallTemp + 4).coerceIn(safeMin, safeMax)
                else -> minOf(targetF, wallTemp - 3).coerceIn(safeMin, safeMax)
            }
            if (canSendCommand && desiredWallSp != currentHwSp) {
                changes[spKey] = desiredWallSp
                if (modeCat == ModeCategory.AUTO && zone.autoCoolSp < desiredWallSp + 2) {
                    changes["autoCool_sp"] = (desiredWallSp + 2).coerceAtMost(zoneConfig.maxCoolF)
                }
            }
        } else if (modeCat == ModeCategory.AUTO) {
            // Comfortably inside AUTO deadband (neither calling): keep wall SP aligned with true virtual targets
            if (canSendCommand) {
                if (zone.autoHeatSp != virtualCfg.targetAutoHeatF) {
                    changes["autoHeat_sp"] = virtualCfg.targetAutoHeatF.coerceIn(zoneConfig.minHeatF, zoneConfig.maxHeatF)
                }
                if (zone.autoCoolSp != virtualCfg.targetAutoCoolF) {
                    changes["autoCool_sp"] = virtualCfg.targetAutoCoolF.coerceIn(zoneConfig.minCoolF, zoneConfig.maxCoolF)
                }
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
            if (dynamicFanLabel != null) append(" · Fan $dynamicFanLabel")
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
     * (used on stale-sensor fallback, disable, or polite BLE background disconnect).
     */
    fun buildRestoreTargetChanges(
        zone: ZoneStatus,
        cfg: ZoneVirtualControlConfig,
    ): Map<String, Any> = when (zone.mode?.category) {
        ModeCategory.COOL -> if (zone.coolSp != cfg.targetTempF) mapOf("cool_sp" to cfg.targetTempF) else emptyMap()
        ModeCategory.HEAT -> if (zone.heatSp != cfg.targetTempF) mapOf("heat_sp" to cfg.targetTempF) else emptyMap()
        ModeCategory.DRY -> if (zone.drySp != cfg.targetTempF) mapOf("dry_sp" to cfg.targetTempF) else emptyMap()
        ModeCategory.AUTO -> buildMap {
            if (zone.autoHeatSp != cfg.targetAutoHeatF) put("autoHeat_sp", cfg.targetAutoHeatF)
            if (zone.autoCoolSp != cfg.targetAutoCoolF) put("autoCool_sp", cfg.targetAutoCoolF)
        }
        else -> emptyMap()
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
        val fanKey = FanEncoding.fanChangeKeyForMode(zone.modeNum, modelPrefix) ?: return null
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
        val dwellOk = (nowMs - (lastFanStageMsByZone[zone.zoneId] ?: 0L)) >= FAN_STAGE_DWELL_MS
        if (currentFanRaw != null && FanEncoding.sanitizeForWrite(currentFanRaw) == rawValue) {
            return null to label
        }
        return if (dwellOk) {
            lastFanStageMsByZone[zone.zoneId] = nowMs
            mapOf(fanKey to rawValue) to label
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

    fun reset(zoneId: Int? = null) {
        if (zoneId == null) {
            callingByZone.clear()
            activeBandByZone.clear()
            lastTransitionMsByZone.clear()
            lastFanStageMsByZone.clear()
            lastCommandMsByZone.clear()
            warmupStartMsByZone.clear()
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
