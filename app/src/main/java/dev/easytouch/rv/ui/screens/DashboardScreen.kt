package dev.easytouch.rv.ui.screens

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
import androidx.compose.material.icons.automirrored.rounded.BluetoothSearching
import androidx.compose.material.icons.rounded.Air
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.easytouch.rv.mob.MobRole
import dev.easytouch.rv.sensors.AlertSeverity
import dev.easytouch.rv.sensors.AutomationRuleState
import dev.easytouch.rv.ui.ThermostatUiState
import dev.easytouch.rv.ui.ThermostatViewModel
import dev.easytouch.rv.ui.components.ConnectionStatusBar
import dev.easytouch.rv.ui.components.ModeAndFanControlsCard
import dev.easytouch.rv.ui.components.TemperatureDialCard
import dev.easytouch.rv.ui.components.ZoneStrip
import dev.easytouch.rv.ui.theme.BleEmerald
import dev.easytouch.rv.ui.theme.CloudViolet
import dev.easytouch.rv.ui.theme.CoolCyan
import dev.easytouch.rv.ui.theme.FaultRed
import dev.easytouch.rv.ui.theme.WarnGold

@Composable
fun DashboardScreen(
    state: ThermostatUiState,
    viewModel: ThermostatViewModel,
    onRequestBlePermissions: () -> Unit,
    onOpenDevicesTab: () -> Unit,
    onOpenDiagnosticsTab: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeDevice = state.activeThermostat
    if (activeDevice == null) {
        EmptyOnboardingState(
            hasBlePermissions = state.hasBlePermissions,
            onRequestPermissions = onRequestBlePermissions,
            onOpenSetup = onOpenDevicesTab,
            modifier = modifier,
        )
        return
    }

    var passcodeDraft by remember(activeDevice.id) { mutableStateOf("") }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ConnectionStatusBar(
            thermostatName = activeDevice.displayName,
            transport = state.transport,
            preference = state.preferences.transportPreference,
            isSyncingCommand = state.isSyncingCommand,
            onSelectPreference = viewModel::setTransportPreference,
            onReconnect = viewModel::reconnectNow,
            onOpenDiagnostics = onOpenDiagnosticsTab,
        )

        // Multi-Operator Beacon (MOB Mode) live status & handoff control card
        val mob = state.mobSnapshot
        if (mob.enabled) {
            val challenge = mob.incomingChallenge
            if (mob.role == MobRole.YIELD_PENDING && challenge != null) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = WarnGold.copy(alpha = 0.20f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "MOB Control Request: ${challenge.challengerName}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = WarnGold,
                        )
                        Text(
                            text = "Auto-yielding thermostat BLE slot in ${challenge.remainingSec}s unless you stay Primary.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(onClick = viewModel::mobStayPrimary, modifier = Modifier.weight(1f)) {
                                Text("Stay Primary")
                            }
                            OutlinedButton(onClick = viewModel::mobYieldNow, modifier = Modifier.weight(1f)) {
                                Text("Yield Now")
                            }
                        }
                    }
                }
            } else {
                val mobColor = when (mob.role) {
                    MobRole.PRIMARY -> BleEmerald
                    MobRole.REQUESTING_HANDOFF -> WarnGold
                    else -> CloudViolet
                }
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = mob.statusLine,
                                style = MaterialTheme.typography.labelLarge,
                                color = mobColor,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (!state.hasBleAdvertisePermission) {
                                Text(
                                    text = "Grant Nearby Devices Advertise permission to broadcast MOB beacon",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = WarnGold,
                                )
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        when {
                            !state.hasBleAdvertisePermission -> Button(onClick = onRequestBlePermissions) { Text("Grant") }
                            mob.role == MobRole.PRIMARY -> OutlinedButton(onClick = viewModel::mobYieldNow) { Text("Release") }
                            mob.role == MobRole.REQUESTING_HANDOFF -> OutlinedButton(onClick = viewModel::mobCancelRequest) { Text("Cancel") }
                            mob.canRequestControl -> Button(onClick = viewModel::mobRequestPrimary) { Text("Take Control") }
                        }
                    }
                }
            }
        }

        if (!state.hasBlePermissions) {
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
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Enable Nearby Bluetooth",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "Android 12+ uses Nearby Devices only — no GPS or Location permission needed.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Button(onClick = onRequestBlePermissions) { Text("Grant") }
                }
            }
        }

        if (state.transport.requiresPasscodePrompt) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Lock, contentDescription = null, tint = FaultRed)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Thermostat Passcode Rejected",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                    Text(
                        "Enter the password associated with your Micro-Air account. Saved encrypted in Android Keystore.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    OutlinedTextField(
                        value = passcodeDraft,
                        onValueChange = { passcodeDraft = it },
                        label = { Text("Micro-Air Passcode") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = {
                            viewModel.updateActiveBlePasscode(passcodeDraft)
                            passcodeDraft = ""
                        },
                        enabled = passcodeDraft.isNotEmpty(),
                    ) {
                        Text("Save Passcode & Reconnect")
                    }
                }
            }
        }

        // Active Sensor Automation Banner (e.g. CO₂ Mitigation Fan, Radon Vent, Dehumidify)
        val activeAutomations = state.automationRuleStatuses.filter { it.state == AutomationRuleState.ACTIVE }
        if (activeAutomations.isNotEmpty()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = CoolCyan.copy(alpha = 0.16f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (ruleSt in activeAutomations) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f).padding(end = 8.dp),
                            ) {
                                Icon(Icons.Rounded.Air, contentDescription = null, tint = CoolCyan)
                                Spacer(Modifier.width(8.dp))
                                Column {
                                    Text(
                                        text = ruleSt.ruleName,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = CoolCyan,
                                        fontWeight = FontWeight.Bold,
                                    )
                                    val zonesLabel = if (ruleSt.affectedZoneIds.isEmpty()) {
                                        ""
                                    } else {
                                        " · " + ruleSt.affectedZoneIds.joinToString(", ") { activeDevice.zoneLabel(it) }
                                    }
                                    Text(
                                        text = "${ruleSt.summary}$zonesLabel",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = { viewModel.snoozeSensorAutomation(ruleSt.ruleId, 15) },
                            ) {
                                Text("Pause 15m")
                            }
                        }
                    }
                }
            }
        }

        // Active Zone Runaway / Drift / Safety Alerts
        for (alert in state.activeAlerts) {
            val alertColor = if (alert.severity == AlertSeverity.CRITICAL) FaultRed else WarnGold
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = alertColor.copy(alpha = 0.16f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = alertColor)
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = alert.title,
                            style = MaterialTheme.typography.titleSmall,
                            color = alertColor,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(alert.message, style = MaterialTheme.typography.bodySmall)
                    }
                    IconButton(onClick = { viewModel.dismissAlert(alert.id) }) {
                        Icon(Icons.Rounded.Close, contentDescription = "Dismiss alert")
                    }
                }
            }
        }

        val status = state.status
        val zone = state.activeZoneStatus
        if (status != null && zone != null) {
            if (zone.faultCode > 0) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = FaultRed.copy(alpha = 0.16f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = FaultRed)
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(
                                "Thermostat Fault (#${zone.faultCode})",
                                style = MaterialTheme.typography.titleSmall,
                                color = FaultRed,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(zone.faultMessage, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }

            if (status.zones.size > 1) {
                ZoneStrip(
                    thermostat = activeDevice,
                    status = status,
                    selectedZoneId = zone.zoneId,
                    virtualSnapshots = state.virtualZoneSnapshots,
                    useCelsius = state.preferences.useCelsius,
                    onSelectZone = viewModel::selectZone,
                    onRenameZone = viewModel::renameZone,
                )
            }

            TemperatureDialCard(
                status = status,
                zone = zone,
                zoneLabel = activeDevice.zoneLabel(zone.zoneId),
                furnaceProfile = state.activeFurnaceProfile,
                virtualConfig = activeDevice.virtualControlFor(zone.zoneId),
                virtualSnapshot = state.virtualZoneSnapshots[zone.zoneId],
                resolvedOutdoor = state.resolvedOutdoorByZone[zone.zoneId],
                useCelsius = state.preferences.useCelsius,
                onAdjustSingle = viewModel::adjustSingleSetpoint,
                onAdjustAutoHeat = viewModel::adjustAutoHeatSetpoint,
                onAdjustAutoCool = viewModel::adjustAutoCoolSetpoint,
            )

            ModeAndFanControlsCard(
                zone = zone,
                config = state.effectiveZoneConfig,
                modelPrefix = status.modelPrefix.ifBlank { activeDevice.modelPrefix },
                systemPower = status.systemPower,
                furnaceProfile = state.activeFurnaceProfile,
                autoHeatDecision = state.autoHeatDecisions[zone.zoneId],
                onSelectCategory = viewModel::selectModeCategory,
                onSelectHeatSource = viewModel::selectHeatSource,
                onSelectFan = viewModel::selectFanOption,
            )

            // Global system toggles cleanly separated from per-zone Off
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
                        "System Controls (All Zones)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.PowerSettingsNew, contentDescription = null)
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text("Master System Power", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "Turns every zone on or off together",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Switch(
                            checked = status.systemPower != false,
                            onCheckedChange = viewModel::setSystemPower,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Thermostat Schedule", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                if (status.scheduleEnabled) "Active on wall thermostat" else "Manual control",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = status.scheduleEnabled,
                            onCheckedChange = viewModel::setScheduleEnabled,
                        )
                    }

                    if (status.supportsAway || status.awayMode) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Away Mode", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "Use energy-saving away limits",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = status.awayMode,
                                onCheckedChange = viewModel::setAwayMode,
                            )
                        }
                    }
                }
            }
        } else {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        "Waiting for first thermostat status…",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "Make sure the thermostat is powered on and not held by another phone's EasyTouch app.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(onClick = viewModel::reconnectNow) { Text("Retry Now") }
                        OutlinedButton(onClick = onOpenDiagnosticsTab) { Text("View Live Log") }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun EmptyOnboardingState(
    hasBlePermissions: Boolean,
    onRequestPermissions: () -> Unit,
    onOpenSetup: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.BluetoothSearching,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(64.dp),
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = "EasyTouch Open",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Local-first Bluetooth control with seamless Micro-Air Cloud Wi-Fi fallback — no forced login, no Location permission nags, and polite BLE release.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
        if (!hasBlePermissions) {
            Button(
                onClick = onRequestPermissions,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Grant Nearby Devices Permission")
            }
            Spacer(Modifier.height(10.dp))
        }
        Button(
            onClick = onOpenSetup,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(),
        ) {
            Icon(Icons.AutoMirrored.Rounded.BluetoothSearching, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Scan for EasyTouch RV / Link Cloud")
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Rounded.Cloud,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                "Tip: Never pair EasyTouch in Android Bluetooth settings — connect directly inside this app.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
