package dev.easytouch.rv.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AcUnit
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Air
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.LocalFireDepartment
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.easytouch.rv.cloud.CloudConnectionState
import dev.easytouch.rv.data.TransportPreference
import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.EasyTouchMode
import dev.easytouch.rv.protocol.FanEncoding
import dev.easytouch.rv.protocol.FurnaceFuelType
import dev.easytouch.rv.protocol.FurnaceProfile
import dev.easytouch.rv.protocol.FurnaceSystemStyle
import dev.easytouch.rv.protocol.HvacActiveState
import dev.easytouch.rv.protocol.ModeCategory
import dev.easytouch.rv.sensors.AlertSeverity
import dev.easytouch.rv.sensors.AssignedBtSensor
import dev.easytouch.rv.sensors.AutomationActionType
import dev.easytouch.rv.sensors.AutomationRuleState
import dev.easytouch.rv.sensors.BtSensorReading
import dev.easytouch.rv.sensors.MultiSensorAggregation
import dev.easytouch.rv.sensors.SensorAutomationPresets
import dev.easytouch.rv.sensors.SensorRole
import dev.easytouch.rv.sensors.ThermalMath
import kotlin.math.roundToInt

private enum class DesktopTab(val label: String, val icon: ImageVector) {
    CONTROL("Control", Icons.Rounded.Thermostat),
    SENSORS("Sensors", Icons.Rounded.Sensors),
    DEVICES("Devices", Icons.Rounded.Devices),
    DIAG("Diag", Icons.Rounded.Terminal),
    TOOLS("Tools", Icons.Rounded.Build),
}

@Composable
fun DesktopEasyTouchApp(controller: DesktopController) {
    val prefs by controller.preferences.collectAsState()
    val thermostats by controller.thermostats.collectAsState()
    val status by controller.liveStatus.collectAsState()
    val activeTransport by controller.activeTransport.collectAsState()
    val alerts by controller.activeAlerts.collectAsState()
    val banner by controller.bannerMessage.collectAsState()
    val isSyncing by controller.isSyncing.collectAsState()
    val resolvedOutdoorByZone by controller.resolvedOutdoorByZone.collectAsState()
    val mobPrimaryPeer by controller.mobPrimaryPeer.collectAsState()

    var currentTab by remember {
        mutableStateOf(if (thermostats.isEmpty()) DesktopTab.DEVICES else DesktopTab.CONTROL)
    }

    DesktopEasyTouchTheme(darkOverride = prefs.darkThemeOverride) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Row(modifier = Modifier.fillMaxSize()) {
                NavigationRail(
                    containerColor = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxHeight(),
                ) {
                    Spacer(Modifier.height(12.dp))
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(12.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Rounded.Thermostat,
                            contentDescription = "EasyTouch Open",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    DesktopTab.entries.forEach { tab ->
                        NavigationRailItem(
                            selected = currentTab == tab,
                            onClick = { currentTab = tab },
                            icon = {
                                if (tab == DesktopTab.SENSORS && alerts.isNotEmpty()) {
                                    BadgedBox(badge = { Badge { Text("${alerts.size}") } }) {
                                        Icon(tab.icon, contentDescription = tab.label)
                                    }
                                } else {
                                    Icon(tab.icon, contentDescription = tab.label)
                                }
                            },
                            label = { Text(tab.label) },
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    // Top status bar
                    val activeDev = thermostats.firstOrNull { it.id == prefs.activeThermostatId }
                        ?: thermostats.firstOrNull()
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        tonalElevation = 2.dp,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column {
                                Text(
                                    text = activeDev?.displayName ?: "EasyTouch Open",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                )
                                val subtitle = buildString {
                                    if (activeDev != null) {
                                        append(EasyTouchConstants.platformNameForPrefix(activeDev.modelPrefix))
                                        if (activeDev.serial.isNotBlank()) append(" · SN ${activeDev.serial}")
                                        status?.firmwareRev?.let { append(" · FW $it") }
                                    } else {
                                        append("Sign in to Micro-Air Cloud or scan local BLE in Devices")
                                    }
                                }
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                val activeOut = resolvedOutdoorByZone[prefs.activeZoneId]
                                val dispOutF = activeOut?.displayTempF?.roundToInt() ?: status?.outdoorTempF
                                if (dispOutF != null) {
                                    val badge = activeOut?.badgeLabel?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                                    val isStale = activeOut?.isStagnant == true
                                    val isSweeping = activeOut?.sweepInProgress == true
                                    PillChip(
                                        text = "${if (isStale) "OAT" else "Outside"} ${EasyTouchConstants.formatTemperature(dispOutF, prefs.useCelsius)}$badge",
                                        color = when {
                                            isSweeping -> CoolCyan.copy(alpha = 0.2f)
                                            isStale -> WarnGold.copy(alpha = 0.2f)
                                            else -> MaterialTheme.colorScheme.surfaceVariant
                                        },
                                        textColor = when {
                                            isSweeping -> CoolCyan
                                            isStale -> WarnGold
                                            else -> MaterialTheme.colorScheme.onSurface
                                        },
                                    )
                                }
                                if (isSyncing) {
                                    PillChip("Syncing…", WarnGold.copy(alpha = 0.2f), WarnGold)
                                }
                                val peer = mobPrimaryPeer
                                if (peer != null && activeTransport != DesktopActiveTransport.BLE) {
                                    PillChip(
                                        text = "MOB Primary: ${peer.operatorName}",
                                        color = CoolCyan.copy(alpha = 0.16f),
                                        textColor = CoolCyan,
                                    )
                                }
                                val (tColor, tBg) = when (activeTransport) {
                                    DesktopActiveTransport.BLE -> BleEmerald to BleEmerald.copy(alpha = 0.16f)
                                    DesktopActiveTransport.CLOUD -> CloudViolet to CloudViolet.copy(alpha = 0.16f)
                                    DesktopActiveTransport.NONE -> MaterialTheme.colorScheme.onSurfaceVariant to MaterialTheme.colorScheme.surfaceVariant
                                }
                                PillChip(activeTransport.label, tBg, tColor)
                                IconButton(onClick = { controller.refreshStatusNow() }) {
                                    Icon(Icons.Rounded.Refresh, contentDescription = "Refresh")
                                }
                            }
                        }
                    }

                    if (banner != null) {
                        Surface(color = MaterialTheme.colorScheme.primaryContainer) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(banner!!, style = MaterialTheme.typography.bodySmall)
                                IconButton(onClick = { controller.clearBanner() }, modifier = Modifier.size(24.dp)) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Dismiss", modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }

                    Box(modifier = Modifier.weight(1f).fillMaxWidth().padding(20.dp)) {
                        when (currentTab) {
                            DesktopTab.CONTROL -> ControlScreen(controller) { currentTab = DesktopTab.DEVICES }
                            DesktopTab.SENSORS -> SensorsScreen(controller)
                            DesktopTab.DEVICES -> DevicesScreen(controller)
                            DesktopTab.DIAG -> DiagnosticsScreen(controller)
                            DesktopTab.TOOLS -> ToolsScreen(controller)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PillChip(text: String, color: Color, textColor: Color) {
    Surface(color = color, shape = RoundedCornerShape(999.dp)) {
        Text(
            text = text,
            color = textColor,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
        )
    }
}

// ── 1. Control Tab ──────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ControlScreen(controller: DesktopController, onOpenDevices: () -> Unit) {
    val thermostats by controller.thermostats.collectAsState()
    val prefs by controller.preferences.collectAsState()
    val status by controller.liveStatus.collectAsState()
    val zoneConfigs by controller.zoneConfigs.collectAsState()
    val snapshots by controller.virtualSnapshots.collectAsState()
    val alerts by controller.activeAlerts.collectAsState()

    val activeDev = thermostats.firstOrNull { it.id == prefs.activeThermostatId } ?: thermostats.firstOrNull()
    if (activeDev == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("No thermostat configured yet", style = MaterialTheme.typography.headlineSmall)
                Text(
                    "Connect via Micro-Air Cloud (AWS IoT mTLS) or scan nearby EasyTouch BLE thermostats.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = onOpenDevices) { Text("Open Devices & Cloud") }
            }
        }
        return
    }

    val zoneIds = status?.sortedZoneIds?.ifEmpty { listOf(0) } ?: listOf(0)
    val activeZoneId = if (prefs.activeZoneId in zoneIds) prefs.activeZoneId else zoneIds.first()
    val zone = status?.zones?.get(activeZoneId)
    val zCfg = zoneConfigs[activeZoneId] ?: controller.configFor(activeZoneId)
    val fuelProfile = activeDev.furnaceProfileFor(activeZoneId)
    val snap = snapshots[activeZoneId]
    val vCfg = activeDev.virtualControlFor(activeZoneId)
    val activeState = zone?.activeState(status?.systemPower) ?: HvacActiveState.OFF

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Active alert banner if any
        if (alerts.isNotEmpty()) {
            val topAlert = alerts.first()
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (topAlert.severity == AlertSeverity.CRITICAL) FaultRed.copy(alpha = 0.16f) else WarnGold.copy(alpha = 0.16f),
                ),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Rounded.Warning, null, tint = if (topAlert.severity == AlertSeverity.CRITICAL) FaultRed else WarnGold)
                        Column {
                            Text(topAlert.title, fontWeight = FontWeight.Bold)
                            Text(topAlert.message, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    TextButton(onClick = { controller.dismissAlert(topAlert.id) }) { Text("Dismiss") }
                }
            }
        }

        // Zone Selector Strip
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            zoneIds.forEach { zId ->
                val z = status?.zones?.get(zId)
                val selected = zId == activeZoneId
                FilterChip(
                    selected = selected,
                    onClick = { controller.selectZone(zId) },
                    label = {
                        val tempText = z?.let { EasyTouchConstants.formatTemperatureShort(it.insideTempF, prefs.useCelsius) } ?: "--°"
                        Text("${activeDev.zoneLabel(zId)}  $tempText")
                    },
                )
            }
        }

        // Two-column widescreen layout
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            // Left: Hero temperature + setpoint + system toggles
            Card(
                modifier = Modifier.weight(1.1f),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text(activeDev.zoneLabel(activeZoneId), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                            val modeLabel = fuelProfile.displayNameFor(zone?.mode)
                            Text(
                                "${activeState.label} · $modeLabel",
                                style = MaterialTheme.typography.bodyMedium,
                                color = when (activeState) {
                                    HvacActiveState.COOLING -> CoolCyan
                                    HvacActiveState.HEATING -> HeatAmber
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val powerOn = status?.systemPower != false
                            FilledTonalButton(onClick = { controller.setSystemPower(!powerOn) }) {
                                Icon(Icons.Rounded.PowerSettingsNew, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (powerOn) "Power On" else "System Off")
                            }
                            if (status?.supportsAway == true) {
                                val away = status?.awayMode == true
                                OutlinedButton(onClick = { controller.setAwayMode(!away) }) {
                                    Text(if (away) "Away: On" else "Home")
                                }
                            }
                        }
                    }

                    // Large temperature readout
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                        Text(
                            text = EasyTouchConstants.formatTemperature(zone?.insideTempF, prefs.useCelsius),
                            fontSize = 60.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (snap?.remoteTempF != null) {
                            Column(modifier = Modifier.padding(bottom = 10.dp)) {
                                Text(
                                    text = "BT Sensor: ${String.format("%.1f°F", snap.remoteTempF)}" +
                                        (snap.remoteHumidity?.let { " · ${it.roundToInt()}% RH" } ?: ""),
                                    color = BleEmerald,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                if (snap.effectiveTempF != null && vCfg.useEffectiveTemp) {
                                    Text(
                                        text = "Effective: ${String.format("%.1f°F", snap.effectiveTempF)} · Gap ${String.format("%.1f°F", snap.activeGapF)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }

                    if (zone != null && zone.faultCode > 0) {
                        Surface(color = FaultRed.copy(alpha = 0.16f), shape = RoundedCornerShape(8.dp)) {
                            Text(
                                "Thermostat Fault #${zone.faultCode}: ${zone.faultMessage}",
                                color = FaultRed,
                                modifier = Modifier.padding(10.dp),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }

                    HorizontalDivider()

                    // Setpoint controls
                    val modeCat = zone?.mode?.category ?: ModeCategory.OFF
                    when (modeCat) {
                        ModeCategory.COOL, ModeCategory.HEAT, ModeCategory.DRY -> {
                            val wallSp = when (modeCat) {
                                ModeCategory.COOL -> zone?.coolSp
                                ModeCategory.HEAT -> zone?.heatSp
                                ModeCategory.DRY -> zone?.drySp
                                else -> null
                            }
                            val displaySp = if (vCfg.enabled) vCfg.targetTempF else wallSp
                            val spLabel = if (vCfg.enabled) {
                                "Virtual Target (Wall SP ${EasyTouchConstants.formatTemperature(wallSp, prefs.useCelsius)})"
                            } else {
                                "Target Setpoint"
                            }
                            SetpointRow(
                                label = spLabel,
                                valueText = EasyTouchConstants.formatTemperature(displaySp, prefs.useCelsius),
                                accent = if (modeCat == ModeCategory.HEAT) HeatAmber else CoolCyan,
                                onMinus = {
                                    when (modeCat) {
                                        ModeCategory.COOL -> controller.adjustCoolSp(activeZoneId, -1)
                                        ModeCategory.HEAT -> controller.adjustHeatSp(activeZoneId, -1)
                                        ModeCategory.DRY -> controller.adjustDrySp(activeZoneId, -1)
                                        else -> Unit
                                    }
                                },
                                onPlus = {
                                    when (modeCat) {
                                        ModeCategory.COOL -> controller.adjustCoolSp(activeZoneId, +1)
                                        ModeCategory.HEAT -> controller.adjustHeatSp(activeZoneId, +1)
                                        ModeCategory.DRY -> controller.adjustDrySp(activeZoneId, +1)
                                        else -> Unit
                                    }
                                },
                            )
                        }
                        ModeCategory.AUTO -> {
                            val heatDisplay = if (vCfg.enabled) vCfg.targetAutoHeatF else zone?.autoHeatSp
                            val coolDisplay = if (vCfg.enabled) vCfg.targetAutoCoolF else zone?.autoCoolSp
                            val heatLabel = if (vCfg.enabled) {
                                "Virtual Auto Heat (Wall ${EasyTouchConstants.formatTemperature(zone?.autoHeatSp, prefs.useCelsius)})"
                            } else {
                                "Auto Heat Setpoint"
                            }
                            val coolLabel = if (vCfg.enabled) {
                                "Virtual Auto Cool (Wall ${EasyTouchConstants.formatTemperature(zone?.autoCoolSp, prefs.useCelsius)})"
                            } else {
                                "Auto Cool Setpoint"
                            }
                            SetpointRow(
                                label = heatLabel,
                                valueText = EasyTouchConstants.formatTemperature(heatDisplay, prefs.useCelsius),
                                accent = HeatAmber,
                                onMinus = { controller.adjustAutoSp(activeZoneId, heatDelta = -1) },
                                onPlus = { controller.adjustAutoSp(activeZoneId, heatDelta = +1) },
                            )
                            SetpointRow(
                                label = coolLabel,
                                valueText = EasyTouchConstants.formatTemperature(coolDisplay, prefs.useCelsius),
                                accent = CoolCyan,
                                onMinus = { controller.adjustAutoSp(activeZoneId, coolDelta = -1) },
                                onPlus = { controller.adjustAutoSp(activeZoneId, coolDelta = +1) },
                            )
                        }
                        else -> {
                            Text(
                                "Select Cool, Heat, Dry, or Auto to adjust temperature setpoints.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (vCfg.enabled && snap != null) {
                        Surface(
                            color = BleEmerald.copy(alpha = 0.12f),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(
                                "Virtual BT Control: ${snap.summary}",
                                color = BleEmerald,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.fillMaxWidth().padding(10.dp),
                            )
                        }
                    }
                }
            }

            // Right: Mode selector + Heat Source + Fan + Air Quality card
            Column(modifier = Modifier.weight(0.9f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text("Operating Mode", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        val activeCat = zone?.mode?.category ?: ModeCategory.OFF
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                ModeCategory.OFF to "Off",
                                ModeCategory.COOL to "Cool",
                                ModeCategory.HEAT to "Heat",
                                ModeCategory.AUTO to "Auto",
                                ModeCategory.FAN to "Fan Only",
                                ModeCategory.DRY to "Dry",
                            ).filter { zCfg.supportsCategory(it.first) }.forEach { (cat, label) ->
                                FilterChip(
                                    selected = activeCat == cat,
                                    onClick = {
                                        val targetMode = when (cat) {
                                            ModeCategory.OFF -> EasyTouchMode.OFF
                                            ModeCategory.COOL -> EasyTouchMode.COOL
                                            ModeCategory.FAN -> EasyTouchMode.FAN_ONLY
                                            ModeCategory.DRY -> EasyTouchMode.DRY
                                            ModeCategory.HEAT -> zCfg.heatModes().firstOrNull() ?: EasyTouchMode.FURNACE
                                            ModeCategory.AUTO -> zCfg.autoModes().firstOrNull() ?: EasyTouchMode.AUTO_FURNACE
                                        }
                                        controller.setMode(activeZoneId, targetMode)
                                    },
                                    label = { Text(label) },
                                )
                            }
                        }

                        // Sub-source selector for Heat / Auto using custom Fuel Profile labels!
                        val subModes = when (activeCat) {
                            ModeCategory.HEAT -> zCfg.heatModes()
                            ModeCategory.AUTO -> zCfg.autoModes()
                            else -> emptyList()
                        }
                        if (subModes.size > 1) {
                            Text("Heat Source (${fuelProfile.fullLabel})", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                subModes.forEach { m ->
                                    FilterChip(
                                        selected = zone?.mode == m,
                                        onClick = { controller.setMode(activeZoneId, m) },
                                        label = { Text(fuelProfile.heatSourceChipLabel(m)) },
                                    )
                                }
                            }
                        }
                    }
                }

                // Fan speed selector
                val modelPrefix = status?.modelPrefix?.ifBlank { activeDev.modelPrefix } ?: activeDev.modelPrefix
                val modeNum = zone?.modeNum ?: 0
                val fanKey = FanEncoding.fanChangeKeyForMode(modeNum, modelPrefix)
                val fanOpts = FanEncoding.availableOptions(zCfg.faForMode(modeNum, modelPrefix))
                val currentFanRaw = zone?.let { FanEncoding.fanStatusValueForMode(it, modelPrefix) }
                if (fanKey != null && fanOpts.isNotEmpty()) {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text("Fan Speed", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                fanOpts.forEach { opt ->
                                    val selected = currentFanRaw != null && FanEncoding.sanitizeForWrite(currentFanRaw) == opt.rawValue
                                    FilterChip(
                                        selected = selected,
                                        onClick = { controller.setFanRaw(activeZoneId, fanKey, opt.rawValue) },
                                        label = { Text(opt.label) },
                                    )
                                }
                            }
                        }
                    }
                }

                // Air Quality quick card (Aranet4 CO2 / Aranet Radon) when present on this zone
                if (snap != null && (snap.co2Ppm != null || snap.radonBqM3 != null || snap.pressureHpa != null)) {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("Zone Air Quality (Aranet / BLE)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                snap.co2Ppm?.let { co2 ->
                                    Column {
                                        Text("CO₂", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(
                                            "$co2 ppm",
                                            style = MaterialTheme.typography.titleLarge,
                                            fontWeight = FontWeight.Bold,
                                            color = when {
                                                co2 >= prefs.driftAlertConfig.criticalCo2Ppm -> FaultRed
                                                co2 >= prefs.driftAlertConfig.highCo2Ppm -> WarnGold
                                                else -> BleEmerald
                                            },
                                        )
                                    }
                                }
                                snap.radonBqM3?.let { bq ->
                                    Column {
                                        Text("Radon", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        val txt = if (prefs.driftAlertConfig.radonUsePciL) {
                                            String.format("%.2f pCi/L", bq / 37.0)
                                        } else "$bq Bq/m³"
                                        Text(
                                            txt,
                                            style = MaterialTheme.typography.titleLarge,
                                            fontWeight = FontWeight.Bold,
                                            color = when {
                                                bq >= prefs.driftAlertConfig.radonCriticalBqM3 -> FaultRed
                                                bq >= prefs.driftAlertConfig.radonWarningBqM3 -> WarnGold
                                                else -> BleEmerald
                                            },
                                        )
                                    }
                                }
                                snap.pressureHpa?.let { p ->
                                    Column {
                                        Text("Barometer", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(String.format("%.1f hPa", p), style = MaterialTheme.typography.titleMedium)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SetpointRow(
    label: String,
    valueText: String,
    accent: Color,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column {
            Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(valueText, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = accent)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilledTonalButton(onClick = onMinus) { Icon(Icons.Rounded.Remove, "Decrease") }
            FilledTonalButton(onClick = onPlus) { Icon(Icons.Rounded.Add, "Increase") }
        }
    }
}

// ── 2. Sensors Tab ──────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SensorsScreen(controller: DesktopController) {
    val bleAvail by controller.bleAvailability.collectAsState()
    val scanActive by controller.sensorScanActive.collectAsState()
    val readings by controller.sensorReadings.collectAsState()
    val prefs by controller.preferences.collectAsState()
    val thermostats by controller.thermostats.collectAsState()
    val alerts by controller.activeAlerts.collectAsState()
    val snapshots by controller.virtualSnapshots.collectAsState()
    val automationStatuses by controller.automationStatuses.collectAsState()

    val activeDev = thermostats.firstOrNull { it.id == prefs.activeThermostatId } ?: thermostats.firstOrNull()
    val activeZoneId = prefs.activeZoneId
    var assignTarget by remember { mutableStateOf<BtSensorReading?>(null) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Active alerts card
        if (alerts.isNotEmpty()) {
            Card(colors = CardDefaults.cardColors(containerColor = FaultRed.copy(alpha = 0.12f))) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Active Climate & Air-Quality Alerts (${alerts.size})", fontWeight = FontWeight.Bold, color = FaultRed)
                    alerts.forEach { al ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(al.title, fontWeight = FontWeight.SemiBold)
                                Text(al.message, style = MaterialTheme.typography.bodySmall)
                            }
                            TextButton(onClick = { controller.dismissAlert(al.id) }) { Text("Dismiss") }
                        }
                    }
                }
            }
        }

        // BLE Passive Sensor Scanner Card
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Passive BLE Environment Sensors", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "Supports Aranet4 CO₂, Aranet Radon (Rn1/Rn+), Aranet2, Govee, RuuviTag, BTHome v2, SwitchBot, Xiaomi ATC/PVVX, Inkbird. " +
                                "For Aranet sensors, enable 'Smart Home integration' in the Aranet Home app.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Button(
                        enabled = bleAvail is DesktopBleAvailability.Ready,
                        onClick = { controller.toggleSensorScan() },
                    ) {
                        Icon(Icons.Rounded.Bluetooth, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (scanActive) "Stop Passive Scan" else "Start Passive Scan")
                    }
                }

                if (bleAvail is DesktopBleAvailability.Unavailable) {
                    Text(
                        (bleAvail as DesktopBleAvailability.Unavailable).reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = WarnGold,
                    )
                }

                val assignedByMac = prefs.assignedSensors.associateBy { it.mac.uppercase() }
                if (readings.isEmpty() && prefs.assignedSensors.isEmpty()) {
                    Text(
                        "No BLE sensors detected yet. Click 'Start Passive Scan' to listen for nearby Aranet/Govee/Ruuvi/BTHome broadcasts.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    readings.values.sortedByDescending { it.rssi }.forEach { r ->
                        val assigned = assignedByMac[r.mac.uppercase()]
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(assigned?.customName ?: r.advertisedName, fontWeight = FontWeight.SemiBold)
                                        PillChip(r.brand.label, MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.primary)
                                        if (assigned != null) {
                                            val roleTxt = if (assigned.role == SensorRole.ZONE_CONTROL) {
                                                "Zone ${(assigned.zoneId ?: 0) + 1} Control"
                                            } else assigned.role.label
                                            PillChip(roleTxt, BleEmerald.copy(alpha = 0.2f), BleEmerald)
                                        }
                                    }
                                    val metrics = buildList {
                                        r.tempF?.let { add(String.format("%.1f°F", it + (assigned?.tempOffsetF ?: 0.0))) }
                                        r.humidityPercent?.let { add("${it.roundToInt()}% RH") }
                                        if (r.tempF != null && r.humidityPercent != null) {
                                            add(String.format("DP %.1f°F", ThermalMath.dewPointF(r.tempF!!, r.humidityPercent!!)))
                                        }
                                        r.co2Ppm?.let { add("CO₂ $it ppm") }
                                        r.radonBqM3?.let { bq ->
                                            add(
                                                if (prefs.driftAlertConfig.radonUsePciL) String.format("Radon %.2f pCi/L (%d Bq/m³)", bq / 37.0, bq)
                                                else "Radon $bq Bq/m³",
                                            )
                                        }
                                        r.pressureHpa?.let { add(String.format("%.1f hPa", it)) }
                                        r.batteryPercent?.let { add("Bat $it%") }
                                        add("${r.rssi} dBm")
                                    }.joinToString("  ·  ")
                                    Text(
                                        if (r.smartHomeDisabledHint) "Enable 'Smart Home integration' in Aranet Home app to broadcast CO₂/Radon/Temp." else metrics,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (r.smartHomeDisabledHint) WarnGold else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedButton(onClick = { assignTarget = r }) {
                                        Text(if (assigned == null) "Assign" else "Edit")
                                    }
                                    if (assigned != null) {
                                        IconButton(onClick = { controller.removeAssignedSensor(r.mac) }) {
                                            Icon(Icons.Rounded.Delete, "Remove")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Virtual Zone Control Configuration Card
        if (activeDev != null) {
            val vCfg = activeDev.virtualControlFor(activeZoneId)
            val snap = snapshots[activeZoneId]
            var targetDraft by remember(activeDev.id, activeZoneId, vCfg.targetTempF) {
                mutableStateOf(vCfg.targetTempF.toFloat())
            }
            var mildGapDraft by remember(activeDev.id, activeZoneId, vCfg.mildGapF) {
                mutableStateOf(vCfg.mildGapF.toFloat())
            }
            var maxOffsetDraft by remember(activeDev.id, activeZoneId, vCfg.maxWallOffsetF) {
                mutableStateOf(vCfg.maxWallOffsetF.toFloat())
            }
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column {
                            Text("Virtual Zone Control — ${activeDev.zoneLabel(activeZoneId)}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(snap?.summary ?: "Assign a Zone Control BT sensor above to regulate this zone.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = vCfg.enabled,
                            onCheckedChange = { enabled ->
                                controller.updateVirtualControl(activeZoneId) { it.copy(enabled = enabled) }
                            },
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Effective Temp (Heat-Index)")
                            Spacer(Modifier.width(8.dp))
                            Switch(checked = vCfg.useEffectiveTemp, onCheckedChange = { enabled ->
                                controller.updateVirtualControl(activeZoneId) { it.copy(useEffectiveTemp = enabled) }
                            })
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Exterior Dynamic Hysteresis")
                            Spacer(Modifier.width(8.dp))
                            Switch(checked = vCfg.exteriorHysteresisEnabled, onCheckedChange = { enabled ->
                                controller.updateVirtualControl(activeZoneId) { it.copy(exteriorHysteresisEnabled = enabled) }
                            })
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Dynamic Cooling Fan")
                            Spacer(Modifier.width(8.dp))
                            Switch(checked = vCfg.dynamicCoolingFan, onCheckedChange = { enabled ->
                                controller.updateVirtualControl(activeZoneId) { it.copy(dynamicCoolingFan = enabled) }
                            })
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("Virtual Target: ${targetDraft.roundToInt()}°F", style = MaterialTheme.typography.labelLarge)
                            Slider(
                                value = targetDraft,
                                onValueChange = { targetDraft = it },
                                onValueChangeFinished = {
                                    val next = targetDraft.roundToInt()
                                    if (next != vCfg.targetTempF) {
                                        controller.updateVirtualControl(activeZoneId) { it.copy(targetTempF = next) }
                                    }
                                },
                                valueRange = 55f..85f,
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            val previewMild = (mildGapDraft * 2f).roundToInt() / 2.0
                            Text("Mild Gap: ${String.format("%.1f°F", previewMild)}  /  Extreme Gap: ${String.format("%.1f°F", vCfg.extremeGapF)}", style = MaterialTheme.typography.labelLarge)
                            Slider(
                                value = mildGapDraft,
                                onValueChange = { mildGapDraft = it },
                                onValueChangeFinished = {
                                    val next = (mildGapDraft * 2f).roundToInt() / 2.0
                                    if (next != vCfg.mildGapF) {
                                        controller.updateVirtualControl(activeZoneId) { it.copy(mildGapF = next) }
                                    }
                                },
                                valueRange = 1.0f..5.0f,
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            Text("Wall Safety Clamp: ±${maxOffsetDraft.roundToInt()}°F", style = MaterialTheme.typography.labelLarge)
                            Slider(
                                value = maxOffsetDraft,
                                onValueChange = { maxOffsetDraft = it },
                                onValueChangeFinished = {
                                    val next = maxOffsetDraft.roundToInt()
                                    if (next != vCfg.maxWallOffsetF) {
                                        controller.updateVirtualControl(activeZoneId) { it.copy(maxWallOffsetF = next) }
                                    }
                                },
                                valueRange = 2f..10f,
                            )
                        }
                    }
                }
            }
        }

        // Sensor-Driven System Automations Card (CO₂ / Radon / Humidity / Temp -> Fan / Dry / Mode)
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Sensor-Driven System Rules (CO₂ / Radon / Humidity)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "Automatically ramp roof A/C fan speed Low → High as CO₂ or Radon climbs toward warning, dehumidify on high humidity, or trigger protective HVAC modes — restoring prior state when cleared.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        controller.upsertSensorAutomation(
                            SensorAutomationPresets.co2MitigationFan(warningPpm = prefs.driftAlertConfig.highCo2Ppm),
                        )
                    }) { Text("+ CO₂ Mitigation Fan (Low → High)") }
                    OutlinedButton(onClick = {
                        controller.upsertSensorAutomation(
                            SensorAutomationPresets.radonVentilationFan(
                                warningBqM3 = prefs.driftAlertConfig.radonWarningBqM3,
                                criticalBqM3 = prefs.driftAlertConfig.radonCriticalBqM3,
                            ),
                        )
                    }) { Text("+ Radon Ventilation Fan") }
                    OutlinedButton(onClick = {
                        controller.upsertSensorAutomation(SensorAutomationPresets.humidityDehumidify())
                    }) { Text("+ High Humidity Dehumidify") }
                    OutlinedButton(onClick = {
                        controller.upsertSensorAutomation(
                            SensorAutomationPresets.overheatSafetyCool(triggerTempF = prefs.driftAlertConfig.overheatAlertF.toDouble()),
                        )
                    }) { Text("+ Overheat Emergency Cool") }
                }

                val stById = automationStatuses.associateBy { it.ruleId }
                if (prefs.sensorAutomations.isEmpty()) {
                    Text(
                        "No sensor automation rules configured yet. Use a preset button above to add one.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    prefs.sensorAutomations.forEach { rule ->
                        val st = stById[rule.id]
                        val statusColor = when (st?.state) {
                            AutomationRuleState.ACTIVE -> CoolCyan
                            AutomationRuleState.SNOOZED, AutomationRuleState.NO_SENSOR -> WarnGold
                            AutomationRuleState.MONITORING -> BleEmerald
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp),
                            border = if (st?.state == AutomationRuleState.ACTIVE) BorderStroke(1.dp, CoolCyan) else null,
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(rule.name, fontWeight = FontWeight.SemiBold)
                                        PillChip(rule.action.shortLabel, CoolCyan.copy(alpha = 0.18f), CoolCyan)
                                        if (st != null) {
                                            PillChip(st.state.label, statusColor.copy(alpha = 0.18f), statusColor)
                                        }
                                    }
                                    val startStr = rule.formatValue(rule.startThreshold, prefs.useCelsius, prefs.driftAlertConfig.radonUsePciL)
                                    val highStr = rule.formatValue(rule.highThreshold, prefs.useCelsius, prefs.driftAlertConfig.radonUsePciL)
                                    val clearStr = rule.formatValue(rule.clearThreshold(), prefs.useCelsius, prefs.driftAlertConfig.radonUsePciL)
                                    val detail = if (rule.action == AutomationActionType.VARIABLE_FAN || rule.action == AutomationActionType.FAN_ONLY_VENT) {
                                        "Low $startStr → High $highStr · Clear $clearStr"
                                    } else {
                                        "Trigger $startStr · Clear $clearStr"
                                    }
                                    Text(
                                        st?.summary?.let { "$it  ·  $detail" } ?: detail,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    when (st?.state) {
                                        AutomationRuleState.ACTIVE -> OutlinedButton(onClick = { controller.snoozeSensorAutomation(rule.id, 15) }) {
                                            Text("Pause 15m")
                                        }
                                        AutomationRuleState.SNOOZED -> Button(onClick = { controller.resumeSensorAutomation(rule.id) }) {
                                            Text("Resume")
                                        }
                                        else -> Unit
                                    }
                                    Switch(
                                        checked = rule.enabled,
                                        onCheckedChange = { on -> controller.setSensorAutomationEnabled(rule.id, on) },
                                    )
                                    IconButton(onClick = { controller.removeSensorAutomation(rule.id) }) {
                                        Icon(Icons.Rounded.Delete, "Remove rule")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Drift & Air Quality Alert Thresholds
        val dCfg = prefs.driftAlertConfig
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Runaway, Drift & Air-Quality Alerts", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Switch(checked = dCfg.enabled, onCheckedChange = { controller.updateDriftAlertConfig(dCfg.copy(enabled = it)) })
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Drift > ${String.format("%.0f°F", dCfg.maxDriftFromTargetF)}  ·  Freeze ≤ ${dCfg.freezeAlertF}°F  ·  Overheat ≥ ${dCfg.overheatAlertF}°F  ·  RH ≥ ${dCfg.highHumidityPercent}%  ·  CO₂ ≥ ${dCfg.highCo2Ppm}/${dCfg.criticalCo2Ppm} ppm  ·  Radon ≥ ${dCfg.radonWarningBqM3}/${dCfg.radonCriticalBqM3} Bq/m³")
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Display Radon in pCi/L (US EPA)")
                    Switch(checked = dCfg.radonUsePciL, onCheckedChange = {
                        controller.updateDriftAlertConfig(dCfg.copy(radonUsePciL = it))
                    })
                }
            }
        }
    }

    // Sensor Assignment Dialog
    assignTarget?.let { sensor ->
        val existing = prefs.assignedSensors.firstOrNull { it.mac.equals(sensor.mac, ignoreCase = true) }
        var customName by remember(sensor.mac) { mutableStateOf(existing?.customName ?: sensor.advertisedName) }
        var role by remember(sensor.mac) { mutableStateOf(existing?.role ?: SensorRole.ZONE_CONTROL) }
        var zoneId by remember(sensor.mac) { mutableStateOf(existing?.zoneId ?: activeZoneId) }
        var offsetStr by remember(sensor.mac) { mutableStateOf((existing?.tempOffsetF ?: 0.0).toString()) }

        AlertDialog(
            onDismissRequest = { assignTarget = null },
            title = { Text("Assign ${sensor.brand.label}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(value = customName, onValueChange = { customName = it }, label = { Text("Sensor Name") }, singleLine = true)
                    Text("Role", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(SensorRole.ZONE_CONTROL, SensorRole.EXTERIOR, SensorRole.MONITOR_ONLY).forEach { r ->
                            FilterChip(selected = role == r, onClick = { role = r }, label = { Text(r.label) })
                        }
                    }
                    if (role == SensorRole.ZONE_CONTROL) {
                        Text("Zone", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            (0..3).forEach { z ->
                                FilterChip(selected = zoneId == z, onClick = { zoneId = z }, label = { Text("Zone ${z + 1}") })
                            }
                        }
                    }
                    OutlinedTextField(value = offsetStr, onValueChange = { offsetStr = it }, label = { Text("Temp Calibration Offset (°F)") }, singleLine = true)
                }
            },
            confirmButton = {
                Button(onClick = {
                    controller.assignSensor(
                        AssignedBtSensor(
                            mac = sensor.mac.uppercase(),
                            customName = customName.ifBlank { sensor.advertisedName },
                            brand = sensor.brand,
                            role = role,
                            zoneId = if (role == SensorRole.ZONE_CONTROL) zoneId else null,
                            tempOffsetF = offsetStr.toDoubleOrNull() ?: 0.0,
                        ),
                    )
                    assignTarget = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { assignTarget = null }) { Text("Cancel") } },
        )
    }
}

// ── 3. Devices & Cloud Tab ──────────────────────────────────────────────────

@Composable
private fun DevicesScreen(controller: DesktopController) {
    val thermostats by controller.thermostats.collectAsState()
    val prefs by controller.preferences.collectAsState()
    val cloudState by controller.cloudState.collectAsState()
    val cloudBusy by controller.cloudSignInBusy.collectAsState()
    val cloudError by controller.cloudError.collectAsState()
    val signedInEmail by controller.cloudSignedInEmail.collectAsState()
    val bleAvail by controller.bleAvailability.collectAsState()
    val discoveredBle by controller.discoveredBle.collectAsState()
    val scanningBle by controller.isScanningBle.collectAsState()

    var email by remember(signedInEmail) { mutableStateOf(signedInEmail.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var passcodeDialogMac by remember { mutableStateOf<String?>(null) }
    var passcodeDraft by remember { mutableStateOf("") }
    var addBleDialogTarget by remember { mutableStateOf<DesktopDiscoveredBle?>(null) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Saved Thermostats
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Saved Thermostats (${thermostats.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                if (thermostats.isEmpty()) {
                    Text("No thermostats saved yet. Sign in to Micro-Air Cloud or scan local BLE below.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    thermostats.forEach { dev ->
                        val isActive = dev.id == prefs.activeThermostatId
                        Surface(
                            color = if (isActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f) else MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp),
                            border = if (isActive) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column {
                                    Text(dev.displayName, fontWeight = FontWeight.Bold)
                                    Text(
                                        buildList {
                                            add(EasyTouchConstants.platformNameForPrefix(dev.modelPrefix))
                                            if (dev.serial.isNotBlank()) add("SN ${dev.serial}")
                                            if (!dev.bleMac.isNullOrBlank()) add("BLE ${dev.bleMac}")
                                            if (!dev.cloudTopic.isNullOrBlank()) add("Cloud Ready")
                                        }.joinToString(" · "),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (!isActive) {
                                        FilledTonalButton(onClick = { controller.selectThermostat(dev.id) }) { Text("Select") }
                                    }
                                    if (!dev.bleMac.isNullOrBlank()) {
                                        OutlinedButton(onClick = {
                                            passcodeDialogMac = dev.bleMac
                                            passcodeDraft = ""
                                        }) { Text("BLE Passcode") }
                                    }
                                    IconButton(onClick = { controller.removeThermostat(dev.id) }) {
                                        Icon(Icons.Rounded.Delete, "Remove")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            // Micro-Air Cloud Account Card
            Card(modifier = Modifier.weight(1f), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.Cloud, null, tint = CloudViolet)
                        Text("Micro-Air Cloud (AWS IoT mTLS)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    }
                    Text(
                        "One-time Cognito SRP login mints and encrypts a persistent client certificate in ~/.easytouch-open/vault.bin for instant MQTT access.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (signedInEmail != null) {
                        val stateStr = when (cloudState) {
                            CloudConnectionState.Connected -> "Connected"
                            CloudConnectionState.Connecting -> "Connecting…"
                            CloudConnectionState.Disconnected -> "Disconnected"
                            CloudConnectionState.NotConfigured -> "Not configured"
                            is CloudConnectionState.Error -> "Error: ${(cloudState as CloudConnectionState.Error).detail}"
                        }
                        Text("Signed in as $signedInEmail · MQTT: $stateStr", color = CloudViolet, fontWeight = FontWeight.SemiBold)
                    }
                    OutlinedTextField(
                        value = email,
                        onValueChange = { email = it },
                        label = { Text("Micro-Air Account Email") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Account Password") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (cloudError != null) {
                        Text(cloudError!!, color = FaultRed, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(enabled = !cloudBusy, onClick = { controller.signInCloud(email, password) }) {
                            Text(if (cloudBusy) "Signing In…" else "Sign In & Sync Devices")
                        }
                        if (signedInEmail != null) {
                            OutlinedButton(onClick = { controller.signOutCloud() }) { Text("Sign Out") }
                        }
                    }
                }
            }

            // Local BLE Scanner Card
            Card(modifier = Modifier.weight(1f), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.Bluetooth, null, tint = BleEmerald)
                        Text("Local Bluetooth (Optional Bleak Helper)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    }
                    when (val av = bleAvail) {
                        is DesktopBleAvailability.Checking -> Text("Checking Python/bleak BLE helper…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        is DesktopBleAvailability.Ready -> Text("Ready (bleak ${av.bleakVersion}) — direct local BLE + passive env sensors active.", color = BleEmerald, style = MaterialTheme.typography.bodySmall)
                        is DesktopBleAvailability.Unavailable -> Text(av.reason, color = WarnGold, style = MaterialTheme.typography.bodySmall)
                    }
                    Button(
                        enabled = bleAvail is DesktopBleAvailability.Ready && !scanningBle,
                        onClick = { controller.scanBleThermostats() },
                    ) {
                        Text(if (scanningBle) "Scanning (6s)…" else "Scan Nearby EasyTouch Thermostats")
                    }
                    discoveredBle.forEach { d ->
                        Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column {
                                    Text(d.name.ifBlank { d.mac }, fontWeight = FontWeight.SemiBold)
                                    Text("${d.platformName} · ${d.mac} · ${d.rssi} dBm", style = MaterialTheme.typography.bodySmall)
                                }
                                FilledTonalButton(onClick = {
                                    addBleDialogTarget = d
                                    passcodeDraft = ""
                                }) { Text("Add") }
                            }
                        }
                    }
                }
            }
        }
    }

    passcodeDialogMac?.let { mac ->
        AlertDialog(
            onDismissRequest = {
                passcodeDialogMac = null
                passcodeDraft = ""
            },
            title = { Text("BLE Passcode for $mac") },
            text = {
                OutlinedTextField(
                    value = passcodeDraft,
                    onValueChange = { passcodeDraft = it },
                    label = { Text("Micro-Air Account Password (DD01)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                )
            },
            confirmButton = {
                Button(onClick = {
                    controller.saveBlePasscode(mac, passcodeDraft)
                    passcodeDialogMac = null
                    passcodeDraft = ""
                }) { Text("Save & Reconnect") }
            },
            dismissButton = {
                TextButton(onClick = {
                    passcodeDialogMac = null
                    passcodeDraft = ""
                }) { Text("Cancel") }
            },
        )
    }

    addBleDialogTarget?.let { target ->
        AlertDialog(
            onDismissRequest = {
                addBleDialogTarget = null
                passcodeDraft = ""
            },
            title = { Text("Connect ${target.name}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Account-linked EasyTouch units require your Micro-Air account password on BLE characteristic DD01.")
                    OutlinedTextField(
                        value = passcodeDraft,
                        onValueChange = { passcodeDraft = it },
                        label = { Text("Passcode (optional if already signed into Cloud)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    controller.addBleThermostat(target, passcodeDraft)
                    addBleDialogTarget = null
                    passcodeDraft = ""
                }) { Text("Add & Connect") }
            },
            dismissButton = {
                TextButton(onClick = {
                    addBleDialogTarget = null
                    passcodeDraft = ""
                }) { Text("Cancel") }
            },
        )
    }
}

// ── 4. Diagnostics Tab ──────────────────────────────────────────────────────

@Composable
private fun DiagnosticsScreen(controller: DesktopController) {
    val thermostats by controller.thermostats.collectAsState()
    val prefs by controller.preferences.collectAsState()
    val zoneConfigs by controller.zoneConfigs.collectAsState()
    val extraByZone by controller.extraDataByZone.collectAsState()
    val cycleMap by controller.cycleTelemetry.collectAsState()
    val oatByZone by controller.zoneOatSnapshots.collectAsState()
    val logs by controller.logs.collectAsState()
    val clipboard = LocalClipboardManager.current

    val activeDev = thermostats.firstOrNull { it.id == prefs.activeThermostatId } ?: thermostats.firstOrNull()
    val zoneId = prefs.activeZoneId
    val cfg = zoneConfigs[zoneId] ?: controller.configFor(zoneId)
    val extra = extraByZone[zoneId]
    val cyc = cycleMap[zoneId]
    val oatSnap = oatByZone[zoneId]

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            // Roof Unit Config & ExtraData
            Card(modifier = Modifier.weight(1f), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Roof Unit Config & ExtraData (Zone ${zoneId + 1})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        OutlinedButton(onClick = { controller.refreshExtraData(zoneId) }) { Text("Fetch ExtraData") }
                    }
                    Text("Limits: Cool ${cfg.minCoolF}..${cfg.maxCoolF}°F · Heat ${cfg.minHeatF}..${cfg.maxHeatF}°F", style = MaterialTheme.typography.bodySmall)
                    Text("Modes: ${cfg.availableModes.sorted().mapNotNull { EasyTouchMode.fromCode(it)?.shortName }.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                    Text("Capabilities: Max ${cfg.maxFanSpeeds(activeDev?.modelPrefix.orEmpty())} speeds · Cycled=${cfg.supportsCycledFan()} · FullAuto=${cfg.supportsFullAutoFan()}", style = MaterialTheme.typography.bodySmall)
                    if (oatSnap != null) {
                        HorizontalDivider()
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("OAT Sensor Airflow", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(
                                    oatSnap.statusSummary,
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
                                OutlinedButton(onClick = { controller.cancelOatFanSweep() }) { Text("Stop Sweep") }
                            } else {
                                OutlinedButton(onClick = { controller.triggerOatFanSweep(zoneId) }) { Text("Sweep Fan") }
                            }
                        }
                    }
                    if (extra != null) {
                        HorizontalDivider()
                        val lines = buildList {
                            extra.outsideAirF?.let { add("OAT: ${it}°F") }
                            extra.insideCoilF?.let { add("Inside Coil: ${it}°F") }
                            extra.outsideCoilF?.let { add("Outside Coil: ${it}°F") }
                            extra.faceplateF?.let { add("Faceplate: ${it}°F") }
                            extra.supplyVolts?.let { add(String.format("Supply: %.2f V", it)) }
                            extra.flags.forEach { (k, v) -> if (v) add("Flag: $k") }
                        }
                        Text(lines.ifEmpty { listOf("No active flags") }.joinToString("  ·  "), style = MaterialTheme.typography.bodySmall, color = CoolCyan)
                    }
                }
            }

            // Cycle & Hysteresis Telemetry
            Card(modifier = Modifier.weight(1f), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Observed Cycle & Hysteresis Telemetry", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    if (cyc == null) {
                        Text("Waiting for live status frames to measure cut-in/cut-out hysteresis…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        Text("Current State: ${cyc.currentState.label}  ·  Completed Cool: ${cyc.completedCoolCycles}  ·  Heat: ${cyc.completedHeatCycles}", style = MaterialTheme.typography.bodySmall)
                        Text("Total Active Runtime: ${cyc.totalActiveSeconds / 60}m ${cyc.totalActiveSeconds % 60}s", style = MaterialTheme.typography.bodySmall)
                        val coolGap = cyc.observedCoolHysteresisF()?.let { "${it}°F" } ?: "--"
                        val heatGap = cyc.observedHeatHysteresisF()?.let { "${it}°F" } ?: "--"
                        Text("Observed Hysteresis: Cool Gap $coolGap  ·  Heat Gap $heatGap", style = MaterialTheme.typography.bodySmall, color = BleEmerald)
                    }
                }
            }
        }

        // Live Protocol Log
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Live Protocol & Transport Log (${logs.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            clipboard.setText(AnnotatedString(controller.exportLogsText()))
                            controller.showBanner("Copied ${logs.size} log lines to clipboard.")
                        }) {
                            Icon(Icons.Rounded.ContentCopy, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Copy Logs")
                        }
                        TextButton(onClick = { controller.clearLogs() }) { Text("Clear") }
                    }
                }
                Surface(color = MaterialTheme.colorScheme.background, shape = RoundedCornerShape(8.dp)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        logs.takeLast(80).reversed().forEach { entry ->
                            Text(
                                "${entry.formattedTime()} [${entry.category}/${entry.severity}] ${entry.message}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

// ── 5. Tools & Fuel Profile Tab ─────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ToolsScreen(controller: DesktopController) {
    val thermostats by controller.thermostats.collectAsState()
    val prefs by controller.preferences.collectAsState()
    val decisions by controller.autoHeatDecisions.collectAsState()
    val oatByZone by controller.zoneOatSnapshots.collectAsState()

    val activeDev = thermostats.firstOrNull { it.id == prefs.activeThermostatId } ?: thermostats.firstOrNull()
    val zoneId = prefs.activeZoneId
    val currentZoneLabel = activeDev?.zoneLabel(zoneId).orEmpty()
    var renameDraft by remember(activeDev?.id, zoneId, currentZoneLabel) { mutableStateOf(currentZoneLabel) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (activeDev != null) {
            val fuel = activeDev.defaultFurnaceProfile
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Furnace Fuel Type & System Style", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("Replaces generic 'Gas/Aqua' labels across all modes, heat source chips, and telemetry.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FurnaceFuelType.entries.forEach { ft ->
                            FilterChip(
                                selected = fuel.fuelType == ft,
                                onClick = { controller.updateDefaultFurnaceProfile(fuel.copy(fuelType = ft)) },
                                label = { Text(ft.displayName) },
                            )
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FurnaceSystemStyle.entries.forEach { style ->
                            FilterChip(
                                selected = fuel.systemStyle == style,
                                onClick = { controller.updateDefaultFurnaceProfile(fuel.copy(systemStyle = style)) },
                                label = { Text(style.displayName) },
                            )
                        }
                    }
                }
            }

            // Auto Heat-Pump <-> Furnace Cutoff
            val cutoff = activeDev.autoHeatCutoffFor(zoneId)
            val dec = decisions[zoneId]
            var cutoffTempDraft by remember(activeDev.id, zoneId, cutoff.cutoffTempF) {
                mutableStateOf(cutoff.cutoffTempF.toFloat())
            }
            var hystDraft by remember(activeDev.id, zoneId, cutoff.hysteresisF) {
                mutableStateOf(cutoff.hysteresisF.toFloat())
            }
            var dwellDraft by remember(activeDev.id, zoneId, cutoff.minDwellMinutes) {
                mutableStateOf(cutoff.minDwellMinutes.toFloat())
            }
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column {
                            Text("Auto Heat-Pump ↔ ${fuel.fullLabel} Changeover (${activeDev.zoneLabel(zoneId)})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(dec?.reason ?: "Automatically switches to ${fuel.fullLabel} below outdoor cutoff with hysteresis & dwell lock.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = cutoff.enabled, onCheckedChange = { enabled ->
                            controller.updateAutoHeatCutoff(zoneId) { it.copy(enabled = enabled) }
                        })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("Cutoff Temp: ${cutoffTempDraft.roundToInt()}°F")
                            Slider(
                                value = cutoffTempDraft,
                                onValueChange = { cutoffTempDraft = it },
                                onValueChangeFinished = {
                                    val next = cutoffTempDraft.roundToInt()
                                    if (next != cutoff.cutoffTempF) {
                                        controller.updateAutoHeatCutoff(zoneId) { it.copy(cutoffTempF = next) }
                                    }
                                },
                                valueRange = 20f..55f,
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            Text("Return Hysteresis: +${hystDraft.roundToInt()}°F")
                            Slider(
                                value = hystDraft,
                                onValueChange = { hystDraft = it },
                                onValueChangeFinished = {
                                    val next = hystDraft.roundToInt()
                                    if (next != cutoff.hysteresisF) {
                                        controller.updateAutoHeatCutoff(zoneId) { it.copy(hysteresisF = next) }
                                    }
                                },
                                valueRange = 1f..8f,
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            Text("Min Dwell: ${dwellDraft.roundToInt()} min")
                            Slider(
                                value = dwellDraft,
                                onValueChange = { dwellDraft = it },
                                onValueChangeFinished = {
                                    val next = dwellDraft.roundToInt()
                                    if (next != cutoff.minDwellMinutes) {
                                        controller.updateAutoHeatCutoff(zoneId) { it.copy(minDwellMinutes = next) }
                                    }
                                },
                                valueRange = 5f..60f,
                            )
                        }
                    }
                }
            }
        }

        // Wall / Roof OAT Sensor Airflow Guard & Fan Sweep
        val oatCfg = prefs.oatAirflowConfig
        var minAirflowDraft by remember(oatCfg.minAirflowSeconds) {
            mutableStateOf(oatCfg.minAirflowSeconds.toFloat())
        }
        var ttlDraft by remember(oatCfg.freshnessTtlMinutes) {
            mutableStateOf(oatCfg.freshnessTtlMinutes.toFloat())
        }
        var sweepIntervalDraft by remember(oatCfg.autoSweepIntervalMinutes) {
            mutableStateOf(oatCfg.autoSweepIntervalMinutes.toFloat())
        }
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Wall / Roof OAT Sensor Airflow Guard", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(
                    "Outside Air Temp sensors connected to the wall/roof thermostat trap stagnant hot (solar-soaked) or cold air whenever a zone is idle. Each measured zone's fan must cycle to move air over its sensor — or assign a shaded BT Exterior sensor in Sensors.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Require Fan Airflow for Wall/Roof OAT")
                        Spacer(Modifier.width(8.dp))
                        Switch(checked = oatCfg.requireAirflowForWallOat, onCheckedChange = { req ->
                            controller.updateOatAirflowConfig { it.copy(requireAirflowForWallOat = req) }
                        })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Auto Fan Sweep When OAT Stale")
                        Spacer(Modifier.width(8.dp))
                        Switch(checked = oatCfg.autoFanSweepEnabled, onCheckedChange = { auto ->
                            controller.updateOatAirflowConfig { it.copy(autoFanSweepEnabled = auto) }
                        })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    Column(Modifier.weight(1f)) {
                        val previewSec = ((minAirflowDraft / 15f).roundToInt() * 15).coerceIn(15, 120)
                        Text("Airflow Qualify: ${previewSec}s")
                        Slider(
                            value = minAirflowDraft,
                            onValueChange = { minAirflowDraft = it },
                            onValueChangeFinished = {
                                val next = ((minAirflowDraft / 15f).roundToInt() * 15).coerceIn(15, 120)
                                if (next != oatCfg.minAirflowSeconds) {
                                    controller.updateOatAirflowConfig { it.copy(minAirflowSeconds = next) }
                                }
                            },
                            valueRange = 15f..120f,
                        )
                    }
                    Column(Modifier.weight(1f)) {
                        val previewTtl = ((ttlDraft / 5f).roundToInt() * 5).coerceIn(5, 60)
                        Text("Freshness TTL: $previewTtl min")
                        Slider(
                            value = ttlDraft,
                            onValueChange = { ttlDraft = it },
                            onValueChangeFinished = {
                                val next = ((ttlDraft / 5f).roundToInt() * 5).coerceIn(5, 60)
                                if (next != oatCfg.freshnessTtlMinutes) {
                                    controller.updateOatAirflowConfig { it.copy(freshnessTtlMinutes = next) }
                                }
                            },
                            valueRange = 5f..60f,
                        )
                    }
                    Column(Modifier.weight(1f)) {
                        val previewInterval = ((sweepIntervalDraft / 15f).roundToInt() * 15).coerceIn(15, 120)
                        Text("Auto Sweep Interval: $previewInterval min")
                        Slider(
                            value = sweepIntervalDraft,
                            onValueChange = { sweepIntervalDraft = it },
                            onValueChangeFinished = {
                                val next = ((sweepIntervalDraft / 15f).roundToInt() * 15).coerceIn(15, 120)
                                if (next != oatCfg.autoSweepIntervalMinutes) {
                                    controller.updateOatAirflowConfig { it.copy(autoSweepIntervalMinutes = next) }
                                }
                            },
                            valueRange = 15f..120f,
                        )
                    }
                }
                val anySweeping = oatByZone.values.any { it.sweepInProgress }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (anySweeping) {
                        OutlinedButton(onClick = { controller.cancelOatFanSweep() }) { Text("Cancel Fan Sweep") }
                    } else {
                        OutlinedButton(onClick = { controller.triggerOatFanSweep(zoneId) }) { Text("Sweep Zone ${zoneId + 1} Fan") }
                        OutlinedButton(onClick = { controller.triggerOatFanSweepAll() }) { Text("Sweep All Measured Zones") }
                    }
                }
            }
        }

        // App Preferences & Wall Unit Tools
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Preferences & Wall-Unit Actions", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Use Celsius (°C)")
                        Spacer(Modifier.width(8.dp))
                        Switch(checked = prefs.useCelsius, onCheckedChange = { v -> controller.updatePreferences { it.copy(useCelsius = v) } })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TransportPreference.entries.forEach { tp ->
                            FilterChip(
                                selected = prefs.transportPreference == tp,
                                onClick = { controller.updatePreferences { it.copy(transportPreference = tp) } },
                                label = { Text(tp.name.replace('_', ' ')) },
                            )
                        }
                    }
                }
                if (activeDev != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = renameDraft,
                            onValueChange = { renameDraft = it },
                            label = { Text("Zone ${zoneId + 1} Name") },
                            singleLine = true,
                        )
                        FilledTonalButton(onClick = { controller.renameZone(zoneId, renameDraft) }) { Text("Rename Zone") }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { controller.syncClockNow() }) { Text("Sync Wall Clock") }
                        OutlinedButton(onClick = { controller.calibrateTouchscreen() }) { Text("Calibrate Touchscreen") }
                        OutlinedButton(onClick = { controller.rebootThermostat() }) { Text("Reboot Thermostat") }
                    }
                }
            }
        }
    }
}
