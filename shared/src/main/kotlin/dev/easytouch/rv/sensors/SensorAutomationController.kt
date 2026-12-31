package dev.easytouch.rv.sensors

import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.EasyTouchMode
import dev.easytouch.rv.protocol.FanEncoding
import dev.easytouch.rv.protocol.ModeCategory
import dev.easytouch.rv.protocol.ThermostatStatus
import dev.easytouch.rv.protocol.ZoneConfig
import dev.easytouch.rv.protocol.ZoneStatus
import kotlin.math.abs

/**
 * Closed-loop sensor-to-HVAC automation engine allowing passive BLE sensors (CO₂, Radon,
 * Humidity, Dew Point, Temp) to drive EasyTouch RV system states beyond temperature control —
 * such as proportionally ramping the roof A/C blower from Low -> Medium -> High as CO₂ climbs
 * toward the warning level, activating dehumidification on high humidity, or forcing protective
 * HVAC modes, with anti-hunt hysteresis, multi-rule arbitration, manual override snoozing,
 * and automatic restoration of each zone's exact prior mode & fan settings once levels clear.
 */
class SensorAutomationController(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class RuleRuntime(
        var active: Boolean = false,
        var activatedAtMs: Long = 0L,
        var currentSpeed: Int = 0,
        var lastSpeedChangeMs: Long = 0L,
        var snoozedUntilMs: Long = 0L,
    )

    private data class ZoneBaseline(
        val prevModeNum: Int,
        val prevFanOnlyRaw: Int,
        val prevCoolFanRaw: Int,
        val prevAutoFanRaw: Int,
        val prevGasFanRaw: Int,
        val prevEleFanRaw: Int,
        val prevCoolSp: Int,
        val prevHeatSp: Int,
        val prevDrySp: Int,
        val capturedAtMs: Long,
        var modifiedMode: Boolean = false,
        var modifiedFan: Boolean = false,
        var modifiedSetpointKeys: MutableSet<String> = mutableSetOf(),
        var restoreOnClear: Boolean = true,
    )

    private data class PendingRestore(
        val zoneId: Int,
        val changes: Map<String, Any>,
        val expectedModeNum: Int?,
        val expectedFanKey: String?,
        val expectedFanRaw: Int?,
        var dispatchedAtMs: Long,
        var attempts: Int = 1,
    )

    private data class ZoneDemand(
        val rule: SensorAutomationRule,
        val desiredSpeed: Int, // 1..maxSpeeds for variable fan rules, 0 otherwise
        val value: Double,
    )

    private val lock = Any()
    private val runtimeByRule = mutableMapOf<String, RuleRuntime>()
    private val baselineByZone = mutableMapOf<Int, ZoneBaseline>()
    private val activeRulesByZone = mutableMapOf<Int, Set<String>>()
    private val pendingRestoreByZone = mutableMapOf<Int, PendingRestore>()
    private val lastCommandMsByZone = mutableMapOf<Int, Long>()
    private var warmupStartMs: Long? = null

    fun markWarmupStart() = synchronized(lock) {
        warmupStartMs = clockMs()
    }

    fun snoozeRule(ruleId: String, minutes: Int = 15) = synchronized(lock) {
        val now = clockMs()
        val rt = runtimeByRule.getOrPut(ruleId) { RuleRuntime() }
        rt.snoozedUntilMs = now + minutes.coerceIn(1, 240) * 60_000L
        rt.active = false
        rt.currentSpeed = 0
    }

    fun resumeRule(ruleId: String) = synchronized(lock) {
        runtimeByRule[ruleId]?.snoozedUntilMs = 0L
    }

    /**
     * Called when the user explicitly modifies mode or fan controls on [zoneId].
     * Automatically snoozes active automation rules affecting that zone so the app never
     * fights a deliberate user tap, and discards the saved baseline for [zoneId] so the
     * user's new setting is preserved.
     *
     * @return names of rules that were auto-snoozed (for optional snackbar feedback).
     */
    fun notifyUserManualOverride(
        zoneId: Int,
        changedKeys: Set<String>,
        rules: List<SensorAutomationRule>,
        snoozeMinutes: Int = 15,
    ): List<String> = synchronized(lock) {
        val relevant = changedKeys.any { it in MANUAL_OVERRIDE_KEYS }
        if (!relevant) return emptyList()

        // Cancel any pending restore on this zone since the user explicitly took over
        pendingRestoreByZone.remove(zoneId)

        val holdingIds = activeRulesByZone[zoneId].orEmpty()
        if (holdingIds.isEmpty()) {
            baselineByZone.remove(zoneId)
            return emptyList()
        }

        val now = clockMs()
        val snoozeUntil = now + snoozeMinutes.coerceIn(1, 240) * 60_000L
        val snoozedNames = mutableListOf<String>()
        val rulesById = rules.associateBy { it.id }

        for (ruleId in holdingIds) {
            val rt = runtimeByRule.getOrPut(ruleId) { RuleRuntime() }
            rt.snoozedUntilMs = snoozeUntil
            rt.active = false
            rt.currentSpeed = 0
            rulesById[ruleId]?.let { snoozedNames += it.name }
        }
        // User explicitly picked their desired mode/fan; do not overwrite it with an older baseline
        baselineByZone.remove(zoneId)
        activeRulesByZone.remove(zoneId)
        return snoozedNames
    }

    /**
     * Builds immediate restore commands for every zone currently held by automation
     * (used on Polite BLE Release, MOB yield, or disconnect cleanup).
     */
    fun buildDisconnectRestoreChanges(
        status: ThermostatStatus,
        zoneConfigs: Map<Int, ZoneConfig>,
        modelPrefix: String,
    ): Map<Int, Map<String, Any>> = synchronized(lock) {
        val result = linkedMapOf<Int, Map<String, Any>>()
        for ((zoneId, baseline) in baselineByZone.toMap()) {
            if (!baseline.restoreOnClear) continue
            val zone = status.zones[zoneId] ?: continue
            val zCfg = zoneConfigs[zoneId]?.takeIf { it.isValid }
                ?: ZoneConfig.fallbackFor(zoneId, modelPrefix)
            val restore = buildRestoreChangesForZone(zone, baseline, zCfg, modelPrefix)
            if (restore.isNotEmpty()) {
                result[zoneId] = restore
            }
        }
        baselineByZone.clear()
        activeRulesByZone.clear()
        pendingRestoreByZone.clear()
        runtimeByRule.values.forEach {
            it.active = false
            it.currentSpeed = 0
        }
        return result
    }

    fun evaluate(
        status: ThermostatStatus,
        zoneConfigs: Map<Int, ZoneConfig>,
        modelPrefix: String,
        rules: List<SensorAutomationRule>,
        assignedSensors: List<AssignedBtSensor>,
        readingsByMac: Map<String, BtSensorReading>,
        staleTimeoutMs: Long = 5 * 60_000L,
        useCelsius: Boolean = false,
        radonUsePciL: Boolean = true,
        isThermostatConnected: Boolean = true,
        activeConnectionStartedAtMs: Long? = null,
    ): SensorAutomationOutput = synchronized(lock) {
        val now = clockMs()
        val activeRuleIdSet = rules.map { it.id }.toSet()
        runtimeByRule.keys.retainAll(activeRuleIdSet)

        val connectionElapsedMs = activeConnectionStartedAtMs?.let { (now - it).coerceAtLeast(0L) }
        val inWarmup = !isThermostatConnected ||
            (connectionElapsedMs != null && connectionElapsedMs < staleTimeoutMs) ||
            (activeConnectionStartedAtMs == null && warmupStartMs != null && (now - warmupStartMs!!) in 0L until STARTUP_WARMUP_GRACE_MS)
        val availableZoneIds = status.sortedZoneIds
        val demandsByZone = linkedMapOf<Int, MutableList<ZoneDemand>>()
        val ruleStatuses = mutableListOf<SensorAutomationRuleStatus>()

        for (rule in rules) {
            val rt = runtimeByRule.getOrPut(rule.id) { RuleRuntime() }

            if (!rule.enabled) {
                rt.active = false
                rt.currentSpeed = 0
                ruleStatuses += SensorAutomationRuleStatus(
                    ruleId = rule.id,
                    ruleName = rule.name,
                    state = AutomationRuleState.DISABLED,
                    metric = rule.metric,
                    summary = "Disabled",
                )
                continue
            }

            if (rt.snoozedUntilMs > now) {
                val remSec = ((rt.snoozedUntilMs - now) / 1_000L).coerceAtLeast(1L)
                val remMin = ((remSec + 59L) / 60L).coerceAtLeast(1L)
                rt.active = false
                rt.currentSpeed = 0
                ruleStatuses += SensorAutomationRuleStatus(
                    ruleId = rule.id,
                    ruleName = rule.name,
                    state = AutomationRuleState.SNOOZED,
                    metric = rule.metric,
                    snoozeRemainingSec = remSec,
                    summary = "Paused (${remMin}m left)",
                )
                continue
            }

            if (status.systemPower == false && !rule.allowPowerOnSystem) {
                rt.active = false
                rt.currentSpeed = 0
                ruleStatuses += SensorAutomationRuleStatus(
                    ruleId = rule.id,
                    ruleName = rule.name,
                    state = AutomationRuleState.PAUSED_SYSTEM_OFF,
                    metric = rule.metric,
                    summary = "Paused · System Power is Off",
                )
                continue
            }

            val targetZones = if (rule.targetZoneIds.isEmpty()) {
                availableZoneIds
            } else {
                rule.targetZoneIds.filter { it in status.zones }
            }

            val readingValue = resolveRuleMetricValue(
                rule = rule,
                targetZones = targetZones,
                assignedSensors = assignedSensors,
                readingsByMac = readingsByMac,
                nowMs = now,
                staleTimeoutMs = staleTimeoutMs,
            )

            if (readingValue == null) {
                if (inWarmup) {
                    if (!isThermostatConnected) {
                        rt.active = false
                        rt.currentSpeed = 0
                    }
                    ruleStatuses += SensorAutomationRuleStatus(
                        ruleId = rule.id,
                        ruleName = rule.name,
                        state = AutomationRuleState.WARMING_UP,
                        metric = rule.metric,
                        summary = if (!isThermostatConnected) {
                            "Waiting for thermostat link…"
                        } else {
                            "Waiting for BT sensor beacon…"
                        },
                    )
                } else {
                    rt.active = false
                    rt.currentSpeed = 0
                    ruleStatuses += SensorAutomationRuleStatus(
                        ruleId = rule.id,
                        ruleName = rule.name,
                        state = AutomationRuleState.NO_SENSOR,
                        metric = rule.metric,
                        summary = "No fresh ${rule.metric.label} sensor reading",
                    )
                }
                continue
            }

            // Evaluate activation / clearance hysteresis
            val triggeredNow = isBeyondStart(rule, readingValue)
            val clearedNow = isCleared(rule, readingValue)
            val minRunMs = rule.minRunSeconds.coerceIn(0, 1800) * 1_000L

            if (!rt.active) {
                if (triggeredNow) {
                    rt.active = true
                    rt.activatedAtMs = now
                    rt.lastSpeedChangeMs = now
                }
            } else {
                if (clearedNow && (now - rt.activatedAtMs) >= minRunMs) {
                    rt.active = false
                    rt.currentSpeed = 0
                }
            }

            val valStr = rule.formatValue(readingValue, useCelsius, radonUsePciL)
            val startStr = rule.formatValue(rule.startThreshold, useCelsius, radonUsePciL)

            if (!rt.active) {
                ruleStatuses += SensorAutomationRuleStatus(
                    ruleId = rule.id,
                    ruleName = rule.name,
                    state = AutomationRuleState.MONITORING,
                    metric = rule.metric,
                    currentValue = readingValue,
                    summary = "${rule.metric.label} $valStr · triggers ${if (rule.metric.isLowerTriggered) "≤" else "≥"} $startStr",
                )
                continue
            }

            // Compute variable speed (using highest available discrete fan speeds across target zones for display)
            val isVariableFan = rule.action == AutomationActionType.VARIABLE_FAN ||
                rule.action == AutomationActionType.FAN_ONLY_VENT
            val displayMaxSpeeds = targetZones.maxOfOrNull { zId ->
                val z = status.zones[zId]
                val zCfg = zoneConfigs[zId]?.takeIf { it.isValid }
                    ?: ZoneConfig.fallbackFor(zId, modelPrefix)
                maxDiscreteSpeedsForZone(z, zCfg, modelPrefix, rule.action)
            }?.coerceAtLeast(1) ?: 3

            val chosenSpeed = if (isVariableFan) {
                val rawSpeed = computeVariableSpeed(rule, readingValue, displayMaxSpeeds)
                applyStepDownDwell(
                    rule = rule,
                    rt = rt,
                    value = readingValue,
                    rawSpeed = rawSpeed,
                    maxSpeeds = displayMaxSpeeds,
                    nowMs = now,
                )
            } else {
                0
            }

            for (zId in targetZones) {
                demandsByZone.getOrPut(zId) { mutableListOf() } += ZoneDemand(
                    rule = rule,
                    desiredSpeed = chosenSpeed,
                    value = readingValue,
                )
            }

            val fanLabel = if (isVariableFan && chosenSpeed > 0) {
                FanEncoding.speedLabel(chosenSpeed, displayMaxSpeeds)
            } else null

            val actionDesc = when (rule.action) {
                AutomationActionType.VARIABLE_FAN -> "${fanLabel ?: "On"} Fan"
                AutomationActionType.FAN_ONLY_VENT -> "Fan-Only (${fanLabel ?: "On"})"
                AutomationActionType.DEHUMIDIFY -> "Dehumidify"
                AutomationActionType.FORCE_MODE -> {
                    val m = rule.forceModeCode?.let(EasyTouchMode::fromCode)?.shortName ?: "Mode"
                    if (rule.forceSetpointF != null) "$m ${rule.forceSetpointF}°F" else m
                }
            }

            ruleStatuses += SensorAutomationRuleStatus(
                ruleId = rule.id,
                ruleName = rule.name,
                state = AutomationRuleState.ACTIVE,
                metric = rule.metric,
                currentValue = readingValue,
                activeFanSpeed = if (isVariableFan) chosenSpeed else null,
                activeFanLabel = fanLabel,
                affectedZoneIds = targetZones,
                summary = "${rule.metric.label} $valStr → $actionDesc",
            )
        }

        // Arbitrate per-zone commands, manage baselines, and restore zones whose rules cleared!
        val changesByZone = linkedMapOf<Int, Map<String, Any>>()
        val zoneLocks = linkedMapOf<Int, ZoneAutomationLock>()

        for (zoneId in availableZoneIds) {
            val zone = status.zones[zoneId] ?: continue
            val zCfg = zoneConfigs[zoneId]?.takeIf { it.isValid }
                ?: ZoneConfig.fallbackFor(zoneId, modelPrefix)
            val zoneDemands = demandsByZone[zoneId].orEmpty()

            if (zoneDemands.isEmpty()) {
                activeRulesByZone.remove(zoneId)
                // If this zone previously had an automation baseline, restore it now!
                val baseline = baselineByZone.remove(zoneId)
                if (baseline != null && baseline.restoreOnClear) {
                    val restore = buildRestoreChangesForZone(zone, baseline, zCfg, modelPrefix)
                    if (restore.isNotEmpty()) {
                        changesByZone[zoneId] = restore
                        lastCommandMsByZone[zoneId] = now
                        val fanKey = restore.keys.firstOrNull { it in FAN_KEYS }
                        pendingRestoreByZone[zoneId] = PendingRestore(
                            zoneId = zoneId,
                            changes = restore,
                            expectedModeNum = restore["mode"] as? Int,
                            expectedFanKey = fanKey,
                            expectedFanRaw = fanKey?.let { restore[it] as? Int },
                            dispatchedAtMs = now,
                        )
                    }
                } else {
                    // Retry-safe restore check if a prior restore write was dropped on BLE
                    val pr = pendingRestoreByZone[zoneId]
                    if (pr != null) {
                        val confirmed = isPendingRestoreConfirmed(zone, pr)
                        if (confirmed || status.systemPower == false) {
                            pendingRestoreByZone.remove(zoneId)
                        } else if ((now - pr.dispatchedAtMs) >= RESTORE_RETRY_INTERVAL_MS) {
                            if (pr.attempts < MAX_RESTORE_ATTEMPTS) {
                                pr.attempts++
                                pr.dispatchedAtMs = now
                                changesByZone[zoneId] = pr.changes
                                lastCommandMsByZone[zoneId] = now
                            } else {
                                pendingRestoreByZone.remove(zoneId)
                            }
                        }
                    }
                }
                continue
            }

            // Zone has one or more active demands: cancel any pending restore & capture baseline once!
            pendingRestoreByZone.remove(zoneId)
            val baseline = baselineByZone.getOrPut(zoneId) {
                ZoneBaseline(
                    prevModeNum = if (zone.modeNum == EasyTouchMode.ZONE_OFF.code) {
                        EasyTouchMode.OFF.code
                    } else {
                        zone.modeNum
                    },
                    prevFanOnlyRaw = zone.fanOnlyRaw,
                    prevCoolFanRaw = zone.coolFanRaw,
                    prevAutoFanRaw = zone.autoFanRaw,
                    prevGasFanRaw = zone.gasFanRaw,
                    prevEleFanRaw = zone.eleFanRaw,
                    prevCoolSp = zone.coolSp,
                    prevHeatSp = zone.heatSp,
                    prevDrySp = zone.drySp,
                    capturedAtMs = now,
                    restoreOnClear = zoneDemands.any { it.rule.restoreOnClear },
                )
            }
            if (zoneDemands.any { it.rule.restoreOnClear }) {
                baseline.restoreOnClear = true
            }

            activeRulesByZone[zoneId] = zoneDemands.map { it.rule.id }.toSet()

            // Determine winning action with strict priority:
            // FORCE_MODE (4) > DEHUMIDIFY (3) > FAN_ONLY_VENT (2) > VARIABLE_FAN (1)
            val topDemand = zoneDemands.maxByOrNull { actionPriority(it.rule.action) }!!
            val anyAllowPowerOn = zoneDemands.any { it.rule.allowPowerOnSystem }
            val anyAllowWakeOff = zoneDemands.any { it.rule.allowWakeOffZone }
            val maxVariableSpeed = zoneDemands
                .filter { it.rule.action == AutomationActionType.VARIABLE_FAN || it.rule.action == AutomationActionType.FAN_ONLY_VENT }
                .maxOfOrNull { it.desiredSpeed } ?: 1

            val desiredChanges = linkedMapOf<String, Any>()
            var ownsMode = false
            var ownsFan = false

            when (topDemand.rule.action) {
                AutomationActionType.FORCE_MODE -> {
                    val reqMode = topDemand.rule.forceModeCode
                    if (reqMode != null && (reqMode == EasyTouchMode.OFF.code || reqMode in zCfg.availableModes)) {
                        ownsMode = true
                        if (zone.modeNum != reqMode && !(reqMode == EasyTouchMode.OFF.code && zone.modeNum == EasyTouchMode.ZONE_OFF.code)) {
                            desiredChanges["mode"] = reqMode
                            baseline.modifiedMode = true
                        }
                        val sp = topDemand.rule.forceSetpointF
                        if (sp != null) {
                            when (EasyTouchMode.fromCode(reqMode)?.category) {
                                ModeCategory.COOL -> {
                                    val clamped = sp.coerceIn(minOf(zCfg.minCoolF, zCfg.maxCoolF), maxOf(zCfg.minCoolF, zCfg.maxCoolF))
                                    if (zone.coolSp != clamped) {
                                        desiredChanges["cool_sp"] = clamped
                                        baseline.modifiedSetpointKeys += "cool_sp"
                                    }
                                }
                                ModeCategory.HEAT -> {
                                    val clamped = sp.coerceIn(minOf(zCfg.minHeatF, zCfg.maxHeatF), maxOf(zCfg.minHeatF, zCfg.maxHeatF))
                                    if (zone.heatSp != clamped) {
                                        desiredChanges["heat_sp"] = clamped
                                        baseline.modifiedSetpointKeys += "heat_sp"
                                    }
                                }
                                ModeCategory.DRY -> {
                                    val clamped = sp.coerceIn(minOf(zCfg.minCoolF, zCfg.maxCoolF), maxOf(zCfg.minCoolF, zCfg.maxCoolF))
                                    if (zone.drySp != clamped) {
                                        desiredChanges["dry_sp"] = clamped
                                        baseline.modifiedSetpointKeys += "dry_sp"
                                    }
                                }
                                else -> Unit
                            }
                        }
                    }
                }

                AutomationActionType.DEHUMIDIFY -> {
                    val isZoneOff = zone.modeNum == EasyTouchMode.OFF.code || zone.modeNum == EasyTouchMode.ZONE_OFF.code
                    if (!isZoneOff || anyAllowWakeOff) {
                        if (EasyTouchMode.DRY.code in zCfg.availableModes) {
                            ownsMode = true
                            if (zone.modeNum != EasyTouchMode.DRY.code) {
                                desiredChanges["mode"] = EasyTouchMode.DRY.code
                                baseline.modifiedMode = true
                            }
                        } else if (EasyTouchMode.COOL.code in zCfg.availableModes) {
                            // Roof unit lacks Dry mode (e.g. Dometic CCC2 EasyTouch 350):
                            // Use Cool + Low fan for maximum latent moisture removal!
                            ownsMode = true
                            ownsFan = true
                            if (zone.modeNum != EasyTouchMode.COOL.code) {
                                desiredChanges["mode"] = EasyTouchMode.COOL.code
                                baseline.modifiedMode = true
                            }
                            val coolFa = zCfg.faForMode(EasyTouchMode.COOL.code, modelPrefix)
                            val lowRaw = pickLowestActiveFanRaw(coolFa, preferCycled = true)
                            if (lowRaw != null && FanEncoding.sanitizeForWrite(zone.coolFanRaw) != lowRaw) {
                                desiredChanges["coolFan"] = lowRaw
                                baseline.modifiedFan = true
                            }
                        }
                    }
                }

                AutomationActionType.FAN_ONLY_VENT -> {
                    val isZoneOff = zone.modeNum == EasyTouchMode.OFF.code || zone.modeNum == EasyTouchMode.ZONE_OFF.code
                    if ((!isZoneOff || anyAllowWakeOff) && EasyTouchMode.FAN_ONLY.code in zCfg.availableModes) {
                        ownsMode = true
                        ownsFan = true
                        val fanOnlyFa = zCfg.faForMode(EasyTouchMode.FAN_ONLY.code, modelPrefix)
                        val maxSp = (fanOnlyFa and FanEncoding.SPEED_MASK).coerceAtLeast(1)
                        val clampedSp = maxVariableSpeed.coerceIn(1, maxSp)
                        val targetRaw = FanEncoding.sanitizeForWrite(clampedSp)
                        if (zone.modeNum != EasyTouchMode.FAN_ONLY.code) {
                            desiredChanges["mode"] = EasyTouchMode.FAN_ONLY.code
                            baseline.modifiedMode = true
                        }
                        if (FanEncoding.sanitizeForWrite(zone.fanOnlyRaw) != targetRaw) {
                            desiredChanges["fanOnly"] = targetRaw
                            baseline.modifiedFan = true
                        }
                    }
                }

                AutomationActionType.VARIABLE_FAN -> {
                    val isZoneOff = zone.modeNum == EasyTouchMode.OFF.code || zone.modeNum == EasyTouchMode.ZONE_OFF.code
                    val curFanKey = FanEncoding.fanChangeKeyForMode(zone.modeNum, modelPrefix)
                    val curFa = zCfg.faForMode(zone.modeNum, modelPrefix)
                    val curOpts = FanEncoding.availableOptions(curFa)
                    val curMaxSp = (curFa and FanEncoding.SPEED_MASK).coerceAtLeast(1)
                    val curSupportsContinuous = curFanKey != null &&
                        curOpts.any { (it.rawValue and FanEncoding.SPEED_MASK) > 0 && !it.isCycled && !it.isAuto }

                    if (!isZoneOff && curSupportsContinuous) {
                        // Preserve current Cool/Heat/Auto/Fan-Only mode and ramp continuous manual fan!
                        ownsFan = true
                        val clampedSp = maxVariableSpeed.coerceIn(1, curMaxSp)
                        val targetRaw = FanEncoding.sanitizeForWrite(clampedSp)
                        val currentRaw = FanEncoding.fanStatusValueForMode(zone, modelPrefix)
                            ?.let(FanEncoding::sanitizeForWrite)
                        // Never downgrade if the user is already running a higher continuous manual fan speed!
                        val currentIsHigherManual = currentRaw != null &&
                            !baseline.modifiedFan &&
                            (currentRaw and FanEncoding.FAN_CYCLED) == 0 &&
                            (currentRaw and FanEncoding.FAN_AUTO) == 0 &&
                            (currentRaw and FanEncoding.SPEED_MASK) > clampedSp

                        if (!currentIsHigherManual && currentRaw != targetRaw) {
                            val fanChanges = FanEncoding.buildFanChanges(zone.modeNum, zCfg, modelPrefix, targetRaw)
                            desiredChanges.putAll(fanChanges)
                            baseline.modifiedFan = true
                        }
                    } else if ((!isZoneOff || anyAllowWakeOff) && EasyTouchMode.FAN_ONLY.code in zCfg.availableModes) {
                        // Zone is Off (or in Dry mode without a fan register): wake into Fan-Only!
                        ownsMode = true
                        ownsFan = true
                        val fanOnlyFa = zCfg.faForMode(EasyTouchMode.FAN_ONLY.code, modelPrefix)
                        val maxSp = (fanOnlyFa and FanEncoding.SPEED_MASK).coerceAtLeast(1)
                        val clampedSp = maxVariableSpeed.coerceIn(1, maxSp)
                        val targetRaw = FanEncoding.sanitizeForWrite(clampedSp)
                        if (zone.modeNum != EasyTouchMode.FAN_ONLY.code) {
                            desiredChanges["mode"] = EasyTouchMode.FAN_ONLY.code
                            baseline.modifiedMode = true
                        }
                        if (FanEncoding.sanitizeForWrite(zone.fanOnlyRaw) != targetRaw) {
                            desiredChanges["fanOnly"] = targetRaw
                            baseline.modifiedFan = true
                        }
                    }
                }
            }

            if (desiredChanges.isNotEmpty() && status.systemPower == false && anyAllowPowerOn) {
                desiredChanges["power"] = 1
            }

            val lastCmd = lastCommandMsByZone[zoneId]
            val canSend = lastCmd == null || (now - lastCmd) >= MIN_CMD_INTERVAL_MS
            if (desiredChanges.isNotEmpty() && canSend) {
                changesByZone[zoneId] = desiredChanges
                lastCommandMsByZone[zoneId] = now
            }

            if (ownsMode || ownsFan) {
                val activeNames = zoneDemands.map { it.rule.name }.distinct()
                val summary = zoneDemands.joinToString(" + ") { d ->
                    val v = d.rule.formatValue(d.value, useCelsius, radonUsePciL)
                    if (d.rule.action == AutomationActionType.VARIABLE_FAN || d.rule.action == AutomationActionType.FAN_ONLY_VENT) {
                        val ms = maxDiscreteSpeedsForZone(zone, zCfg, modelPrefix, d.rule.action)
                        "${d.rule.name} ($v → ${FanEncoding.speedLabel(d.desiredSpeed.coerceIn(1, ms), ms)})"
                    } else {
                        "${d.rule.name} ($v → ${d.rule.action.shortLabel})"
                    }
                }
                zoneLocks[zoneId] = ZoneAutomationLock(
                    zoneId = zoneId,
                    ownsMode = ownsMode,
                    ownsFan = ownsFan,
                    activeRuleIds = zoneDemands.map { it.rule.id }.distinct(),
                    activeRuleNames = activeNames,
                    summary = summary,
                )
            }
        }

        return SensorAutomationOutput(
            ruleStatuses = ruleStatuses,
            changesByZone = changesByZone,
            zoneLocks = zoneLocks,
        )
    }

    fun reset() = synchronized(lock) {
        runtimeByRule.clear()
        baselineByZone.clear()
        activeRulesByZone.clear()
        pendingRestoreByZone.clear()
        lastCommandMsByZone.clear()
        warmupStartMs = null
    }

    private fun resolveRuleMetricValue(
        rule: SensorAutomationRule,
        targetZones: List<Int>,
        assignedSensors: List<AssignedBtSensor>,
        readingsByMac: Map<String, BtSensorReading>,
        nowMs: Long,
        staleTimeoutMs: Long,
    ): Double? {
        val eligibleSensors = when (rule.sensorScope) {
            AutomationSensorScope.SPECIFIC_SENSOR -> {
                val mac = rule.sensorMac?.uppercase() ?: return null
                assignedSensors.filter { it.mac.equals(mac, ignoreCase = true) }
            }
            AutomationSensorScope.ZONE_SENSORS -> {
                val zoneSet = targetZones.toSet()
                assignedSensors.filter { it.role == SensorRole.ZONE_CONTROL && it.zoneId != null && it.zoneId in zoneSet }
            }
            AutomationSensorScope.ANY_SENSOR -> {
                // Include indoor sensors (Zone Control + Monitor Only); exclude Exterior unless explicitly picked
                assignedSensors.filter { it.role != SensorRole.EXTERIOR && it.role != SensorRole.UNASSIGNED }
            }
        }

        val values = eligibleSensors.mapNotNull { sensor ->
            val r = readingsByMac[sensor.mac.uppercase()] ?: return@mapNotNull null
            if ((nowMs - r.timestampMs) > staleTimeoutMs || r.smartHomeDisabledHint) return@mapNotNull null
            extractMetricValue(rule.metric, r, sensor.tempOffsetF)
        }
        if (values.isEmpty()) return null
        return if (rule.metric.isLowerTriggered) values.min() else values.max()
    }

    private fun extractMetricValue(
        metric: AutomationMetric,
        reading: BtSensorReading,
        tempOffsetF: Double,
    ): Double? = when (metric) {
        AutomationMetric.CO2_PPM -> reading.co2Ppm?.toDouble()
        AutomationMetric.RADON_BQ_M3 -> reading.radonBqM3?.toDouble()
        AutomationMetric.HUMIDITY_RH -> reading.humidityPercent
        AutomationMetric.DEW_POINT_F -> {
            val t = reading.tempF?.plus(tempOffsetF)
            val rh = reading.humidityPercent
            if (t != null && rh != null) ThermalMath.dewPointF(t, rh) else null
        }
        AutomationMetric.TEMP_HIGH_F,
        AutomationMetric.TEMP_LOW_F,
        -> reading.tempF?.plus(tempOffsetF)
    }

    private fun isBeyondStart(rule: SensorAutomationRule, value: Double): Boolean =
        if (rule.metric.isLowerTriggered) value <= rule.startThreshold
        else value >= rule.startThreshold

    private fun isCleared(rule: SensorAutomationRule, value: Double): Boolean {
        val clear = rule.clearThreshold()
        return if (rule.metric.isLowerTriggered) value >= clear else value <= clear
    }

    /**
     * Maps a sensor reading smoothly from Low (1) at [SensorAutomationRule.startThreshold]
     * up to High ([maxSpeeds]) at [SensorAutomationRule.highThreshold].
     */
    internal fun computeVariableSpeed(
        rule: SensorAutomationRule,
        value: Double,
        maxSpeeds: Int,
    ): Int {
        val maxSp = maxSpeeds.coerceAtLeast(1)
        if (maxSp == 1) return 1
        val span = if (rule.metric.isLowerTriggered) {
            rule.startThreshold - rule.highThreshold
        } else {
            rule.highThreshold - rule.startThreshold
        }
        if (span <= 0.0001) return maxSp
        val progress = if (rule.metric.isLowerTriggered) {
            (rule.startThreshold - value) / span
        } else {
            (value - rule.startThreshold) / span
        }.coerceIn(0.0, 1.0)

        return when {
            maxSp == 2 -> if (progress >= 0.50) 2 else 1
            else -> when {
                progress >= 0.75 -> maxSp
                progress >= 0.35 -> 2
                else -> 1
            }
        }
    }

    private fun applyStepDownDwell(
        rule: SensorAutomationRule,
        rt: RuleRuntime,
        value: Double,
        rawSpeed: Int,
        maxSpeeds: Int,
        nowMs: Long,
    ): Int {
        val prev = rt.currentSpeed
        if (prev <= 0 || rawSpeed >= prev) {
            if (rawSpeed != prev) {
                rt.currentSpeed = rawSpeed
                rt.lastSpeedChangeMs = nowMs
            }
            return rawSpeed
        }

        // Anti-hunt dwell + step-down hysteresis band before stepping fan speed down
        val dwellMs = rule.stepDownDwellSeconds.coerceIn(0, 1800) * 1_000L
        if ((nowMs - rt.lastSpeedChangeMs) < dwellMs) {
            return prev
        }

        // Require reading to retreat past the step boundary by a small hysteresis margin
        val span = abs(rule.highThreshold - rule.startThreshold)
        val stepMargin = maxOf(span * 0.08, rule.clearHysteresis * 0.25)
        val boundaryFraction = when {
            maxSpeeds == 2 && prev == 2 -> 0.50
            maxSpeeds >= 3 && prev >= 3 -> 0.75
            maxSpeeds >= 3 && prev == 2 -> 0.35
            else -> 0.0
        }
        val boundaryVal = if (rule.metric.isLowerTriggered) {
            rule.startThreshold - span * boundaryFraction
        } else {
            rule.startThreshold + span * boundaryFraction
        }
        val retreatedEnough = if (rule.metric.isLowerTriggered) {
            value >= boundaryVal + stepMargin
        } else {
            value <= boundaryVal - stepMargin
        }

        return if (retreatedEnough) {
            rt.currentSpeed = rawSpeed
            rt.lastSpeedChangeMs = nowMs
            rawSpeed
        } else {
            prev
        }
    }

    private fun maxDiscreteSpeedsForZone(
        zone: ZoneStatus?,
        zCfg: ZoneConfig,
        modelPrefix: String,
        action: AutomationActionType,
    ): Int {
        val targetMode = when {
            action == AutomationActionType.FAN_ONLY_VENT -> EasyTouchMode.FAN_ONLY.code
            zone == null || zone.modeNum == EasyTouchMode.OFF.code || zone.modeNum == EasyTouchMode.ZONE_OFF.code || zone.modeNum == EasyTouchMode.DRY.code ->
                EasyTouchMode.FAN_ONLY.code
            else -> zone.modeNum
        }
        val fa = zCfg.faForMode(targetMode, modelPrefix)
        return (fa and FanEncoding.SPEED_MASK).coerceAtLeast(1)
    }

    private fun pickLowestActiveFanRaw(faByte: Int, preferCycled: Boolean): Int? {
        val opts = FanEncoding.availableOptions(faByte)
        if (preferCycled) {
            opts.firstOrNull { it.isCycled && (it.rawValue and FanEncoding.SPEED_MASK) > 0 }?.let { return it.rawValue }
        }
        return opts.firstOrNull { !it.isAuto && (it.rawValue and FanEncoding.SPEED_MASK) > 0 }?.rawValue
    }

    private fun buildRestoreChangesForZone(
        zone: ZoneStatus,
        baseline: ZoneBaseline,
        zCfg: ZoneConfig,
        modelPrefix: String,
    ): Map<String, Any> {
        val restore = linkedMapOf<String, Any>()
        if (baseline.modifiedMode) {
            val curNormalized = if (zone.modeNum == EasyTouchMode.ZONE_OFF.code) EasyTouchMode.OFF.code else zone.modeNum
            if (curNormalized != baseline.prevModeNum) {
                restore["mode"] = baseline.prevModeNum
            }
        }
        if (baseline.modifiedFan || baseline.modifiedMode) {
            when (baseline.prevModeNum) {
                EasyTouchMode.FAN_ONLY.code -> {
                    val want = FanEncoding.sanitizeForWrite(baseline.prevFanOnlyRaw)
                    if (FanEncoding.sanitizeForWrite(zone.fanOnlyRaw) != want || baseline.modifiedMode) {
                        restore["fanOnly"] = want
                    }
                }
                EasyTouchMode.COOL.code -> {
                    val want = FanEncoding.sanitizeForWrite(baseline.prevCoolFanRaw)
                    if (FanEncoding.sanitizeForWrite(zone.coolFanRaw) != want || baseline.modifiedMode) {
                        restore["coolFan"] = want
                    }
                }
                EasyTouchMode.GAS_HEAT_AQUA.code,
                EasyTouchMode.FURNACE.code,
                EasyTouchMode.GAS_HEAT.code,
                -> {
                    val want = FanEncoding.sanitizeForWrite(baseline.prevGasFanRaw)
                    if (FanEncoding.sanitizeForWrite(zone.gasFanRaw) != want || baseline.modifiedMode) {
                        restore["gasFan"] = want
                    }
                }
                EasyTouchMode.HEAT_PUMP.code,
                EasyTouchMode.HEAT_STRIP.code,
                EasyTouchMode.ELECTRIC_HEAT.code,
                -> {
                    val want = FanEncoding.sanitizeForWrite(baseline.prevEleFanRaw)
                    if (FanEncoding.sanitizeForWrite(zone.eleFanRaw) != want || baseline.modifiedMode) {
                        restore["eleFan"] = want
                    }
                }
                EasyTouchMode.AUTO.code,
                EasyTouchMode.AUTO_HEAT_PUMP.code,
                EasyTouchMode.AUTO_HEAT_STRIP.code,
                EasyTouchMode.AUTO_FURNACE.code,
                -> {
                    val wantAuto = FanEncoding.sanitizeForWrite(baseline.prevAutoFanRaw)
                    if (FanEncoding.sanitizeForWrite(zone.autoFanRaw) != wantAuto || baseline.modifiedMode) {
                        restore["autoFan"] = wantAuto
                    }
                    // Also restore secondary heat fan register if it was synced during buildFanChanges
                    if (baseline.prevModeNum == EasyTouchMode.AUTO.code || baseline.prevModeNum == EasyTouchMode.AUTO_FURNACE.code) {
                        val wantGas = FanEncoding.sanitizeForWrite(baseline.prevGasFanRaw)
                        val gasFa = zCfg.faForMode(EasyTouchMode.FURNACE.code, modelPrefix)
                        if (FanEncoding.availableOptions(gasFa).any { it.rawValue == wantGas } &&
                            (FanEncoding.sanitizeForWrite(zone.gasFanRaw) != wantGas || baseline.modifiedMode)
                        ) {
                            restore["gasFan"] = wantGas
                        }
                    } else {
                        val wantEle = FanEncoding.sanitizeForWrite(baseline.prevEleFanRaw)
                        val eleMode = if (baseline.prevModeNum == EasyTouchMode.AUTO_HEAT_PUMP.code) {
                            EasyTouchMode.HEAT_PUMP.code
                        } else {
                            EasyTouchMode.HEAT_STRIP.code
                        }
                        val eleFa = zCfg.faForMode(eleMode, modelPrefix)
                        if (FanEncoding.availableOptions(eleFa).any { it.rawValue == wantEle } &&
                            (FanEncoding.sanitizeForWrite(zone.eleFanRaw) != wantEle || baseline.modifiedMode)
                        ) {
                            restore["eleFan"] = wantEle
                        }
                    }
                }
                else -> Unit // OFF / DRY have no fan register to restore
            }
        }
        if ("cool_sp" in baseline.modifiedSetpointKeys && EasyTouchConstants.isValidTempF(baseline.prevCoolSp) && zone.coolSp != baseline.prevCoolSp) {
            restore["cool_sp"] = baseline.prevCoolSp
        }
        if ("heat_sp" in baseline.modifiedSetpointKeys && EasyTouchConstants.isValidTempF(baseline.prevHeatSp) && zone.heatSp != baseline.prevHeatSp) {
            restore["heat_sp"] = baseline.prevHeatSp
        }
        if ("dry_sp" in baseline.modifiedSetpointKeys && EasyTouchConstants.isValidTempF(baseline.prevDrySp) && zone.drySp != baseline.prevDrySp) {
            restore["dry_sp"] = baseline.prevDrySp
        }
        return restore
    }

    private fun isPendingRestoreConfirmed(zone: ZoneStatus, pr: PendingRestore): Boolean {
        val curModeNorm = if (zone.modeNum == EasyTouchMode.ZONE_OFF.code) EasyTouchMode.OFF.code else zone.modeNum
        if (pr.expectedModeNum != null && curModeNorm != pr.expectedModeNum) return false
        if (pr.expectedFanKey != null && pr.expectedFanRaw != null) {
            val curFan = when (pr.expectedFanKey) {
                "fanOnly" -> zone.fanOnlyRaw
                "coolFan" -> zone.coolFanRaw
                "autoFan" -> zone.autoFanRaw
                "gasFan" -> zone.gasFanRaw
                "eleFan" -> zone.eleFanRaw
                else -> null
            }
            if (curFan != null && FanEncoding.sanitizeForWrite(curFan) != pr.expectedFanRaw) return false
        }
        return true
    }

    private fun actionPriority(action: AutomationActionType): Int = when (action) {
        AutomationActionType.FORCE_MODE -> 4
        AutomationActionType.DEHUMIDIFY -> 3
        AutomationActionType.FAN_ONLY_VENT -> 2
        AutomationActionType.VARIABLE_FAN -> 1
    }

    companion object {
        private const val MIN_CMD_INTERVAL_MS = 15_000L
        private const val RESTORE_RETRY_INTERVAL_MS = 15_000L
        private const val MAX_RESTORE_ATTEMPTS = 3
        private const val STARTUP_WARMUP_GRACE_MS = 60_000L
        private val FAN_KEYS = setOf("fanOnly", "coolFan", "autoFan", "gasFan", "eleFan")
        private val MANUAL_OVERRIDE_KEYS = setOf("mode", "fanOnly", "coolFan", "autoFan", "gasFan", "eleFan")
    }
}
