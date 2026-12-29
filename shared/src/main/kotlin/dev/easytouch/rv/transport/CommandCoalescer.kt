package dev.easytouch.rv.transport

import dev.easytouch.rv.protocol.EasyTouchCodec
import dev.easytouch.rv.protocol.ThermostatStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Coalesces rapid user adjustments (+/- taps, mode flips, fan changes) into one batched
 * Change JSON payload, applies an immediate optimistic UI overlay so controls feel instant,
 * and suppresses stale in-flight status polls for a short settle window post-write.
 *
 * Concurrency model:
 * - A cancellable [debounceJob] only delays for [debounceMs] and never cancels an active write.
 * - A single serialized [drainJob] + [dispatchMutex] drains [pendingByZone] one zone at a time
 *   until empty, tracking active dispatches in [inFlightByZone] so optimistic overlays,
 *   stale-poll suppression, and [isSyncing] remain accurate throughout in-flight I/O.
 */
class CommandCoalescer(
    private val scope: CoroutineScope,
    private val debounceMs: Long = 650L,
    private val settleSuppressionMs: Long = 2_500L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onDispatch: suspend (zoneId: Int, changes: Map<String, Any>, json: String) -> Boolean,
) {
    private val lock = Any()
    private val dispatchMutex = Mutex()
    private val pendingByZone = linkedMapOf<Int, MutableMap<String, Any>>()
    private val inFlightByZone = linkedMapOf<Int, Map<String, Any>>()
    private var debounceJob: Job? = null
    private var debounceSeq: Long = 0L
    private var drainJob: Job? = null
    private var drainRunning: Boolean = false
    private var generation: Long = 0L
    private var suppressPollsUntilMs: Long = 0L

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    /**
     * Queue one or more zone changes (e.g. "cool_sp" to 72). Later values for the same key
     * supersede earlier ones before the debounce window fires. Never cancels an in-flight
     * [onDispatch] call.
     */
    fun enqueue(zoneId: Int, changes: Map<String, Any>, immediate: Boolean = false) {
        if (changes.isEmpty()) return
        synchronized(lock) {
            val map = pendingByZone.getOrPut(zoneId) { linkedMapOf() }
            map.putAll(changes)
            _isSyncing.value = true
            debounceJob?.cancel()
            if (immediate || debounceMs <= 0L) {
                debounceJob = null
                debounceSeq++
                ensureDrainRunningLocked()
            } else {
                val myGen = generation
                val mySeq = ++debounceSeq
                debounceJob = scope.launch {
                    delay(debounceMs)
                    synchronized(lock) {
                        if (generation == myGen && debounceSeq == mySeq) {
                            debounceJob = null
                            ensureDrainRunningLocked()
                        }
                    }
                }
            }
        }
    }

    fun shouldIgnoreStaleStatus(nowMs: Long = clockMs()): Boolean = synchronized(lock) {
        pendingByZone.isNotEmpty() || inFlightByZone.isNotEmpty() || nowMs < suppressPollsUntilMs
    }

    /**
     * Overlay any in-flight and queued user edits onto the last real ThermostatStatus so the UI
     * never snaps back while waiting for debounce, in-flight I/O, or hardware acknowledgement.
     */
    fun applyOptimisticOverlay(base: ThermostatStatus?): ThermostatStatus? {
        if (base == null) return null
        val snapshot: Map<Int, Map<String, Any>> = synchronized(lock) {
            if (inFlightByZone.isEmpty() && pendingByZone.isEmpty()) return base
            val merged = linkedMapOf<Int, MutableMap<String, Any>>()
            for ((z, m) in inFlightByZone) {
                merged.getOrPut(z) { linkedMapOf() }.putAll(m)
            }
            for ((z, m) in pendingByZone) {
                merged.getOrPut(z) { linkedMapOf() }.putAll(m)
            }
            merged.mapValues { (_, v) -> v.toMap() }
        }
        var updatedSystemPower = base.systemPower
        var updatedAway = base.awayMode
        var updatedSchedule = base.scheduleEnabled
        var updatedPush = base.pushEnabled
        var updatedAlertUpper = base.alertUpperF
        var updatedAlertLower = base.alertLowerF
        val updatedZones = base.zones.toMutableMap()

        for ((zoneId, changes) in snapshot) {
            changes["power"]?.asBoolOrNull()?.let { updatedSystemPower = it }
            changes["hA"]?.asBoolOrNull()?.let { updatedAway = it }
            changes["Schedule"]?.asBoolOrNull()?.let { updatedSchedule = it }
            changes["push"]?.asBoolOrNull()?.let { updatedPush = it }
            changes["alertUL"]?.asIntOrNull()?.let { updatedAlertUpper = it }
            changes["alertLL"]?.asIntOrNull()?.let { updatedAlertLower = it }

            val z = updatedZones[zoneId] ?: continue
            updatedZones[zoneId] = z.copy(
                modeNum = changes["mode"]?.asIntOrNull() ?: z.modeNum,
                coolSp = changes["cool_sp"]?.asIntOrNull() ?: z.coolSp,
                heatSp = changes["heat_sp"]?.asIntOrNull() ?: z.heatSp,
                drySp = changes["dry_sp"]?.asIntOrNull() ?: z.drySp,
                autoCoolSp = changes["autoCool_sp"]?.asIntOrNull() ?: z.autoCoolSp,
                autoHeatSp = changes["autoHeat_sp"]?.asIntOrNull() ?: z.autoHeatSp,
                fanOnlyRaw = changes["fanOnly"]?.asIntOrNull() ?: z.fanOnlyRaw,
                coolFanRaw = changes["coolFan"]?.asIntOrNull() ?: z.coolFanRaw,
                eleFanRaw = changes["eleFan"]?.asIntOrNull() ?: z.eleFanRaw,
                autoFanRaw = changes["autoFan"]?.asIntOrNull() ?: z.autoFanRaw,
                gasFanRaw = changes["gasFan"]?.asIntOrNull() ?: z.gasFanRaw,
            )
        }

        return base.copy(
            systemPower = updatedSystemPower,
            awayMode = updatedAway,
            scheduleEnabled = updatedSchedule,
            pushEnabled = updatedPush,
            alertUpperF = updatedAlertUpper,
            alertLowerF = updatedAlertLower,
            zones = updatedZones,
        )
    }

    suspend fun flushNow() {
        val gen = synchronized(lock) {
            debounceJob?.cancel()
            debounceJob = null
            debounceSeq++
            generation
        }
        drainPending(gen)
    }

    private fun ensureDrainRunningLocked() {
        if (drainRunning || pendingByZone.isEmpty() || debounceJob?.isActive == true) return
        drainRunning = true
        val gen = generation
        drainJob = scope.launch {
            try {
                drainPending(gen)
            } finally {
                synchronized(lock) {
                    if (generation == gen) {
                        drainRunning = false
                        drainJob = null
                        if (pendingByZone.isNotEmpty() && debounceJob?.isActive != true) {
                            ensureDrainRunningLocked()
                        } else {
                            _isSyncing.value = pendingByZone.isNotEmpty() || inFlightByZone.isNotEmpty()
                        }
                    }
                }
            }
        }
    }

    private suspend fun drainPending(expectedGen: Long) {
        dispatchMutex.withLock {
            while (true) {
                val next: Pair<Int, Map<String, Any>>? = synchronized(lock) {
                    if (generation != expectedGen || debounceJob?.isActive == true) {
                        null
                    } else {
                        val iter = pendingByZone.entries.iterator()
                        if (!iter.hasNext()) {
                            if (inFlightByZone.isEmpty()) _isSyncing.value = false
                            null
                        } else {
                            val entry = iter.next()
                            val zoneId = entry.key
                            val changes = entry.value.toMap()
                            iter.remove()
                            inFlightByZone[zoneId] = changes
                            _isSyncing.value = true
                            zoneId to changes
                        }
                    }
                }
                if (next == null) break

                val (zoneId, changes) = next
                val json = EasyTouchCodec.buildChange(zone = zoneId, changes = changes)
                var succeeded = false
                try {
                    succeeded = onDispatch(zoneId, changes, json)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    succeeded = false
                } finally {
                    synchronized(lock) {
                        if (generation == expectedGen) {
                            inFlightByZone.remove(zoneId)
                            suppressPollsUntilMs = if (succeeded) {
                                clockMs() + settleSuppressionMs
                            } else {
                                0L
                            }
                            if (pendingByZone.isEmpty() && inFlightByZone.isEmpty()) {
                                _isSyncing.value = false
                            }
                        }
                    }
                }
            }
        }
    }

    fun cancelAll() {
        synchronized(lock) {
            generation++
            debounceSeq++
            debounceJob?.cancel()
            debounceJob = null
            drainJob?.cancel()
            drainJob = null
            drainRunning = false
            pendingByZone.clear()
            inFlightByZone.clear()
            suppressPollsUntilMs = 0L
            _isSyncing.value = false
        }
    }

    private fun Any.asIntOrNull(): Int? = when (this) {
        is Number -> this.toInt()
        is Boolean -> if (this) 1 else 0
        else -> null
    }

    private fun Any.asBoolOrNull(): Boolean? = when (this) {
        is Boolean -> this
        is Number -> this.toInt() != 0
        else -> null
    }
}
