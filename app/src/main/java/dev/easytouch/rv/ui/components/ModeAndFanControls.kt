package dev.easytouch.rv.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.easytouch.rv.protocol.EasyTouchMode
import dev.easytouch.rv.protocol.FanEncoding
import dev.easytouch.rv.protocol.FurnaceProfile
import dev.easytouch.rv.protocol.ModeCategory
import dev.easytouch.rv.protocol.ZoneConfig
import dev.easytouch.rv.protocol.ZoneStatus
import dev.easytouch.rv.transport.AutoHeatDecision
import dev.easytouch.rv.ui.theme.BleEmerald
import dev.easytouch.rv.ui.theme.CoolCyan
import dev.easytouch.rv.ui.theme.HeatAmber

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ModeAndFanControlsCard(
    zone: ZoneStatus,
    config: ZoneConfig,
    modelPrefix: String,
    systemPower: Boolean?,
    furnaceProfile: FurnaceProfile,
    autoHeatDecision: AutoHeatDecision?,
    onSelectCategory: (ModeCategory) -> Unit,
    onSelectHeatSource: (EasyTouchMode) -> Unit,
    onSelectFan: (FanEncoding.FanOption) -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeCategory = if (systemPower == false) ModeCategory.OFF else (zone.mode?.category ?: ModeCategory.OFF)
    val heatSources = config.heatModes()
    val faByte = config.faForMode(zone.modeNum, modelPrefix)
    val fanOptions = if (systemPower == false || zone.mode?.isOff == true || zone.mode?.category == ModeCategory.DRY) {
        emptyList()
    } else {
        FanEncoding.availableOptions(faByte)
    }
    val activeFanRaw = FanEncoding.fanStatusValueForMode(zone, modelPrefix)

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp,
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Text(
                text = "Mode",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))

            // Material 3 FilterChip already includes vertical touch-target margin; keep verticalSpacing = 0.dp
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                val orderedCategories = listOf(
                    ModeCategory.OFF to "Off",
                    ModeCategory.COOL to "Cool",
                    ModeCategory.HEAT to "Heat",
                    ModeCategory.AUTO to "Auto",
                    ModeCategory.FAN to "Fan",
                    ModeCategory.DRY to "Dry",
                )
                for ((cat, label) in orderedCategories) {
                    if (!config.supportsCategory(cat)) continue
                    val selected = activeCategory == cat
                    val selContainer = when (cat) {
                        ModeCategory.COOL -> CoolCyan.copy(alpha = 0.22f)
                        ModeCategory.HEAT -> HeatAmber.copy(alpha = 0.22f)
                        else -> MaterialTheme.colorScheme.primaryContainer
                    }
                    FilterChip(
                        selected = selected,
                        onClick = { onSelectCategory(cat) },
                        label = {
                            Text(
                                text = label,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = selContainer),
                    )
                }
            }

            if (heatSources.size > 1 && (activeCategory == ModeCategory.HEAT || activeCategory == ModeCategory.AUTO)) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "Heat Source",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(4.dp))
                val activeHeatMode = zone.mode?.correspondingHeatMode()
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    for (source in heatSources) {
                        val selected = activeHeatMode == source
                        FilterChip(
                            selected = selected,
                            onClick = { onSelectHeatSource(source) },
                            label = {
                                Text(
                                    text = furnaceProfile.heatSourceChipLabel(source),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = HeatAmber.copy(alpha = 0.24f),
                            ),
                        )
                    }
                }
                if (autoHeatDecision != null) {
                    Text(
                        text = "Auto cutoff active · ${autoHeatDecision.reason}",
                        style = MaterialTheme.typography.labelSmall,
                        color = BleEmerald,
                    )
                }
            }

            if (fanOptions.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "Fan Speed",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(4.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    for (opt in fanOptions) {
                        val selected = activeFanRaw != null &&
                            FanEncoding.sanitizeForWrite(activeFanRaw) == opt.rawValue
                        FilterChip(
                            selected = selected,
                            onClick = { onSelectFan(opt) },
                            label = {
                                Text(
                                    text = opt.label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            ),
                        )
                    }
                }
                val isFurnaceMode = zone.modeNum in setOf(3, 4, 11, 13)
                val isCycledOrAutoFan = activeFanRaw != null &&
                    ((activeFanRaw and FanEncoding.FAN_CYCLED) != 0 || (activeFanRaw and FanEncoding.FAN_AUTO) != 0)
                if (isFurnaceMode && isCycledOrAutoFan) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Cycled/Auto roof fan runs only with A/C or Heat Pump — ${furnaceProfile.fullLabel} uses its own blowers (pick Low/Med/High for continuous roof circulation).",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
