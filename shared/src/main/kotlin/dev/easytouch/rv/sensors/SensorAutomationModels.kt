package dev.easytouch.rv.sensors

import dev.easytouch.rv.protocol.EasyTouchMode
import kotlinx.serialization.Serializable

/**
 * Environmental metrics readable from passive BLE sensors (Aranet4 CO2, Aranet Radon,
 * Govee, RuuviTag, BTHome v2, SwitchBot, Xiaomi ATC/PVVX, Inkbird) that can trigger
 * automated EasyTouch RV system-state controls beyond temperature regulation.
 */
@Serializable
enum class AutomationMetric(
    val label: String,
    val unitLabel: String,
    val isLowerTriggered: Boolean = false,
) {
    CO2_PPM("CO₂", "ppm"),
    RADON_BQ_M3("Radon", "Bq/m³"),
    HUMIDITY_RH("Humidity", "% RH"),
    DEW_POINT_F("Dew Point", "°F"),
    TEMP_HIGH_F("High Temp", "°F"),
    TEMP_LOW_F("Low Temp", "°F", isLowerTriggered = true),
}

@Serializable
enum class AutomationSensorScope(val label: String) {
    /** Evaluate all fresh indoor assigned sensors (Zone Control + Monitor Only) reporting the metric. */
    ANY_SENSOR("Any Indoor Sensor"),

    /** Evaluate a single assigned sensor identified by [SensorAutomationRule.sensorMac]. */
    SPECIFIC_SENSOR("Specific Sensor"),

    /** Evaluate only sensors assigned with role ZONE_CONTROL on each target zone. */
    ZONE_SENSORS("Target Zone Sensors"),
}

@Serializable
enum class AutomationActionType(
    val label: String,
    val shortLabel: String,
) {
    /**
     * Proportions continuous roof blower speed Low -> Medium -> High between
     * [SensorAutomationRule.startThreshold] and [SensorAutomationRule.highThreshold],
     * keeping the current Cool/Heat/Auto HVAC mode intact (or switching Off zones to Fan-Only).
     */
    VARIABLE_FAN("Variable A/C Fan (Low → High)", "Variable Fan"),

    /**
     * Switches target zone(s) to pure Fan-Only mode and ramps Low -> Medium -> High
     * proportionally; restores prior mode & fan when cleared.
     */
    FAN_ONLY_VENT("Variable Fan-Only Ventilation", "Fan-Only Vent"),

    /**
     * Activates Dry mode (or Cool on Low continuous fan on roof units without Dry mode)
     * to remove cabin moisture; restores prior mode & fan when cleared.
     */
    DEHUMIDIFY("Dehumidify (Dry / Low Cool)", "Dehumidify"),

    /**
     * Forces target zone(s) into a specific [EasyTouchMode] (Cool, Heat, Auto, Fan Only, Dry, Off)
     * with an optional setpoint; restores prior mode & fan when cleared if enabled.
     */
    FORCE_MODE("Switch HVAC Mode", "Force Mode"),
}

@Serializable
data class SensorAutomationRule(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val metric: AutomationMetric = AutomationMetric.CO2_PPM,
    val sensorScope: AutomationSensorScope = AutomationSensorScope.ANY_SENSOR,
    val sensorMac: String? = null,
    /** Empty list means apply to all active zones on the thermostat. */
    val targetZoneIds: List<Int> = emptyList(),
    val action: AutomationActionType = AutomationActionType.VARIABLE_FAN,
    /** Value where mitigation starts (Low speed for variable fan, or activates mode rule). */
    val startThreshold: Double = 850.0,
    /** Value where variable fan reaches High (e.g. CO₂ warning threshold). */
    val highThreshold: Double = 1200.0,
    /** Clearance margin below [startThreshold] (or above for TEMP_LOW_F) before restoring prior state. */
    val clearHysteresis: Double = 100.0,
    /** Anti-hunt dwell time before stepping fan speed down. */
    val stepDownDwellSeconds: Int = 90,
    /** Minimum active duration once triggered before restoring prior state. */
    val minRunSeconds: Int = 60,
    /** Allow turning a Zone-Off zone into Fan-Only (restores Off on clear). */
    val allowWakeOffZone: Boolean = true,
    /** Safety guard: never turn master systemPower from Off -> On unless explicitly enabled. */
    val allowPowerOnSystem: Boolean = false,
    /** Restore the zone's exact pre-automation mode and fan state once reading clears. */
    val restoreOnClear: Boolean = true,
    /** Target EasyTouchMode code when [action] == [AutomationActionType.FORCE_MODE]. */
    val forceModeCode: Int? = null,
    /** Optional target setpoint (°F) when [action] == [AutomationActionType.FORCE_MODE]. */
    val forceSetpointF: Int? = null,
) {
    /** Value at or beyond which an active rule clears and restores the prior zone state. */
    fun clearThreshold(): Double = if (metric.isLowerTriggered) {
        startThreshold + clearHysteresis.coerceAtLeast(0.0)
    } else {
        startThreshold - clearHysteresis.coerceAtLeast(0.0)
    }

    /** Formats a metric value in human-friendly units matching the user's display preferences. */
    fun formatValue(value: Double, useCelsius: Boolean, radonUsePciL: Boolean): String =
        formatMetricValue(metric, value, useCelsius, radonUsePciL)

    companion object {
        fun formatMetricValue(
            metric: AutomationMetric,
            value: Double,
            useCelsius: Boolean,
            radonUsePciL: Boolean,
        ): String = when (metric) {
            AutomationMetric.CO2_PPM -> "${value.toInt()} ppm"
            AutomationMetric.RADON_BQ_M3 -> if (radonUsePciL) {
                String.format("%.2f pCi/L", value / 37.0)
            } else {
                "${value.toInt()} Bq/m³"
            }
            AutomationMetric.HUMIDITY_RH -> "${value.toInt()}% RH"
            AutomationMetric.DEW_POINT_F,
            AutomationMetric.TEMP_HIGH_F,
            AutomationMetric.TEMP_LOW_F,
            -> if (useCelsius) {
                String.format("%.1f°C", (value - 32.0) * 5.0 / 9.0)
            } else {
                String.format("%.1f°F", value)
            }
        }
    }
}

enum class AutomationRuleState(val label: String) {
    DISABLED("Disabled"),
    WARMING_UP("Waiting for sensor…"),
    NO_SENSOR("No sensor reading"),
    PAUSED_SYSTEM_OFF("System Power Off"),
    SNOOZED("Paused"),
    MONITORING("Monitoring"),
    ACTIVE("Active"),
}

data class SensorAutomationRuleStatus(
    val ruleId: String,
    val ruleName: String,
    val state: AutomationRuleState,
    val metric: AutomationMetric,
    val currentValue: Double? = null,
    val activeFanSpeed: Int? = null,
    val activeFanLabel: String? = null,
    val affectedZoneIds: List<Int> = emptyList(),
    val snoozeRemainingSec: Long = 0L,
    val summary: String,
)

data class ZoneAutomationLock(
    val zoneId: Int,
    val ownsMode: Boolean,
    val ownsFan: Boolean,
    val activeRuleIds: List<String>,
    val activeRuleNames: List<String>,
    val summary: String,
)

data class SensorAutomationOutput(
    val ruleStatuses: List<SensorAutomationRuleStatus> = emptyList(),
    val changesByZone: Map<Int, Map<String, Any>> = emptyMap(),
    val zoneLocks: Map<Int, ZoneAutomationLock> = emptyMap(),
)

/**
 * Curated one-tap RV sensor automation templates for common non-temperature triggers.
 */
object SensorAutomationPresets {
    fun co2MitigationFan(
        warningPpm: Int = 1200,
        targetZoneIds: List<Int> = emptyList(),
        id: String = "preset_co2_fan_${System.currentTimeMillis()}",
    ): SensorAutomationRule {
        val peak = warningPpm.coerceIn(800, 2500)
        val start = (peak - 350).coerceAtLeast(650)
        return SensorAutomationRule(
            id = id,
            name = "CO₂ Mitigation Fan",
            enabled = true,
            metric = AutomationMetric.CO2_PPM,
            sensorScope = AutomationSensorScope.ANY_SENSOR,
            targetZoneIds = targetZoneIds,
            action = AutomationActionType.VARIABLE_FAN,
            startThreshold = start.toDouble(),
            highThreshold = peak.toDouble(),
            clearHysteresis = 100.0,
            stepDownDwellSeconds = 90,
            minRunSeconds = 60,
            allowWakeOffZone = true,
            restoreOnClear = true,
        )
    }

    fun radonVentilationFan(
        warningBqM3: Int = 100,
        criticalBqM3: Int = 148,
        targetZoneIds: List<Int> = emptyList(),
        id: String = "preset_radon_fan_${System.currentTimeMillis()}",
    ): SensorAutomationRule {
        val start = (warningBqM3 * 0.75).coerceIn(40.0, 200.0)
        val peak = criticalBqM3.coerceAtLeast(warningBqM3 + 20).toDouble()
        return SensorAutomationRule(
            id = id,
            name = "Radon Ventilation Fan",
            enabled = true,
            metric = AutomationMetric.RADON_BQ_M3,
            sensorScope = AutomationSensorScope.ANY_SENSOR,
            targetZoneIds = targetZoneIds,
            action = AutomationActionType.VARIABLE_FAN,
            startThreshold = start,
            highThreshold = peak,
            clearHysteresis = 18.0,
            stepDownDwellSeconds = 120,
            minRunSeconds = 90,
            allowWakeOffZone = true,
            restoreOnClear = true,
        )
    }

    fun humidityDehumidify(
        startRh: Double = 68.0,
        targetZoneIds: List<Int> = emptyList(),
        id: String = "preset_humidity_dry_${System.currentTimeMillis()}",
    ): SensorAutomationRule = SensorAutomationRule(
        id = id,
        name = "High Humidity Dehumidify",
        enabled = true,
        metric = AutomationMetric.HUMIDITY_RH,
        sensorScope = AutomationSensorScope.ANY_SENSOR,
        targetZoneIds = targetZoneIds,
        action = AutomationActionType.DEHUMIDIFY,
        startThreshold = startRh.coerceIn(45.0, 90.0),
        highThreshold = (startRh + 12.0).coerceAtMost(95.0),
        clearHysteresis = 8.0,
        stepDownDwellSeconds = 120,
        minRunSeconds = 180,
        allowWakeOffZone = true,
        restoreOnClear = true,
    )

    fun overheatSafetyCool(
        triggerTempF: Double = 85.0,
        coolSetpointF: Int = 74,
        targetZoneIds: List<Int> = emptyList(),
        id: String = "preset_overheat_cool_${System.currentTimeMillis()}",
    ): SensorAutomationRule = SensorAutomationRule(
        id = id,
        name = "Cabin Overheat Guard",
        enabled = true,
        metric = AutomationMetric.TEMP_HIGH_F,
        sensorScope = AutomationSensorScope.ANY_SENSOR,
        targetZoneIds = targetZoneIds,
        action = AutomationActionType.FORCE_MODE,
        startThreshold = triggerTempF,
        highThreshold = triggerTempF + 5.0,
        clearHysteresis = 4.0,
        stepDownDwellSeconds = 120,
        minRunSeconds = 180,
        allowWakeOffZone = true,
        restoreOnClear = true,
        forceModeCode = EasyTouchMode.COOL.code,
        forceSetpointF = coolSetpointF,
    )
}
