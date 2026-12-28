package dev.easytouch.rv.sensors

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Psychrometric & HVAC comfort math for effective temperature regulation, dew point,
 * and exterior-load-adjusted hysteresis.
 */
object ThermalMath {

    /**
     * Magnus-Tetens dew point in °F from dry-bulb temp (°F) and relative humidity (0..100%).
     */
    fun dewPointF(tempF: Double, humidityPercent: Double): Double {
        val rh = humidityPercent.coerceIn(1.0, 100.0)
        val tempC = (tempF - 32.0) * 5.0 / 9.0
        val a = 17.625
        val b = 243.04
        val alpha = ln(rh / 100.0) + (a * tempC) / (b + tempC)
        val dpC = (b * alpha) / (a - alpha)
        return dpC * 9.0 / 5.0 + 32.0
    }

    /**
     * Effective (apparent) indoor comfort temperature in °F.
     *
     * - Below 68°F or without humidity: equals dry-bulb temperature.
     * - Between 68°F and 80°F: smooth humidity-comfort offset (e.g., 75°F @ 75% RH feels ~2°F warmer,
     *   preventing clammy RV cabins when cooling).
     * - Above 80°F with RH >= 40%: full Rothfusz NWS Heat Index regression.
     */
    fun effectiveTempF(tempF: Double, humidityPercent: Double?): Double {
        if (humidityPercent == null) return tempF
        val rh = humidityPercent.coerceIn(0.0, 100.0)
        if (tempF < 68.0) return tempF
        if (tempF >= 80.0 && rh >= 40.0) {
            val t = tempF
            val hi = -42.379 +
                2.04901523 * t +
                10.14333127 * rh -
                0.22475541 * t * rh -
                0.00683783 * t * t -
                0.05481717 * rh * rh +
                0.00122874 * t * t * rh +
                0.00085282 * t * rh * rh -
                0.00000199 * t * t * rh * rh
            return max(tempF, hi)
        }
        // Indoor comfort band (68..80°F): gentle humidity penalty above 50% RH (0.08°F per %RH above 50%)
        val excessRh = max(0.0, rh - 50.0)
        val weight = ((tempF - 68.0) / 12.0).coerceIn(0.0, 1.0)
        return tempF + excessRh * 0.08 * weight
    }

    /**
     * Exterior-based dynamic hysteresis gap (°F).
     *
     * Under mild exterior load (delta <= 10°F), widens gap toward [mildGapF] to minimize
     * compressor/furnace short-cycling and battery/generator draw.
     * Under extreme exterior heat or cold (delta >= 30°F), tightens gap toward [extremeGapF]
     * so cabin temperature never overshoots or slides during heavy solar/winter thermal load.
     */
    fun exteriorAdjustedHysteresisF(
        targetTempF: Double,
        exteriorTempF: Double?,
        isCooling: Boolean,
        mildGapF: Double,
        extremeGapF: Double,
        enabled: Boolean = true,
    ): Double {
        val lo = min(extremeGapF, mildGapF).coerceIn(0.5, 5.0)
        val hi = max(extremeGapF, mildGapF).coerceIn(lo, 6.0)
        if (!enabled || exteriorTempF == null) return ((lo + hi) / 2.0)

        val thermalLoadF = if (isCooling) {
            max(0.0, exteriorTempF - targetTempF)
        } else {
            max(0.0, targetTempF - exteriorTempF)
        }
        // 10°F load -> mildGapF (wide); 30°F+ load -> extremeGapF (tight)
        val fraction = ((thermalLoadF - 10.0) / 20.0).coerceIn(0.0, 1.0)
        return hi - (hi - lo) * fraction
    }
}
