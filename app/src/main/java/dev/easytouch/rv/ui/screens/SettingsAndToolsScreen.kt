package dev.easytouch.rv.ui.screens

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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.easytouch.rv.protocol.EasyTouchMode
import dev.easytouch.rv.protocol.FurnaceFuelType
import dev.easytouch.rv.protocol.FurnaceProfile
import dev.easytouch.rv.protocol.FurnaceSystemStyle
import dev.easytouch.rv.protocol.ZoneConfig
import dev.easytouch.rv.ui.ThermostatUiState
import dev.easytouch.rv.ui.ThermostatViewModel
import dev.easytouch.rv.ui.theme.BleEmerald
import dev.easytouch.rv.ui.theme.FaultRed
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun SettingsAndToolsScreen(
    state: ThermostatUiState,
    viewModel: ThermostatViewModel,
    onRequestBlePermissions: () -> Unit = {},
    onRequestNotificationPermission: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val prefs = state.preferences
    val active = state.activeThermostat
    val status = state.status
    var showRebootConfirm by remember { mutableStateOf(false) }
    var showPasscodeDialog by remember { mutableStateOf(false) }
    var passcodeDraft by remember(active?.id) { mutableStateOf("") }

    var selectedDay by rememberSaveable(active?.id) { mutableIntStateOf(0) }
    var wifiSsid by remember(active?.id) { mutableStateOf("") }
    var wifiPassword by remember(active?.id) { mutableStateOf("") }

    var alertEdited by remember(active?.id) { mutableStateOf(false) }
    var alertUpper by remember(active?.id) { mutableStateOf((status?.alertUpperF ?: 95).toString()) }
    var alertLower by remember(active?.id) { mutableStateOf((status?.alertLowerF ?: 45).toString()) }
    var alertPush by remember(active?.id) { mutableStateOf(status?.pushEnabled ?: false) }

    LaunchedEffect(active?.id, status?.alertUpperF, status?.alertLowerF, status?.pushEnabled) {
        if (!alertEdited && status != null) {
            status.alertUpperF?.let { alertUpper = it.toString() }
            status.alertLowerF?.let { alertLower = it.toString() }
            alertPush = status.pushEnabled
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Furnace Fuel Type & Equipment Profile (Replaces coarse "Gas / Aqua")
        if (active != null) {
            val defaultProfile = active.defaultFurnaceProfile
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        "Furnace Fuel & Heating Equipment",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "Micro-Air groups auxiliary heat under generic \"Gas\" or \"Aqua\". Choose your coach's actual fuel and system type to label modes, controls, widgets, and telemetry accurately.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Text("Furnace Fuel Type", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    val fuels = FurnaceFuelType.entries
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        fuels.forEachIndexed { idx, fuel ->
                            SegmentedButton(
                                selected = defaultProfile.fuelType == fuel,
                                onClick = { viewModel.setDefaultFurnaceProfile(fuel, defaultProfile.systemStyle) },
                                shape = SegmentedButtonDefaults.itemShape(index = idx, count = fuels.size),
                                icon = {},
                                label = { Text(fuel.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            )
                        }
                    }

                    Text("Heating System Style", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    val styles = FurnaceSystemStyle.entries
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        styles.forEachIndexed { idx, style ->
                            SegmentedButton(
                                selected = defaultProfile.systemStyle == style,
                                onClick = { viewModel.setDefaultFurnaceProfile(defaultProfile.fuelType, style) },
                                shape = SegmentedButtonDefaults.itemShape(index = idx, count = styles.size),
                                icon = {},
                                label = { Text(style.suffix, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            )
                        }
                    }

                    Text(
                        text = "Preview: \"${defaultProfile.fullLabel}\" · \"${defaultProfile.autoLabel}\"",
                        style = MaterialTheme.typography.labelSmall,
                        color = BleEmerald,
                    )

                    // Optional per-zone fuel override when multi-zone
                    val zoneIds = status?.sortedZoneIds.orEmpty()
                    if (zoneIds.size > 1) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                        Text(
                            "Per-Zone Fuel Overrides (Optional)",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        for (zId in zoneIds) {
                            val override = active.zoneFurnaceProfiles[zId]
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = active.zoneLabel(zId),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.width(92.dp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    FilterChip(
                                        selected = override == null,
                                        onClick = { viewModel.setZoneFurnaceProfile(zId, null) },
                                        label = { Text("Default", style = MaterialTheme.typography.labelSmall) },
                                    )
                                    FurnaceFuelType.entries.forEach { fuel ->
                                        FilterChip(
                                            selected = override?.fuelType == fuel,
                                            onClick = {
                                                viewModel.setZoneFurnaceProfile(
                                                    zId,
                                                    FurnaceProfile(fuel, defaultProfile.systemStyle),
                                                )
                                            },
                                            label = { Text(fuel.shortLabel, style = MaterialTheme.typography.labelSmall) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 2. Hysteresis & Heat-Source Auto-Changeover Controls
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "Hysteresis & Auto-Changeover",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )

                var deadbandDraft by remember(prefs.autoModeDeadbandF) {
                    mutableFloatStateOf(prefs.autoModeDeadbandF.toFloat())
                }
                Text(
                    "Auto-Mode Heat/Cool Deadband: ${deadbandDraft.roundToInt()}°F",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "Minimum temperature gap enforced between Auto Heat Min and Auto Cool Max (hardware minimum 2°F).",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Slider(
                    value = deadbandDraft,
                    onValueChange = { deadbandDraft = it },
                    onValueChangeFinished = {
                        val next = deadbandDraft.roundToInt()
                        if (next != prefs.autoModeDeadbandF) {
                            viewModel.setAutoModeDeadband(next)
                        }
                    },
                    valueRange = 2f..8f,
                    steps = 5,
                )

                if (active != null) {
                    val zoneIds = status?.sortedZoneIds?.ifEmpty { listOf(0) } ?: listOf(0)
                    val prefix = status?.modelPrefix?.ifBlank { active.modelPrefix }.orEmpty()
                    for (zId in zoneIds) {
                        val zCfg = state.zoneConfigs[zId]?.takeIf { it.isValid }
                            ?: ZoneConfig.fallbackFor(zId, prefix)
                        if (!zCfg.hasHeatPump || !zCfg.hasFurnaceOrAuxHeat) continue

                        val cutCfg = active.autoHeatCutoffFor(zId)
                        val fuelName = active.furnaceProfileFor(zId).fullLabel
                        val decision = state.autoHeatDecisions[zId]

                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                        ToggleRow(
                            title = "${active.zoneLabel(zId)} Outdoor Heat Pump Cutoff",
                            subtitle = "Automatically switch between Heat Pump and $fuelName based on outdoor temp",
                            checked = cutCfg.enabled,
                            onCheckedChange = { enabled ->
                                viewModel.updateZoneAutoHeatCutoff(zId) { it.copy(enabled = enabled) }
                            },
                        )

                        if (cutCfg.enabled) {
                            var cutoffDraft by remember(active.id, zId, cutCfg.cutoffTempF) {
                                mutableFloatStateOf(cutCfg.cutoffTempF.toFloat())
                            }
                            var hystDraft by remember(active.id, zId, cutCfg.hysteresisF) {
                                mutableFloatStateOf(cutCfg.hysteresisF.toFloat())
                            }
                            var dwellDraft by remember(active.id, zId, cutCfg.minDwellMinutes) {
                                mutableFloatStateOf(cutCfg.minDwellMinutes.toFloat())
                            }
                            val cutoffPreview = cutoffDraft.roundToInt()
                            val hystPreview = hystDraft.roundToInt()
                            val dwellPreview = dwellDraft.roundToInt()
                            Text(
                                "Cutoff: $cutoffPreview°F  ·  Return Hysteresis: +$hystPreview°F (back to Heat Pump ≥ ${cutoffPreview + hystPreview}°F)",
                                style = MaterialTheme.typography.labelSmall,
                                color = BleEmerald,
                            )
                            Text("Cutoff Temperature ($cutoffPreview°F)", style = MaterialTheme.typography.labelSmall)
                            Slider(
                                value = cutoffDraft,
                                onValueChange = { cutoffDraft = it },
                                onValueChangeFinished = {
                                    val next = cutoffDraft.roundToInt()
                                    if (next != cutCfg.cutoffTempF) {
                                        viewModel.updateZoneAutoHeatCutoff(zId) { it.copy(cutoffTempF = next) }
                                    }
                                },
                                valueRange = 20f..60f,
                                steps = 39,
                            )
                            Text("Switch-Back Hysteresis (+$hystPreview°F)", style = MaterialTheme.typography.labelSmall)
                            Slider(
                                value = hystDraft,
                                onValueChange = { hystDraft = it },
                                onValueChangeFinished = {
                                    val next = hystDraft.roundToInt()
                                    if (next != cutCfg.hysteresisF) {
                                        viewModel.updateZoneAutoHeatCutoff(zId) { it.copy(hysteresisF = next) }
                                    }
                                },
                                valueRange = 1f..8f,
                                steps = 6,
                            )
                            Text("Minimum Dwell Between Switches ($dwellPreview min)", style = MaterialTheme.typography.labelSmall)
                            Slider(
                                value = dwellDraft,
                                onValueChange = { dwellDraft = it },
                                onValueChangeFinished = {
                                    val next = dwellDraft.roundToInt()
                                    if (next != cutCfg.minDwellMinutes) {
                                        viewModel.updateZoneAutoHeatCutoff(zId) { it.copy(minDwellMinutes = next) }
                                    }
                                },
                                valueRange = 5f..60f,
                                steps = 10,
                            )
                            if (decision != null) {
                                Text(
                                    text = "Live status: ${decision.reason}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                val oatCfg = prefs.oatAirflowConfig
                Text(
                    "Wall / Roof OAT Sensor Airflow Guard",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "Wired/roof OAT sensors trap stagnant hot (solar-soaked) or cold air when a zone is idle. Each measured zone's fan must cycle to move air over the sensor — or pair a shaded BT Exterior sensor under Sensors.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ToggleRow(
                    title = "Require Zone Fan Airflow for Wall/Roof OAT",
                    subtitle = "Ignores stagnant idle roof OAT for heat-pump cutoff & exterior hysteresis until fan sweeps air",
                    checked = oatCfg.requireAirflowForWallOat,
                    onCheckedChange = { req -> viewModel.updateOatAirflowConfig { it.copy(requireAirflowForWallOat = req) } },
                )
                if (oatCfg.requireAirflowForWallOat) {
                    var minAirflowDraft by remember(oatCfg.minAirflowSeconds) {
                        mutableFloatStateOf(oatCfg.minAirflowSeconds.toFloat())
                    }
                    var freshnessTtlDraft by remember(oatCfg.freshnessTtlMinutes) {
                        mutableFloatStateOf(oatCfg.freshnessTtlMinutes.toFloat())
                    }
                    val airflowPreview = (minAirflowDraft / 15f).roundToInt() * 15
                    val ttlPreview = (freshnessTtlDraft / 5f).roundToInt() * 5
                    Text(
                        "Airflow Qualify: ${airflowPreview}s  ·  Reading Freshness TTL: ${ttlPreview}m",
                        style = MaterialTheme.typography.labelSmall,
                        color = BleEmerald,
                    )
                    Slider(
                        value = minAirflowDraft,
                        onValueChange = { minAirflowDraft = it },
                        onValueChangeFinished = {
                            val next = (minAirflowDraft / 15f).roundToInt() * 15
                            if (next != oatCfg.minAirflowSeconds) {
                                viewModel.updateOatAirflowConfig { it.copy(minAirflowSeconds = next) }
                            }
                        },
                        valueRange = 15f..120f,
                        steps = 6,
                    )
                    Slider(
                        value = freshnessTtlDraft,
                        onValueChange = { freshnessTtlDraft = it },
                        onValueChangeFinished = {
                            val next = (freshnessTtlDraft / 5f).roundToInt() * 5
                            if (next != oatCfg.freshnessTtlMinutes) {
                                viewModel.updateOatAirflowConfig { it.copy(freshnessTtlMinutes = next) }
                            }
                        },
                        valueRange = 5f..60f,
                        steps = 10,
                    )
                }
                ToggleRow(
                    title = "Auto Fan Sweep When OAT Stale",
                    subtitle = "Briefly runs Fan-Only Low on idle zones (one at a time, only when no BT exterior sensor is assigned) and restores prior mode",
                    checked = oatCfg.autoFanSweepEnabled,
                    onCheckedChange = { auto -> viewModel.updateOatAirflowConfig { it.copy(autoFanSweepEnabled = auto) } },
                )
                if (oatCfg.autoFanSweepEnabled) {
                    var sweepIntervalDraft by remember(oatCfg.autoSweepIntervalMinutes) {
                        mutableFloatStateOf(oatCfg.autoSweepIntervalMinutes.toFloat())
                    }
                    val sweepIntervalPreview = (sweepIntervalDraft / 15f).roundToInt() * 15
                    Text(
                        "Sweep Every ${sweepIntervalPreview}m  ·  Duration ${oatCfg.sweepDurationSeconds}s",
                        style = MaterialTheme.typography.labelSmall,
                    )
                    Slider(
                        value = sweepIntervalDraft,
                        onValueChange = { sweepIntervalDraft = it },
                        onValueChangeFinished = {
                            val next = (sweepIntervalDraft / 15f).roundToInt() * 15
                            if (next != oatCfg.autoSweepIntervalMinutes) {
                                viewModel.updateOatAirflowConfig { it.copy(autoSweepIntervalMinutes = next) }
                            }
                        },
                        valueRange = 15f..120f,
                        steps = 6,
                    )
                }
                val anySweepActive = state.zoneOatSnapshots.values.any { it.sweepInProgress }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    if (anySweepActive) {
                        OutlinedButton(onClick = viewModel::cancelOatFanSweep, modifier = Modifier.weight(1f)) {
                            Text("Cancel Fan Sweep")
                        }
                    } else {
                        OutlinedButton(
                            onClick = { viewModel.triggerOatFanSweep(state.selectedZoneId) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Sweep Zone ${state.selectedZoneId + 1}")
                        }
                        if ((status?.zones?.size ?: 0) > 1) {
                            OutlinedButton(
                                onClick = viewModel::triggerOatFanSweepAll,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Sweep All Zones")
                            }
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                Text(
                    "Wall-Unit Firmware Temperature Gap: EasyTouch's internal cycle gap (Settings → Temperature Gap on the wall display) is not yet confirmed over BLE JSON; real-world observed Cool & Heat cut-in/cut-out gap is measured live under Diagnostics → Cycles & Gap.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // 3. Display & BLE Coexistence Settings
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("App & Bluetooth Behavior", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                ToggleRow(
                    title = "Display Celsius (°C)",
                    subtitle = "Thermostat wire protocol stays native °F",
                    checked = prefs.useCelsius,
                    onCheckedChange = { c -> viewModel.updatePreferences { it.copy(useCelsius = c) } },
                )

                ToggleRow(
                    title = "Force RV Night Dark Theme",
                    subtitle = "High-contrast dark UI for nighttime coach use",
                    checked = prefs.darkThemeOverride == true,
                    onCheckedChange = { d ->
                        viewModel.updatePreferences { it.copy(darkThemeOverride = if (d) true else null) }
                    },
                )

                ToggleRow(
                    title = "Polite BLE Release in Background",
                    subtitle = "Closes the single-central BLE link when backgrounded so Home Assistant or another phone can connect",
                    checked = prefs.politeBleRelease,
                    onCheckedChange = { p -> viewModel.updatePreferences { it.copy(politeBleRelease = p) } },
                )

                if (prefs.politeBleRelease) {
                    var graceDraft by remember(prefs.politeReleaseGraceSeconds) {
                        mutableFloatStateOf(prefs.politeReleaseGraceSeconds.toFloat())
                    }
                    Text(
                        "Background release delay: ${graceDraft.roundToInt()}s",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Slider(
                        value = graceDraft,
                        onValueChange = { graceDraft = it },
                        onValueChangeFinished = {
                            val next = graceDraft.roundToInt()
                            if (next != prefs.politeReleaseGraceSeconds) {
                                viewModel.updatePreferences { it.copy(politeReleaseGraceSeconds = next) }
                            }
                        },
                        valueRange = 0f..60f,
                        steps = 11,
                    )
                }

                ToggleRow(
                    title = "Force WRITE_TYPE_NO_RESPONSE",
                    subtitle = "Prevents GATT 0x0E prepared-write drops on older/MTU-23 firmware (auto-detected if triggered)",
                    checked = active?.preferNoResponseWrite == true,
                    onCheckedChange = viewModel::setAdaptiveNoResponseOverride,
                )

                OutlinedButton(
                    onClick = { showPasscodeDialog = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Update Saved BLE Passcode")
                }
            }
        }

        // 3b. Multi-Operator Beacon (MOB Mode)
        val mobCfg = prefs.mobConfig
        val mobSnap = state.mobSnapshot
        var mobNameDraft by remember(mobCfg.operatorName) { mutableStateOf(mobCfg.operatorName) }
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "Multi-Operator Beacon (MOB Mode)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "Share the thermostat's single BLE slot across multiple phones/tablets over local Bluetooth beacons (no Wi-Fi needed). A requesting operator notifies the active Primary and automatically assumes control if the Primary is AFK past the timeout.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ToggleRow(
                    title = "Enable MOB Mode",
                    subtitle = if (mobCfg.enabled) mobSnap.statusLine else "Broadcast primary lease & allow cooperative handoffs",
                    checked = mobCfg.enabled,
                    onCheckedChange = { enabled ->
                        viewModel.updateMobConfig { it.copy(enabled = enabled) }
                    },
                )
                if (mobCfg.enabled) {
                    if (!state.mobAdvertiserSupported) {
                        Text(
                            "This device's Bluetooth chip does not support BLE advertising; MOB listen-only Standby still works.",
                            style = MaterialTheme.typography.labelSmall,
                            color = FaultRed,
                        )
                    }
                    if (!state.hasBleAdvertisePermission || !state.hasNotificationPermission) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            if (!state.hasBleAdvertisePermission) {
                                Button(
                                    onClick = onRequestBlePermissions,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Grant BLE Advertise", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (!state.hasNotificationPermission) {
                                OutlinedButton(
                                    onClick = onRequestNotificationPermission,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Allow Alerts", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        OutlinedTextField(
                            value = mobNameDraft,
                            onValueChange = { mobNameDraft = it.take(8) },
                            label = { Text("Operator Callsign (max 8 chars)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(onClick = {
                            viewModel.updateMobConfig { it.copy(operatorName = mobNameDraft.trim().take(8)) }
                        }) {
                            Text("Save")
                        }
                    }
                    var handoffDraft by remember(mobCfg.handoffTimeoutSeconds) {
                        mutableFloatStateOf(mobCfg.handoffTimeoutSeconds.toFloat())
                    }
                    val handoffPreview = ((handoffDraft / 5f).roundToInt() * 5).coerceIn(5, 60)
                    Text(
                        "AFK Handoff Notification Timeout: ${handoffPreview}s",
                        style = MaterialTheme.typography.labelSmall,
                        color = BleEmerald,
                    )
                    Slider(
                        value = handoffDraft,
                        onValueChange = { handoffDraft = it },
                        onValueChangeFinished = {
                            val sec = ((handoffDraft / 5f).roundToInt() * 5).coerceIn(5, 60)
                            if (sec != mobCfg.handoffTimeoutSeconds) {
                                viewModel.updateMobConfig { it.copy(handoffTimeoutSeconds = sec) }
                            }
                        },
                        valueRange = 5f..60f,
                        steps = 10,
                    )
                    var leaseDraft by remember(mobCfg.leaseTimeoutSeconds) {
                        mutableFloatStateOf(mobCfg.leaseTimeoutSeconds.toFloat())
                    }
                    val leasePreview = ((leaseDraft / 5f).roundToInt() * 5).coerceIn(10, 60)
                    Text(
                        "Stale Primary Lease Timeout: ${leasePreview}s",
                        style = MaterialTheme.typography.labelSmall,
                    )
                    Slider(
                        value = leaseDraft,
                        onValueChange = { leaseDraft = it },
                        onValueChangeFinished = {
                            val sec = ((leaseDraft / 5f).roundToInt() * 5).coerceIn(10, 60)
                            if (sec != mobCfg.leaseTimeoutSeconds) {
                                viewModel.updateMobConfig { it.copy(leaseTimeoutSeconds = sec) }
                            }
                        },
                        valueRange = 10f..60f,
                        steps = 9,
                    )
                    ToggleRow(
                        title = "Auto-Request Primary When BLE Busy",
                        subtitle = "Automatically send a MOB handoff request if another operator holds the BLE slot when you open the app",
                        checked = mobCfg.autoRequestOnBusy,
                        onCheckedChange = { auto ->
                            viewModel.updateMobConfig { it.copy(autoRequestOnBusy = auto) }
                        },
                    )
                }
            }
        }

        // 4. Thermostat Alerts & Clock Sync
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Clock & Temperature Alerts", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                Button(onClick = viewModel::syncClockNow, modifier = Modifier.fillMaxWidth()) {
                    Text("Sync Thermostat Clock & Timezone Now")
                }

                ToggleRow(
                    title = "Micro-Air Push Alerts",
                    subtitle = "Alert when RV exceeds high/low limits",
                    checked = alertPush,
                    onCheckedChange = {
                        alertEdited = true
                        alertPush = it
                    },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = alertLower,
                        onValueChange = {
                            alertEdited = true
                            alertLower = it.filter(Char::isDigit)
                        },
                        label = { Text("Low Limit (°F)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = alertUpper,
                        onValueChange = {
                            alertEdited = true
                            alertUpper = it.filter(Char::isDigit)
                        },
                        label = { Text("High Limit (°F)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                OutlinedButton(
                    onClick = {
                        viewModel.saveAlertLimits(
                            push = alertPush,
                            upperF = alertUpper.toIntOrNull() ?: 95,
                            lowerF = alertLower.toIntOrNull() ?: 45,
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Save Alert Limits")
                }
            }
        }

        // 5. Schedule Reader / Toggle Viewer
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
                Text("Thermostat Schedule", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                val dayLabels = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    dayLabels.forEachIndexed { idx, label ->
                        FilterChip(
                            selected = selectedDay == idx,
                            enabled = !state.scheduleBusy,
                            onClick = {
                                selectedDay = idx
                                viewModel.loadSchedule(idx)
                            },
                            label = {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                )
                            },
                        )
                    }
                }
                Button(
                    onClick = { viewModel.loadSchedule(selectedDay) },
                    enabled = !state.scheduleBusy,
                ) {
                    if (state.scheduleBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text("Load ${dayLabels[selectedDay]} Schedule")
                }

                state.loadedSchedule?.let { day ->
                    if (day.events.isEmpty()) {
                        Text("No events configured for ${dayLabels[day.dayIndex]}.", style = MaterialTheme.typography.bodySmall)
                    } else {
                        val fuelProfile = active?.defaultFurnaceProfile ?: FurnaceProfile()
                        day.events.forEachIndexed { i, ev ->
                            val modeName = fuelProfile.shortNameFor(EasyTouchMode.fromCode(ev.modeNum))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = String.format("%02d:%02d · %s · %d°/%d°F", ev.hour, ev.minute, modeName, ev.heatSp, ev.coolSp),
                                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 10.dp),
                                )
                                Switch(
                                    checked = ev.enabled,
                                    enabled = !state.scheduleBusy,
                                    onCheckedChange = { enabled ->
                                        val updated = day.events.toMutableList()
                                        updated[i] = ev.copy(enabled = enabled)
                                        viewModel.saveSchedule(day.dayIndex, updated)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        // 6. Thermostat Wi-Fi Provisioning (2.4 GHz over BLE)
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
                Text("Provision Thermostat Wi-Fi (2.4 GHz)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "Scan nearby 2.4 GHz networks from the thermostat over BLE and send credentials directly.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = viewModel::scanThermostatWifi,
                    enabled = !state.wifiScanBusy,
                ) {
                    if (state.wifiScanBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text("Scan Networks via Thermostat")
                }
                if (state.scannedWifiSsids.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(0.dp),
                    ) {
                        state.scannedWifiSsids.take(8).forEach { ssid ->
                            FilterChip(
                                selected = wifiSsid == ssid,
                                onClick = { wifiSsid = ssid },
                                label = {
                                    Text(
                                        text = ssid,
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = wifiSsid,
                    onValueChange = { wifiSsid = it },
                    label = { Text("2.4 GHz Network SSID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = wifiPassword,
                    onValueChange = { wifiPassword = it },
                    label = { Text("Wi-Fi Password") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = { viewModel.provisionThermostatWifi(wifiSsid, wifiPassword) },
                    enabled = wifiSsid.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Send Wi-Fi Credentials to Thermostat")
                }
            }
        }

        // 7. Maintenance Actions
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Maintenance", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                OutlinedButton(onClick = viewModel::calibrateThermostat, modifier = Modifier.fillMaxWidth()) {
                    Text("Recalibrate Wall Touchscreen")
                }
                Button(
                    onClick = { showRebootConfirm = true },
                    colors = ButtonDefaults.buttonColors(containerColor = FaultRed),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Reboot Thermostat")
                }
            }
        }

        Spacer(Modifier.height(12.dp))
    }

    if (showRebootConfirm) {
        AlertDialog(
            onDismissRequest = { showRebootConfirm = false },
            title = { Text("Reboot Thermostat?") },
            text = { Text("Sends a clean reset command to restart the EasyTouch wall unit. BLE will drop briefly while it reboots.") },
            confirmButton = {
                TextButton(onClick = {
                    showRebootConfirm = false
                    viewModel.rebootThermostat()
                }) { Text("Reboot", color = FaultRed) }
            },
            dismissButton = {
                TextButton(onClick = { showRebootConfirm = false }) { Text("Cancel") }
            },
        )
    }

    if (showPasscodeDialog) {
        AlertDialog(
            onDismissRequest = {
                passcodeDraft = ""
                showPasscodeDialog = false
            },
            title = { Text("Update BLE Passcode") },
            text = {
                OutlinedTextField(
                    value = passcodeDraft,
                    onValueChange = { passcodeDraft = it },
                    label = { Text("Micro-Air Password (blank = none)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.updateActiveBlePasscode(passcodeDraft)
                    passcodeDraft = ""
                    showPasscodeDialog = false
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = {
                    passcodeDraft = ""
                    showPasscodeDialog = false
                }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
