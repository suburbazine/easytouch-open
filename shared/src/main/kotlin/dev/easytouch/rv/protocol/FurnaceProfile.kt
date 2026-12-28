package dev.easytouch.rv.protocol

import kotlinx.serialization.Serializable

/**
 * User-defined fuel type for auxiliary / furnace heating modes (EasyTouch wire modes 3, 4, 11, 13),
 * replacing Micro-Air's coarse "Gas" / "Aqua" labels with accurate RV equipment terminology.
 */
@Serializable
enum class FurnaceFuelType(
    val displayName: String,
    val shortLabel: String,
) {
    PROPANE("Propane", "Propane"),
    DIESEL("Diesel", "Diesel"),
    ELECTRIC("Electric", "Electric"),
}

@Serializable
enum class FurnaceSystemStyle(
    val displayName: String,
    val suffix: String,
) {
    FURNACE("Forced-Air Furnace", "Furnace"),
    HYDRONIC("Hydronic (Aqua-Hot / Oasis)", "Hydronic"),
}

@Serializable
data class FurnaceProfile(
    val fuelType: FurnaceFuelType = FurnaceFuelType.PROPANE,
    val systemStyle: FurnaceSystemStyle = FurnaceSystemStyle.FURNACE,
) {
    val fullLabel: String get() = "${fuelType.displayName} ${systemStyle.suffix}"
    val shortLabel: String get() = fuelType.shortLabel
    val autoLabel: String get() = "Auto (${fuelType.shortLabel})"
    val autoShortLabel: String get() = "Auto ${fuelType.shortLabel}"

    fun displayNameFor(mode: EasyTouchMode?): String = when (mode) {
        EasyTouchMode.FURNACE, EasyTouchMode.GAS_HEAT_AQUA, EasyTouchMode.GAS_HEAT -> fullLabel
        EasyTouchMode.AUTO_FURNACE, EasyTouchMode.AUTO -> autoLabel
        null -> "Unknown"
        else -> mode.displayName
    }

    fun shortNameFor(mode: EasyTouchMode?): String = when (mode) {
        EasyTouchMode.FURNACE, EasyTouchMode.GAS_HEAT_AQUA, EasyTouchMode.GAS_HEAT -> shortLabel
        EasyTouchMode.AUTO_FURNACE, EasyTouchMode.AUTO -> autoShortLabel
        null -> "Unknown"
        else -> mode.shortName
    }

    fun heatSourceChipLabel(mode: EasyTouchMode): String = when (mode) {
        EasyTouchMode.FURNACE, EasyTouchMode.GAS_HEAT_AQUA, EasyTouchMode.GAS_HEAT -> fullLabel
        EasyTouchMode.AUTO_FURNACE, EasyTouchMode.AUTO -> autoLabel
        else -> mode.heatSourceLabel ?: mode.displayName
    }
}

@Serializable
data class AutoHeatCutoffConfig(
    val enabled: Boolean = false,
    val cutoffTempF: Int = 40,
    val hysteresisF: Int = 3,
    val minDwellMinutes: Int = 15,
)
