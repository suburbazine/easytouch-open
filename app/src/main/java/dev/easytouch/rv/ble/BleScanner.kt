package dev.easytouch.rv.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import dev.easytouch.rv.data.LogCategory
import dev.easytouch.rv.data.ProtocolLogger
import dev.easytouch.rv.protocol.EasyTouchConstants
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * Modern Android 12-17 BLE scanner for Micro-Air EasyTouch RV thermostats.
 * Requires ONLY BLUETOOTH_SCAN (neverForLocation) + BLUETOOTH_CONNECT on Android 12+;
 * no GPS or Location permission needed.
 */
class BleScanner(
    private val context: Context,
    private val logger: ProtocolLogger,
) {
    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(BluetoothManager::class.java)

    // Shared Android AppScanStats quota guard (Android throttles > 5 scan starts / 30s per UID)
    private val scanRateLock = Any()
    private val scanStartElapsedMs = ArrayDeque<Long>()
    private val recentlySeenByMac = linkedMapOf<String, Pair<DiscoveredEasyTouch, Long>>()

    fun hasBlePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasAdvertisePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isBluetoothEnabled(): Boolean = bluetoothManager?.adapter?.isEnabled == true

    fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    /**
     * Records a BLE scan start across the app UID so targeted connect pre-scans and passive
     * sensor scans stay cooperatively beneath Android's 5-starts/30s AppScanStats throttle.
     */
    internal fun recordScanStart(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        synchronized(scanRateLock) {
            pruneScanWindowLocked(nowElapsedMs)
            scanStartElapsedMs.addLast(nowElapsedMs)
        }
    }

    /**
     * Attempts to reserve a scan slot under the given [maxInWindow] limit within 30s.
     * Returns true and records the start if within budget; false if rate-limited.
     */
    internal fun tryAcquireScanSlot(
        maxInWindow: Int = MAX_SCANS_PER_WINDOW,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
    ): Boolean = synchronized(scanRateLock) {
        pruneScanWindowLocked(nowElapsedMs)
        if (scanStartElapsedMs.size >= maxInWindow) {
            return@synchronized false
        }
        scanStartElapsedMs.addLast(nowElapsedMs)
        true
    }

    /**
     * Returns a recently seen [DiscoveredEasyTouch] for [mac] if seen within [maxAgeMs]
     * (used to avoid redundant pre-connect scans during backoff retries).
     */
    internal fun getRecentlySeen(
        mac: String,
        maxAgeMs: Long = RECENT_CACHE_TTL_MS,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
    ): DiscoveredEasyTouch? = synchronized(scanRateLock) {
        val entry = recentlySeenByMac[mac.uppercase()] ?: return@synchronized null
        if (nowElapsedMs - entry.second <= maxAgeMs) entry.first else null
    }

    private fun recordSeenDevice(entry: DiscoveredEasyTouch) {
        val nowElapsed = SystemClock.elapsedRealtime()
        synchronized(scanRateLock) {
            recentlySeenByMac[entry.mac] = entry to nowElapsed
            if (recentlySeenByMac.size > 32) {
                val oldestKey = recentlySeenByMac.entries.minByOrNull { it.value.second }?.key
                if (oldestKey != null) recentlySeenByMac.remove(oldestKey)
            }
        }
    }

    private fun pruneScanWindowLocked(nowElapsedMs: Long) {
        while (scanStartElapsedMs.isNotEmpty() && (nowElapsedMs - scanStartElapsedMs.first()) > SCAN_QUOTA_WINDOW_MS) {
            scanStartElapsedMs.removeFirst()
        }
    }

    @SuppressLint("MissingPermission")
    fun scanDevices(filterMac: String? = null): Flow<List<DiscoveredEasyTouch>> = callbackFlow {
        if (!hasBlePermissions()) {
            logger.w(LogCategory.BLE, "Scan aborted: missing BLE runtime permissions")
            close()
            return@callbackFlow
        }
        val adapter = bluetoothManager?.adapter
        val scanner = adapter?.bluetoothLeScanner
        if (adapter == null || !adapter.isEnabled || scanner == null) {
            logger.w(LogCategory.BLE, "Scan aborted: Bluetooth adapter disabled or unavailable")
            close()
            return@callbackFlow
        }

        val targetMac = filterMac?.uppercase()

        // For targeted pre-connect scans: return cached recent sight or skip if scan quota is tight
        // so repeated connect backoff retries never trip Android's 5-starts/30s AppScanStats throttle.
        if (targetMac != null) {
            val cached = getRecentlySeen(targetMac)
            if (cached != null) {
                trySend(listOf(cached))
                close()
                return@callbackFlow
            }
            if (!tryAcquireScanSlot(maxInWindow = TARGETED_SCAN_QUOTA_LIMIT)) {
                logger.w(LogCategory.BLE, "Skipping targeted BLE pre-scan for $targetMac (scan-rate guard); proceeding to direct GATT connect")
                close()
                return@callbackFlow
            }
        } else {
            if (!tryAcquireScanSlot(maxInWindow = MAX_SCANS_PER_WINDOW)) {
                logger.w(LogCategory.BLE, "BLE scan rate-limited (5 starts / 30s Android quota); try again shortly")
                close()
                return@callbackFlow
            }
        }

        val found = linkedMapOf<String, DiscoveredEasyTouch>()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                processResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach(::processResult)
            }

            override fun onScanFailed(errorCode: Int) {
                logger.e(LogCategory.BLE, "BLE scan failed with code $errorCode")
                close()
            }

            private fun processResult(result: ScanResult) {
                val device = result.device ?: return
                val mac = device.address?.uppercase() ?: return
                val advName = result.scanRecord?.deviceName ?: device.name.orEmpty()
                val hasVendorUuid = result.scanRecord?.serviceUuids?.any {
                    it.uuid == EasyTouchConstants.SERVICE_UUID
                } == true

                val matchesEasyTouch = advName.contains(EasyTouchConstants.BLE_NAME_SUBSTRING, ignoreCase = true) ||
                    hasVendorUuid ||
                    (targetMac != null && mac == targetMac)

                if (!matchesEasyTouch) return
                if (targetMac != null && mac != targetMac) return

                val entry = DiscoveredEasyTouch(
                    mac = mac,
                    name = advName.ifBlank { "EasyTouch ($mac)" },
                    rssi = result.rssi,
                    lastSeenMs = System.currentTimeMillis(),
                )
                recordSeenDevice(entry)
                val isNew = mac !in found
                found[mac] = entry
                if (isNew) {
                    logger.i(LogCategory.BLE, "Discovered ${entry.name} [$mac] RSSI=${entry.rssi} dBm")
                }
                trySend(found.values.sortedByDescending { it.rssi })
            }
        }

        // Use explicit hardware MAC filter for targeted scans (works with screen off + reduces Binder wakeups)
        val filters: List<ScanFilter>? = if (targetMac != null && BluetoothAdapter.checkBluetoothAddress(targetMac)) {
            listOf(ScanFilter.Builder().setDeviceAddress(targetMac).build())
        } else {
            null
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()

        logger.i(LogCategory.BLE, "Starting BLE scan${if (targetMac != null) " for $targetMac" else ""}")
        try {
            scanner.startScan(filters, settings, callback)
        } catch (t: Throwable) {
            logger.e(LogCategory.BLE, "startScan threw ${t.javaClass.simpleName}: ${t.message}")
            close()
            return@callbackFlow
        }

        awaitClose {
            runCatching { scanner.stopScan(callback) }
            logger.d(LogCategory.BLE, "Stopped BLE scan")
        }
    }

    companion object {
        private const val SCAN_QUOTA_WINDOW_MS = 30_000L
        private const val MAX_SCANS_PER_WINDOW = 5
        private const val TARGETED_SCAN_QUOTA_LIMIT = 4
        private const val RECENT_CACHE_TTL_MS = 15_000L
    }
}
