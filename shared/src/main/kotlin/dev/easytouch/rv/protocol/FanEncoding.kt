package dev.easytouch.rv.protocol

import kotlinx.serialization.Serializable

/**
 * Capability-driven fan speed encoder/decoder for EasyTouch RV thermostats.
 *
 * Wire encoding:
 * - 0x00: Off
 * - 0x01..0x0F: Manual continuous speed (1..N)
 * - 0x40 | speed: Cycled auto speed (runs only during HVAC cycle)
 * - 0x80: Full Auto
 * - Always masked with 0xCF before writing.
 *
 * Config FA[mode] capability byte:
 * - 0x0F: Max discrete speeds N (typically 1, 2, or 3)
 * - 0x10: Fixed speed (locked to max; no user selection)
 * - 0x20: Off allowed
 * - 0x40: Cycled (manual-range auto) allowed
 * - 0x80: Full auto allowed
 */
object FanEncoding {
    const val FAN_CYCLED = 0x40
    const val FAN_AUTO = 0x80
    const val SPEED_MASK = 0x0F
    const val WRITE_MASK = 0xCF

    const val FA_FIXED_SPEED = 0x10
    const val FA_ALLOW_OFF = 0x20
    const val FA_ALLOW_CYCLED = 0x40
    const val FA_ALLOW_FULL_AUTO = 0x80

    const val DEFAULT_FAN_ONLY_FA = FA_ALLOW_OFF or 2
    const val DEFAULT_GENERAL_FA = FA_ALLOW_FULL_AUTO or FA_ALLOW_CYCLED or FA_ALLOW_OFF or 2
    const val DEFAULT_350_GENERAL_FA = FA_ALLOW_FULL_AUTO or FA_ALLOW_CYCLED or FA_ALLOW_OFF or 3
    const val DEFAULT_350_FAN_ONLY_FA = FA_ALLOW_OFF or 3

    @Serializable
    data class FanOption(
        val rawValue: Int,
        val label: String,
        val isAuto: Boolean = false,
        val isCycled: Boolean = false,
    )

    fun sanitizeForWrite(rawValue: Int): Int = rawValue and WRITE_MASK

    fun fanChangeKeyForMode(modeNum: Int, modelPrefix: String = ""): String? = when (modeNum) {
        1 -> "fanOnly"
        2 -> "coolFan"
        3, 4, 13 -> "gasFan"
        5, 7, 12 -> "eleFan"
        8, 9, 10, 11 -> "autoFan"
        else -> null // Off (0), Dry (6), Zone Off (16) have no fan key
    }

    fun fanStatusValueForMode(zone: ZoneStatus, modelPrefix: String = ""): Int? = when (zone.modeNum) {
        1 -> zone.fanOnlyRaw
        2 -> zone.coolFanRaw
        3, 4, 13 -> zone.gasFanRaw
        5, 7, 12 -> zone.eleFanRaw
        8, 9, 10, 11 -> zone.autoFanRaw
        else -> null
    }

    /**
     * Builds the Change map for a fan selection in [modeNum].
     *
     * On EasyTouch 350 / Dometic CCC2, Auto / Auto Furnace (modes 8, 11) read `autoFan` for display/cooling
     * while the heating half can rely on `gasFan` (and similarly Auto Heat Pump / Heat Strip modes
     * 9–10 pair with `eleFan`). Syncing the matching secondary heat-fan register whenever the chosen
     * speed is permitted by its `FA` capability prevents out-of-sync cycled fan behavior.
     */
    fun buildFanChanges(
        modeNum: Int,
        zoneConfig: ZoneConfig,
        modelPrefix: String,
        rawValue: Int,
    ): Map<String, Any> {
        val primaryKey = fanChangeKeyForMode(modeNum, modelPrefix) ?: return emptyMap()
        val sanitized = sanitizeForWrite(rawValue)
        val changes = linkedMapOf<String, Any>(primaryKey to sanitized)
        when (modeNum) {
            EasyTouchMode.AUTO.code -> {
                val heatMode = when {
                    EasyTouchMode.GAS_HEAT_AQUA.code in zoneConfig.availableModes -> EasyTouchMode.GAS_HEAT_AQUA.code
                    EasyTouchMode.FURNACE.code in zoneConfig.availableModes -> EasyTouchMode.FURNACE.code
                    EasyTouchMode.GAS_HEAT.code in zoneConfig.availableModes -> EasyTouchMode.GAS_HEAT.code
                    else -> EasyTouchMode.GAS_HEAT_AQUA.code
                }
                val gasFa = zoneConfig.faForMode(heatMode, modelPrefix)
                if (availableOptions(gasFa).any { it.rawValue == sanitized }) {
                    changes["gasFan"] = sanitized
                }
            }
            EasyTouchMode.AUTO_FURNACE.code -> {
                val gasFa = zoneConfig.faForMode(EasyTouchMode.FURNACE.code, modelPrefix)
                if (availableOptions(gasFa).any { it.rawValue == sanitized }) {
                    changes["gasFan"] = sanitized
                }
            }
            EasyTouchMode.AUTO_HEAT_PUMP.code -> {
                val hpFa = zoneConfig.faForMode(EasyTouchMode.HEAT_PUMP.code, modelPrefix)
                if (availableOptions(hpFa).any { it.rawValue == sanitized }) {
                    changes["eleFan"] = sanitized
                }
            }
            EasyTouchMode.AUTO_HEAT_STRIP.code -> {
                val hsFa = zoneConfig.faForMode(EasyTouchMode.HEAT_STRIP.code, modelPrefix)
                if (availableOptions(hsFa).any { it.rawValue == sanitized }) {
                    changes["eleFan"] = sanitized
                }
            }
        }
        return changes
    }

    fun speedLabel(speed: Int, maxSpeeds: Int): String = when {
        speed <= 0 -> "Off"
        maxSpeeds <= 1 -> "On"
        maxSpeeds == 2 -> if (speed == 1) "Low" else "High"
        maxSpeeds == 3 -> when (speed) {
            1 -> "Low"
            2 -> "Medium"
            else -> "High"
        }
        else -> "Speed $speed"
    }

    fun describeFanValue(rawValue: Int, maxSpeeds: Int): String {
        if ((rawValue and FAN_AUTO) != 0) return "Auto"
        val speed = rawValue and SPEED_MASK
        if (speed == 0) return "Off"
        val base = speedLabel(speed, maxSpeeds)
        return if ((rawValue and FAN_CYCLED) != 0) "Cycled $base" else base
    }

    fun defaultFaForMode(modeNum: Int, modelPrefix: String = ""): Int {
        val is350 = modelPrefix == "350"
        return when (modeNum) {
            0, 6, 16 -> 0
            1 -> if (is350) DEFAULT_350_FAN_ONLY_FA else DEFAULT_FAN_ONLY_FA
            else -> if (is350) DEFAULT_350_GENERAL_FA else DEFAULT_GENERAL_FA
        }
    }

    /**
     * Build ordered list of allowed fan choices from a mode's FA capability byte.
     */
    fun availableOptions(faByte: Int): List<FanOption> {
        if (faByte == 0) return emptyList()
        val rawSpeeds = faByte and SPEED_MASK
        val speeds = if (faByte == FA_ALLOW_OFF) 1 else rawSpeeds
        val values = mutableListOf<Int>()

        if ((faByte and FA_FIXED_SPEED) != 0) {
            if (speeds > 0) values += speeds
        } else {
            if ((faByte and FA_ALLOW_FULL_AUTO) != 0) {
                values += FAN_AUTO
            }
            if ((faByte and FA_ALLOW_CYCLED) != 0) {
                for (s in 1..speeds) {
                    values += (FAN_CYCLED or s)
                }
            }
            for (s in 1..speeds) {
                values += s
            }
            if ((faByte and FA_ALLOW_OFF) != 0) {
                values += 0
            }
        }

        return values.distinct().map { v ->
            FanOption(
                rawValue = sanitizeForWrite(v),
                label = describeFanValue(v, speeds.coerceAtLeast(1)),
                isAuto = (v and FAN_AUTO) != 0,
                isCycled = (v and FAN_CYCLED) != 0,
            )
        }
    }
}
