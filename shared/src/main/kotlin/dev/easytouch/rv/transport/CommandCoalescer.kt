package dev.easytouch.rv.transport

import dev.easytouch.rv.protocol.EasyTouchCodec
import dev.easytouch.rv.protocol.ThermostatStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Coalesces rapid user adjustments (+/- taps, mode flips, fan changes) into one batched
 * Change JSON payload, applies an immediate optimistic UI overlay so controls feel instant,
 * and suppresses stale in-flight status polls for a short settle window post-write.
 */
class CommandCoalescer(
    private val scope: CoroutineScope,
    private val debounceMs: Long = 650L,
    private val settleSuppressionMs: Long = 2_500L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onDispatch: suspend (zoneId: Int, changes: Map<String, Any>, json: String) -> Boolean,
) {
    private val lock = Any()
    private val pendingByZone = linkedMapOf<Int, MutableMap<String, Any>>()
    private var flushJob: Job? = null
    private var suppressPollsUntilMs: Long = 0L

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    /**
     * Queue one or more zone changes (e.g. "cool_sp" to 72). Later values for the same key
     * supersede earlier ones before the debounce window fires.
     */
    fun enqueue(zoneId: Int, changes: Map<String, Any>, immediate: Boolean = false) {
        synchronized(lock) {
            val map = pendingByZone.getOrPut(zoneId) { linkedMapOf() }
            map.putAll(changes)
            _isSyncing.value = true
            flushJob?.cancel()
            flushJob = scope.launch {
                if (!immediate) delay(debounceMs)
                flushAll()
            }
        }
    }

    fun shouldIgnoreStaleStatus(nowMs: Long = clockMs()): Boolean = synchronized(lock) {
        pendingByZone.isNotEmpty() || nowMs < suppressPollsUntilMs
    }

    /**
     * Overlay any queued/in-flight user edits onto the last real ThermostatStatus so the UI
     * never snaps back while waiting for debounce or hardware acknowledgement.
     */
    fun applyOptimisticOverlay(base: ThermostatStatus?): ThermostatStatus? {
        if (base == null) return null
        val snapshot: Map<Int, Map<String, Any>> = synchronized(lock) {
            if (pendingByZone.isEmpty()) return base
            pendingByZone.mapValues { (_, v) -> v.toMap() }
        }
        var updatedSystemPower = base.systemPower
        var updatedAway = base.awayMode
        var updatedSchedule = base.scheduleEnabled
        val updatedZones = base.zones.toMutableMap()

        for ((zoneId, changes) in snapshot) {
            (changes["power"] as? Number)?.let { updatedSystemPower = it.toInt() != 0 }
            (changes["hA"] as? Number)?.let { updatedAway = it.toInt() != 0 }
            (changes["Schedule"] as? Number)?.let { updatedSchedule = it.toInt() != 0 }

            val z = updatedZones[zoneId] ?: continue
            updatedZones[zoneId] = z.copy(
                modeNum = (changes["mode"] as? Number)?.toInt() ?: z.modeNum,
                coolSp = (changes["cool_sp"] as? Number)?.toInt() ?: z.coolSp,
                heatSp = (changes["heat_sp"] as? Number)?.toInt() ?: z.heatSp,
                drySp = (changes["dry_sp"] as? Number)?.toInt() ?: z.drySp,
                autoCoolSp = (changes["autoCool_sp"] as? Number)?.toInt() ?: z.autoCoolSp,
                autoHeatSp = (changes["autoHeat_sp"] as? Number)?.toInt() ?: z.autoHeatSp,
                fanOnlyRaw = (changes["fanOnly"] as? Number)?.toInt() ?: z.fanOnlyRaw,
                coolFanRaw = (changes["coolFan"] as? Number)?.toInt() ?: z.coolFanRaw,
                eleFanRaw = (changes["eleFan"] as? Number)?.toInt() ?: z.eleFanRaw,
                autoFanRaw = (changes["autoFan"] as? Number)?.toInt() ?: z.autoFanRaw,
                gasFanRaw = (changes["gasFan"] as? Number)?.toInt() ?: z.gasFanRaw,
            )
        }

        return base.copy(
            systemPower = updatedSystemPower,
            awayMode = updatedAway,
            scheduleEnabled = updatedSchedule,
            zones = updatedZones,
        )
    }

    suspend fun flushNow() {
        synchronized(lock) {
            flushJob?.cancel()
            flushJob = null
        }
        flushAll()
    }

    private suspend fun flushAll() {
        val batches: List<Pair<Int, Map<String, Any>>> = synchronized(lock) {
            if (pendingByZone.isEmpty()) return
            val copy = pendingByZone.map { (z, m) -> z to m.toMap() }
            pendingByZone.clear()
            suppressPollsUntilMs = clockMs() + settleSuppressionMs
            copy
        }
        try {
            for ((zoneId, changes) in batches) {
                val json = EasyTouchCodec.buildChange(zone = zoneId, changes = changes)
                onDispatch(zoneId, changes, json)
            }
        } finally {
            synchronized(lock) {
                if (pendingByZone.isEmpty()) {
                    _isSyncing.value = false
                }
            }
        }
    }

    fun cancelAll() {
        synchronized(lock) {
            flushJob?.cancel()
            flushJob = null
            pendingByZone.clear()
            suppressPollsUntilMs = 0L
            _isSyncing.value = false
        }
    }
}
