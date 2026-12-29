package dev.easytouch.rv.sensors

import kotlinx.serialization.Serializable

@Serializable
enum class SensorBrand(val label: String) {
    ARANET4("Aranet4 CO₂"),
    ARANET_RADON("Aranet Radon"),
    ARANET2("Aranet2"),
    GOVEE("Govee"),
    RUUVI("RuuviTag"),
    BTHOME("BTHome v2"),
    SWITCHBOT("SwitchBot"),
    ATC_PVVX("Xiaomi / ATC"),
    INKBIRD("Inkbird"),
    GENERIC_ESS("BLE Sensor"),
}

@Serializable
enum class SensorRole(val label: String) {
    UNASSIGNED("Unassigned"),
    ZONE_CONTROL("Zone Control"),
    EXTERIOR("Exterior / Ambient"),
    MONITOR_ONLY("Monitor Only"),
}

@Serializable
enum class MultiSensorAggregation(val label: String) {
    AVERAGE("Average"),
    MAX("Highest (Cool Bias)"),
    MIN("Lowest (Heat Bias)"),
}

data class BtSensorReading(
    val mac: String,
    val advertisedName: String,
    val brand: SensorBrand,
    val tempF: Double?,
    val humidityPercent: Double?,
    val pressureHpa: Double? = null,
    val co2Ppm: Int? = null,
    val radonBqM3: Int? = null,
    val batteryPercent: Int?,
    val rssi: Int,
    val timestampMs: Long,
    val smartHomeDisabledHint: Boolean = false,
) {
    val radonPciL: Double? get() = radonBqM3?.let { it / 37.0 }
}

@Serializable
data class AssignedBtSensor(
    val mac: String,
    val customName: String,
    val brand: SensorBrand,
    val role: SensorRole = SensorRole.MONITOR_ONLY,
    val zoneId: Int? = null, // used when role == ZONE_CONTROL
    val tempOffsetF: Double = 0.0,
)

@Serializable
data class ZoneVirtualControlConfig(
    val enabled: Boolean = false,
    val targetTempF: Int = 72,
    val targetAutoHeatF: Int = 68,
    val targetAutoCoolF: Int = 74,
    val useEffectiveTemp: Boolean = true,
    val dynamicCoolingFan: Boolean = true,
    val aggregation: MultiSensorAggregation = MultiSensorAggregation.AVERAGE,
    val exteriorHysteresisEnabled: Boolean = true,
    val mildGapF: Double = 3.0,      // wider gap when outdoor load is mild (<= 10°F delta)
    val extremeGapF: Double = 1.5,   // tighter gap when outdoor load is extreme (>= 30°F delta)
    val maxWallOffsetF: Int = 6,     // hard safety clamp around target on wall thermostat
    val minCycleOnMinutes: Int = 5,  // anti-short-cycle: minimum active run time before shutting off
    val minCycleOffMinutes: Int = 4, // anti-short-cycle: minimum off rest time before restarting
)

@Serializable
data class DriftAlertConfig(
    val enabled: Boolean = true,
    val maxDriftFromTargetF: Double = 5.0,
    val runawaySlopeWindowMinutes: Int = 15,
    val minRunawayDeltaF: Double = 1.5,
    val freezeAlertF: Int = 45,
    val overheatAlertF: Int = 88,
    val highHumidityPercent: Int = 75,
    val highCo2Ppm: Int = 1200,
    val criticalCo2Ppm: Int = 1800,
    val radonWarningBqM3: Int = 100,   // ~2.7 pCi/L (WHO guideline)
    val radonCriticalBqM3: Int = 148,  // 4.0 pCi/L (US EPA action level)
    val radonUsePciL: Boolean = true,
    val staleSensorMinutes: Int = 5,
)

enum class AlertSeverity { WARNING, CRITICAL }

enum class DriftAlertKind {
    THERMAL_RUNAWAY,
    EXCESSIVE_DRIFT,
    FREEZE_RISK,
    OVERHEAT_RISK,
    HIGH_HUMIDITY,
    HIGH_CO2,
    HIGH_RADON,
    STALE_SENSOR,
}

data class ClimateAlert(
    val id: String,
    val kind: DriftAlertKind,
    val severity: AlertSeverity,
    val zoneId: Int?,
    val title: String,
    val message: String,
    val detectedAtMs: Long,
)
