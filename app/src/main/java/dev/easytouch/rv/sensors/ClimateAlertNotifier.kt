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
import dev.easytouch.rv.mob.MobNotificationActionReceiver
import dev.easytouch.rv.mob.MobPendingChallenge
import java.util.concurrent.ConcurrentHashMap

/**
 * Posts high-priority Android notifications when a zone slides out of control
 * (thermal runaway, excessive drift, freeze/overheat bounds, or offline BT sensor)
 * with a thread-safe per-alert cooldown to prevent spam.
 */
class ClimateAlertNotifier(private val context: Context) {
    private val cooldownLock = Any()
    private val lastNotifiedById = ConcurrentHashMap<String, Long>()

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
        val mobChannel = NotificationChannel(
            MOB_CHANNEL_ID,
            "Multi-Operator Control Handoffs",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Notifies the active Primary operator when another operator requests thermostat BLE control."
        }
        mgr.createNotificationChannel(channel)
        mgr.createNotificationChannel(mobChannel)
    }

    fun showMobHandoffChallenge(challenge: MobPendingChallenge) {
        if (!hasNotificationPermission()) return
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPi = PendingIntent.getActivity(
            context,
            501,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stayPi = PendingIntent.getBroadcast(
            context,
            502,
            Intent(context, MobNotificationActionReceiver::class.java).apply {
                action = MobNotificationActionReceiver.ACTION_STAY_PRIMARY
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val yieldPi = PendingIntent.getBroadcast(
            context,
            503,
            Intent(context, MobNotificationActionReceiver::class.java).apply {
                action = MobNotificationActionReceiver.ACTION_YIELD_NOW
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val msg = "${challenge.challengerName} is requesting Primary BLE control. Auto-yielding in ${challenge.remainingSec}s unless you tap Stay Primary."
        val notif = NotificationCompat.Builder(context, MOB_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_thermostat_tile)
            .setContentTitle("MOB Control Request (${challenge.challengerName})")
            .setContentText(msg)
            .setStyle(NotificationCompat.BigTextStyle().bigText(msg))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setTimeoutAfter((challenge.timeoutSec + 2) * 1_000L)
            .setContentIntent(openPi)
            .addAction(0, "Stay Primary", stayPi)
            .addAction(0, "Yield Now", yieldPi)
            .build()

        runCatching { NotificationManagerCompat.from(context).notify(MOB_NOTIFICATION_ID, notif) }
    }

    fun cancelMobHandoffChallenge() {
        runCatching { NotificationManagerCompat.from(context).cancel(MOB_NOTIFICATION_ID) }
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
        synchronized(cooldownLock) {
            if (lastNotifiedById.size > 200) {
                lastNotifiedById.entries.removeIf { (_, ts) -> now - ts >= COOLDOWN_MS }
            }
            for (alert in alerts) {
                val last = lastNotifiedById[alert.id] ?: 0L
                if (now - last < COOLDOWN_MS) continue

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

                val posted = runCatching {
                    nm.notify(alert.id.hashCode(), notif)
                    true
                }.getOrDefault(false)
                // Only record cooldown timestamp after NotificationManager.notify() actually succeeds
                if (posted) {
                    lastNotifiedById[alert.id] = now
                }
            }
        }
    }

    companion object {
        private const val CHANNEL_ID = "easytouch_climate_alerts"
        private const val MOB_CHANNEL_ID = "easytouch_mob_handoff"
        private const val MOB_NOTIFICATION_ID = 7072
        private const val COOLDOWN_MS = 15 * 60_000L
    }
}
