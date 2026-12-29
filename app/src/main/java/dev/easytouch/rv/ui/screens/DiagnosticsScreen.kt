package dev.easytouch.rv.ui.screens

import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.easytouch.rv.ble.BleConnectionState
import dev.easytouch.rv.data.LogSeverity
import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.ExtraData
import dev.easytouch.rv.protocol.ZoneConfig
import dev.easytouch.rv.transport.ActiveRoute
import dev.easytouch.rv.transport.ZoneCycleTelemetry
import dev.easytouch.rv.ui.ThermostatUiState
import dev.easytouch.rv.ui.ThermostatViewModel
import dev.easytouch.rv.ui.theme.BleEmerald
import dev.easytouch.rv.ui.theme.CoolCyan
import dev.easytouch.rv.ui.theme.FaultRed
import dev.easytouch.rv.ui.theme.HeatAmber
import dev.easytouch.rv.ui.theme.WarnGold

private enum class DiagSection(val label: String) {
    ROOF_UNITS("Roof Units"),
    CYCLES("Cycles & Gap"),
    LOG("Live Log"),
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun DiagnosticsScreen(
    state: ThermostatUiState,
    viewModel: ThermostatViewModel,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val useC = state.preferences.useCelsius
    var section by rememberSaveable { mutableStateOf(DiagSection.ROOF_UNITS) }
    var isResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> isResumed = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> isResumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        isResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            isResumed = false
        }
    }

    val shouldPollRoofUnits = isResumed &&
        section == DiagSection.ROOF_UNITS &&
        state.transport.activeRoute != ActiveRoute.NONE

    DisposableEffect(shouldPollRoofUnits) {
        viewModel.setDiagnosticsPollingActive(shouldPollRoofUnits)
        onDispose {
            if (shouldPollRoofUnits) viewModel.setDiagnosticsPollingActive(false)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val sections = DiagSection.entries
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            sections.forEachIndexed { idx, s ->
                SegmentedButton(
                    selected = section == s,
                    onClick = { section = s },
                    shape = SegmentedButtonDefaults.itemShape(index = idx, count = sections.size),
                    icon = {},
                    label = {
                        Text(
                            text = s.label,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
        }

        when (section) {
            DiagSection.ROOF_UNITS -> RoofUnitsSection(state, viewModel, useC)
            DiagSection.CYCLES -> CyclesAndHysteresisSection(state, viewModel, useC)
            DiagSection.LOG -> LiveProtocolLogSection(state, viewModel, context)
        }

        Spacer(Modifier.height(12.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RoofUnitsSection(
    state: ThermostatUiState,
    viewModel: ThermostatViewModel,
    useC: Boolean,
) {
    val active = state.activeThermostat
    val status = state.status
    val modelPrefix = status?.modelPrefix?.ifBlank { active?.modelPrefix.orEmpty() }.orEmpty()

    // 1. Bus & Link Overview
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "Controller & Bus Telemetry",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = viewModel::refreshRoofUnitConfigs) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Read CFG")
                }
            }

            DiagRow("Active Route", "${state.transport.activeRoute.label} (${state.transport.statusLine})")
            val ble = state.transport.bleState
            if (ble is BleConnectionState.Connected) {
                DiagRow("BLE Link", "RSSI ${ble.rssi ?: "—"} dBm · MTU ${ble.mtu} B")
                DiagRow("BLE Transport", "${if (ble.writeNoResponse) "NoResp" else "Ack"} · ${if (ble.notifyEnabled) "Notify" else "RT ReadPoll"}")
            }
            if (status != null) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                DiagRow("Platform", EasyTouchConstants.platformNameForPrefix(modelPrefix))
                DiagRow("Serial / FW", "${status.serial.ifBlank { "—" }} · REV ${status.firmwareRev ?: "—"}")
                DiagRow(
                    "PRM Global Flags",
                    status.prmFlags?.let { f ->
                        val activeFlags = buildList {
                            if (status.wifiConnected) add("Wi-Fi")
                            if (status.cloudConnected) add("Cloud")
                            if (status.pushEnabled) add("Push")
                            if (status.systemPower == true) add("Power")
                            if (status.scheduleEnabled) add("Sched")
                            if ((f and EasyTouchConstants.PRM_FLAG_AQUA_ICON) != 0) add("AquaBit")
                            if (status.awayMode) add("Away")
                        }.joinToString(", ").ifEmpty { "None" }
                        "0x${f.toString(16).uppercase()} ($activeFlags)"
                    } ?: "—",
                )
                status.faceplateTempF?.let {
                    DiagRow("Faceplate Sensor", EasyTouchConstants.formatTemperature(it, useC))
                }
                status.weatherTempF?.let {
                    DiagRow("Cloud Weather Temp", EasyTouchConstants.formatTemperature(it, useC))
                }

                // Bus Zone Slot Map (Zones 1..4)
                val activeZones = status.zones.keys
                val slotSummary = (0 until EasyTouchConstants.MAX_CONFIG_ZONES).joinToString(" · ") { z ->
                    if (z in activeZones) "Z${z + 1} Active" else "Z${z + 1} Empty"
                }
                DiagRow("Bus Zone Map (1–4)", slotSummary)
            }
        }
    }

    // 2. Per-Roof-Unit Hardware Config & ExtraData Cards
    val zoneIds = status?.sortedZoneIds ?: state.zoneConfigs.keys.sorted()
    if (zoneIds.isEmpty()) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                "Connect to a thermostat to inspect per-zone roof unit hardware capabilities and sensor data.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp),
            )
        }
        return
    }

    for (zId in zoneIds) {
        val zStatus = status?.zones?.get(zId)
        val rawCfg = state.zoneConfigs[zId]
        val effectiveCfg = rawCfg?.takeIf { it.isValid } ?: ZoneConfig.fallbackFor(zId, modelPrefix)
        val extra: ExtraData? = state.extraDataByZone[zId] ?: state.extraData?.takeIf { it.zoneId == zId }
        val fuelProfile = active?.furnaceProfileFor(zId)
        val zoneTitle = active?.zoneLabel(zId) ?: "Zone ${zId + 1}"

        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)),
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "$zoneTitle — Roof Unit (Bus ID $zId)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (rawCfg?.isValid == true) "Hardware CFG verified" else "Using model fallback (tap Read CFG)",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (rawCfg?.isValid == true) BleEmerald else WarnGold,
                        )
                    }
                    if (zStatus != null) {
                        Text(
                            text = zStatus.activeState(status.systemPower).label,
                            style = MaterialTheme.typography.labelMedium,
                            color = CoolCyan,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                // Detected Equipment Badges from CFG MAV/MA
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    if (effectiveCfg.hasCooling) EquipmentPill("A/C Cooling")
                    if (effectiveCfg.hasHeatPump) EquipmentPill("Heat Pump")
                    if (effectiveCfg.hasHeatStrip) EquipmentPill("Heat Strip")
                    if (effectiveCfg.hasElectricHeat) EquipmentPill("Electric Heat")
                    if (effectiveCfg.hasFurnaceOrAuxHeat) {
                        EquipmentPill(fuelProfile?.fullLabel ?: "Furnace")
                    }
                    if (effectiveCfg.hasDry) EquipmentPill("Dry")
                }

                val fanDesc = buildString {
                    append("${effectiveCfg.maxFanSpeeds(modelPrefix)}-speed")
                    if (effectiveCfg.supportsFullAutoFan()) append(" · Full Auto")
                    if (effectiveCfg.supportsCycledFan()) append(" · Cycled")
                }
                DiagRow("Blower Architecture", fanDesc)
                DiagRow(
                    "Hardware Setpoint Limits",
                    "Cool ${effectiveCfg.minCoolF}–${effectiveCfg.maxCoolF}°F · Heat ${effectiveCfg.minHeatF}–${effectiveCfg.maxHeatF}°F",
                )
                rawCfg?.rawMavMask?.let { mav ->
                    DiagRow("CFG MAV Bitmask", "0x${mav.toString(16).uppercase()} (modes: ${rawCfg.availableModes.sorted().joinToString(",")})")
                }
                if (rawCfg != null && rawCfg.fanCapabilities.isNotEmpty()) {
                    val faHex = rawCfg.fanCapabilities.take(12).joinToString(" ") {
                        it.toString(16).uppercase().padStart(2, '0')
                    }
                    DiagRow("CFG FA Bytes (0–11)", faHex)
                }

                if (zStatus != null) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                    val modeLabel = fuelProfile?.displayNameFor(zStatus.mode) ?: zStatus.mode?.displayName ?: "Mode ${zStatus.modeNum}"
                    DiagRow("Active Mode / Code", "$modeLabel (mode=${zStatus.modeNum}, act=${zStatus.activityRaw})")
                    DiagRow("Indoor / Outdoor", "${EasyTouchConstants.formatTemperature(zStatus.insideTempF, useC)} / ${EasyTouchConstants.formatTemperature(zStatus.outsideTempF, useC)}")
                    val oatSnap = state.zoneOatSnapshots[zId]
                    if (oatSnap != null && (oatSnap.rawOatF != null || oatSnap.verifiedOatF != null || oatSnap.sweepInProgress)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "OAT Sensor Airflow",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = oatSnap.statusSummary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = when {
                                        oatSnap.sweepInProgress -> CoolCyan
                                        oatSnap.isPurgedFresh -> BleEmerald
                                        else -> WarnGold
                                    },
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            if (oatSnap.sweepInProgress) {
                                OutlinedButton(onClick = viewModel::cancelOatFanSweep) { Text("Stop") }
                            } else {
                                OutlinedButton(onClick = { viewModel.triggerOatFanSweep(zId) }) { Text("Sweep Fan") }
                            }
                        }
                    }
                    if (zStatus.isElectricHeatLockout || zStatus.isElectricHeatOverride) {
                        DiagRow(
                            "EH Flags",
                            buildList {
                                if (zStatus.isElectricHeatLockout) add("EH Lockout")
                                if (zStatus.isElectricHeatOverride) add("EH Override")
                            }.joinToString(", "),
                        )
                    }
                }

                // Live ExtraData Sensors & Relays
                if (extra != null) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                    Text(
                        "Live Roof Sensors (ExtraData · auto-polling)",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = CoolCyan,
                    )
                    extra.outsideAirF?.let { DiagRow("Outside Air (OAT)", EasyTouchConstants.formatTemperature(it, useC)) }
                    extra.insideCoilF?.let { DiagRow("Inside / Freeze Coil", EasyTouchConstants.formatTemperature(it, useC)) }
                    extra.outsideCoilF?.let { DiagRow("Outside Coil", EasyTouchConstants.formatTemperature(it, useC)) }
                    extra.faceplateF?.let { DiagRow("Faceplate Sensor", EasyTouchConstants.formatTemperature(it, useC)) }
                    extra.roomSensorF?.let { DiagRow("Room Sensor", EasyTouchConstants.formatTemperature(it, useC)) }
                    extra.supplyVolts?.let { DiagRow("12V Supply", String.format("%.2f V", it)) }
                    for ((k, v) in extra.flags) {
                        DiagRow(k, if (v) "Active" else "Off")
                    }
                    if (extra.rawFields.isNotEmpty()) {
                        val rawLine = extra.rawFields.entries.joinToString("  ") { "${it.key}=${it.value}" }
                        Text(
                            text = "Raw: $rawLine",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EquipmentPill(label: String) {
    AssistChip(
        onClick = {},
        label = { Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1) },
    )
}

@Composable
private fun CyclesAndHysteresisSection(
    state: ThermostatUiState,
    viewModel: ThermostatViewModel,
    useC: Boolean,
) {
    val active = state.activeThermostat
    val status = state.status

    // 1. Active Hysteresis & Deadband Policy Summary
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "Active Hysteresis & Deadband",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = viewModel::resetCycleTelemetry) {
                    Text("Reset Stats")
                }
            }

            DiagRow("Auto-Mode Heat/Cool Deadband", "${state.preferences.autoModeDeadbandF}°F")
            if (active != null && status != null) {
                for (zId in status.sortedZoneIds) {
                    val cutCfg = active.autoHeatCutoffFor(zId)
                    val fuel = active.furnaceProfileFor(zId).shortLabel
                    val decision = state.autoHeatDecisions[zId]
                    val summary = if (cutCfg.enabled) {
                        "≤ ${cutCfg.cutoffTempF}°F → $fuel (return ≥ ${cutCfg.cutoffTempF + cutCfg.hysteresisF}°F, ${cutCfg.minDwellMinutes}m dwell)"
                    } else {
                        "Manual heat source"
                    }
                    DiagRow("${active.zoneLabel(zId)} Cutoff", summary)
                    if (decision != null) {
                        Text(
                            text = "  Decision: ${decision.reason}",
                            style = MaterialTheme.typography.labelSmall,
                            color = BleEmerald,
                        )
                    }
                }
            }
            Text(
                text = "Note: Observed Cool/Heat hysteresis below is measured directly from your thermostat's real cut-in and cut-out switching temperatures while connected. Adjust Auto Deadband and Outdoor Cutoff Hysteresis in the Tools tab.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    // 2. Per-Zone Observed Cycle & Hysteresis Telemetry
    val zoneIds = status?.sortedZoneIds ?: state.cycleTelemetry.keys.sorted()
    for (zId in zoneIds) {
        val t: ZoneCycleTelemetry = state.cycleTelemetry[zId] ?: ZoneCycleTelemetry(zoneId = zId)
        val zoneTitle = active?.zoneLabel(zId) ?: "Zone ${zId + 1}"
        val activeDur = t.activeDurationSec()

        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(zoneTitle, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        text = if (activeDur != null) "${t.currentState.label} · ${formatDuration(activeDur)}" else t.currentState.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (activeDur != null) HeatAmber else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                DiagRow("Completed Cycles", "Cool: ${t.completedCoolCycles} · Heat: ${t.completedHeatCycles}")
                DiagRow("Last Cycle Duration", t.lastCycleDurationSec?.let(::formatDuration) ?: "Waiting for cycle")
                DiagRow("Total Active Runtime", formatDuration(t.totalActiveSeconds + (activeDur ?: 0L)))

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                val coolGap = t.observedCoolHysteresisF()?.let { "${it}°F" } ?: "Observing…"
                val coolIn = t.lastCoolCutInDeltaF
                val coolOut = t.lastCoolCutOutDeltaF
                val coolDetail = if (coolIn != null && coolOut != null) {
                    "$coolGap (in ${signedDelta(coolIn)} / out ${signedDelta(coolOut)})"
                } else if (coolIn != null) {
                    "Cut-in ${signedDelta(coolIn)} (awaiting cut-out)"
                } else {
                    "Waiting for cool cycle"
                }
                DiagRow("Observed Cool Gap", coolDetail)

                val heatGap = t.observedHeatHysteresisF()?.let { "${it}°F" } ?: "Observing…"
                val heatIn = t.lastHeatCutInDeltaF
                val heatOut = t.lastHeatCutOutDeltaF
                val heatDetail = if (heatIn != null && heatOut != null) {
                    "$heatGap (in ${signedDelta(heatIn)} / out ${signedDelta(heatOut)})"
                } else if (heatIn != null) {
                    "Cut-in ${signedDelta(heatIn)} (awaiting cut-out)"
                } else {
                    "Waiting for heat cycle"
                }
                DiagRow("Observed Heat Gap", heatDetail)

                t.currentCycleCutInTempF?.let { cutInF ->
                    DiagRow(
                        "Current Cycle Cut-In",
                        "${EasyTouchConstants.formatTemperature(cutInF, useC)} (target ${EasyTouchConstants.formatTemperature(t.currentCycleSetpointF, useC)})",
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveProtocolLogSection(
    state: ThermostatUiState,
    viewModel: ThermostatViewModel,
    context: android.content.Context,
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Live Protocol Log (${state.logs.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row {
                    IconButton(onClick = {
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "EasyTouch Open Diagnostics")
                            putExtra(Intent.EXTRA_TEXT, viewModel.exportLogsText())
                        }
                        context.startActivity(Intent.createChooser(share, "Share Redacted Diagnostics"))
                    }) {
                        Icon(Icons.Rounded.Share, contentDescription = "Share log")
                    }
                    IconButton(onClick = viewModel::clearLogs) {
                        Icon(Icons.Rounded.DeleteSweep, contentDescription = "Clear log")
                    }
                }
            }

            Text(
                "Passwords, emails, tokens, and private keys are automatically redacted.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            val recent = state.logs.asReversed().take(100)
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (recent.isEmpty()) {
                    Text(
                        text = "No events logged yet.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp),
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .horizontalScroll(rememberScrollState())
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        for (entry in recent) {
                            val color = when (entry.severity) {
                                LogSeverity.ERROR -> FaultRed
                                LogSeverity.WARN -> WarnGold
                                LogSeverity.INFO -> BleEmerald
                                LogSeverity.DEBUG -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                            Text(
                                text = "${entry.formattedTime()} [${entry.category}] ${entry.message}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                color = color,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiagRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.42f),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(0.58f),
        )
    }
}

private fun formatDuration(totalSec: Long): String {
    val m = totalSec / 60
    val s = totalSec % 60
    return if (m > 0) "${m}m ${s}s" else "${s}s"
}

private fun signedDelta(deltaF: Int): String = if (deltaF >= 0) "+${deltaF}°F" else "${deltaF}°F"
