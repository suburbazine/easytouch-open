package dev.easytouch.rv.sensors

import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.EasyTouchMode
import dev.easytouch.rv.protocol.ExtraData
import dev.easytouch.rv.protocol.FanEncoding
import dev.easytouch.rv.protocol.HvacActiveState
import dev.easytouch.rv.protocol.ZoneConfig
import dev.easytouch.rv.protocol.ZoneStatus
import dev.easytouch.rv.protocol.ThermostatStatus
import kotlinx.serialization.Serializable

private val OAT_NANO_ORIGIN: Long = System.nanoTime()
private fun defaultMonotonicOatClockMs(): Long =
    1_000_000L + (System.nanoTime() - OAT_NANO_ORIGIN) / 1_000_000L

/**
 * Configuration for wall/roof-thermostat Outside Air Temp (OAT) airflow qualification and
 * optional per-zone fan sweep.
 *
 * RV roof/wired OAT sensors sit in housings or plenums that trap stagnant hot (solar-soaked)
 * or cold air whenever that zone's fan is idle. Air must move across each measured zone's
 * sensor before its OAT reading is trusted for automated changeover or exterior hysteresis.
 */
@Serializable
data class OatAirflowConfig(
    val requireAirflowForWallOat: Boolean = true,
    val minAirflowSeconds: Int = 60,
    val freshnessTtlMinutes: Int = 20,
    val autoFanSweepEnabled: Boolean = false,
    val autoSweepIntervalMinutes: Int = 45,
    val sweepDurationSeconds: Int = 60,
)

enum class OutdoorTempSource(val label: String) {
    BT_EXTERIOR("BT Exterior"),
    ROOF_OAT_SWEPT("Fan-Swept OAT"),
    WEATHER_CLOUD("Cloud Weather"),
    ROOF_OAT_STAGNANT("Stagnant OAT"),
    NONE("Unavailable"),
}

data class ZoneOatSnapshot(
    val zoneId: Int,
    val rawOatF: Int? = null,
    val verifiedOatF: Int? = null,
    val verifiedAtMs: Long? = null,
    val isAirflowActive: Boolean = false,
    val airflowElapsedSec: Long = 0L,
    val requiredAirflowSec: Int = 60,
    val isPurgedFresh: Boolean = false,
    val ageMinutes: Int? = null,
    val sweepInProgress: Boolean = false,
    val sweepRemainingSec: Long = 0L,
    val statusSummary: String = "No wired OAT",
)

data class ResolvedOutdoorTemp(
    /** Trusted outdoor temp for control logic (null when only stagnant wall/roof OAT exists and guard is enabled). */
    val tempF: Double? = null,
    /** Best available display value (may show stagnant raw OAT alongside a stale-air warning badge). */
    val displayTempF: Double? = null,
    val source: OutdoorTempSource = OutdoorTempSource.NONE,
    val isStagnant: Boolean = false,
    val measuredZoneId: Int? = null,
    val ageMinutes: Int? = null,
    val sweepInProgress: Boolean = false,
    val sweepRemainingSec: Long = 0L,
    val badgeLabel: String = "",
)

/**
 * Tracks per-zone airflow across wall/roof thermostat OAT sensors so stagnant solar-soaked or
 * cold-pocket readings are never confused with true ambient outdoor temperature.
 */
class OatAirflowTracker(
    private val clockMs: () -> Long = ::defaultMonotonicOatClockMs,
) {
    private data class ZoneTrackState(
        var rawOatF: Int? = null,
        var rawUpdatedAtMs: Long? = null,
        var airflowStartedAtMs: Long? = null,
        var verifiedOatF: Int? = null,
        var verifiedAtMs: Long? = null,
        var airflowActive: Boolean = false,
        var lastStatusAtMs: Long? = null,
        var lastStatusReceivedAtMs: Long = 0L,
    )

    private val lock = Any()
    private val byZone = linkedMapOf<Int, ZoneTrackState>()
    private var lastMonotonicMs: Long? = null

    private fun monotonicNowLocked(): Long {
        val raw = clockMs()
        val prev = lastMonotonicMs
        val mono = if (prev == null || raw >= prev) raw else prev
        lastMonotonicMs = mono
        return mono
    }

    fun recordStatus(
        status: ThermostatStatus,
        config: OatAirflowConfig = OatAirflowConfig(),
        activeSweepZoneId: Int? = null,
        activeSweepRemainingSec: Long = 0L,
    ): Map<Int, ZoneOatSnapshot> = synchronized(lock) {
        val now = monotonicNowLocked()
        val minAirMs = config.minAirflowSeconds.coerceIn(10, 300) * 1_000L

        for ((zoneId, z) in status.zones) {
            val st = byZone.getOrPut(zoneId) { ZoneTrackState() }
            // Ignore out-of-order delayed status frames so cached statuses cannot rewind airflow state
            if (status.receivedAtMs > 0L && st.lastStatusReceivedAtMs > 0L && status.receivedAtMs < st.lastStatusReceivedAtMs) {
                continue
            }
            if (status.receivedAtMs > 0L) {
                st.lastStatusReceivedAtMs = status.receivedAtMs
            }

            val prevStatusAt = st.lastStatusAtMs
            val hadLongPollGap = prevStatusAt != null && (now - prevStatusAt) > MAX_AIRFLOW_POLL_GAP_MS
            st.lastStatusAtMs = now

            val rawOat = z.outsideTempF?.takeIf { EasyTouchConstants.isValidTempF(it) }
            if (rawOat != null) {
                st.rawOatF = rawOat
                st.rawUpdatedAtMs = now
            }

            val movingAir = isZoneMovingAirOverOat(z, status.systemPower, status.modelPrefix)
            st.airflowActive = movingAir
            if (movingAir) {
                // If we missed polls across a long disconnect gap, restart airflow timer from now
                val start = if (hadLongPollGap || st.airflowStartedAtMs == null) {
                    now.also { st.airflowStartedAtMs = it }
                } else {
                    st.airflowStartedAtMs!!
                }
                val elapsedMs = (now - start).coerceAtLeast(0L)
                if (elapsedMs >= minAirMs && st.rawOatF != null) {
                    st.verifiedOatF = st.rawOatF
                    st.verifiedAtMs = now
                }
            } else {
                st.airflowStartedAtMs = null
            }
        }
        snapshotLocked(now, config, activeSweepZoneId, activeSweepRemainingSec)
    }

    fun recordExtraData(
        extra: ExtraData,
        config: OatAirflowConfig = OatAirflowConfig(),
        activeSweepZoneId: Int? = null,
        activeSweepRemainingSec: Long = 0L,
    ): Map<Int, ZoneOatSnapshot> = synchronized(lock) {
        val now = monotonicNowLocked()
        val oat = extra.outsideAirF?.takeIf { EasyTouchConstants.isValidTempF(it) }
        if (oat != null) {
            val st = byZone.getOrPut(extra.zoneId) { ZoneTrackState() }
            st.rawOatF = oat
            st.rawUpdatedAtMs = now
            val minAirMs = config.minAirflowSeconds.coerceIn(10, 300) * 1_000L
            val lastSt = st.lastStatusAtMs
            val airflowStatusFresh = lastSt != null && (now - lastSt) <= MAX_AIRFLOW_POLL_GAP_MS
            if (!airflowStatusFresh) {
                st.airflowActive = false
                st.airflowStartedAtMs = null
            }
            val start = st.airflowStartedAtMs
            if (st.airflowActive && start != null && (now - start) >= minAirMs) {
                st.verifiedOatF = oat
                st.verifiedAtMs = now
            }
        }
        snapshotLocked(now, config, activeSweepZoneId, activeSweepRemainingSec)
    }

    fun snapshots(
        config: OatAirflowConfig = OatAirflowConfig(),
        activeSweepZoneId: Int? = null,
        activeSweepRemainingSec: Long = 0L,
    ): Map<Int, ZoneOatSnapshot> = synchronized(lock) {
        snapshotLocked(monotonicNowLocked(), config, activeSweepZoneId, activeSweepRemainingSec)
    }

    /**
     * Resolves outdoor temperature for a specific zone with strict preference order:
     *  1. Fresh Bluetooth Exterior sensor (`SensorRole.EXTERIOR`) — shaded/ambient, never needs fan sweep.
     *  2. Fan-swept OAT verified on [zoneId] (within freshness TTL).
     *  3. Micro-Air cloud weather feed (`status.weatherTempF` from `PRM[2]`, only when `cloudConnected`).
     *  4. Raw stagnant OAT on [zoneId] (flagged `isStagnant=true`, `tempF=null` when guard is enabled).
     */
    fun resolveForZone(
        zoneId: Int,
        status: ThermostatStatus?,
        btExteriorTempF: Double?,
        config: OatAirflowConfig = OatAirflowConfig(),
        activeSweepZoneId: Int? = null,
        activeSweepRemainingSec: Long = 0L,
    ): ResolvedOutdoorTemp = synchronized(lock) {
        val now = monotonicNowLocked()
        val sweepingThisZone = activeSweepZoneId == zoneId && activeSweepRemainingSec > 0L

        if (btExteriorTempF != null) {
            return ResolvedOutdoorTemp(
                tempF = btExteriorTempF,
                displayTempF = btExteriorTempF,
                source = OutdoorTempSource.BT_EXTERIOR,
                isStagnant = false,
                measuredZoneId = null,
                badgeLabel = "BT",
            )
        }

        val snap = snapshotLocked(now, config, activeSweepZoneId, activeSweepRemainingSec)[zoneId]
        if (snap != null && snap.isPurgedFresh && snap.verifiedOatF != null) {
            val badge = when {
                sweepingThisZone -> "Sweeping ${activeSweepRemainingSec}s"
                snap.isAirflowActive -> "Swept · Live"
                snap.ageMinutes != null && snap.ageMinutes > 0 -> "Swept ${snap.ageMinutes}m"
                else -> "Swept"
            }
            return ResolvedOutdoorTemp(
                tempF = snap.verifiedOatF.toDouble(),
                displayTempF = snap.verifiedOatF.toDouble(),
                source = OutdoorTempSource.ROOF_OAT_SWEPT,
                isStagnant = false,
                measuredZoneId = zoneId,
                ageMinutes = snap.ageMinutes,
                sweepInProgress = sweepingThisZone,
                sweepRemainingSec = if (sweepingThisZone) activeSweepRemainingSec else 0L,
                badgeLabel = badge,
            )
        }

        // Only trust PRM[2] cloud weather when the thermostat is actually connected to Micro-Air Cloud!
        // When offline (`cloudConnected == false`), PRM[2] freezes at an old cached weather reading.
        val cloudWeather = status?.weatherTempF?.takeIf {
            status.cloudConnected && EasyTouchConstants.isValidTempF(it)
        }
        if (cloudWeather != null) {
            return ResolvedOutdoorTemp(
                tempF = cloudWeather.toDouble(),
                displayTempF = cloudWeather.toDouble(),
                source = OutdoorTempSource.WEATHER_CLOUD,
                isStagnant = false,
                measuredZoneId = null,
                sweepInProgress = sweepingThisZone,
                sweepRemainingSec = if (sweepingThisZone) activeSweepRemainingSec else 0L,
                badgeLabel = if (sweepingThisZone) "Sweeping ${activeSweepRemainingSec}s" else "Weather",
            )
        }

        val rawOat = snap?.rawOatF ?: status?.zones?.get(zoneId)?.outsideTempF?.takeIf { EasyTouchConstants.isValidTempF(it) }
        if (rawOat != null) {
            val blocked = config.requireAirflowForWallOat
            val badge = when {
                sweepingThisZone -> "Sweeping ${activeSweepRemainingSec}s"
                snap != null && snap.isAirflowActive -> "OAT settling ${snap.airflowElapsedSec}/${snap.requiredAirflowSec}s"
                blocked -> "Stale · fan idle"
                else -> "Roof OAT"
            }
            return ResolvedOutdoorTemp(
                tempF = if (blocked) null else rawOat.toDouble(),
                displayTempF = rawOat.toDouble(),
                source = OutdoorTempSource.ROOF_OAT_STAGNANT,
                isStagnant = blocked,
                measuredZoneId = zoneId,
                sweepInProgress = sweepingThisZone,
                sweepRemainingSec = if (sweepingThisZone) activeSweepRemainingSec else 0L,
                badgeLabel = badge,
            )
        }

        return ResolvedOutdoorTemp(
            sweepInProgress = sweepingThisZone,
            sweepRemainingSec = if (sweepingThisZone) activeSweepRemainingSec else 0L,
            badgeLabel = if (sweepingThisZone) "Sweeping ${activeSweepRemainingSec}s" else "",
        )
    }

    fun reset() = synchronized(lock) {
        byZone.clear()
        lastMonotonicMs = null
    }

    private fun snapshotLocked(
        now: Long,
        config: OatAirflowConfig,
        activeSweepZoneId: Int?,
        activeSweepRemainingSec: Long,
    ): Map<Int, ZoneOatSnapshot> {
        val ttlMs = config.freshnessTtlMinutes.coerceIn(5, 180) * 60_000L
        val reqSec = config.minAirflowSeconds.coerceIn(10, 300)
        return byZone.mapValues { (zoneId, st) ->
            val airflowFresh = st.lastStatusAtMs != null && (now - st.lastStatusAtMs!!) <= MAX_AIRFLOW_POLL_GAP_MS
            val activeAir = st.airflowActive && airflowFresh
            val elapsedSec = if (activeAir && st.airflowStartedAtMs != null) {
                ((now - st.airflowStartedAtMs!!) / 1_000L).coerceAtLeast(0L)
            } else 0L
            val ageMs = st.verifiedAtMs?.let { (now - it).coerceAtLeast(0L) }
            val fresh = st.verifiedOatF != null && ageMs != null && ageMs <= ttlMs
            val ageMin = ageMs?.let { (it / 60_000L).toInt() }
            val sweeping = activeSweepZoneId == zoneId && activeSweepRemainingSec > 0L

            val summary = when {
                sweeping -> "Sweeping fan (${activeSweepRemainingSec}s left) — flushing sensor"
                st.rawOatF == null && st.verifiedOatF == null -> "No OAT sensor reported on this zone"
                fresh && activeAir -> "Verified ${st.verifiedOatF}°F (airflow active)"
                fresh -> "Verified ${st.verifiedOatF}°F (swept ${ageMin ?: 0}m ago)"
                activeAir -> "OAT settling (${elapsedSec}s/${reqSec}s, passive) · raw ${st.rawOatF}°F"
                else -> "Stagnant (${st.rawOatF}°F) — fan idle; cycle zone fan to read true OAT"
            }

            ZoneOatSnapshot(
                zoneId = zoneId,
                rawOatF = st.rawOatF,
                verifiedOatF = st.verifiedOatF,
                verifiedAtMs = st.verifiedAtMs,
                isAirflowActive = activeAir,
                airflowElapsedSec = elapsedSec,
                requiredAirflowSec = reqSec,
                isPurgedFresh = fresh,
                ageMinutes = ageMin,
                sweepInProgress = sweeping,
                sweepRemainingSec = if (sweeping) activeSweepRemainingSec else 0L,
                statusSummary = summary,
            )
        }
    }

    companion object {
        private const val MAX_AIRFLOW_POLL_GAP_MS = 120_000L

        /**
         * Determines whether [zone] currently has air actively moving across its rooftop/wired OAT sensor.
         *
         * - Cooling, Fan Only, Heat Pump, Heat Strip, and Electric Heat run the zone's roof/unit fan.
         * - Continuous manual fan (speed > 0 without cycled or auto bits) moves air even on standby.
         * - Subfloor propane/diesel/hydronic furnace heating (`mode` 3/4/11/13) does NOT spin the rooftop
         *   fan unless `gasFanRaw` explicitly engages a roof blower speed (`autoFanRaw` controls the
         *   cooling half in AUTO_FURNACE and must NOT qualify subfloor furnace heating).
         */
        fun isZoneMovingAirOverOat(
            zone: ZoneStatus,
            systemPower: Boolean?,
            modelPrefix: String = "",
        ): Boolean {
            if (systemPower == false || zone.modeNum == EasyTouchMode.OFF.code || zone.modeNum == EasyTouchMode.ZONE_OFF.code) {
                return false
            }
            val active = zone.activeState(systemPower)
            if (active == HvacActiveState.COOLING || active == HvacActiveState.FAN || active == HvacActiveState.OPERATING) {
                return true
            }
            if (active == HvacActiveState.HEATING) {
                val isSubfloorFurnaceMode = zone.modeNum in setOf(
                    EasyTouchMode.GAS_HEAT_AQUA.code,
                    EasyTouchMode.FURNACE.code,
                    EasyTouchMode.AUTO_FURNACE.code,
                    EasyTouchMode.GAS_HEAT.code,
                )
                if (!isSubfloorFurnaceMode) return true // Heat Pump / Heat Strip / Electric Heat runs roof unit
                val gasFan = zone.gasFanRaw
                val hasGasRoofBlower = (gasFan and FanEncoding.SPEED_MASK) > 0 ||
                    (gasFan and FanEncoding.FAN_AUTO) != 0
                if (hasGasRoofBlower) return true
            }
            // Check continuous (non-cycled, non-auto) manual fan speed while zone is in Standby
            val fanRaw = FanEncoding.fanStatusValueForMode(zone, modelPrefix)
            if (fanRaw != null) {
                val isContinuousManual = (fanRaw and FanEncoding.SPEED_MASK) > 0 &&
                    (fanRaw and FanEncoding.FAN_CYCLED) == 0 &&
                    (fanRaw and FanEncoding.FAN_AUTO) == 0
                if (isContinuousManual) return true
            }
            return false
        }
    }
}

sealed class OatSweepAction {
    data class StartSweep(
        val zoneId: Int,
        val changes: Map<String, Any>,
        val durationSec: Int,
    ) : OatSweepAction()

    data class RestoreAfterSweep(
        val zoneId: Int,
        val changes: Map<String, Any>,
        val capturedOatF: Int?,
    ) : OatSweepAction()

    data class AbortedByUser(val zoneId: Int) : OatSweepAction()

    data class SkippedAlreadyActive(val zoneId: Int, val reason: String) : OatSweepAction()
}

/**
 * Coordinates safe, single-zone-at-a-time Fan-Only sweeps to flush stagnant air across wall/roof
 * OAT sensors and restore the exact previous mode & fan state once stabilized.
 */
class OatFanSweepCoordinator(
    private val clockMs: () -> Long = ::defaultMonotonicOatClockMs,
) {
    private data class ActiveSweep(
        val zoneId: Int,
        val prevModeNum: Int,
        val prevFanOnlyRaw: Int,
        val prevModeFanChanges: Map<String, Any>,
        val startedAtMs: Long,
        val durationSec: Int,
        val minAirflowSec: Int,
        val maxCapSec: Int,
        var confirmedFanOnlyAtMs: Long? = null,
    )

    private data class PendingRestore(
        val zoneId: Int,
        val changes: Map<String, Any>,
        val capturedOatF: Int?,
        var dispatchedAtMs: Long,
        var attempts: Int = 1,
    )

    private val lock = Any()
    private var active: ActiveSweep? = null
    private var pendingRestore: PendingRestore? = null
    private val manualQueue = ArrayDeque<Int>()
    private val lastSweepCompletedByZone = mutableMapOf<Int, Long>()
    private var lastMonotonicMs: Long? = null

    private fun monotonicNowLocked(): Long {
        val raw = clockMs()
        val prev = lastMonotonicMs
        val mono = if (prev == null || raw >= prev) raw else prev
        lastMonotonicMs = mono
        return mono
    }

    val activeZoneId: Int? get() = synchronized(lock) { active?.zoneId }

    fun remainingSeconds(): Long = synchronized(lock) {
        val cur = active ?: return 0L
        val elapsedSec = ((monotonicNowLocked() - cur.startedAtMs) / 1_000L).coerceAtLeast(0L)
        (cur.durationSec - elapsedSec).coerceAtLeast(0L)
    }

    fun requestSweep(zoneId: Int) = synchronized(lock) {
        if (active?.zoneId == zoneId) return@synchronized
        if (pendingRestore?.zoneId == zoneId) pendingRestore = null
        if (zoneId !in manualQueue) manualQueue.addLast(zoneId)
    }

    fun requestSweepAll(zoneIds: Collection<Int>) = synchronized(lock) {
        for (z in zoneIds) {
            if (active?.zoneId != z && z !in manualQueue) {
                manualQueue.addLast(z)
            }
        }
    }

    fun cancelActive(): OatSweepAction.RestoreAfterSweep? = synchronized(lock) {
        manualQueue.clear()
        pendingRestore = null
        val cur = active ?: return null
        active = null
        OatSweepAction.RestoreAfterSweep(
            zoneId = cur.zoneId,
            changes = restoreChangesFor(cur),
            capturedOatF = null,
        )
    }

    fun tick(
        status: ThermostatStatus,
        zoneConfigs: Map<Int, ZoneConfig>,
        modelPrefix: String,
        oatSnapshots: Map<Int, ZoneOatSnapshot>,
        config: OatAirflowConfig,
        hasBtExterior: Boolean,
        lockedZoneIds: Set<Int> = emptySet(),
    ): OatSweepAction? = synchronized(lock) {
        val now = monotonicNowLocked()

        // 0. Retry-safe restore check: if a previous restore write failed and zone is still stuck in FAN_ONLY, re-send!
        val pr = pendingRestore
        if (pr != null && active == null) {
            val prZone = status.zones[pr.zoneId]
            if (status.systemPower == false || prZone == null || prZone.modeNum != EasyTouchMode.FAN_ONLY.code) {
                pendingRestore = null
            } else if ((now - pr.dispatchedAtMs) >= RESTORE_RETRY_INTERVAL_MS) {
                if (pr.attempts < MAX_RESTORE_ATTEMPTS) {
                    pr.attempts++
                    pr.dispatchedAtMs = now
                    return OatSweepAction.RestoreAfterSweep(
                        zoneId = pr.zoneId,
                        changes = pr.changes,
                        capturedOatF = pr.capturedOatF,
                    )
                } else {
                    pendingRestore = null
                }
            }
        }

        // 1. Progress active sweep
        val cur = active
        if (cur != null) {
            val z = status.zones[cur.zoneId]
            val elapsedSec = ((now - cur.startedAtMs) / 1_000L).coerceAtLeast(0L)

            if (status.systemPower == false) {
                active = null
                return OatSweepAction.AbortedByUser(cur.zoneId)
            }

            if (z != null && z.modeNum == EasyTouchMode.FAN_ONLY.code) {
                if (cur.confirmedFanOnlyAtMs == null) {
                    cur.confirmedFanOnlyAtMs = now
                }
            } else if (z != null) {
                val sameAsPrev = z.modeNum == cur.prevModeNum ||
                    (cur.prevModeNum == EasyTouchMode.OFF.code && z.modeNum == EasyTouchMode.ZONE_OFF.code)
                // Only abort if FAN_ONLY was previously confirmed AND later changed,
                // OR if after the 15s settle window the zone changed to a genuinely DIFFERENT mode (not stale prevModeNum)!
                if (cur.confirmedFanOnlyAtMs != null || (elapsedSec >= 15L && !sameAsPrev)) {
                    active = null
                    return OatSweepAction.AbortedByUser(cur.zoneId)
                }
            }

            val snap = oatSnapshots[cur.zoneId]
            val airflowStillPurging = cur.confirmedFanOnlyAtMs != null &&
                snap?.isPurgedFresh != true &&
                snap?.isAirflowActive == true &&
                snap.airflowElapsedSec > 0L &&
                snap.airflowElapsedSec < cur.minAirflowSec &&
                elapsedSec < cur.maxCapSec

            if (elapsedSec >= cur.durationSec && !airflowStillPurging) {
                active = null
                lastSweepCompletedByZone[cur.zoneId] = now
                val captured = snap?.verifiedOatF ?: z?.outsideTempF
                val restoreChanges = restoreChangesFor(cur)
                if (cur.prevModeNum != EasyTouchMode.FAN_ONLY.code) {
                    pendingRestore = PendingRestore(
                        zoneId = cur.zoneId,
                        changes = restoreChanges,
                        capturedOatF = captured,
                        dispatchedAtMs = now,
                    )
                }
                return OatSweepAction.RestoreAfterSweep(
                    zoneId = cur.zoneId,
                    changes = restoreChanges,
                    capturedOatF = captured,
                )
            }
            return null
        }

        // 2. Start next manually requested zone sweep (never interrupt active heating/cooling or powered-off system!)
        while (manualQueue.isNotEmpty()) {
            val zId = manualQueue.removeFirst()
            val z = status.zones[zId] ?: continue
            if (status.systemPower == false) {
                manualQueue.clear()
                return OatSweepAction.SkippedAlreadyActive(
                    zoneId = zId,
                    reason = "System power is Off — skipped Fan-Only sweep on Zone ${zId + 1}",
                )
            }
            val state = z.activeState(status.systemPower)
            if (zId in lockedZoneIds) {
                return OatSweepAction.SkippedAlreadyActive(
                    zoneId = zId,
                    reason = "Zone ${zId + 1} is held by Sensor Automation — skipped Fan-Only sweep",
                )
            }
            if (state == HvacActiveState.HEATING || state == HvacActiveState.COOLING || state == HvacActiveState.CYCLE_DELAY) {
                return OatSweepAction.SkippedAlreadyActive(
                    zoneId = zId,
                    reason = "Zone ${zId + 1} is actively ${state.label} — skipped Fan-Only sweep so cycled fan & burn aren't interrupted",
                )
            }
            val zCfg = zoneConfigs[zId] ?: ZoneConfig.fallbackFor(zId, modelPrefix)
            if (EasyTouchMode.FAN_ONLY.code !in zCfg.availableModes) continue
            return beginSweepLocked(z, zCfg, modelPrefix, config, now)
        }

        // 3. Optional automated periodic sweep for idle zones with stagnant OAT (only when no BT Exterior)
        if (!config.autoFanSweepEnabled || hasBtExterior || status.systemPower == false) {
            return null
        }
        val minIntervalMs = config.autoSweepIntervalMinutes.coerceIn(15, 240) * 60_000L
        for (zId in status.sortedZoneIds) {
            val z = status.zones[zId] ?: continue
            val snap = oatSnapshots[zId]
            val hasRawOat = (snap?.rawOatF ?: z.outsideTempF) != null
            if (!hasRawOat) continue
            if (snap?.isPurgedFresh == true || snap?.isAirflowActive == true) continue

            // Never interrupt active cooling/heating/cycle-delay or active sensor automations!
            if (zId in lockedZoneIds) continue
            val state = z.activeState(status.systemPower)
            if (state != HvacActiveState.STANDBY && state != HvacActiveState.OFF) continue

            val lastDone = lastSweepCompletedByZone[zId]
            if (lastDone != null && (now - lastDone) < minIntervalMs) continue

            val zCfg = zoneConfigs[zId] ?: ZoneConfig.fallbackFor(zId, modelPrefix)
            if (EasyTouchMode.FAN_ONLY.code !in zCfg.availableModes) continue
            return beginSweepLocked(z, zCfg, modelPrefix, config, now)
        }

        return null
    }

    private fun beginSweepLocked(
        z: ZoneStatus,
        zCfg: ZoneConfig,
        modelPrefix: String,
        config: OatAirflowConfig,
        now: Long,
    ): OatSweepAction.StartSweep {
        val minAirSec = config.minAirflowSeconds.coerceIn(10, 300)
        // Ensure sweep duration always leaves enough margin (+15s settle/poll buffer) for OAT verification
        val durSec = maxOf(config.sweepDurationSeconds.coerceIn(20, 300), minAirSec + 15)
        val maxCapSec = (durSec + 30).coerceAtMost(360)
        val fanOnlyFa = zCfg.faForMode(EasyTouchMode.FAN_ONLY.code, modelPrefix)
        val options = FanEncoding.availableOptions(fanOnlyFa)
        // Pick lowest non-zero manual speed (quietest flush)
        val lowSpeedRaw = options.firstOrNull { (it.rawValue and FanEncoding.SPEED_MASK) > 0 }?.rawValue ?: 1

        // Normalize ZONE_OFF (16) -> OFF (0) for wire restore compatibility
        val normalizedPrevMode = if (z.modeNum == EasyTouchMode.ZONE_OFF.code) {
            EasyTouchMode.OFF.code
        } else {
            z.modeNum
        }

        val prevModeFanRaw = FanEncoding.fanStatusValueForMode(z, modelPrefix)
        val prevModeFanChanges = if (normalizedPrevMode != EasyTouchMode.FAN_ONLY.code && prevModeFanRaw != null) {
            FanEncoding.buildFanChanges(normalizedPrevMode, zCfg, modelPrefix, prevModeFanRaw)
        } else {
            emptyMap()
        }

        pendingRestore = null
        active = ActiveSweep(
            zoneId = z.zoneId,
            prevModeNum = normalizedPrevMode,
            prevFanOnlyRaw = z.fanOnlyRaw,
            prevModeFanChanges = prevModeFanChanges,
            startedAtMs = now,
            durationSec = durSec,
            minAirflowSec = minAirSec,
            maxCapSec = maxCapSec,
            confirmedFanOnlyAtMs = if (z.modeNum == EasyTouchMode.FAN_ONLY.code) now else null,
        )
        val changes = linkedMapOf<String, Any>(
            "mode" to EasyTouchMode.FAN_ONLY.code,
            "fanOnly" to FanEncoding.sanitizeForWrite(lowSpeedRaw),
        )
        return OatSweepAction.StartSweep(zoneId = z.zoneId, changes = changes, durationSec = durSec)
    }

    private fun restoreChangesFor(sweep: ActiveSweep): Map<String, Any> = linkedMapOf<String, Any>().apply {
        put("mode", sweep.prevModeNum)
        if (sweep.prevModeNum == EasyTouchMode.FAN_ONLY.code) {
            put("fanOnly", FanEncoding.sanitizeForWrite(sweep.prevFanOnlyRaw))
        } else {
            // Re-assert prior mode's exact fan register(s) (e.g. autoFan + gasFan for Cycled)
            // and avoid sending fanOnly=0 alongside a non-Fan mode restore!
            putAll(sweep.prevModeFanChanges)
        }
    }

    fun reset() = synchronized(lock) {
        active = null
        pendingRestore = null
        manualQueue.clear()
        lastSweepCompletedByZone.clear()
        lastMonotonicMs = null
    }

    companion object {
        private const val RESTORE_RETRY_INTERVAL_MS = 15_000L
        private const val MAX_RESTORE_ATTEMPTS = 3
    }
}
