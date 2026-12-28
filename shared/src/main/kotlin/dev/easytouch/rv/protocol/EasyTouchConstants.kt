package dev.easytouch.rv.protocol

import java.util.UUID
import kotlin.math.roundToInt

/**
 * Wire-level constants for Micro-Air EasyTouch RV thermostats (unified protocol, REV > 1.0.5.99).
 * Shared across both BLE GATT and AWS IoT MQTT transports.
 */
object EasyTouchConstants {
    // BLE GATT Service & Characteristic UUIDs
    val SERVICE_UUID: UUID = UUID.fromString("000000FF-0000-1000-8000-00805F9B34FB")
    val STATUS_ONLY_UUID: UUID = UUID.fromString("0000BB01-0000-1000-8000-00805F9B34FB")
    val PASSWORD_UUID: UUID = UUID.fromString("0000DD01-0000-1000-8000-00805F9B34FB")
    val JSON_CMD_UUID: UUID = UUID.fromString("0000EE01-0000-1000-8000-00805F9B34FB")
    val JSON_RETURN_UUID: UUID = UUID.fromString("0000FF01-0000-1000-8000-00805F9B34FB")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    const val BLE_NAME_SUBSTRING = "EasyTouch"

    // PRM[1] global bitfield flags
    const val PRM_FLAG_WIFI_CONNECTED = 0x01
    const val PRM_FLAG_CLOUD_CONNECTED = 0x02
    const val PRM_FLAG_PUSH_ENABLED = 0x04
    const val PRM_FLAG_SYSTEM_POWER = 0x08
    const val PRM_FLAG_SCHEDULE_ENABLED = 0x10
    const val PRM_FLAG_AQUA_ICON = 0x20
    const val PRM_FLAG_AWAY_MODE = 0x40

    // Z_sts[z][15] activity bitfield flags
    const val ACT_CYCLE_ACTIVE = 0x01
    const val ACT_COOLING = 0x02
    const val ACT_HEATING = 0x04
    const val ACT_EH_OVERRIDE = 0x08
    const val ACT_EH_LOCKOUT = 0x10
    const val ACT_AUTO_HEAT = 0x20

    // Z_sts fixed 16-element array indices
    const val IDX_AUTO_HEAT_SP = 0
    const val IDX_AUTO_COOL_SP = 1
    const val IDX_COOL_SP = 2
    const val IDX_HEAT_SP = 3
    const val IDX_DRY_SP = 4
    const val IDX_HUMIDITY_SP = 5
    const val IDX_FAN_FAN_ONLY = 6
    const val IDX_FAN_COOL = 7
    const val IDX_FAN_ELECTRIC = 8
    const val IDX_FAN_AUTO = 9
    const val IDX_MODE = 10
    const val IDX_FAN_GAS = 11
    const val IDX_INSIDE_TEMP = 12
    const val IDX_OUTSIDE_TEMP = 13
    const val IDX_FAULT = 14
    const val IDX_ACTIVITY = 15
    const val MIN_ZONE_ARRAY_SIZE = 16

    // Default setpoint bounds (°F) when Get Config hasn't arrived yet
    const val DEFAULT_MIN_COOL_F = 60
    const val DEFAULT_MAX_COOL_F = 90
    const val DEFAULT_MIN_HEAT_F = 55
    const val DEFAULT_MAX_HEAT_F = 90
    const val AUTO_DEADBAND_F = 2

    const val MAX_CONFIG_ZONES = 4

    // AWS Cloud Constants (from Micro-Air EasyTouch RV backend)
    const val AWS_REGION = "us-east-1"
    const val IOT_ENDPOINT = "al2tvpwq2i0lf-ats.iot.us-east-1.amazonaws.com"
    const val IOT_PORT = 8883
    const val IOT_POLICY_NAME = "MyAndroidPolicy"
    const val DYNAMODB_TABLE = "User_Accounts"
    const val DYNAMODB_KEY = "email_address"
    const val DYNAMODB_THINGS_ATTR = "Thing_list"

    fun extractSerialFromName(name: String?): String {
        if (name.isNullOrBlank()) return ""
        val digits = name.filter { it.isDigit() }
        return if (digits.length >= 9) digits.takeLast(9) else digits
    }

    fun modelPrefixFromSerial(serial: String?): String {
        val digits = serial.orEmpty().filter { it.isDigit() }
        val clean = if (digits.length >= 9) digits.takeLast(9) else digits
        return if (clean.length >= 3) clean.take(3) else ""
    }

    fun platformNameForPrefix(prefix: String): String = when (prefix) {
        "347" -> "GE"
        "350" -> "Dometic CCC2"
        "351" -> "Dometic Single-Zone"
        "352", "359" -> "Dometic"
        "353" -> "Furrion"
        "354" -> "Coleman 8000"
        "355" -> "Coleman 9000"
        "356" -> "Coleman Two-Stage"
        "357" -> "Dometic CCC1"
        "358" -> "Atwood"
        else -> if (prefix.isNotEmpty()) "EasyTouch $prefix" else "EasyTouch RV"
    }

    fun isValidTempF(temp: Int?): Boolean = temp != null && temp > -60 && temp < 160

    fun fahrenheitToCelsius(f: Int): Double = (f - 32.0) * 5.0 / 9.0

    fun celsiusToFahrenheit(c: Double): Int = (c * 9.0 / 5.0 + 32.0).roundToInt()

    fun formatTemperature(tempF: Int?, useCelsius: Boolean): String {
        if (tempF == null) return "--°"
        return if (useCelsius) {
            val c = fahrenheitToCelsius(tempF)
            String.format("%.1f°C", c)
        } else {
            "${tempF}°F"
        }
    }

    fun formatTemperatureShort(tempF: Int?, useCelsius: Boolean): String {
        if (tempF == null) return "--°"
        return if (useCelsius) {
            "${fahrenheitToCelsius(tempF).roundToInt()}°"
        } else {
            "${tempF}°"
        }
    }
}

enum class ModeCategory {
    OFF, COOL, HEAT, AUTO, FAN, DRY
}

enum class EasyTouchMode(
    val code: Int,
    val displayName: String,
    val shortName: String,
    val category: ModeCategory,
    val heatSourceLabel: String? = null,
) {
    OFF(0, "Off", "Off", ModeCategory.OFF),
    FAN_ONLY(1, "Fan Only", "Fan", ModeCategory.FAN),
    COOL(2, "Cool", "Cool", ModeCategory.COOL),
    GAS_HEAT_AQUA(3, "Heat / Aqua", "Heat", ModeCategory.HEAT, "Heat / Aqua"),
    FURNACE(4, "Furnace", "Furnace", ModeCategory.HEAT, "Furnace"),
    HEAT_PUMP(5, "Heat Pump", "Heat Pump", ModeCategory.HEAT, "Heat Pump"),
    DRY(6, "Dry", "Dry", ModeCategory.DRY),
    HEAT_STRIP(7, "Heat Strip", "Heat Strip", ModeCategory.HEAT, "Heat Strip"),
    AUTO(8, "Auto", "Auto", ModeCategory.AUTO, "Heat / Aqua"),
    AUTO_HEAT_STRIP(9, "Auto (Heat Strip)", "Auto HS", ModeCategory.AUTO, "Heat Strip"),
    AUTO_HEAT_PUMP(10, "Auto (Heat Pump)", "Auto HP", ModeCategory.AUTO, "Heat Pump"),
    AUTO_FURNACE(11, "Auto (Furnace)", "Auto Gas", ModeCategory.AUTO, "Furnace"),
    ELECTRIC_HEAT(12, "Electric Heat", "Electric", ModeCategory.HEAT, "Electric"),
    GAS_HEAT(13, "Gas Heat", "Gas", ModeCategory.HEAT, "Gas"),
    ZONE_OFF(16, "Zone Off", "Off", ModeCategory.OFF);

    val isHeat: Boolean get() = category == ModeCategory.HEAT
    val isAuto: Boolean get() = category == ModeCategory.AUTO
    val isOff: Boolean get() = category == ModeCategory.OFF

    fun correspondingAutoMode(): EasyTouchMode? = when (this) {
        GAS_HEAT_AQUA -> AUTO
        HEAT_STRIP -> AUTO_HEAT_STRIP
        HEAT_PUMP -> AUTO_HEAT_PUMP
        FURNACE -> AUTO_FURNACE
        AUTO, AUTO_HEAT_STRIP, AUTO_HEAT_PUMP, AUTO_FURNACE -> this
        else -> null
    }

    fun correspondingHeatMode(): EasyTouchMode? = when (this) {
        AUTO -> GAS_HEAT_AQUA
        AUTO_HEAT_STRIP -> HEAT_STRIP
        AUTO_HEAT_PUMP -> HEAT_PUMP
        AUTO_FURNACE -> FURNACE
        GAS_HEAT_AQUA, FURNACE, HEAT_PUMP, HEAT_STRIP, ELECTRIC_HEAT, GAS_HEAT -> this
        else -> null
    }

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun fromCode(code: Int): EasyTouchMode? = byCode[code]
    }
}

enum class HvacActiveState(val label: String) {
    OFF("Off"),
    STANDBY("Standby"),
    COOLING("Cooling"),
    HEATING("Heating"),
    FAN("Fan Running"),
    CYCLE_DELAY("Cycle Delay"),
    OPERATING("Operating"),
}

enum class FaultCode(val code: Int, val label: String) {
    NONE(0, ""),
    NO_COMMUNICATION(1, "No Communication"),
    BAD_REMOTE_SENSOR(2, "Bad Remote Sensor"),
    BAD_OUTSIDE_SENSOR(3, "Bad Outside Sensor"),
    BAD_FREEZE_SENSOR(4, "Bad Freeze Sensor"),
    FREEZE_DETECTED(5, "Freeze Detected"),
    BAD_HUMIDITY_SENSOR(6, "Bad Humidity Sensor"),
    NO_AC_POWER(7, "No AC Power"),
    INVALID_CONFIG(8, "Invalid Config"),
    LOW_DC_VOLTAGE(9, "Low DC Voltage"),
    BAD_INDOOR_SENSOR(10, "Bad Indoor Sensor"),
    INSIDE_COIL_SENSOR(11, "Inside Coil Sensor"),
    OUTSIDE_COIL_SENSOR(12, "Outside Coil Sensor"),
    LOW_REFRIGERANT(13, "Low Refrigerant");

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun describe(code: Int): String {
            if (code <= 0) return ""
            return byCode[code]?.label ?: "Undefined Fault (#$code)"
        }
    }
}
