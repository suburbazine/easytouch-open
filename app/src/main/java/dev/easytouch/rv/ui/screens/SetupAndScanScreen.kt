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
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.automirrored.rounded.BluetoothSearching
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.easytouch.rv.ble.DiscoveredEasyTouch
import dev.easytouch.rv.ui.ThermostatUiState
import dev.easytouch.rv.ui.ThermostatViewModel
import dev.easytouch.rv.ui.theme.BleEmerald
import dev.easytouch.rv.ui.theme.CloudViolet

@Composable
fun SetupAndScanScreen(
    state: ThermostatUiState,
    viewModel: ThermostatViewModel,
    onRequestBlePermissions: () -> Unit,
    onDeviceSelected: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var pendingBleDevice by remember { mutableStateOf<DiscoveredEasyTouch?>(null) }
    var blePasscodeDraft by remember { mutableStateOf("") }

    var cloudEmail by remember(state.cloudSignedInEmail) { mutableStateOf(state.cloudSignedInEmail.orEmpty()) }
    var cloudPassword by remember { mutableStateOf("") }

    DisposableEffect(Unit) {
        onDispose { viewModel.stopBleScan() }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Saved Thermostats
        if (state.savedThermostats.isNotEmpty()) {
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
                        "Saved Thermostats",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    for (dev in state.savedThermostats) {
                        val isActive = dev.id == state.activeThermostat?.id
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (isActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
                            else MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                    Text(
                                        text = dev.displayName,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val tags = buildList {
                                        if (!dev.bleMac.isNullOrBlank()) add("BLE: ${dev.bleMac}")
                                        if (!dev.cloudTopic.isNullOrBlank()) add("Cloud: ${dev.cloudTopic}")
                                    }.joinToString(" · ")
                                    Text(
                                        tags.ifBlank { dev.serial },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (isActive) {
                                    Icon(Icons.Rounded.CheckCircle, contentDescription = "Active", tint = BleEmerald)
                                } else {
                                    TextButton(onClick = {
                                        viewModel.selectSavedThermostat(dev.id)
                                        onDeviceSelected()
                                    }) { Text("Use") }
                                }
                                IconButton(onClick = { viewModel.removeSavedThermostat(dev.id) }) {
                                    Icon(Icons.Rounded.Delete, contentDescription = "Remove")
                                }
                            }
                        }
                    }
                }
            }
        }

        // 2. Local Bluetooth Scanner (Zero-Login)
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
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                    ) {
                        Icon(Icons.Rounded.Bluetooth, contentDescription = null, tint = BleEmerald)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Nearby Bluetooth",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!state.hasBlePermissions) {
                        Button(onClick = onRequestBlePermissions) { Text("Allow BLE") }
                    } else if (state.isScanningBle) {
                        OutlinedButton(onClick = viewModel::stopBleScan) { Text("Stop") }
                    } else {
                        Button(onClick = viewModel::startBleScan) {
                            Icon(Icons.AutoMirrored.Rounded.BluetoothSearching, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Scan")
                        }
                    }
                }

                Text(
                    "Works offline with zero account required. If your unit isn't visible, close the official EasyTouch app on all phones (EasyTouch allows 1 BLE connection at a time).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (state.isScanningBle) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("Listening for EasyTouch advertisements…", style = MaterialTheme.typography.labelMedium)
                    }
                }

                for (found in state.discoveredBleDevices) {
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
                                    text = found.name,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${found.platformName} · ${found.mac} · ${found.rssi} dBm",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Button(onClick = {
                                pendingBleDevice = found
                                blePasscodeDraft = ""
                            }) {
                                Text("Connect")
                            }
                        }
                    }
                }
            }
        }

        // 3. Optional Micro-Air Cloud (AWS IoT MQTT)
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
                    Icon(Icons.Rounded.Cloud, contentDescription = null, tint = CloudViolet)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Micro-Air Cloud Fallback",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Text(
                    "Optional. Signs in via AWS Cognito SRP, fetches your thermostat list, and persists one reusable mTLS IoT certificate in Android Keystore for instant remote fallback whenever you're out of Bluetooth range.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (state.cloudSignedInEmail != null) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = CloudViolet.copy(alpha = 0.14f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Cloud Linked", fontWeight = FontWeight.SemiBold, color = CloudViolet)
                                Text(state.cloudSignedInEmail, style = MaterialTheme.typography.bodySmall)
                            }
                            OutlinedButton(onClick = viewModel::signOutCloud) { Text("Sign Out") }
                        }
                    }
                }

                OutlinedTextField(
                    value = cloudEmail,
                    onValueChange = { cloudEmail = it },
                    label = { Text("Micro-Air Account Email") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = cloudPassword,
                    onValueChange = { cloudPassword = it },
                    label = { Text("Password") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )

                if (!state.cloudSignInMessage.isNullOrBlank()) {
                    Text(
                        state.cloudSignInMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                Button(
                    onClick = { viewModel.signInMicroAirCloud(cloudEmail, cloudPassword) },
                    enabled = !state.cloudSignInBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (state.cloudSignInBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(if (state.cloudSignedInEmail != null) "Re-Sync Cloud Thermostats" else "Sign In & Link Cloud")
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }

    pendingBleDevice?.let { dev ->
        AlertDialog(
            onDismissRequest = {
                blePasscodeDraft = ""
                pendingBleDevice = null
            },
            title = { Text("Connect to ${dev.name}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Most EasyTouch RV thermostats require your Micro-Air account password to accept Bluetooth commands (stored encrypted in Android Keystore). Leave blank only if your thermostat was never linked to an account.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = blePasscodeDraft,
                        onValueChange = { blePasscodeDraft = it },
                        label = { Text("Micro-Air Account Password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val code = blePasscodeDraft
                    blePasscodeDraft = ""
                    pendingBleDevice = null
                    viewModel.addOrSelectBleThermostat(dev, code)
                    onDeviceSelected()
                }) { Text("Connect") }
            },
            dismissButton = {
                TextButton(onClick = {
                    blePasscodeDraft = ""
                    pendingBleDevice = null
                }) { Text("Cancel") }
            },
        )
    }
}
