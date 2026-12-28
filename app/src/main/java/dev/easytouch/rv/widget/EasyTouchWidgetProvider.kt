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
        val app = context.applicationContext as? EasyTouchApp ?: return
        when (intent.action) {
            ACTION_TEMP_UP -> nudgeSetpoint(context, app, +1)
            ACTION_TEMP_DOWN -> nudgeSetpoint(context, app, -1)
            ACTION_REFRESH -> requestWidgetRefresh(context)
        }
    }

    private fun nudgeSetpoint(context: Context, app: EasyTouchApp, delta: Int) {
        val active = app.repository.activeThermostat() ?: return
        val status = app.arbiter.liveStatus.value ?: active.lastStatus ?: return
        val zoneId = app.repository.preferences.value.activeZoneId
        val zone = status.zones[zoneId] ?: status.zones.values.firstOrNull() ?: return
        val changeKey = when (zone.mode?.category) {
            ModeCategory.COOL -> "cool_sp" to (zone.coolSp + delta).coerceIn(60, 90)
            ModeCategory.HEAT -> "heat_sp" to (zone.heatSp + delta).coerceIn(55, 90)
            ModeCategory.DRY -> "dry_sp" to (zone.drySp + delta).coerceIn(60, 90)
            else -> null
        }
        if (changeKey != null) {
            app.arbiter.enqueueChange(zone.zoneId, mapOf(changeKey))
            requestWidgetRefresh(context)
        } else {
            val openIntent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(openIntent)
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

            val targetText = when {
                zone == null -> "--°"
                zone.mode?.isAuto == true ->
                    "${EasyTouchConstants.formatTemperatureShort(zone.autoHeatSp, useC)}–${EasyTouchConstants.formatTemperatureShort(zone.autoCoolSp, useC)}"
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
