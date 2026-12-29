package dev.easytouch.rv.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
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

        val found = linkedMapOf<String, DiscoveredEasyTouch>()
        val targetMac = filterMac?.uppercase()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                processResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach(::processResult)
            }

            override fun onScanFailed(errorCode: Int) {
                logger.e(LogCategory.BLE, "BLE scan failed with code $errorCode")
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
                val isNew = mac !in found
                found[mac] = entry
                if (isNew) {
                    logger.i(LogCategory.BLE, "Discovered ${entry.name} [$mac] RSSI=${entry.rssi} dBm")
                }
                trySend(found.values.sortedByDescending { it.rssi })
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()

        logger.i(LogCategory.BLE, "Starting BLE scan${if (targetMac != null) " for $targetMac" else ""}")
        try {
            scanner.startScan(null, settings, callback)
        } catch (t: Throwable) {
            logger.e(LogCategory.BLE, "startScan threw ${t.javaClass.simpleName}: ${t.message}")
            close(t)
            return@callbackFlow
        }

        awaitClose {
            runCatching { scanner.stopScan(callback) }
            logger.d(LogCategory.BLE, "Stopped BLE scan")
        }
    }
}
