package dev.easytouch.rv.mob

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.content.Context
import dev.easytouch.rv.ble.BleScanner
import dev.easytouch.rv.data.LogCategory
import dev.easytouch.rv.data.ProtocolLogger

/**
 * Connectionless BLE Manufacturer-Data beacon advertiser for Multi-Operator Beacon (MOB Mode).
 * Broadcasts 20-byte MOB frames (Company ID 0xE570) inside a legacy 27-byte ADV packet.
 *
 * Uses Android's [AdvertisingSet] API (minSdk 26+) so rapid `PRIMARY_LEASE -> YIELDED` or
 * `DENY_ACTIVE` transitions update advertisement payload in-place via `setAdvertisingData()`
 * without tearing down/recreating advertiser slots (eliminating `TOO_MANY_ADVERTISERS`).
 */
class MobBleAdvertiser(
    context: Context,
    private val bleScanner: BleScanner,
    private val logger: ProtocolLogger,
) {
    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(BluetoothManager::class.java)
    private val lock = Any()

    private var activeCallback: AdvertisingSetCallback? = null
    private var activeSet: AdvertisingSet? = null
    private var latestFrame: MobBeaconFrame? = null
    private var pendingSteadyFrame: MobBeaconFrame? = null
    @Volatile private var lastKnownSupported: Boolean? = null

    fun isSupported(): Boolean {
        val adapter = bluetoothManager?.adapter ?: return false
        if (!adapter.isEnabled) {
            // Android returns null for bluetoothLeAdvertiser (and may return false for
            // isMultipleAdvertisementSupported) while BT is turned off — never treat BT-off
            // as permanently unsupported hardware!
            return lastKnownSupported ?: true
        }
        val supported = adapter.isMultipleAdvertisementSupported && adapter.bluetoothLeAdvertiser != null
        lastKnownSupported = supported
        return supported
    }

    /**
     * Resets active advertising handles on Bluetooth adapter OFF/ON transitions and automatically
     * resumes any pending steady beacon (`PRIMARY_LEASE` / `HANDOFF_REQUEST`) when BT turns ON.
     */
    fun onBluetoothStateChanged(enabled: Boolean) = synchronized(lock) {
        if (!enabled) {
            activeCallback = null
            activeSet = null
            latestFrame = null
            logger.d(LogCategory.BLE, "Cleared MOB BLE advertiser state (Bluetooth OFF)")
        } else {
            val frame = pendingSteadyFrame ?: return@synchronized
            if (activeCallback == null && bleScanner.hasAdvertisePermission() && bleScanner.isBluetoothEnabled()) {
                startAdvertisingLocked(frame)
            }
        }
    }

    fun retryPendingIfPermitted() = synchronized(lock) {
        val frame = pendingSteadyFrame ?: return@synchronized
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
        // Only retain steady non-burst frames in pendingSteadyFrame; never re-broadcast
        // expired YIELDED / DENY_ACTIVE bursts on a later permission or BT-ON retry!
        val isBurst = frame.type == MobFrameType.YIELDED || frame.type == MobFrameType.DENY_ACTIVE
        pendingSteadyFrame = if (isBurst) null else frame
        latestFrame = frame

        if (!bleScanner.hasAdvertisePermission() || !bleScanner.isBluetoothEnabled()) {
            stopAdvertisingLocked(clearPending = false)
            logger.w(LogCategory.BLE, "MOB advertise skipped (missing BLUETOOTH_ADVERTISE permission or BT off)")
            return
        }
        val advertiser = bluetoothManager?.adapter?.bluetoothLeAdvertiser ?: run {
            stopAdvertisingLocked(clearPending = false)
            logger.w(LogCategory.BLE, "MOB advertise unavailable on this Bluetooth hardware")
            return
        }

        val data = buildAdvertiseData(frame)

        // Fast-path: an AdvertisingSet is already active — update payload in-place with ZERO
        // stop/start slot churn (prevents ADVERTISE_FAILED_TOO_MANY_ADVERTISERS on rapid transitions).
        val existingSet = activeSet
        if (existingSet != null && activeCallback != null) {
            val updated = runCatching {
                existingSet.setAdvertisingData(data)
                true
            }.onFailure {
                logger.w(LogCategory.BLE, "MOB setAdvertisingData failed (${it.message}); recreating set")
            }.getOrDefault(false)
            if (updated) {
                logger.d(LogCategory.BLE, "MOB beacon updated in-place: ${frame.type} seq=${frame.seq} (${frame.operatorName})")
                return
            }
            stopAdvertisingLocked(clearPending = false)
        } else if (activeCallback != null) {
            // An AdvertisingSet start is currently in-flight; latestFrame is stored and will be
            // applied immediately inside onAdvertisingSetStarted once the set handle arrives.
            logger.d(LogCategory.BLE, "MOB beacon start in-flight; queued ${frame.type} seq=${frame.seq}")
            return
        }

        val urgent = frame.type != MobFrameType.PRIMARY_LEASE
        val params = AdvertisingSetParameters.Builder()
            .setLegacyMode(true)
            .setConnectable(false)
            .setScannable(false)
            .setInterval(
                if (urgent) AdvertisingSetParameters.INTERVAL_LOW
                else AdvertisingSetParameters.INTERVAL_MEDIUM,
            )
            .setTxPowerLevel(
                if (urgent) AdvertisingSetParameters.TX_POWER_HIGH
                else AdvertisingSetParameters.TX_POWER_MEDIUM,
            )
            .build()

        val initialFrame = frame
        val cb = object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(
                advertisingSet: AdvertisingSet?,
                txPower: Int,
                status: Int,
            ) {
                synchronized(lock) {
                    if (activeCallback !== this) {
                        // Stopped or superseded while starting — release set immediately
                        runCatching { bluetoothManager?.adapter?.bluetoothLeAdvertiser?.stopAdvertisingSet(this) }
                        return
                    }
                    if (status != ADVERTISE_SUCCESS || advertisingSet == null) {
                        activeCallback = null
                        activeSet = null
                        logger.w(LogCategory.BLE, "MOB advertise start failed (status=$status, type=${initialFrame.type})")
                        return
                    }
                    activeSet = advertisingSet
                    val pending = latestFrame
                    if (pending != null && pending != initialFrame) {
                        runCatching { advertisingSet.setAdvertisingData(buildAdvertiseData(pending)) }
                        logger.d(LogCategory.BLE, "MOB beacon active (updated): ${pending.type} seq=${pending.seq} (${pending.operatorName})")
                    } else {
                        logger.d(LogCategory.BLE, "MOB beacon active: ${initialFrame.type} seq=${initialFrame.seq} (${initialFrame.operatorName})")
                    }
                }
            }

            override fun onAdvertisingDataSet(advertisingSet: AdvertisingSet?, status: Int) {
                if (status != ADVERTISE_SUCCESS) {
                    logger.w(LogCategory.BLE, "MOB setAdvertisingData callback failed (status=$status)")
                }
            }

            override fun onAdvertisingSetStopped(advertisingSet: AdvertisingSet?) {
                synchronized(lock) {
                    if (activeCallback === this) {
                        activeCallback = null
                        activeSet = null
                    }
                }
            }
        }

        runCatching {
            activeCallback = cb
            activeSet = null
            advertiser.startAdvertisingSet(params, data, null, null, null, cb)
        }.onFailure {
            if (activeCallback === cb) {
                activeCallback = null
                activeSet = null
            }
            logger.w(LogCategory.BLE, "MOB startAdvertisingSet error: ${it.message}")
        }
    }

    fun stopAdvertising() = synchronized(lock) {
        stopAdvertisingLocked(clearPending = true)
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertisingLocked(clearPending: Boolean) {
        if (clearPending) {
            pendingSteadyFrame = null
            latestFrame = null
        }
        val cb = activeCallback ?: return
        activeCallback = null
        activeSet = null
        runCatching { bluetoothManager?.adapter?.bluetoothLeAdvertiser?.stopAdvertisingSet(cb) }
        logger.d(LogCategory.BLE, "Stopped MOB BLE beacon")
    }

    private fun buildAdvertiseData(frame: MobBeaconFrame): AdvertiseData {
        val payload = MobCodec.encode(frame)
        return AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(MobCodec.COMPANY_ID_MOB, payload)
            .build()
    }
}
