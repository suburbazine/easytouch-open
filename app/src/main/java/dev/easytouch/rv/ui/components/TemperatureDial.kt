package dev.easytouch.rv.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.FurnaceProfile
import dev.easytouch.rv.protocol.HvacActiveState
import dev.easytouch.rv.protocol.ModeCategory
import dev.easytouch.rv.protocol.ThermostatStatus
import dev.easytouch.rv.protocol.ZoneStatus
import dev.easytouch.rv.sensors.ResolvedOutdoorTemp
import dev.easytouch.rv.sensors.VirtualZoneSnapshot
import dev.easytouch.rv.sensors.ZoneVirtualControlConfig
import dev.easytouch.rv.ui.theme.BleEmerald
import dev.easytouch.rv.ui.theme.CoolCyan
import dev.easytouch.rv.ui.theme.FaultRed
import dev.easytouch.rv.ui.theme.HeatAmber
import dev.easytouch.rv.ui.theme.WarnGold
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TemperatureDialCard(
    status: ThermostatStatus,
    zone: ZoneStatus,
    zoneLabel: String,
    furnaceProfile: FurnaceProfile,
    virtualConfig: ZoneVirtualControlConfig? = null,
    virtualSnapshot: VirtualZoneSnapshot? = null,
    resolvedOutdoor: ResolvedOutdoorTemp? = null,
    useCelsius: Boolean,
    onAdjustSingle: (Int) -> Unit,
    onAdjustAutoHeat: (Int) -> Unit,
    onAdjustAutoCool: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeState = zone.activeState(status.systemPower)
    val accentColor: Color = when {
        zone.faultCode > 0 -> FaultRed
        activeState == HvacActiveState.COOLING -> CoolCyan
        activeState == HvacActiveState.HEATING -> HeatAmber
        activeState == HvacActiveState.CYCLE_DELAY -> WarnGold
        zone.mode?.category == ModeCategory.COOL -> CoolCyan
        zone.mode?.category == ModeCategory.HEAT -> HeatAmber
        else -> MaterialTheme.colorScheme.primary
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(26.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.5.dp, accentColor.copy(alpha = 0.35f)),
        tonalElevation = 4.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = zoneLabel,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp),
                )
                Surface(
                    shape = RoundedCornerShape(50),
                    color = accentColor.copy(alpha = 0.18f),
                ) {
                    Text(
                        text = if (status.systemPower == false) "SYSTEM OFF" else activeState.label.uppercase(),
                        style = MaterialTheme.typography.labelMedium,
                        color = accentColor,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    )
                }
            }

            Spacer(Modifier.height(6.dp))

            val remoteTemp = virtualSnapshot?.remoteTempF
            val heroTempText = if (remoteTemp != null) {
                if (useCelsius) String.format("%.1f°", (remoteTemp - 32.0) * 5.0 / 9.0)
                else String.format("%.1f°", remoteTemp)
            } else {
                EasyTouchConstants.formatTemperatureShort(zone.insideTempF, useCelsius)
            }

            Text(
                text = heroTempText,
                style = MaterialTheme.typography.displayLarge.copy(
                    fontSize = 68.sp,
                    lineHeight = 72.sp,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (remoteTemp != null) {
                    Text(
                        text = if (virtualConfig?.enabled == true) "BT Control" else "BT Sensor",
                        style = MaterialTheme.typography.labelSmall,
                        color = BleEmerald,
                        fontWeight = FontWeight.SemiBold,
                    )
                    virtualSnapshot.remoteHumidity?.let { rh ->
                        Text(
                            text = "• ${rh.roundToInt()}% RH",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    virtualSnapshot.effectiveTempF?.let { eff ->
                        if (virtualConfig?.useEffectiveTemp == true && kotlin.math.abs(eff - remoteTemp) >= 0.4) {
                            val effStr = if (useCelsius) String.format("%.1f°C", (eff - 32.0) * 5.0 / 9.0)
                            else String.format("%.1f°F", eff)
                            Text(
                                text = "• Feels $effStr",
                                style = MaterialTheme.typography.bodySmall,
                                color = WarnGold,
                            )
                        }
                    }
                    Text(
                        text = "• Wall ${EasyTouchConstants.formatTemperature(zone.insideTempF, useCelsius)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        text = "Indoor",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val dispOut = resolvedOutdoor?.displayTempF?.roundToInt()
                    ?: virtualSnapshot?.exteriorTempF?.roundToInt()
                    ?: zone.outsideTempF
                    ?: status.outdoorTempF
                if (dispOut != null) {
                    val badge = resolvedOutdoor?.badgeLabel?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                    val isStale = resolvedOutdoor?.isStagnant == true
                    val isSweeping = resolvedOutdoor?.sweepInProgress == true
                    Text(
                        text = "• ${if (isStale) "OAT" else "Outdoor"} ${EasyTouchConstants.formatTemperature(dispOut, useCelsius)}$badge",
                        style = MaterialTheme.typography.bodySmall,
                        color = when {
                            isSweeping -> CoolCyan
                            isStale -> WarnGold
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        fontWeight = if (isStale || isSweeping) FontWeight.SemiBold else FontWeight.Normal,
                    )
                }
                if (zone.isElectricHeatLockout) {
                    val isElectricOrHpMode = zone.modeNum in setOf(5, 7, 9, 10, 12)
                    Text(
                        text = if (isElectricOrHpMode) "• EH Lockout" else "• HP Locked (Cold OAT)",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isElectricOrHpMode) WarnGold else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = if (isElectricOrHpMode) FontWeight.SemiBold else FontWeight.Normal,
                    )
                }
                virtualSnapshot?.co2Ppm?.let { co2 ->
                    val co2Color = when {
                        co2 >= 1800 -> FaultRed
                        co2 >= 1200 -> WarnGold
                        else -> BleEmerald
                    }
                    Text(
                        text = "• CO₂ $co2 ppm",
                        style = MaterialTheme.typography.labelSmall,
                        color = co2Color,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                virtualSnapshot?.radonBqM3?.let { bq ->
                    val radColor = when {
                        bq >= 148 -> FaultRed
                        bq >= 100 -> WarnGold
                        else -> BleEmerald
                    }
                    Text(
                        text = String.format("• Radon %.2f pCi/L", bq / 37.0),
                        style = MaterialTheme.typography.labelSmall,
                        color = radColor,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            if (virtualConfig?.enabled == true && virtualSnapshot != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = virtualSnapshot.summary,
                    style = MaterialTheme.typography.labelSmall,
                    color = BleEmerald,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.height(14.dp))

            val virtualActive = virtualConfig?.enabled == true
            when (zone.mode?.category) {
                ModeCategory.COOL, ModeCategory.HEAT, ModeCategory.DRY -> {
                    val targetF = if (virtualActive) virtualConfig.targetTempF else zone.activeSingleSetpoint()
                    val label = when (zone.mode?.category) {
                        ModeCategory.COOL -> if (virtualActive) "Cool Target (BT)" else "Cool Target"
                        ModeCategory.HEAT -> "${furnaceProfile.displayNameFor(zone.mode)} Target"
                        ModeCategory.DRY -> "Dry Target"
                        else -> "Target"
                    }
                    SetpointStepperRow(
                        label = label,
                        tempText = EasyTouchConstants.formatTemperature(targetF, useCelsius),
                        accent = accentColor,
                        onDecrement = { onAdjustSingle(-1) },
                        onIncrement = { onAdjustSingle(+1) },
                    )
                }
                ModeCategory.AUTO -> {
                    val heatTarget = if (virtualActive) virtualConfig.targetAutoHeatF else zone.autoHeatSp
                    val coolTarget = if (virtualActive) virtualConfig.targetAutoCoolF else zone.autoCoolSp
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CompactAutoTargetCard(
                            label = "Heat Min",
                            tempText = EasyTouchConstants.formatTemperature(heatTarget, useCelsius),
                            accent = HeatAmber,
                            onDecrement = { onAdjustAutoHeat(-1) },
                            onIncrement = { onAdjustAutoHeat(+1) },
                            modifier = Modifier.weight(1f),
                        )
                        CompactAutoTargetCard(
                            label = "Cool Max",
                            tempText = EasyTouchConstants.formatTemperature(coolTarget, useCelsius),
                            accent = CoolCyan,
                            onDecrement = { onAdjustAutoCool(-1) },
                            onIncrement = { onAdjustAutoCool(+1) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                ModeCategory.FAN -> {
                    Text(
                        text = "Fan Only — choose fan speed below",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                else -> {
                    Text(
                        text = if (status.systemPower == false) "Master system power is off" else "Zone is off — choose a mode below",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactAutoTargetCard(
    label: String,
    tempText: String,
    accent: Color,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Text(
                text = tempText,
                style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Bold,
                color = accent,
                maxLines = 1,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val btnColors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = accent.copy(alpha = 0.22f),
                    contentColor = accent,
                )
                FilledTonalIconButton(
                    onClick = onDecrement,
                    modifier = Modifier.size(42.dp),
                    shape = CircleShape,
                    colors = btnColors,
                ) {
                    Icon(Icons.Rounded.Remove, contentDescription = "Decrease $label", modifier = Modifier.size(22.dp))
                }
                FilledTonalIconButton(
                    onClick = onIncrement,
                    modifier = Modifier.size(42.dp),
                    shape = CircleShape,
                    colors = btnColors,
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = "Increase $label", modifier = Modifier.size(22.dp))
                }
            }
        }
    }
}

@Composable
private fun SetpointStepperRow(
    label: String,
    tempText: String,
    accent: Color,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilledTonalIconButton(
            onClick = onDecrement,
            modifier = Modifier.size(52.dp),
            shape = CircleShape,
        ) {
            Icon(Icons.Rounded.Remove, contentDescription = "Decrease $label", modifier = Modifier.size(26.dp))
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = tempText,
                style = MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Bold,
                color = accent,
                maxLines = 1,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        FilledTonalIconButton(
            onClick = onIncrement,
            modifier = Modifier.size(52.dp),
            shape = CircleShape,
        ) {
            Icon(Icons.Rounded.Add, contentDescription = "Increase $label", modifier = Modifier.size(26.dp))
        }
    }
}
