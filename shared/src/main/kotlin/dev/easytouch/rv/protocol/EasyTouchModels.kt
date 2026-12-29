package dev.easytouch.rv.protocol

import kotlinx.serialization.Serializable

enum class ResponseType {
    STATUS,
    CONFIG,
    OK,
    EXTRA_DATA,
    SCHEDULE,
    SSID,
    INVALID,
    UNKNOWN,
}

@Serializable
data class ZoneStatus(
    val zoneId: Int,
    val autoHeatSp: Int,
    val autoCoolSp: Int,
    val coolSp: Int,
    val heatSp: Int,
    val drySp: Int,
    val humiditySp: Int,
    val fanOnlyRaw: Int,
    val coolFanRaw: Int,
    val eleFanRaw: Int,
    val autoFanRaw: Int,
    val gasFanRaw: Int,
    val modeNum: Int,
    val insideTempF: Int,
    val outsideTempF: Int?,
    val faultCode: Int,
    val activityRaw: Int,
) {
    val mode: EasyTouchMode? get() = EasyTouchMode.fromCode(modeNum)
    val hasValidInsideTemp: Boolean get() = EasyTouchConstants.isValidTempF(insideTempF)
    val faultMessage: String get() = FaultCode.describe(faultCode)
    val isElectricHeatLockout: Boolean get() = (activityRaw and EasyTouchConstants.ACT_EH_LOCKOUT) != 0
    val isElectricHeatOverride: Boolean get() = (activityRaw and EasyTouchConstants.ACT_EH_OVERRIDE) != 0

    /**
     * Resolve human-readable operating action, accounting for both standard bitfield
     * (0x01/0x02/0x04) and EasyTouch 350-series extended activity codes (32/35/36/37/48/60/64/96/97).
     */
    fun activeState(systemPower: Boolean?): HvacActiveState {
        if (systemPower == false || modeNum == 0 || modeNum == 16) return HvacActiveState.OFF
        return when (activityRaw) {
            0, 32, 48 -> HvacActiveState.STANDBY
            1 -> if (modeNum == 1) HvacActiveState.FAN else HvacActiveState.STANDBY
            2, 3, 35 -> HvacActiveState.COOLING
            4, 5, 7, 36, 37, 60 -> HvacActiveState.HEATING
            33 -> HvacActiveState.OPERATING
            64, 65, 96, 97 -> HvacActiveState.CYCLE_DELAY
            else -> when {
                (activityRaw and EasyTouchConstants.ACT_COOLING) != 0 -> HvacActiveState.COOLING
                (activityRaw and EasyTouchConstants.ACT_HEATING) != 0 -> HvacActiveState.HEATING
                (activityRaw and EasyTouchConstants.ACT_CYCLE_ACTIVE) != 0 && modeNum == 1 -> HvacActiveState.FAN
                (activityRaw and EasyTouchConstants.ACT_CYCLE_ACTIVE) != 0 -> HvacActiveState.OPERATING
                else -> HvacActiveState.STANDBY
            }
        }
    }

    fun activeSingleSetpoint(): Int? = when (mode?.category) {
        ModeCategory.COOL -> coolSp
        ModeCategory.HEAT -> heatSp
        ModeCategory.DRY -> drySp
        else -> null
    }
}

@Serializable
data class ThermostatStatus(
    val serial: String,
    val firmwareRev: String?,
    val modelPrefix: String,
    val displayedZone: Int,
    val prmFlags: Int?,
    val systemPower: Boolean?,
    val wifiConnected: Boolean,
    val cloudConnected: Boolean,
    val pushEnabled: Boolean,
    val scheduleEnabled: Boolean,
    val awayMode: Boolean,
    val supportsAway: Boolean,
    val weatherTempF: Int?,
    val faceplateTempF: Int?,
    val alertUpperF: Int?,
    val alertLowerF: Int?,
    val zones: Map<Int, ZoneStatus>,
    val receivedAtMs: Long,
) {
    val sortedZoneIds: List<Int> get() = zones.keys.sorted()

    /**
     * Best outdoor temperature reported directly by the thermostat:
     * Only trust cloud weather (`PRM[2]`) when the thermostat is actually connected to the cloud;
     * otherwise `PRM[2]` holds a stale value from the last online session, so prefer per-zone OAT.
     */
    val outdoorTempF: Int?
        get() = zones.values.firstNotNullOfOrNull { it.outsideTempF?.takeIf { t -> EasyTouchConstants.isValidTempF(t) } }
            ?: weatherTempF?.takeIf { cloudConnected && EasyTouchConstants.isValidTempF(it) }
}

@Serializable
data class ZoneConfig(
    val zoneId: Int,
    val availableModes: Set<Int>,
    val minCoolF: Int = EasyTouchConstants.DEFAULT_MIN_COOL_F,
    val maxCoolF: Int = EasyTouchConstants.DEFAULT_MAX_COOL_F,
    val minHeatF: Int = EasyTouchConstants.DEFAULT_MIN_HEAT_F,
    val maxHeatF: Int = EasyTouchConstants.DEFAULT_MAX_HEAT_F,
    val fanCapabilities: List<Int> = emptyList(),
    val rawMavMask: Int? = null,
    val rawFields: Map<String, String> = emptyMap(),
) {
    /**
     * A real configured zone reports at least one operational mode beyond Off.
     */
    val isValid: Boolean
        get() = availableModes.any { it in 2..13 }

    val hasCooling: Boolean get() = 2 in availableModes
    val hasDry: Boolean get() = 6 in availableModes
    val hasHeatPump: Boolean get() = 5 in availableModes || 10 in availableModes
    val hasHeatStrip: Boolean get() = 7 in availableModes || 9 in availableModes
    val hasElectricHeat: Boolean get() = 12 in availableModes
    val hasFurnaceOrAuxHeat: Boolean get() = 4 in availableModes || 11 in availableModes || 3 in availableModes || 13 in availableModes

    fun maxFanSpeeds(modelPrefix: String = ""): Int {
        val reportedMax = fanCapabilities.maxOfOrNull { it and FanEncoding.SPEED_MASK } ?: 0
        return if (reportedMax > 0) reportedMax else if (modelPrefix == "350") 3 else 2
    }

    fun supportsCycledFan(): Boolean =
        fanCapabilities.any { (it and FanEncoding.FA_ALLOW_CYCLED) != 0 }

    fun supportsFullAutoFan(): Boolean =
        fanCapabilities.any { (it and FanEncoding.FA_ALLOW_FULL_AUTO) != 0 }

    fun faForMode(modeNum: Int, modelPrefix: String = ""): Int {
        val reported = fanCapabilities.getOrNull(modeNum)
        return if (reported != null && reported > 0) {
            reported
        } else {
            FanEncoding.defaultFaForMode(modeNum, modelPrefix)
        }
    }

    fun heatModes(): List<EasyTouchMode> {
        val preferredOrder = listOf(4, 5, 7, 3, 12, 13)
        return preferredOrder
            .filter { it in availableModes }
            .mapNotNull { EasyTouchMode.fromCode(it) }
    }

    fun autoModes(): List<EasyTouchMode> {
        val preferredOrder = listOf(11, 10, 9, 8)
        return preferredOrder
            .filter { it in availableModes }
            .mapNotNull { EasyTouchMode.fromCode(it) }
    }

    fun supportsCategory(category: ModeCategory): Boolean = when (category) {
        ModeCategory.OFF -> true
        ModeCategory.FAN -> 1 in availableModes
        ModeCategory.COOL -> 2 in availableModes
        ModeCategory.DRY -> 6 in availableModes
        ModeCategory.HEAT -> availableModes.any { it in setOf(3, 4, 5, 7, 12, 13) }
        ModeCategory.AUTO -> availableModes.any { it in setOf(8, 9, 10, 11) }
    }

    companion object {
        fun fallbackFor(zoneId: Int, modelPrefix: String = ""): ZoneConfig {
            val modes = if (modelPrefix == "350") {
                setOf(0, 1, 2, 4, 5, 10, 11)
            } else {
                setOf(0, 1, 2, 4, 5, 6, 7, 10, 11)
            }
            return ZoneConfig(zoneId = zoneId, availableModes = modes)
        }
    }
}

@Serializable
data class ExtraData(
    val zoneId: Int,
    val modelPrefix: String,
    val outsideAirF: Int? = null,
    val insideCoilF: Int? = null,
    val outsideCoilF: Int? = null,
    val faceplateF: Int? = null,
    val roomSensorF: Int? = null,
    val supplyVolts: Double? = null,
    val flags: Map<String, Boolean> = emptyMap(),
    val rawFields: Map<String, String> = emptyMap(),
    val receivedAtMs: Long = 0L,
)

@Serializable
data class ScheduleEvent(
    val enabled: Boolean,
    val hour: Int,
    val minute: Int, // 0, 15, 30, 45
    val heatSp: Int,
    val coolSp: Int,
    val modeNum: Int,
    val zoneMask: Int, // bit 0 = zone 0, etc.
    val fanRaw: Int,
) {
    fun packedTime(): Int {
        val q = (minute.coerceIn(0, 45) / 15) and 0x03
        val h = (hour.coerceIn(0, 23) and 0x1F) shl 2
        val dis = if (enabled) 0 else 0x80
        return dis or h or q
    }

    fun packedModeZones(): Int = (modeNum and 0x0F) or ((zoneMask and 0x0F) shl 4)

    companion object {
        fun fromFiveInts(t: Int, heatSp: Int, coolSp: Int, modeZones: Int, fan: Int): ScheduleEvent {
            val enabled = (t and 0x80) == 0
            val hour = (t shr 2) and 0x1F
            val minute = (t and 0x03) * 15
            val modeNum = modeZones and 0x0F
            val zoneMask = (modeZones shr 4) and 0x0F
            return ScheduleEvent(
                enabled = enabled,
                hour = hour.coerceIn(0, 23),
                minute = minute.coerceIn(0, 45),
                heatSp = heatSp,
                coolSp = coolSp,
                modeNum = modeNum,
                zoneMask = zoneMask,
                fanRaw = fan,
            )
        }
    }
}

@Serializable
data class ScheduleDay(
    val dayIndex: Int, // 0 = Sunday .. 6 = Saturday
    val events: List<ScheduleEvent>,
)

@Serializable
data class WifiScanState(
    val inProgress: Boolean,
    val ssids: List<String>,
)
