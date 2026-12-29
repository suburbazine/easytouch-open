package dev.easytouch.rv.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.easytouch.rv.data.SavedThermostat
import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.HvacActiveState
import dev.easytouch.rv.protocol.ThermostatStatus
import dev.easytouch.rv.sensors.VirtualZoneSnapshot
import dev.easytouch.rv.ui.theme.CoolCyan
import dev.easytouch.rv.ui.theme.FaultRed
import dev.easytouch.rv.ui.theme.HeatAmber
import dev.easytouch.rv.ui.theme.WarnGold

@Composable
fun ZoneStrip(
    thermostat: SavedThermostat,
    status: ThermostatStatus,
    selectedZoneId: Int,
    virtualSnapshots: Map<Int, VirtualZoneSnapshot> = emptyMap(),
    useCelsius: Boolean,
    onSelectZone: (Int) -> Unit,
    onRenameZone: (Int, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var renamingZoneId by remember { mutableStateOf<Int?>(null) }
    var renameDraft by remember { mutableStateOf("") }

    val zoneIds = status.sortedZoneIds
    if (zoneIds.isEmpty()) return

    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        for (zId in zoneIds) {
            val z = status.zones[zId] ?: continue
            val selected = zId == selectedZoneId
            val activeState = z.activeState(status.systemPower)
            val accent = when {
                z.faultCode > 0 -> FaultRed
                activeState == HvacActiveState.COOLING -> CoolCyan
                activeState == HvacActiveState.HEATING -> HeatAmber
                activeState == HvacActiveState.CYCLE_DELAY -> WarnGold
                else -> MaterialTheme.colorScheme.outline
            }

            val selectedBorderColor = when {
                z.faultCode > 0 -> FaultRed
                activeState == HvacActiveState.COOLING -> CoolCyan
                activeState == HvacActiveState.HEATING -> HeatAmber
                activeState == HvacActiveState.CYCLE_DELAY -> WarnGold
                else -> MaterialTheme.colorScheme.primary
            }
            val remoteTemp = virtualSnapshots[zId]?.remoteTempF
            val tempDisplay = if (remoteTemp != null) {
                if (useCelsius) String.format("%.1f°", (remoteTemp - 32.0) * 5.0 / 9.0)
                else String.format("%.1f°", remoteTemp)
            } else {
                EasyTouchConstants.formatTemperatureShort(z.insideTempF, useCelsius)
            }

            Surface(
                modifier = Modifier
                    .widthIn(min = 140.dp, max = 192.dp)
                    .clickable { onSelectZone(zId) },
                shape = RoundedCornerShape(16.dp),
                color = if (selected) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.surface,
                border = BorderStroke(
                    width = if (selected) 2.dp else 1.dp,
                    color = if (selected) selectedBorderColor else accent.copy(alpha = 0.4f),
                ),
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = thermostat.zoneLabel(zId),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(CircleShape)
                                .clickable {
                                    renamingZoneId = zId
                                    renameDraft = thermostat.customZoneNames[zId].orEmpty()
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Edit,
                                contentDescription = "Rename zone",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = tempDisplay,
                            style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"),
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                        Text(
                            text = thermostat.furnaceProfileFor(zId).shortNameFor(z.mode),
                            style = MaterialTheme.typography.labelMedium,
                            color = accent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(bottom = 3.dp),
                        )
                    }
                    Text(
                        text = if (z.faultCode > 0) z.faultMessage else activeState.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (z.faultCode > 0) FaultRed else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }

    renamingZoneId?.let { zId ->
        AlertDialog(
            onDismissRequest = { renamingZoneId = null },
            title = { Text("Rename Zone ${zId + 1}") },
            text = {
                OutlinedTextField(
                    value = renameDraft,
                    onValueChange = { renameDraft = it },
                    label = { Text("Custom name (e.g. Living Room, Bedroom)") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onRenameZone(zId, renameDraft)
                    renamingZoneId = null
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { renamingZoneId = null }) { Text("Cancel") }
            },
        )
    }
}
