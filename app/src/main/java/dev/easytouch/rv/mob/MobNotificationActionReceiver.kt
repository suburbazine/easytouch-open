package dev.easytouch.rv.mob

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.easytouch.rv.EasyTouchApp

/**
 * Handles direct notification action buttons ("Stay Primary" / "Yield Now") for
 * incoming Multi-Operator Beacon (MOB) handoff requests, even from the lock screen.
 */
class MobNotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? EasyTouchApp ?: return
        when (intent.action) {
            ACTION_STAY_PRIMARY -> app.arbiter.mobStayPrimary()
            ACTION_YIELD_NOW -> app.arbiter.mobYieldNow()
        }
    }

    companion object {
        const val ACTION_STAY_PRIMARY = "dev.easytouch.rv.mob.ACTION_STAY_PRIMARY"
        const val ACTION_YIELD_NOW = "dev.easytouch.rv.mob.ACTION_YIELD_NOW"
    }
}
