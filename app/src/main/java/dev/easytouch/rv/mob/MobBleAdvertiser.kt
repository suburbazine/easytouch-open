package dev.easytouch.rv.mob

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import dev.easytouch.rv.ble.BleScanner
import dev.easytouch.rv.data.LogCategory
import dev.easytouch.rv.data.ProtocolLogger

/**
 * Connectionless BLE Manufacturer-Data beacon advertiser for Multi-Operator Beacon (MOB Mode).
 * Broadcasts 20-byte MOB frames (Company ID 0xE570) inside a legacy 27-byte ADV packet.
 */
class MobBleAdvertiser(
    context: Context,
    private val bleScanner: BleScanner,
    private val logger: ProtocolLogger,
) {
    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(BluetoothManager::class.java)
    private val lock = Any()
    private var activeCallback: AdvertiseCallback? = null
    private var pendingFrame: MobBeaconFrame? = null

    fun isSupported(): Boolean =
        bluetoothManager?.adapter?.isMultipleAdvertisementSupported == true &&
            bluetoothManager.adapter?.bluetoothLeAdvertiser != null

    fun retryPendingIfPermitted() = synchronized(lock) {
        val frame = pendingFrame ?: return@synchronized
        if (activeCallback == null && bleScanner.hasAdvertisePermission() && bleScanner.isBluetoothEnabled()) {
            startAdvertisingLocked(frame)
        }
    }

    @SuppressLint("MissingPermission")
    fun startAdvertising(frame: MobBeaconFrame) = synchronized(lock) {
        startAdvertisingLocked(frame)
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertisingLocked(frame: MobBeaconFrame) {
        stopAdvertisingLocked(clearPending = false)
        pendingFrame = frame

        if (!bleScanner.hasAdvertisePermission() || !bleScanner.isBluetoothEnabled()) {
            logger.w(LogCategory.BLE, "MOB advertise skipped (missing BLUETOOTH_ADVERTISE permission or BT off)")
            return
        }
        val advertiser = bluetoothManager?.adapter?.bluetoothLeAdvertiser ?: run {
            logger.w(LogCategory.BLE, "MOB advertise unavailable on this Bluetooth hardware")
            return
        }

        val urgent = frame.type != MobFrameType.PRIMARY_LEASE
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(
                if (urgent) AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
                else AdvertiseSettings.ADVERTISE_MODE_LOW_POWER,
            )
            .setTxPowerLevel(
                if (urgent) AdvertiseSettings.ADVERTISE_TX_POWER_HIGH
                else AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM,
            )
            .setConnectable(false)
            .setTimeout(0)
            .build()

        val payload = MobCodec.encode(frame)
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(MobCodec.COMPANY_ID_MOB, payload)
            .build()

        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                logger.d(LogCategory.BLE, "MOB beacon active: ${frame.type} seq=${frame.seq} (${frame.operatorName})")
            }

            override fun onStartFailure(errorCode: Int) {
                logger.w(LogCategory.BLE, "MOB advertise failed (code=$errorCode, type=${frame.type})")
            }
        }

        runCatching {
            advertiser.startAdvertising(settings, data, cb)
            activeCallback = cb
        }.onFailure {
            logger.w(LogCategory.BLE, "MOB startAdvertising error: ${it.message}")
        }
    }

    fun stopAdvertising() = synchronized(lock) {
        stopAdvertisingLocked(clearPending = true)
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertisingLocked(clearPending: Boolean) {
        if (clearPending) pendingFrame = null
        val cb = activeCallback ?: return
        activeCallback = null
        runCatching { bluetoothManager?.adapter?.bluetoothLeAdvertiser?.stopAdvertising(cb) }
        logger.d(LogCategory.BLE, "Stopped MOB BLE beacon")
    }
}
