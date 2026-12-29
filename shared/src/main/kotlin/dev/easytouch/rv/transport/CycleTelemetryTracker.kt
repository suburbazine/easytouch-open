package dev.easytouch.rv.transport

import dev.easytouch.rv.protocol.HvacActiveState
import dev.easytouch.rv.protocol.ModeCategory
import dev.easytouch.rv.protocol.ThermostatStatus
import dev.easytouch.rv.protocol.ZoneStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ZoneCycleTelemetry(
    val zoneId: Int,
    val currentState: HvacActiveState = HvacActiveState.STANDBY,
    val currentCycleStartedMs: Long? = null,
    val currentCycleCutInTempF: Int? = null,
    val currentCycleSetpointF: Int? = null,
    val completedCoolCycles: Int = 0,
    val completedHeatCycles: Int = 0,
    val lastCycleType: HvacActiveState? = null,
    val lastCycleDurationSec: Long? = null,
    val lastCoolCutInDeltaF: Int? = null,   // indoorTemp - coolSetpoint when cooling started
    val lastCoolCutOutDeltaF: Int? = null,  // indoorTemp - coolSetpoint when cooling stopped
    val lastHeatCutInDeltaF: Int? = null,   // heatSetpoint - indoorTemp when heating started
    val lastHeatCutOutDeltaF: Int? = null,  // heatSetpoint - indoorTemp when heating stopped
    val totalActiveSeconds: Long = 0L,
    val sessionStartedMs: Long = 0L,
) {
    fun observedCoolHysteresisF(): Int? {
        val cutIn = lastCoolCutInDeltaF ?: return null
        val cutOut = lastCoolCutOutDeltaF ?: return null
        return (cutIn - cutOut).coerceAtLeast(0)
    }

    fun observedHeatHysteresisF(): Int? {
        val cutIn = lastHeatCutInDeltaF ?: return null
        val cutOut = lastHeatCutOutDeltaF ?: return null
        return (cutIn - cutOut).coerceAtLeast(0)
    }

    fun activeDurationSec(nowMs: Long = System.currentTimeMillis()): Long? {
        val start = currentCycleStartedMs ?: return null
        return ((nowMs - start) / 1_000L).coerceAtLeast(0L)
    }
}

/**
 * Observes incoming ThermostatStatus frames and measures real-world HVAC cycle durations,
 * duty cycle, and observed cut-in/cut-out hysteresis deltas per roof unit / zone.
 */
class CycleTelemetryTracker(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val byZone = linkedMapOf<Int, ZoneCycleTelemetry>()
    private val lastRecordedAtMsByZone = mutableMapOf<Int, Long>()
    private val _telemetry = MutableStateFlow<Map<Int, ZoneCycleTelemetry>>(emptyMap())
    val telemetry: StateFlow<Map<Int, ZoneCycleTelemetry>> = _telemetry.asStateFlow()

    fun record(status: ThermostatStatus) = synchronized(lock) {
        val now = status.receivedAtMs.takeIf { it > 0L } ?: clockMs()
        var anyUpdated = false
        for ((zoneId, z) in status.zones) {
            val lastRecorded = lastRecordedAtMsByZone[zoneId]
            if (lastRecorded != null && now < lastRecorded) {
                continue // Ignore out-of-order delayed status frames
            }
            lastRecordedAtMsByZone[zoneId] = now
            anyUpdated = true

            val nextState = z.activeState(status.systemPower)
            val prev = byZone[zoneId] ?: ZoneCycleTelemetry(
                zoneId = zoneId,
                currentState = nextState,
                currentCycleStartedMs = if (isCompressorOrFurnaceCycle(nextState)) now else null,
                currentCycleCutInTempF = if (isCompressorOrFurnaceCycle(nextState)) z.insideTempF else null,
                currentCycleSetpointF = relevantSetpoint(z, nextState),
                sessionStartedMs = now,
            )

            if (zoneId !in byZone) {
                byZone[zoneId] = prev
                continue
            }

            val wasRunning = isCompressorOrFurnaceCycle(prev.currentState)
            val nowRunning = isCompressorOrFurnaceCycle(nextState)

            var updated = prev.copy(currentState = nextState)

            // Transition: idle/delay -> active cooling/heating cycle start (cut-in)
            if (!wasRunning && nowRunning) {
                val sp = relevantSetpoint(z, nextState)
                updated = updated.copy(
                    currentCycleStartedMs = now,
                    currentCycleCutInTempF = z.insideTempF,
                    currentCycleSetpointF = sp,
                    lastCoolCutInDeltaF = if (nextState == HvacActiveState.COOLING && sp != null) {
                        z.insideTempF - sp
                    } else updated.lastCoolCutInDeltaF,
                    lastHeatCutInDeltaF = if (nextState == HvacActiveState.HEATING && sp != null) {
                        sp - z.insideTempF
                    } else updated.lastHeatCutInDeltaF,
                )
            }

            // Transition: active cooling/heating -> stopped OR direct COOLING <-> HEATING switch
            if (wasRunning && (!nowRunning || prev.currentState != nextState)) {
                val durSec = prev.currentCycleStartedMs?.let { ((now - it) / 1_000L).coerceAtLeast(0L) }
                val sp = prev.currentCycleSetpointF ?: relevantSetpoint(z, prev.currentState)
                val nextSp = if (nowRunning) relevantSetpoint(z, nextState) else null
                updated = updated.copy(
                    completedCoolCycles = if (prev.currentState == HvacActiveState.COOLING) prev.completedCoolCycles + 1 else prev.completedCoolCycles,
                    completedHeatCycles = if (prev.currentState == HvacActiveState.HEATING) prev.completedHeatCycles + 1 else prev.completedHeatCycles,
                    lastCycleType = prev.currentState,
                    lastCycleDurationSec = durSec,
                    totalActiveSeconds = prev.totalActiveSeconds + (durSec ?: 0L),
                    lastCoolCutOutDeltaF = if (prev.currentState == HvacActiveState.COOLING && sp != null) {
                        z.insideTempF - sp
                    } else updated.lastCoolCutOutDeltaF,
                    lastHeatCutOutDeltaF = if (prev.currentState == HvacActiveState.HEATING && sp != null) {
                        sp - z.insideTempF
                    } else updated.lastHeatCutOutDeltaF,
                    lastCoolCutInDeltaF = if (nowRunning && nextState == HvacActiveState.COOLING && nextSp != null) {
                        z.insideTempF - nextSp
                    } else updated.lastCoolCutInDeltaF,
                    lastHeatCutInDeltaF = if (nowRunning && nextState == HvacActiveState.HEATING && nextSp != null) {
                        nextSp - z.insideTempF
                    } else updated.lastHeatCutInDeltaF,
                    currentCycleStartedMs = if (nowRunning) now else null,
                    currentCycleCutInTempF = if (nowRunning) z.insideTempF else null,
                    currentCycleSetpointF = nextSp,
                )
            }

            byZone[zoneId] = updated
        }
        if (anyUpdated) {
            _telemetry.value = byZone.toMap()
        }
    }

    fun reset() = synchronized(lock) {
        byZone.clear()
        lastRecordedAtMsByZone.clear()
        _telemetry.value = emptyMap()
    }

    private fun isCompressorOrFurnaceCycle(state: HvacActiveState): Boolean =
        state == HvacActiveState.COOLING || state == HvacActiveState.HEATING

    private fun relevantSetpoint(z: ZoneStatus, state: HvacActiveState): Int? = when (state) {
        HvacActiveState.COOLING -> if (z.mode?.category == ModeCategory.AUTO) z.autoCoolSp else z.coolSp
        HvacActiveState.HEATING -> if (z.mode?.category == ModeCategory.AUTO) z.autoHeatSp else z.heatSp
        else -> null
    }
}
