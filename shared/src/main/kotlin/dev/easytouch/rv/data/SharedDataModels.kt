package dev.easytouch.rv.data

import dev.easytouch.rv.mob.MobConfig
import dev.easytouch.rv.protocol.AutoHeatCutoffConfig
import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.FurnaceProfile
import dev.easytouch.rv.protocol.ThermostatStatus
import dev.easytouch.rv.protocol.ZoneConfig
import dev.easytouch.rv.sensors.AssignedBtSensor
import dev.easytouch.rv.sensors.DriftAlertConfig
import dev.easytouch.rv.sensors.OatAirflowConfig
import dev.easytouch.rv.sensors.SensorAutomationRule
import dev.easytouch.rv.sensors.ZoneVirtualControlConfig
import kotlinx.serialization.Serializable

@Serializable
data class CloudCredentialsRecord(
    val email: String,
    val canonicalEmail: String,
    val password: String,
    val poolLabel: String = "current",
    val federationLabel: String = "current",
    val certPem: String = "",
    val keyPem: String = "",
    val certId: String = "",
    val refreshToken: String = "",
)

@Serializable
enum class TransportPreference {
    AUTO,
    BLE_ONLY,
    CLOUD_ONLY,
}

@Serializable
data class SavedThermostat(
    val id: String, // BLE MAC (uppercase) or "cloud:<serial>"
    val displayName: String,
    val bleMac: String? = null,
    val bleAdvertisedName: String? = null,
    val serial: String = "",
    val modelPrefix: String = "",
    val controlType: String = "",
    val cloudTopic: String? = null,
    val preferNoResponseWrite: Boolean = false,
    val customZoneNames: Map<Int, String> = emptyMap(),
    val defaultFurnaceProfile: FurnaceProfile = FurnaceProfile(),
    val zoneFurnaceProfiles: Map<Int, FurnaceProfile> = emptyMap(),
    val zoneAutoHeatCutoff: Map<Int, AutoHeatCutoffConfig> = emptyMap(),
    val zoneVirtualControl: Map<Int, ZoneVirtualControlConfig> = emptyMap(),
    val cachedConfigs: Map<Int, ZoneConfig> = emptyMap(),
    val lastStatus: ThermostatStatus? = null,
) {
    fun zoneLabel(zoneId: Int): String =
        customZoneNames[zoneId]?.takeIf { it.isNotBlank() } ?: "Zone ${zoneId + 1}"

    fun furnaceProfileFor(zoneId: Int): FurnaceProfile =
        zoneFurnaceProfiles[zoneId] ?: defaultFurnaceProfile

    fun autoHeatCutoffFor(zoneId: Int): AutoHeatCutoffConfig =
        zoneAutoHeatCutoff[zoneId] ?: AutoHeatCutoffConfig()

    fun virtualControlFor(zoneId: Int): ZoneVirtualControlConfig =
        zoneVirtualControl[zoneId] ?: ZoneVirtualControlConfig()
}

@Serializable
data class AppPreferences(
    val useCelsius: Boolean = false,
    val transportPreference: TransportPreference = TransportPreference.AUTO,
    val politeBleRelease: Boolean = true,
    val politeReleaseGraceSeconds: Int = 20,
    val blePollSeconds: Int = 5,
    val cloudPollSeconds: Int = 30,
    val autoSyncClockOnConnect: Boolean = true,
    val autoModeDeadbandF: Int = EasyTouchConstants.AUTO_DEADBAND_F,
    val assignedSensors: List<AssignedBtSensor> = emptyList(),
    val sensorAutomations: List<SensorAutomationRule> = emptyList(),
    val driftAlertConfig: DriftAlertConfig = DriftAlertConfig(),
    val oatAirflowConfig: OatAirflowConfig = OatAirflowConfig(),
    val mobConfig: MobConfig = MobConfig(),
    val activeThermostatId: String? = null,
    val activeZoneId: Int = 0,
    val darkThemeOverride: Boolean? = null,
)

@Serializable
data class PersistedAppState(
    val thermostats: List<SavedThermostat> = emptyList(),
    val preferences: AppPreferences = AppPreferences(),
)
