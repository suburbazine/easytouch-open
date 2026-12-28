package dev.easytouch.rv.widget

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.easytouch.rv.EasyTouchApp
import dev.easytouch.rv.MainActivity
import dev.easytouch.rv.protocol.EasyTouchConstants

/**
 * Android Quick Settings Tile ("RV Climate") showing live/cached indoor temperature & mode,
 * opening EasyTouch Open in one tap from anywhere in Android.
 */
class EasyTouchTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        val app = applicationContext as? EasyTouchApp
        val active = app?.repository?.activeThermostat()
        val useC = app?.repository?.preferences?.value?.useCelsius == true
        val status = app?.arbiter?.liveStatus?.value ?: active?.lastStatus
        val zone = status?.zones?.values?.firstOrNull()

        if (zone != null) {
            val temp = EasyTouchConstants.formatTemperatureShort(zone.insideTempF, useC)
            val mode = active?.furnaceProfileFor(zone.zoneId)?.shortNameFor(zone.mode) ?: zone.mode?.shortName ?: "RV"
            tile.label = "$temp · $mode"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = zone.activeState(status.systemPower).label
            }
            tile.state = if (status.systemPower == false || zone.mode?.isOff == true) {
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
