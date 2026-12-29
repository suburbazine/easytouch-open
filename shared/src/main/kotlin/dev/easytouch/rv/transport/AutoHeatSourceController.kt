package dev.easytouch.rv.transport

import dev.easytouch.rv.protocol.AutoHeatCutoffConfig
import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.EasyTouchMode
import dev.easytouch.rv.protocol.FurnaceProfile
import dev.easytouch.rv.protocol.ThermostatStatus
import dev.easytouch.rv.protocol.ZoneConfig
import dev.easytouch.rv.protocol.ZoneStatus
import dev.easytouch.rv.sensors.ResolvedOutdoorTemp
import kotlin.math.roundToInt

enum class HeatSourceTarget { HEAT_PUMP, FURNACE }

data class AutoHeatDecision(
    val zoneId: Int,
    val target: HeatSourceTarget,
    val recommendedModeCode: Int?, // null if no mode change needed
    val reason: String,
    val dwellRemainingSec: Long = 0L,
)

/**
 * Outdoor-temperature Heat Pump <-> Furnace automatic changeover controller with
 * configurable cutoff temperature, asymmetric switch-back hysteresis, and minimum dwell time.
 *
 * Never shifts user temperature setpoints; only switches between Heat Pump (5 / 10)
 * and Furnace (4 / 11) when a zone supports both and is actively in a Heat or Auto mode.
 */
class AutoHeatSourceController(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val lastSwitchMsByZone = mutableMapOf<Int, Long>()
    private val cachedOutdoorByZone = mutableMapOf<Int, Pair<Int, Long>>()

    fun evaluate(
        status: ThermostatStatus,
        zone: ZoneStatus,
        zoneConfig: ZoneConfig,
        cutoffConfig: AutoHeatCutoffConfig,
        furnaceProfile: FurnaceProfile,
        overrideOutdoorTempF: Double? = null,
        outdoorReading: ResolvedOutdoorTemp? = null,
        commitDwellImmediately: Boolean = true,
    ): AutoHeatDecision? = synchronized(lock) {
        if (!cutoffConfig.enabled) return null
        if (!isZoneEligible(zoneConfig)) {
            return AutoHeatDecision(
                zoneId = zone.zoneId,
                target = HeatSourceTarget.FURNACE,
                recommendedModeCode = null,
                reason = "Zone lacks both Heat Pump and ${furnaceProfile.fullLabel}",
            )
        }

        val now = clockMs()
        val currentlyFurnace = zone.modeNum == EasyTouchMode.FURNACE.code ||
            zone.modeNum == EasyTouchMode.AUTO_FURNACE.code

        // Never switch heat sources based on stagnant unpurged wall/roof OAT air!
        if (outdoorReading != null && outdoorReading.isStagnant && outdoorReading.tempF == null) {
            val rawLabel = outdoorReading.displayTempF?.let { "${it.roundToInt()}°F " }.orEmpty()
            return AutoHeatDecision(
                zoneId = zone.zoneId,
                target = if (currentlyFurnace) HeatSourceTarget.FURNACE else HeatSourceTarget.HEAT_PUMP,
                recommendedModeCode = null,
                reason = "Roof OAT ${rawLabel}is stagnant (zone fan idle) — holding current mode until fan sweep or BT exterior reading",
            )
        }

        // Do NOT fall back to resolveOutdoorTemp() when a ResolvedOutdoorTemp was explicitly provided
        // (e.g., OatAirflowTracker rejected offline PRM[2] weather and returned tempF = null).
        val outdoor: Int? = when {
            outdoorReading != null -> outdoorReading.tempF?.roundToInt()
            overrideOutdoorTempF != null -> overrideOutdoorTempF.roundToInt()
            else -> resolveOutdoorTempLocked(status, zone, now)
        }
        val sourceNote = outdoorReading?.badgeLabel?.takeIf { it.isNotBlank() }?.let { " [$it]" }.orEmpty()
        val cutoff = cutoffConfig.cutoffTempF.coerceIn(20, 60)
        val hyst = cutoffConfig.hysteresisF.coerceIn(1, 8)
        val dwellMs = cutoffConfig.minDwellMinutes.coerceIn(1, 120) * 60_000L

        val (target, reason) = when {
            outdoor == null -> HeatSourceTarget.FURNACE to "No verified outdoor reading (safe fallback to ${furnaceProfile.shortLabel})"
            currentlyFurnace -> {
                val returnThreshold = cutoff + hyst
                if (outdoor >= returnThreshold) {
                    HeatSourceTarget.HEAT_PUMP to "${outdoor}°F$sourceNote ≥ ${returnThreshold}°F (${cutoff}°F + ${hyst}°F gap)"
                } else {
                    HeatSourceTarget.FURNACE to "${outdoor}°F$sourceNote < ${returnThreshold}°F return threshold"
                }
            }
            outdoor > cutoff -> HeatSourceTarget.HEAT_PUMP to "${outdoor}°F$sourceNote > ${cutoff}°F cutoff"
            else -> HeatSourceTarget.FURNACE to "${outdoor}°F$sourceNote ≤ ${cutoff}°F cutoff"
        }

        if (status.systemPower == false) {
            return AutoHeatDecision(zone.zoneId, target, null, "System off ($reason)")
        }

        val heatPumpCode = preferredHeatPumpMode(zoneConfig)
        val autoElectricCode = preferredAutoElectricHeatMode(zoneConfig)
        val autoFurnaceCode = EasyTouchMode.AUTO_FURNACE.code.takeIf { it in zoneConfig.availableModes }
        val desiredMode: Int? = when (zone.modeNum) {
            EasyTouchMode.FURNACE.code, EasyTouchMode.HEAT_PUMP.code, EasyTouchMode.HEAT_STRIP.code ->
                if (target == HeatSourceTarget.FURNACE) EasyTouchMode.FURNACE.code else heatPumpCode
            EasyTouchMode.AUTO_FURNACE.code, EasyTouchMode.AUTO_HEAT_PUMP.code, EasyTouchMode.AUTO_HEAT_STRIP.code ->
                if (target == HeatSourceTarget.FURNACE) autoFurnaceCode else autoElectricCode
            else -> null // Cool / Off / Fan / Dry -> do nothing
        }

        if (desiredMode == null || desiredMode == zone.modeNum) {
            return AutoHeatDecision(zone.zoneId, target, null, reason)
        }

        val lastSwitch = lastSwitchMsByZone[zone.zoneId]
        if (lastSwitch != null && (now - lastSwitch) < dwellMs) {
            val remaining = ((dwellMs - (now - lastSwitch)) / 1_000L).coerceAtLeast(1L)
            return AutoHeatDecision(
                zoneId = zone.zoneId,
                target = target,
                recommendedModeCode = null,
                reason = "Dwell lock (${remaining}s left): $reason",
                dwellRemainingSec = remaining,
            )
        }

        if (commitDwellImmediately) {
            lastSwitchMsByZone[zone.zoneId] = now
        }
        return AutoHeatDecision(
            zoneId = zone.zoneId,
            target = target,
            recommendedModeCode = desiredMode,
            reason = reason,
        )
    }

    fun isZoneEligible(config: ZoneConfig): Boolean =
        EasyTouchMode.FURNACE.code in config.availableModes && preferredHeatPumpMode(config) != null

    fun recordSwitchApplied(zoneId: Int) = synchronized(lock) {
        lastSwitchMsByZone[zoneId] = clockMs()
    }

    fun clearDwell(zoneId: Int) = synchronized(lock) {
        lastSwitchMsByZone.remove(zoneId)
    }

    fun reset() = synchronized(lock) {
        lastSwitchMsByZone.clear()
        cachedOutdoorByZone.clear()
    }

    private fun preferredHeatPumpMode(config: ZoneConfig): Int? = when {
        EasyTouchMode.HEAT_PUMP.code in config.availableModes -> EasyTouchMode.HEAT_PUMP.code
        EasyTouchMode.HEAT_STRIP.code in config.availableModes -> EasyTouchMode.HEAT_STRIP.code
        else -> null
    }

    private fun preferredAutoElectricHeatMode(config: ZoneConfig): Int? = when {
        EasyTouchMode.AUTO_HEAT_PUMP.code in config.availableModes -> EasyTouchMode.AUTO_HEAT_PUMP.code
        EasyTouchMode.AUTO_HEAT_STRIP.code in config.availableModes -> EasyTouchMode.AUTO_HEAT_STRIP.code
        else -> null
    }

    private fun resolveOutdoorTempLocked(status: ThermostatStatus, zone: ZoneStatus, nowMs: Long): Int? {
        val candidate = zone.outsideTempF?.takeIf { EasyTouchConstants.isValidTempF(it) }
            ?: status.weatherTempF?.takeIf { status.cloudConnected && EasyTouchConstants.isValidTempF(it) }
        if (candidate != null) {
            cachedOutdoorByZone[zone.zoneId] = candidate to nowMs
            return candidate
        }
        val cached = cachedOutdoorByZone[zone.zoneId]
        if (cached != null && (nowMs - cached.second) in 0L..OUTDOOR_STALE_MS) {
            return cached.first
        }
        return null
    }

    companion object {
        private const val OUTDOOR_STALE_MS = 10 * 60 * 1_000L
    }
}
