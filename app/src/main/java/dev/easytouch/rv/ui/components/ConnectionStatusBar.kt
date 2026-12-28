package dev.easytouch.rv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.BluetoothDisabled
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.easytouch.rv.data.TransportPreference
import dev.easytouch.rv.transport.ActiveRoute
import dev.easytouch.rv.transport.TransportSnapshot
import dev.easytouch.rv.ui.theme.BleEmerald
import dev.easytouch.rv.ui.theme.CloudViolet
import dev.easytouch.rv.ui.theme.FaultRed
import dev.easytouch.rv.ui.theme.WarnGold

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectionStatusBar(
    thermostatName: String,
    transport: TransportSnapshot,
    preference: TransportPreference,
    isSyncingCommand: Boolean,
    onSelectPreference: (TransportPreference) -> Unit,
    onReconnect: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accentColor = when {
        transport.requiresPasscodePrompt -> FaultRed
        transport.activeRoute == ActiveRoute.BLE -> BleEmerald
        transport.activeRoute == ActiveRoute.CLOUD -> CloudViolet
        transport.isConnecting -> WarnGold
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    // Keep low-level BLE MTU/write-mode strings on the Diagnostics tab; show clean status here
    val friendlySubtitle: String? = when {
        transport.activeRoute == ActiveRoute.BLE -> null
        transport.activeRoute == ActiveRoute.CLOUD -> transport.detailHint
        else -> transport.detailHint
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp,
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(accentColor.copy(alpha = 0.16f))
                        .clickable(onClick = onOpenDiagnostics),
                    contentAlignment = Alignment.Center,
                ) {
                    if (transport.isConnecting || isSyncingCommand) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = accentColor,
                        )
                    } else {
                        Icon(
                            imageVector = when {
                                transport.requiresPasscodePrompt -> Icons.Rounded.Warning
                                transport.activeRoute == ActiveRoute.BLE -> Icons.Rounded.Bluetooth
                                transport.activeRoute == ActiveRoute.CLOUD -> Icons.Rounded.Cloud
                                else -> Icons.Rounded.BluetoothDisabled
                            },
                            contentDescription = transport.statusLine,
                            tint = accentColor,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }

                Spacer(Modifier.width(12.dp))

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clickable(onClick = onOpenDiagnostics),
                ) {
                    Text(
                        text = thermostatName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (isSyncingCommand) "${transport.statusLine} · Syncing…" else transport.statusLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = accentColor,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!friendlySubtitle.isNullOrBlank()) {
                        Text(
                            text = friendlySubtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                IconButton(onClick = onReconnect) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "Reconnect",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            val modes = TransportPreference.entries
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                modes.forEachIndexed { idx, mode ->
                    val label = when (mode) {
                        TransportPreference.AUTO -> "Auto"
                        TransportPreference.BLE_ONLY -> "BLE Only"
                        TransportPreference.CLOUD_ONLY -> "Cloud"
                    }
                    SegmentedButton(
                        selected = preference == mode,
                        onClick = { onSelectPreference(mode) },
                        shape = SegmentedButtonDefaults.itemShape(index = idx, count = modes.size),
                        icon = {},
                        label = {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
            }
        }
    }
}
