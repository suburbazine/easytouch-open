package dev.easytouch.rv.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.sensors.AssignedBtSensor
import dev.easytouch.rv.sensors.BtSensorReading
import dev.easytouch.rv.sensors.MultiSensorAggregation
import dev.easytouch.rv.sensors.SensorBrand
import dev.easytouch.rv.sensors.SensorRole
import dev.easytouch.rv.sensors.ThermalMath
import dev.easytouch.rv.sensors.VirtualDemandState
import dev.easytouch.rv.ui.ThermostatUiState
import dev.easytouch.rv.ui.ThermostatViewModel
import dev.easytouch.rv.ui.theme.BleEmerald
import dev.easytouch.rv.ui.theme.CoolCyan
import dev.easytouch.rv.ui.theme.FaultRed
import dev.easytouch.rv.ui.theme.WarnGold
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private enum class SensorSubTab(val label: String) {
    SENSORS("BT Sensors"),
    VIRTUAL("Zone Control"),
    ALERTS("Drift Alerts"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SensorsScreen(
    state: ThermostatUiState,
    viewModel: ThermostatViewModel,
    onRequestBlePermissions: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var subTab by rememberSaveable { mutableStateOf(SensorSubTab.SENSORS) }
    var editingSensor by remember { mutableStateOf<AssignedBtSensor?>(null) }

    DisposableEffect(state.hasBlePermissions) {
        if (state.hasBlePermissions) {
            viewModel.setSensorDiscoveryActive(true)
        }
        onDispose {
            viewModel.setSensorDiscoveryActive(false)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val tabs = SensorSubTab.entries
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            tabs.forEachIndexed { idx, t ->
                SegmentedButton(
                    selected = subTab == t,
                    onClick = { subTab = t },
                    shape = SegmentedButtonDefaults.itemShape(index = idx, count = tabs.size),
                    icon = {},
                    label = {
                        Text(
                            text = t.label,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
        }

        when (subTab) {
            SensorSubTab.SENSORS -> SensorDiscoverySection(
                state = state,
                viewModel = viewModel,
                onRequestBlePermissions = onRequestBlePermissions,
                onEditSensor = { editingSensor = it },
            )
            SensorSubTab.VIRTUAL -> VirtualZoneControlSection(state, viewModel)
            SensorSubTab.ALERTS -> DriftAlertsConfigSection(state, viewModel, onRequestNotificationPermission)
        }

        Spacer(Modifier.height(12.dp))
    }

    editingSensor?.let { initial ->
        AssignSensorDialog(
            initial = initial,
            state = state,
            onDismiss = { editingSensor = null },
            onSave = { updated ->
                viewModel.upsertAssignedSensor(updated)
                editingSensor = null
            },
        )
    }
}

@Composable
private fun SensorDiscoverySection(
    state: ThermostatUiState,
    viewModel: ThermostatViewModel,
    onRequestBlePermissions: () -> Unit,
    onEditSensor: (AssignedBtSensor) -> Unit,
) {
    val useC = state.preferences.useCelsius
    val assigned = state.preferences.assignedSensors
    val assignedMacs = assigned.map { it.mac.uppercase() }.toSet()
    val readings = state.btSensorReadings
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000L)
            now = System.currentTimeMillis()
        }
    }

    // 1. Assigned Sensors Card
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
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Sensors, contentDescription = null, tint = BleEmerald)
                Spacer(Modifier.width(8.dp))
                Text(
                    "Assigned RV Environment Sensors",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (assigned.isEmpty()) {
                Text(
                    "No BT sensors assigned yet. Nearby passive BLE sensors (Aranet4 CO₂, Aranet Radon, Govee, RuuviTag, SwitchBot, Shelly BLU / BTHome v2, Xiaomi ATC/PVVX, Inkbird) appear below automatically without using the thermostat's BLE connection.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                for (sensor in assigned) {
                    val live = readings[sensor.mac.uppercase()]
                    val tempF = live?.tempF?.plus(sensor.tempOffsetF)
                    val ageSec = live?.let { ((now - it.timestampMs) / 1000L).coerceAtLeast(0L) }
                    val roleDesc = when (sensor.role) {
                        SensorRole.ZONE_CONTROL -> {
                            val zId = sensor.zoneId ?: 0
                            "Controls ${state.activeThermostat?.zoneLabel(zId) ?: "Zone ${zId + 1}"}"
                        }
                        else -> sensor.role.label
                    }

                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(
                                    text = sensor.customName,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "$roleDesc · ${sensor.brand.label}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = BleEmerald,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val metricLine = if (live != null) {
                                    if (live.smartHomeDisabledHint) {
                                        "Enable 'Smart Home integration' in Aranet Home app"
                                    } else {
                                        val parts = buildList {
                                            tempF?.let { add(formatTempDouble(it, useC)) }
                                            live.humidityPercent?.let { add("${it.roundToInt()}% RH") }
                                            live.co2Ppm?.let { add("CO₂ $it ppm") }
                                            live.radonBqM3?.let { bq ->
                                                if (state.preferences.driftAlertConfig.radonUsePciL) {
                                                    add(String.format("Radon %.2f pCi/L", bq / 37.0))
                                                } else {
                                                    add("Radon $bq Bq/m³")
                                                }
                                            }
                                            live.pressureHpa?.let { add(String.format("%.0f hPa", it)) }
                                            live.batteryPercent?.let { add("Bat $it%") }
                                        }
                                        "${parts.joinToString(" · ")} (${ageSec}s ago)"
                                    }
                                } else {
                                    "Waiting for BLE broadcast… (${sensor.mac})"
                                }
                                Text(
                                    text = metricLine,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (live?.smartHomeDisabledHint == true) WarnGold else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { onEditSensor(sensor) }) {
                                Icon(Icons.Rounded.Edit, contentDescription = "Edit sensor")
                            }
                            IconButton(onClick = { viewModel.removeAssignedSensor(sensor.mac) }) {
                                Icon(Icons.Rounded.Delete, contentDescription = "Remove sensor")
                            }
                        }
                    }
                }
            }
        }
    }

    // 2. Nearby Discovered Passive BLE Sensors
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Text(
                        "Nearby Passive Sensors",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (state.isSensorScannerActive) {
                        Spacer(Modifier.width(8.dp))
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    }
                }
                if (!state.hasBlePermissions) {
                    Button(onClick = onRequestBlePermissions) { Text("Allow BLE") }
                }
            }

            Text(
                "Supports Aranet4 (CO₂), Aranet Radon / Rn+, Aranet2, Govee (H5075/H5074/H510x/H5179), RuuviTag, BTHome v2 (Shelly BLU / PVVX), SwitchBot, ATC1441, and Inkbird.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            val unassigned = readings.values
                .filterNot { it.mac.uppercase() in assignedMacs }
                .sortedByDescending { it.rssi }

            if (unassigned.isEmpty()) {
                Text(
                    if (state.isSensorScannerActive) "Listening passively for nearby environmental sensor advertisements…"
                    else "Enable Bluetooth permissions to listen for nearby BT sensors.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                for (r: BtSensorReading in unassigned) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(
                                    text = r.advertisedName,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (r.smartHomeDisabledHint) {
                                    Text(
                                        text = "Enable 'Smart Home integration' in Aranet Home app to read passively",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = WarnGold,
                                    )
                                } else {
                                    val parts = buildList {
                                        r.tempF?.let { t ->
                                            val eff = ThermalMath.effectiveTempF(t, r.humidityPercent)
                                            val tempStr = formatTempDouble(t, useC)
                                            if (kotlin.math.abs(eff - t) >= 0.4) {
                                                add("$tempStr (Eff ${formatTempDouble(eff, useC)})")
                                            } else {
                                                add(tempStr)
                                            }
                                        }
                                        r.humidityPercent?.let { add("${it.roundToInt()}% RH") }
                                        r.co2Ppm?.let { add("CO₂ $it ppm") }
                                        r.radonBqM3?.let { bq ->
                                            if (state.preferences.driftAlertConfig.radonUsePciL) {
                                                add(String.format("Radon %.2f pCi/L", bq / 37.0))
                                            } else {
                                                add("Radon $bq Bq/m³")
                                            }
                                        }
                                    }
                                    Text(
                                        text = parts.joinToString(" · ").ifEmpty { "Active Aranet sensor" },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = CoolCyan,
                                    )
                                }
                                val batText = r.batteryPercent?.let { " · Bat $it%" }.orEmpty()
                                val presText = r.pressureHpa?.let { String.format(" · %.0f hPa", it) }.orEmpty()
                                Text(
                                    text = "${r.brand.label} · ${r.mac} · ${r.rssi} dBm$presText$batText",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Button(onClick = {
                                val defaultRole = if (r.tempF == null) SensorRole.MONITOR_ONLY else SensorRole.ZONE_CONTROL
                                onEditSensor(
                                    AssignedBtSensor(
                                        mac = r.mac.uppercase(),
                                        customName = r.advertisedName,
                                        brand = r.brand,
                                        role = defaultRole,
                                        zoneId = if (defaultRole == SensorRole.ZONE_CONTROL) state.selectedZoneId else null,
                                    ),
                                )
                            }) { Text("Assign") }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VirtualZoneControlSection(
    state: ThermostatUiState,
    viewModel: ThermostatViewModel,
) {
    val active = state.activeThermostat
    val status = state.status
    val useC = state.preferences.useCelsius

    if (active == null) {
        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
            Text(
                "Connect to an EasyTouch thermostat first to enable BT-sensor virtual zone control.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(16.dp),
            )
        }
        return
    }

    val zoneIds = status?.sortedZoneIds?.ifEmpty { listOf(0) } ?: listOf(0)
    for (zId in zoneIds) {
        val vCfg = active.virtualControlFor(zId)
        val assignedForZone = state.preferences.assignedSensors.filter {
            it.role == SensorRole.ZONE_CONTROL && it.zoneId == zId
        }
        val snap = state.virtualZoneSnapshots[zId]
        val zoneLabel = active.zoneLabel(zId)

        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            border = if (vCfg.enabled) BorderStroke(1.dp, BleEmerald.copy(alpha = 0.5f)) else null,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                        Text(
                            "$zoneLabel — BT Sensor Control",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            if (assignedForZone.isEmpty()) "Assign a BT sensor to this zone in the BT Sensors tab first"
                            else "Sensors: ${assignedForZone.joinToString { it.customName }}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = vCfg.enabled,
                        enabled = assignedForZone.isNotEmpty() || vCfg.enabled,
                        onCheckedChange = { enabled ->
                            viewModel.updateZoneVirtualControl(zId) { it.copy(enabled = enabled) }
                        },
                    )
                }

                if (snap != null) {
                    val badgeColor = when (snap.demandState) {
                        VirtualDemandState.STALE_FALLBACK -> FaultRed
                        VirtualDemandState.CALLING_COOL -> CoolCyan
                        VirtualDemandState.CALLING_HEAT -> WarnGold
                        else -> BleEmerald
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = badgeColor.copy(alpha = 0.14f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = snap.summary,
                                style = MaterialTheme.typography.labelMedium,
                                color = badgeColor,
                                fontWeight = FontWeight.SemiBold,
                            )
                            snap.remoteTempF?.let { rTemp ->
                                val effText = snap.effectiveTempF?.let { " · Effective ${formatTempDouble(it, useC)}" }.orEmpty()
                                val rhText = snap.remoteHumidity?.let { " · ${it.roundToInt()}% RH" }.orEmpty()
                                Text(
                                    text = "Remote ${formatTempDouble(rTemp, useC)}$effText$rhText",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                }

                if (assignedForZone.size > 1) {
                    Text("Multi-Sensor Aggregation", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    val aggs = MultiSensorAggregation.entries
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        aggs.forEachIndexed { idx, agg ->
                            SegmentedButton(
                                selected = vCfg.aggregation == agg,
                                onClick = { viewModel.updateZoneVirtualControl(zId) { it.copy(aggregation = agg) } },
                                shape = SegmentedButtonDefaults.itemShape(index = idx, count = aggs.size),
                                icon = {},
                                label = { Text(agg.label.substringBefore(" "), maxLines = 1) },
                            )
                        }
                    }
                }

                SimpleSwitchRow(
                    title = "Effective Temperature Regulation",
                    subtitle = "Accounts for indoor humidity (Heat Index / comfort offset) so humid days cool until cabin actually feels on-target",
                    checked = vCfg.useEffectiveTemp,
                    onCheckedChange = { on -> viewModel.updateZoneVirtualControl(zId) { it.copy(useEffectiveTemp = on) } },
                )

                SimpleSwitchRow(
                    title = "Dynamic Cooling Fan Output",
                    subtitle = "Automatically stages roof blower High / Medium / Low by cooling demand and humidity (3-min anti-hunt dwell)",
                    checked = vCfg.dynamicCoolingFan,
                    onCheckedChange = { on -> viewModel.updateZoneVirtualControl(zId) { it.copy(dynamicCoolingFan = on) } },
                )

                SimpleSwitchRow(
                    title = "Exterior-Based Dynamic Hysteresis",
                    subtitle = "Uses exterior BT sensor (or OAT) to widen cycle gap in mild weather and tighten it in extreme heat/cold",
                    checked = vCfg.exteriorHysteresisEnabled,
                    onCheckedChange = { on -> viewModel.updateZoneVirtualControl(zId) { it.copy(exteriorHysteresisEnabled = on) } },
                )

                if (vCfg.exteriorHysteresisEnabled) {
                    var mildGapDraft by remember(active.id, zId, vCfg.mildGapF) {
                        mutableFloatStateOf(vCfg.mildGapF.toFloat())
                    }
                    val mildGapPreview = (mildGapDraft * 2f).roundToInt() / 2.0
                    Text(
                        String.format("Mild-Weather Gap: %.1f°F (prevents short-cycling)", mildGapPreview),
                        style = MaterialTheme.typography.labelSmall,
                    )
                    Slider(
                        value = mildGapDraft,
                        onValueChange = { mildGapDraft = it },
                        onValueChangeFinished = {
                            val rounded = (mildGapDraft * 2f).roundToInt() / 2.0
                            if (rounded != vCfg.mildGapF) {
                                viewModel.updateZoneVirtualControl(zId) { it.copy(mildGapF = rounded) }
                            }
                        },
                        valueRange = 1.5f..5.0f,
                        steps = 6,
                    )

                    var extremeGapDraft by remember(active.id, zId, vCfg.extremeGapF) {
                        mutableFloatStateOf(vCfg.extremeGapF.toFloat())
                    }
                    val extremeGapPreview = (extremeGapDraft * 2f).roundToInt() / 2.0
                    Text(
                        String.format("Extreme-Weather Gap: %.1f°F (tight control under heavy load)", extremeGapPreview),
                        style = MaterialTheme.typography.labelSmall,
                    )
                    Slider(
                        value = extremeGapDraft,
                        onValueChange = { extremeGapDraft = it },
                        onValueChangeFinished = {
                            val rounded = (extremeGapDraft * 2f).roundToInt() / 2.0
                            if (rounded != vCfg.extremeGapF) {
                                viewModel.updateZoneVirtualControl(zId) { it.copy(extremeGapF = rounded) }
                            }
                        },
                        valueRange = 0.5f..3.0f,
                        steps = 4,
                    )
                }

                var minOnDraft by remember(active.id, zId, vCfg.minCycleOnMinutes) {
                    mutableFloatStateOf(vCfg.minCycleOnMinutes.toFloat())
                }
                var minOffDraft by remember(active.id, zId, vCfg.minCycleOffMinutes) {
                    mutableFloatStateOf(vCfg.minCycleOffMinutes.toFloat())
                }
                Text(
                    "Anti-Short-Cycle Min On: ${minOnDraft.roundToInt()} min  ·  Min Off: ${minOffDraft.roundToInt()} min",
                    style = MaterialTheme.typography.labelSmall,
                )
                Slider(
                    value = minOnDraft,
                    onValueChange = { minOnDraft = it },
                    onValueChangeFinished = {
                        val next = minOnDraft.roundToInt()
                        if (next != vCfg.minCycleOnMinutes) {
                            viewModel.updateZoneVirtualControl(zId) { it.copy(minCycleOnMinutes = next) }
                        }
                    },
                    valueRange = 1f..15f,
                    steps = 13,
                )
                Slider(
                    value = minOffDraft,
                    onValueChange = { minOffDraft = it },
                    onValueChangeFinished = {
                        val next = minOffDraft.roundToInt()
                        if (next != vCfg.minCycleOffMinutes) {
                            viewModel.updateZoneVirtualControl(zId) { it.copy(minCycleOffMinutes = next) }
                        }
                    },
                    valueRange = 1f..15f,
                    steps = 13,
                )

                var maxOffsetDraft by remember(active.id, zId, vCfg.maxWallOffsetF) {
                    mutableFloatStateOf(vCfg.maxWallOffsetF.toFloat())
                }
                Text(
                    "Max Safe Wall Setpoint Offset: ±${maxOffsetDraft.roundToInt()}°F (safety clamp around target)",
                    style = MaterialTheme.typography.labelSmall,
                )
                Slider(
                    value = maxOffsetDraft,
                    onValueChange = { maxOffsetDraft = it },
                    onValueChangeFinished = {
                        val next = maxOffsetDraft.roundToInt()
                        if (next != vCfg.maxWallOffsetF) {
                            viewModel.updateZoneVirtualControl(zId) { it.copy(maxWallOffsetF = next) }
                        }
                    },
                    valueRange = 3f..8f,
                    steps = 4,
                )
            }
        }
    }
}

@Composable
private fun DriftAlertsConfigSection(
    state: ThermostatUiState,
    viewModel: ThermostatViewModel,
    onRequestNotificationPermission: () -> Unit,
) {
    val cfg = state.preferences.driftAlertConfig

    if (!state.hasNotificationPermission) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                    Text("Enable Alert Notifications", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text("Allow Android notifications so you're alerted immediately if a zone slides out of control.", style = MaterialTheme.typography.bodySmall)
                }
                Button(onClick = onRequestNotificationPermission) { Text("Allow") }
            }
        }
    }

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
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.NotificationsActive, contentDescription = null, tint = WarnGold)
                Spacer(Modifier.width(8.dp))
                Text("Runaway & Drift Protection", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }

            SimpleSwitchRow(
                title = "Monitor All Zones for Drift & Runaway",
                subtitle = "Detects wrong-direction thermal slope while HVAC is active (e.g., tripped breaker, coil freeze, out of fuel), setpoint drift, and pet/plumbing bounds",
                checked = cfg.enabled,
                onCheckedChange = { on -> viewModel.updateDriftAlertConfig { it.copy(enabled = on) } },
            )

            if (cfg.enabled) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

                var maxDriftDraft by remember(cfg.maxDriftFromTargetF) {
                    mutableFloatStateOf(cfg.maxDriftFromTargetF.toFloat())
                }
                Text(
                    String.format("Max Excursion From Target: %.1f°F", maxDriftDraft.roundToInt().toDouble()),
                    style = MaterialTheme.typography.labelSmall,
                )
                Slider(
                    value = maxDriftDraft,
                    onValueChange = { maxDriftDraft = it },
                    onValueChangeFinished = {
                        val next = maxDriftDraft.roundToInt().toDouble()
                        if (next != cfg.maxDriftFromTargetF) {
                            viewModel.updateDriftAlertConfig { it.copy(maxDriftFromTargetF = next) }
                        }
                    },
                    valueRange = 3f..10f,
                    steps = 6,
                )

                var runawayWindowDraft by remember(cfg.runawaySlopeWindowMinutes) {
                    mutableFloatStateOf(cfg.runawaySlopeWindowMinutes.toFloat())
                }
                Text(
                    "Runaway Slope Check Window: ${runawayWindowDraft.roundToInt()} min (flags ≥ ${String.format("%.1f", cfg.minRunawayDeltaF)}°F wrong-way move)",
                    style = MaterialTheme.typography.labelSmall,
                )
                Slider(
                    value = runawayWindowDraft,
                    onValueChange = { runawayWindowDraft = it },
                    onValueChangeFinished = {
                        val next = runawayWindowDraft.roundToInt()
                        if (next != cfg.runawaySlopeWindowMinutes) {
                            viewModel.updateDriftAlertConfig { it.copy(runawaySlopeWindowMinutes = next) }
                        }
                    },
                    valueRange = 10f..30f,
                    steps = 3,
                )

                var freezeAlertDraft by remember(cfg.freezeAlertF) {
                    mutableFloatStateOf(cfg.freezeAlertF.toFloat())
                }
                Text("Freeze Safety Floor: ${freezeAlertDraft.roundToInt()}°F", style = MaterialTheme.typography.labelSmall)
                Slider(
                    value = freezeAlertDraft,
                    onValueChange = { freezeAlertDraft = it },
                    onValueChangeFinished = {
                        val next = freezeAlertDraft.roundToInt()
                        if (next != cfg.freezeAlertF) {
                            viewModel.updateDriftAlertConfig { it.copy(freezeAlertF = next) }
                        }
                    },
                    valueRange = 35f..55f,
                    steps = 19,
                )

                var overheatAlertDraft by remember(cfg.overheatAlertF) {
                    mutableFloatStateOf(cfg.overheatAlertF.toFloat())
                }
                Text("Overheat / Pet Safety Ceiling: ${overheatAlertDraft.roundToInt()}°F", style = MaterialTheme.typography.labelSmall)
                Slider(
                    value = overheatAlertDraft,
                    onValueChange = { overheatAlertDraft = it },
                    onValueChangeFinished = {
                        val next = overheatAlertDraft.roundToInt()
                        if (next != cfg.overheatAlertF) {
                            viewModel.updateDriftAlertConfig { it.copy(overheatAlertF = next) }
                        }
                    },
                    valueRange = 78f..100f,
                    steps = 21,
                )

                var highHumidityDraft by remember(cfg.highHumidityPercent) {
                    mutableFloatStateOf(cfg.highHumidityPercent.toFloat())
                }
                Text("High Humidity Alert: ${highHumidityDraft.roundToInt()}% RH", style = MaterialTheme.typography.labelSmall)
                Slider(
                    value = highHumidityDraft,
                    onValueChange = { highHumidityDraft = it },
                    onValueChangeFinished = {
                        val next = highHumidityDraft.roundToInt()
                        if (next != cfg.highHumidityPercent) {
                            viewModel.updateDriftAlertConfig { it.copy(highHumidityPercent = next) }
                        }
                    },
                    valueRange = 60f..85f,
                    steps = 4,
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                Text("Aranet Air Quality Thresholds", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)

                var highCo2Draft by remember(cfg.highCo2Ppm) {
                    mutableFloatStateOf(cfg.highCo2Ppm.toFloat())
                }
                val warnCo2Preview = (highCo2Draft / 100f).roundToInt() * 100
                val critCo2Preview = (warnCo2Preview + 600).coerceAtMost(3000)
                Text("CO₂ Warning Alert: $warnCo2Preview ppm (Critical: $critCo2Preview ppm)", style = MaterialTheme.typography.labelSmall)
                Slider(
                    value = highCo2Draft,
                    onValueChange = { highCo2Draft = it },
                    onValueChangeFinished = {
                        val warn = (highCo2Draft / 100f).roundToInt() * 100
                        val crit = (warn + 600).coerceAtMost(3000)
                        if (warn != cfg.highCo2Ppm || crit != cfg.criticalCo2Ppm) {
                            viewModel.updateDriftAlertConfig { it.copy(highCo2Ppm = warn, criticalCo2Ppm = crit) }
                        }
                    },
                    valueRange = 800f..2000f,
                    steps = 11,
                )

                SimpleSwitchRow(
                    title = "Display Radon in pCi/L (US EPA)",
                    subtitle = "Off = Bq/m³ (1 pCi/L = 37 Bq/m³)",
                    checked = cfg.radonUsePciL,
                    onCheckedChange = { usePci -> viewModel.updateDriftAlertConfig { it.copy(radonUsePciL = usePci) } },
                )

                var radonWarnDraft by remember(cfg.radonWarningBqM3) {
                    mutableFloatStateOf(cfg.radonWarningBqM3.toFloat())
                }
                val radonBqPreview = (radonWarnDraft / 10f).roundToInt() * 10
                val radonWarnLabel = if (cfg.radonUsePciL) {
                    String.format("Radon Warning: %.1f pCi/L (%d Bq/m³)", radonBqPreview / 37.0, radonBqPreview)
                } else {
                    "Radon Warning: $radonBqPreview Bq/m³"
                }
                Text(radonWarnLabel, style = MaterialTheme.typography.labelSmall)
                Slider(
                    value = radonWarnDraft,
                    onValueChange = { radonWarnDraft = it },
                    onValueChangeFinished = {
                        val bq = (radonWarnDraft / 10f).roundToInt() * 10
                        val crit = (bq + 48).coerceAtMost(400)
                        if (bq != cfg.radonWarningBqM3 || crit != cfg.radonCriticalBqM3) {
                            viewModel.updateDriftAlertConfig { it.copy(radonWarningBqM3 = bq, radonCriticalBqM3 = crit) }
                        }
                    },
                    valueRange = 40f..250f,
                    steps = 20,
                )

                var staleSensorDraft by remember(cfg.staleSensorMinutes) {
                    mutableFloatStateOf(cfg.staleSensorMinutes.toFloat())
                }
                Text("Stale BT Sensor Fallback Timeout: ${staleSensorDraft.roundToInt()} min", style = MaterialTheme.typography.labelSmall)
                Slider(
                    value = staleSensorDraft,
                    onValueChange = { staleSensorDraft = it },
                    onValueChangeFinished = {
                        val next = staleSensorDraft.roundToInt()
                        if (next != cfg.staleSensorMinutes) {
                            viewModel.updateDriftAlertConfig { it.copy(staleSensorMinutes = next) }
                        }
                    },
                    valueRange = 2f..15f,
                    steps = 12,
                )
            }
        }
    }
}

@Composable
private fun AssignSensorDialog(
    initial: AssignedBtSensor,
    state: ThermostatUiState,
    onDismiss: () -> Unit,
    onSave: (AssignedBtSensor) -> Unit,
) {
    var name by remember(initial.mac) { mutableStateOf(initial.customName) }
    var role by remember(initial.mac) { mutableStateOf(initial.role) }
    var zoneId by remember(initial.mac) { mutableStateOf(initial.zoneId ?: state.selectedZoneId) }
    var offsetF by remember(initial.mac) { mutableDoubleStateOf(initial.tempOffsetF) }
    val zoneIds = state.status?.sortedZoneIds?.ifEmpty { listOf(0) } ?: listOf(0, 1, 2)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Configure BT Sensor") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Friendly Name (e.g. Bedroom, Under Awning)") },
                    singleLine = true,
                )
                Text("Sensor Role", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(SensorRole.ZONE_CONTROL, SensorRole.EXTERIOR, SensorRole.MONITOR_ONLY).forEach { r ->
                        FilterChip(
                            selected = role == r,
                            onClick = { role = r },
                            label = { Text(r.label, style = MaterialTheme.typography.labelSmall) },
                        )
                    }
                }
                if (role == SensorRole.ZONE_CONTROL) {
                    Text("Target Zone", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        zoneIds.forEach { z ->
                            val label = state.activeThermostat?.zoneLabel(z) ?: "Zone ${z + 1}"
                            FilterChip(
                                selected = zoneId == z,
                                onClick = { zoneId = z },
                                label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                            )
                        }
                    }
                }
                Text(
                    String.format("Calibration Offset: %+.1f°F", offsetF),
                    style = MaterialTheme.typography.labelSmall,
                )
                Slider(
                    value = offsetF.toFloat(),
                    onValueChange = { v -> offsetF = (v * 2f).roundToInt() / 2.0 },
                    valueRange = -5.0f..5.0f,
                    steps = 19,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(
                    initial.copy(
                        customName = name.trim().ifEmpty { initial.customName },
                        role = role,
                        zoneId = if (role == SensorRole.ZONE_CONTROL) zoneId else null,
                        tempOffsetF = offsetF,
                    ),
                )
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun SimpleSwitchRow(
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

private fun formatTempDouble(tempF: Double, useCelsius: Boolean): String =
    if (useCelsius) String.format("%.1f°C", (tempF - 32.0) * 5.0 / 9.0)
    else String.format("%.1f°F", tempF)
