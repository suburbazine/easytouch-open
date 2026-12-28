package dev.easytouch.rv.sensors

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.easytouch.rv.MainActivity
import dev.easytouch.rv.R

/**
 * Posts high-priority Android notifications when a zone slides out of control
 * (thermal runaway, excessive drift, freeze/overheat bounds, or offline BT sensor)
 * with a per-alert cooldown to prevent spam.
 */
class ClimateAlertNotifier(private val context: Context) {
    private val lastNotifiedById = mutableMapOf<String, Long>()

    init {
        createChannel()
    }

    fun hasNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun createChannel() {
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Zone Climate & Runaway Alerts",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Alerts when an RV zone loses ground while cooling/heating, drifts off target, or breaches safety bounds."
        }
        mgr.createNotificationChannel(channel)
    }

    fun notifyAlerts(alerts: List<ClimateAlert>) {
        if (alerts.isEmpty() || !hasNotificationPermission()) return
        val now = System.currentTimeMillis()
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            404,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val nm = NotificationManagerCompat.from(context)
        for (alert in alerts) {
            val last = lastNotifiedById[alert.id] ?: 0L
            if (now - last < COOLDOWN_MS) continue
            lastNotifiedById[alert.id] = now

            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_thermostat_tile)
                .setContentTitle(alert.title)
                .setContentText(alert.message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(alert.message))
                .setPriority(
                    if (alert.severity == AlertSeverity.CRITICAL) NotificationCompat.PRIORITY_HIGH
                    else NotificationCompat.PRIORITY_DEFAULT,
                )
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()

            runCatching { nm.notify(alert.id.hashCode(), notif) }
        }
    }

    companion object {
        private const val CHANNEL_ID = "easytouch_climate_alerts"
        private const val COOLDOWN_MS = 15 * 60_000L
    }
}
