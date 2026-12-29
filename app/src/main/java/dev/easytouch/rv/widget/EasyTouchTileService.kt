package dev.easytouch.rv.widget

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.easytouch.rv.EasyTouchApp
import dev.easytouch.rv.MainActivity
import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.ThermostatStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Android Quick Settings Tile ("RV Climate") showing live/cached indoor temperature & mode,
 * opening EasyTouch Open in one tap from anywhere in Android.
 */
class EasyTouchTileService : TileService() {

    private var listeningScope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        listeningScope?.cancel()
        val app = applicationContext as? EasyTouchApp
        if (app == null) {
            renderTile(app = null, status = null)
            return
        }
        renderTile(app, app.arbiter.liveStatus.value ?: app.repository.activeThermostat()?.lastStatus)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        listeningScope = scope
        scope.launch {
            combine(
                app.arbiter.liveStatus,
                app.repository.thermostats,
                app.repository.preferences,
            ) { liveStatus, _, _ ->
                liveStatus ?: app.repository.activeThermostat()?.lastStatus
            }.collect { status ->
                renderTile(app, status)
            }
        }
    }

    override fun onStopListening() {
        listeningScope?.cancel()
        listeningScope = null
        super.onStopListening()
    }

    override fun onDestroy() {
        listeningScope?.cancel()
        listeningScope = null
        super.onDestroy()
    }

    private fun renderTile(app: EasyTouchApp?, status: ThermostatStatus?) {
        val tile = qsTile ?: return
        val active = app?.repository?.activeThermostat()
        val prefs = app?.repository?.preferences?.value
        val useC = prefs?.useCelsius == true
        val effectiveStatus = status ?: active?.lastStatus
        val zoneId = prefs?.activeZoneId ?: 0
        val zone = effectiveStatus?.zones?.get(zoneId)
            ?: effectiveStatus?.zones?.values?.firstOrNull()

        if (zone != null && effectiveStatus != null) {
            val temp = EasyTouchConstants.formatTemperatureShort(zone.insideTempF, useC)
            val mode = active?.furnaceProfileFor(zone.zoneId)?.shortNameFor(zone.mode)
                ?: zone.mode?.shortName
                ?: "RV"
            tile.label = "$temp · $mode"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = zone.activeState(effectiveStatus.systemPower).label
            }
            tile.state = if (effectiveStatus.systemPower == false || zone.mode?.isOff == true) {
                Tile.STATE_INACTIVE
            } else {
                Tile.STATE_ACTIVE
            }
        } else {
            tile.label = "RV Climate"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "EasyTouch Open"
            }
            tile.state = Tile.STATE_INACTIVE
        }
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
