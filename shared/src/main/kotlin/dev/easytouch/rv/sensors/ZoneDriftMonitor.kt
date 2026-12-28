package dev.easytouch.rv.sensors

import dev.easytouch.rv.protocol.HvacActiveState
import dev.easytouch.rv.protocol.ModeCategory
import dev.easytouch.rv.protocol.ZoneStatus
import kotlin.math.abs

private data class TempSamplePoint(
    val timestampMs: Long,
    val tempF: Double,
    val activeState: HvacActiveState,
)

/**
 * Monitors every RV zone (using BT sensor temps when assigned, or wall temps otherwise)
 * to detect when a zone is sliding out of control:
 *  - Thermal Runaway: actively cooling while temp keeps rising (or heating while temp keeps falling)
 *  - Excessive Drift: sustained excursion beyond target +/- maxDriftFromTargetF
 *  - Absolute Freeze / Overheat Safety Bounds (pet & plumbing protection)
 *  - High Humidity / Condensation risk
 *  - Stale assigned BT control sensor
 */
class ZoneDriftMonitor(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val historyByZone = mutableMapOf<Int, ArrayDeque<TempSamplePoint>>()
    private val dismissedIds = mutableSetOf<String>()

    fun evaluateZone(
        zone: ZoneStatus,
        zoneName: String,
        systemPower: Boolean?,
        measuredTempF: Double,
        measuredHumidity: Double?,
        co2Ppm: Int? = null,
        radonBqM3: Int? = null,
        targetTempF: Double?,
        sensorStale: Boolean,
        config: DriftAlertConfig,
    ): List<ClimateAlert> {
        if (!config.enabled) return emptyList()
        val now = clockMs()
        val activeState = zone.activeState(systemPower)
        val alerts = mutableListOf<ClimateAlert>()

        // Append to rolling 45-minute sample window
        val deque = historyByZone.getOrPut(zone.zoneId) { ArrayDeque() }
        deque.addLast(TempSamplePoint(now, measuredTempF, activeState))
        val maxWindowMs = 45 * 60_000L
        while (deque.isNotEmpty() && (now - deque.first().timestampMs) > maxWindowMs) {
            deque.removeFirst()
        }

        // 1. Absolute Freeze & Overheat Safety Bounds
        if (measuredTempF <= config.freezeAlertF) {
            alerts += ClimateAlert(
                id = "freeze_${zone.zoneId}",
                kind = DriftAlertKind.FREEZE_RISK,
                severity = AlertSeverity.CRITICAL,
                zoneId = zone.zoneId,
                title = "$zoneName Freeze Risk",
                message = String.format("Temp dropped to %.1f°F (below %d°F safety floor).", measuredTempF, config.freezeAlertF),
                detectedAtMs = now,
            )
        } else if (measuredTempF >= config.overheatAlertF) {
            alerts += ClimateAlert(
                id = "overheat_${zone.zoneId}",
                kind = DriftAlertKind.OVERHEAT_RISK,
                severity = AlertSeverity.CRITICAL,
                zoneId = zone.zoneId,
                title = "$zoneName Overheat Warning",
                message = String.format("Temp climbed to %.1f°F (above %d°F safety ceiling).", measuredTempF, config.overheatAlertF),
                detectedAtMs = now,
            )
        }

        // 2. Thermal Runaway (wrong-direction thermal slope while actively calling)
        val windowMs = config.runawaySlopeWindowMinutes.coerceIn(5, 45) * 60_000L
        val baseline = deque.firstOrNull { (now - it.timestampMs) >= windowMs }
        if (baseline != null && (activeState == HvacActiveState.COOLING || activeState == HvacActiveState.HEATING)) {
            val sustainedSameAction = deque
                .filter { it.timestampMs >= baseline.timestampMs }
                .all { it.activeState == activeState }
            if (sustainedSameAction) {
                val deltaF = measuredTempF - baseline.tempF
                val hours = ((now - baseline.timestampMs).toDouble() / 3_600_000.0).coerceAtLeast(0.05)
                val ratePerHr = deltaF / hours

                if (activeState == HvacActiveState.COOLING && deltaF >= config.minRunawayDeltaF) {
                    alerts += ClimateAlert(
                        id = "runaway_cool_${zone.zoneId}",
                        kind = DriftAlertKind.THERMAL_RUNAWAY,
                        severity = AlertSeverity.CRITICAL,
                        zoneId = zone.zoneId,
                        title = "$zoneName Losing Ground (Cooling)",
                        message = String.format(
                            "Rose +%.1f°F (+%.1f°F/hr) over %d min while cooling. Check shore power, breaker, airflow, or coil freeze.",
                            deltaF, ratePerHr, config.runawaySlopeWindowMinutes,
                        ),
                        detectedAtMs = now,
                    )
                } else if (activeState == HvacActiveState.HEATING && deltaF <= -config.minRunawayDeltaF) {
                    alerts += ClimateAlert(
                        id = "runaway_heat_${zone.zoneId}",
                        kind = DriftAlertKind.THERMAL_RUNAWAY,
                        severity = AlertSeverity.CRITICAL,
                        zoneId = zone.zoneId,
                        title = "$zoneName Losing Ground (Heating)",
                        message = String.format(
                            "Dropped %.1f°F (%.1f°F/hr) over %d min while heating. Check fuel supply, breaker, or burner lockout.",
                            deltaF, ratePerHr, config.runawaySlopeWindowMinutes,
                        ),
                        detectedAtMs = now,
                    )
                }
            }
        }

        // 3. Excessive Drift away from active setpoint
        val cat = zone.mode?.category ?: ModeCategory.OFF
        if (systemPower != false && targetTempF != null && cat in setOf(ModeCategory.COOL, ModeCategory.HEAT, ModeCategory.DRY)) {
            val badDrift = when (cat) {
                ModeCategory.COOL, ModeCategory.DRY -> (measuredTempF - targetTempF) >= config.maxDriftFromTargetF
                ModeCategory.HEAT -> (targetTempF - measuredTempF) >= config.maxDriftFromTargetF
                else -> false
            }
            if (badDrift) {
                val diff = abs(measuredTempF - targetTempF)
                alerts += ClimateAlert(
                    id = "drift_${zone.zoneId}",
                    kind = DriftAlertKind.EXCESSIVE_DRIFT,
                    severity = AlertSeverity.WARNING,
                    zoneId = zone.zoneId,
                    title = "$zoneName Drifting Off Target",
                    message = String.format(
                        "Currently %.1f°F — %.1f°F off %.0f°F target.",
                        measuredTempF, diff, targetTempF,
                    ),
                    detectedAtMs = now,
                )
            }
        }

        // 4. High Humidity Warning
        if (measuredHumidity != null && measuredHumidity >= config.highHumidityPercent) {
            val dp = ThermalMath.dewPointF(measuredTempF, measuredHumidity)
            alerts += ClimateAlert(
                id = "humidity_${zone.zoneId}",
                kind = DriftAlertKind.HIGH_HUMIDITY,
                severity = AlertSeverity.WARNING,
                zoneId = zone.zoneId,
                title = "$zoneName High Humidity",
                message = String.format(
                    "%.0f%% RH (dew point %.1f°F). Consider cooling on Low fan or Dry mode.",
                    measuredHumidity, dp,
                ),
                detectedAtMs = now,
            )
        }

        // 5. Air Quality Alerts (Aranet4 CO2 & Aranet Radon)
        if (co2Ppm != null && co2Ppm >= config.highCo2Ppm) {
            val critical = co2Ppm >= config.criticalCo2Ppm
            alerts += ClimateAlert(
                id = "co2_${zone.zoneId}",
                kind = DriftAlertKind.HIGH_CO2,
                severity = if (critical) AlertSeverity.CRITICAL else AlertSeverity.WARNING,
                zoneId = zone.zoneId,
                title = if (critical) "$zoneName High CO₂ ($co2Ppm ppm)" else "$zoneName Elevated CO₂ ($co2Ppm ppm)",
                message = if (critical) {
                    "CO₂ reached $co2Ppm ppm (above ${config.criticalCo2Ppm} ppm). Open a roof vent or window for fresh air."
                } else {
                    "CO₂ at $co2Ppm ppm (above ${config.highCo2Ppm} ppm). Consider cracking a vent or running ventilation fan."
                },
                detectedAtMs = now,
            )
        }

        if (radonBqM3 != null && radonBqM3 >= config.radonWarningBqM3) {
            val critical = radonBqM3 >= config.radonCriticalBqM3
            val readingStr = if (config.radonUsePciL) {
                String.format("%.2f pCi/L (%d Bq/m³)", radonBqM3 / 37.0, radonBqM3)
            } else {
                "$radonBqM3 Bq/m³"
            }
            alerts += ClimateAlert(
                id = "radon_${zone.zoneId}",
                kind = DriftAlertKind.HIGH_RADON,
                severity = if (critical) AlertSeverity.CRITICAL else AlertSeverity.WARNING,
                zoneId = zone.zoneId,
                title = if (critical) "$zoneName High Radon" else "$zoneName Elevated Radon",
                message = "Radon reading $readingStr. Increase fresh-air ventilation in the coach.",
                detectedAtMs = now,
            )
        }

        // 6. Stale BT Control Sensor
        if (sensorStale) {
            alerts += ClimateAlert(
                id = "stale_${zone.zoneId}",
                kind = DriftAlertKind.STALE_SENSOR,
                severity = AlertSeverity.WARNING,
                zoneId = zone.zoneId,
                title = "$zoneName BT Sensor Offline",
                message = "No BLE broadcast for ${config.staleSensorMinutes}+ min — fell back safely to wall thermostat sensor.",
                detectedAtMs = now,
            )
        }

        // Clear dismissed flags for alerts that are no longer active
        val activeIds = alerts.map { it.id }.toSet()
        dismissedIds.retainAll(activeIds)

        return alerts.filterNot { it.id in dismissedIds }
    }

    fun dismiss(alertId: String) {
        dismissedIds += alertId
    }

    fun reset() {
        historyByZone.clear()
        dismissedIds.clear()
    }
}
