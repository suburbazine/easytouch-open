package dev.easytouch.rv.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import dev.easytouch.rv.EasyTouchApp
import dev.easytouch.rv.MainActivity
import dev.easytouch.rv.R
import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.ModeCategory
import dev.easytouch.rv.protocol.ZoneConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Lightweight, zero-overhead home screen widget showing the RV thermostat's indoor temp,
 * mode/activity, setpoint, and interactive +/- buttons.
 */
class EasyTouchWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            updateSingleWidget(context, appWidgetManager, id)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        if (action != ACTION_TEMP_UP && action != ACTION_TEMP_DOWN && action != ACTION_REFRESH) return
        val app = context.applicationContext as? EasyTouchApp ?: return
        val pendingResult = goAsync()
        app.appScope.launch {
            try {
                withTimeoutOrNull(8_000L) {
                    when (action) {
                        ACTION_TEMP_UP -> handleNudgeSetpoint(context, app, +1)
                        ACTION_TEMP_DOWN -> handleNudgeSetpoint(context, app, -1)
                        ACTION_REFRESH -> {
                            if (app.arbiter.hasActiveConnection()) {
                                app.arbiter.refreshNow(forceBypassSettle = true)
                            }
                            requestWidgetRefresh(context)
                        }
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun handleNudgeSetpoint(context: Context, app: EasyTouchApp, delta: Int) {
        val active = app.repository.activeThermostat()
        val status = app.arbiter.liveStatus.value ?: active?.lastStatus
        val zoneId = app.repository.preferences.value.activeZoneId
        val zone = status?.zones?.get(zoneId) ?: status?.zones?.values?.firstOrNull()
        val category = zone?.mode?.category

        if (active == null || status == null || zone == null ||
            (category != ModeCategory.COOL && category != ModeCategory.HEAT && category != ModeCategory.DRY)
        ) {
            launchMainApp(context)
            return
        }

        // Never display a fake optimistic setpoint when offline; open the app to reconnect cleanly.
        if (!app.arbiter.hasActiveConnection()) {
            requestWidgetRefresh(context)
            launchMainApp(context)
            return
        }

        val prefix = status.modelPrefix.ifBlank { active.modelPrefix }
        val cfg = app.arbiter.zoneConfigs.value[zone.zoneId]?.takeIf { it.isValid }
            ?: active.cachedConfigs[zone.zoneId]?.takeIf { it.isValid }
            ?: ZoneConfig.fallbackFor(zone.zoneId, prefix)

        if (active.virtualControlFor(zone.zoneId).enabled) {
            val minF = if (category == ModeCategory.HEAT) cfg.minHeatF else cfg.minCoolF
            val maxF = if (category == ModeCategory.HEAT) cfg.maxHeatF else cfg.maxCoolF
            app.repository.updateThermostat(active.id) { dev ->
                val cur = dev.virtualControlFor(zone.zoneId)
                val map = dev.zoneVirtualControl.toMutableMap()
                map[zone.zoneId] = cur.copy(targetTempF = (cur.targetTempF + delta).coerceIn(minF, maxF))
                dev.copy(zoneVirtualControl = map)
            }
            app.arbiter.reevaluateVirtualZonesNow()
            requestWidgetRefresh(context)
            app.arbiter.coalescer.flushNow()
            requestWidgetRefresh(context)
            return
        }

        val changeKey = when (category) {
            ModeCategory.COOL -> {
                val next = (zone.coolSp + delta).coerceIn(cfg.minCoolF, cfg.maxCoolF)
                if (next != zone.coolSp) "cool_sp" to next else null
            }
            ModeCategory.HEAT -> {
                val next = (zone.heatSp + delta).coerceIn(cfg.minHeatF, cfg.maxHeatF)
                if (next != zone.heatSp) "heat_sp" to next else null
            }
            ModeCategory.DRY -> {
                val next = (zone.drySp + delta).coerceIn(cfg.minCoolF, cfg.maxCoolF)
                if (next != zone.drySp) "dry_sp" to next else null
            }
            else -> null
        }
        if (changeKey != null) {
            app.arbiter.enqueueChange(zone.zoneId, mapOf(changeKey), immediate = true)
            requestWidgetRefresh(context)
            app.arbiter.coalescer.flushNow()
            requestWidgetRefresh(context)
        }
    }

    private suspend fun launchMainApp(context: Context) {
        withContext(Dispatchers.Main) {
            val openIntent = Intent(context, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP,
            )
            runCatching { context.startActivity(openIntent) }
        }
    }

    companion object {
        const val ACTION_TEMP_UP = "dev.easytouch.rv.widget.ACTION_TEMP_UP"
        const val ACTION_TEMP_DOWN = "dev.easytouch.rv.widget.ACTION_TEMP_DOWN"
        const val ACTION_REFRESH = "dev.easytouch.rv.widget.ACTION_REFRESH"

        fun requestWidgetRefresh(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, EasyTouchWidgetProvider::class.java))
            if (ids.isEmpty()) return
            for (id in ids) {
                updateSingleWidget(context, mgr, id)
            }
        }

        private fun updateSingleWidget(context: Context, manager: AppWidgetManager, widgetId: Int) {
            val app = context.applicationContext as? EasyTouchApp
            val views = RemoteViews(context.packageName, R.layout.widget_thermostat)

            val active = app?.repository?.activeThermostat()
            val prefs = app?.repository?.preferences?.value
            val useC = prefs?.useCelsius == true
            val status = app?.arbiter?.liveStatus?.value ?: active?.lastStatus
            val zoneId = prefs?.activeZoneId ?: 0
            val zone = status?.zones?.get(zoneId) ?: status?.zones?.values?.firstOrNull()

            val zoneTitle = if (active != null && zone != null) {
                "${active.displayName} · ${active.zoneLabel(zone.zoneId)}"
            } else {
                active?.displayName ?: "EasyTouch Open"
            }
            views.setTextViewText(R.id.widget_zone_name, zoneTitle)

            val badge = app?.arbiter?.transportSnapshot?.value?.activeRoute?.label ?: "Cached"
            views.setTextViewText(R.id.widget_transport_badge, badge)

            views.setTextViewText(
                R.id.widget_indoor_temp,
                EasyTouchConstants.formatTemperatureShort(zone?.insideTempF, useC),
            )

            val modeText = if (zone != null) {
                val action = zone.activeState(status?.systemPower).label
                val fuelProfile = active?.furnaceProfileFor(zone.zoneId)
                val modeName = fuelProfile?.shortNameFor(zone.mode) ?: zone.mode?.shortName ?: "Mode ${zone.modeNum}"
                "$modeName · $action"
            } else {
                "Tap to connect"
            }
            views.setTextViewText(R.id.widget_mode_status, modeText)

            val vCfg = if (active != null && zone != null) active.virtualControlFor(zone.zoneId) else null
            val targetText = when {
                zone == null -> "--°"
                zone.mode?.isAuto == true -> {
                    val heatSp = if (vCfg?.enabled == true) vCfg.targetAutoHeatF else zone.autoHeatSp
                    val coolSp = if (vCfg?.enabled == true) vCfg.targetAutoCoolF else zone.autoCoolSp
                    "${EasyTouchConstants.formatTemperatureShort(heatSp, useC)}–${EasyTouchConstants.formatTemperatureShort(coolSp, useC)}"
                }
                vCfg?.enabled == true && zone.activeSingleSetpoint() != null ->
                    EasyTouchConstants.formatTemperatureShort(vCfg.targetTempF, useC)
                else -> EasyTouchConstants.formatTemperatureShort(zone.activeSingleSetpoint(), useC)
            }
            views.setTextViewText(R.id.widget_setpoint, targetText)

            // Tap root -> open app
            val openAppIntent = Intent(context, MainActivity::class.java)
            val openPending = PendingIntent.getActivity(
                context,
                0,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_root, openPending)

            // +/- buttons
            views.setOnClickPendingIntent(R.id.widget_btn_up, broadcastPending(context, ACTION_TEMP_UP, 101))
            views.setOnClickPendingIntent(R.id.widget_btn_down, broadcastPending(context, ACTION_TEMP_DOWN, 102))

            manager.updateAppWidget(widgetId, views)
        }

        private fun broadcastPending(context: Context, action: String, reqCode: Int): PendingIntent {
            val intent = Intent(context, EasyTouchWidgetProvider::class.java).setAction(action)
            return PendingIntent.getBroadcast(
                context,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}
