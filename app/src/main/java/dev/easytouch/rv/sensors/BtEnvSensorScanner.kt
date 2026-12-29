package dev.easytouch.rv.sensors

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import dev.easytouch.rv.ble.BleScanner
import dev.easytouch.rv.data.LogCategory
import dev.easytouch.rv.data.ProtocolLogger
import dev.easytouch.rv.mob.MobBeaconFrame
import dev.easytouch.rv.mob.MobCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Passive BLE environment-sensor listener. Runs completely connectionless alongside
 * EasyTouch's single GATT link, decoding Govee, RuuviTag, BTHome v2 (Shelly BLU / PVVX),
 * SwitchBot, ATC1441, Aranet, and Inkbird advertisements into live telemetry readings,
 * and routing Multi-Operator Beacon (MOB) frames directly to MobCoordinator.
 *
 * Uses explicit hardware [ScanFilter]s in low-power/background mode so Android 8.1-17
 * `ScanManager` keeps MOB handoff & sensor reception active even when the screen turns off.
 */
class BtEnvSensorScanner(
    context: Context,
    private val bleScanner: BleScanner,
    private val logger: ProtocolLogger,
) {
    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(BluetoothManager::class.java)

    private val lock = Any()
    private val readingsMap = linkedMapOf<String, BtSensorReading>()
    private val assignedMacs = linkedSetOf<String>()
    private val _readings = MutableStateFlow<Map<String, BtSensorReading>>(emptyMap())
    val readings: StateFlow<Map<String, BtSensorReading>> = _readings.asStateFlow()

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private var activeCallback: ScanCallback? = null
    private var activeHighDuty: Boolean = false

    @Volatile
    var onMobBeaconReceived: ((MobBeaconFrame, Int) -> Unit)? = null

    /**
     * Updates the set of explicitly assigned sensor MAC addresses so MAC-filtered hardware
     * ScanFilters also cover name-based devices (like Inkbird IBS-TH2) when screen is off.
     */
    fun setAssignedSensorMacs(macs: Collection<String>) = synchronized(lock) {
        assignedMacs.clear()
        for (raw in macs) {
            val norm = raw.trim().uppercase()
            if (BluetoothAdapter.checkBluetoothAddress(norm)) {
                assignedMacs.add(norm)
            }
        }
    }

    /**
     * Resets scanner state when the Android Bluetooth adapter toggles OFF/ON so a dead
     * pre-toggle [ScanCallback] never permanently blocks future [startListening] calls.
     */
    fun onBluetoothStateChanged(enabled: Boolean) = synchronized(lock) {
        if (!enabled) {
            activeCallback = null
            _isListening.value = false
            logger.d(LogCategory.BLE, "Passive BT env sensor listener cleared (Bluetooth OFF)")
        }
    }

    @SuppressLint("MissingPermission")
    fun startListening(highDuty: Boolean = false) = synchronized(lock) {
        if (!bleScanner.hasBlePermissions() || !bleScanner.isBluetoothEnabled()) {
            return@synchronized
        }
        if (activeCallback != null && activeHighDuty == highDuty) {
            return@synchronized
        }
        stopListeningLocked()

        val scanner = bluetoothManager?.adapter?.bluetoothLeScanner ?: return@synchronized
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                processScanResult(this, result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                for (r in results) {
                    processScanResult(this, r)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                synchronized(lock) {
                    if (activeCallback === this) {
                        activeCallback = null
                        _isListening.value = false
                    }
                }
                logger.w(LogCategory.BLE, "Passive BT sensor scan failed (code=$errorCode)")
            }
        }

        // Always supply explicit ScanFilters in low-power/background mode so Android 8.1-17
        // ScanManager does NOT suspend MOB & sensor reception when the screen turns off.
        // In foreground discovery mode (highDuty=true), keep filters null so prefix-named
        // Inkbird variants (e.g. "IBS-TH2") can also be discovered before assignment.
        val filters: List<ScanFilter>? = if (highDuty) null else buildExplicitScanFiltersLocked()

        val settings = ScanSettings.Builder()
            .setScanMode(if (highDuty) ScanSettings.SCAN_MODE_BALANCED else ScanSettings.SCAN_MODE_LOW_POWER)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()

        runCatching {
            bleScanner.recordScanStart()
            scanner.startScan(filters, settings, cb)
            activeCallback = cb
            activeHighDuty = highDuty
            _isListening.value = true
            logger.i(
                LogCategory.BLE,
                "Started passive BT env sensor listener (highDuty=$highDuty, filters=${filters?.size ?: 0})",
            )
        }.onFailure {
            logger.w(LogCategory.BLE, "Could not start passive sensor listener: ${it.message}")
        }
    }

    fun stopListening() = synchronized(lock) {
        stopListeningLocked()
    }

    @SuppressLint("MissingPermission")
    private fun stopListeningLocked() {
        val cb = activeCallback ?: return
        activeCallback = null
        _isListening.value = false
        runCatching { bluetoothManager?.adapter?.bluetoothLeScanner?.stopScan(cb) }
        logger.d(LogCategory.BLE, "Stopped passive BT env sensor listener")
    }

    private fun buildExplicitScanFiltersLocked(): List<ScanFilter> {
        val filters = mutableListOf<ScanFilter>()
        // MOB Multi-Operator Beacon (Company ID 0xE570)
        filters += ScanFilter.Builder()
            .setManufacturerData(MobCodec.COMPANY_ID_MOB, ByteArray(0))
            .build()

        // Supported manufacturer-data sensors (Aranet, Govee, Ruuvi, SwitchBot)
        for (companyId in SUPPORTED_MFG_COMPANY_IDS) {
            filters += ScanFilter.Builder()
                .setManufacturerData(companyId, ByteArray(0))
                .build()
        }

        // Supported 16-bit service-data sensors (BTHome v2, SwitchBot, ATC1441/PVVX)
        for (shortUuid in SUPPORTED_SERVICE_UUIDS_16) {
            val parcelUuid = ParcelUuid.fromString(
                String.format(Locale.US, "0000%04X-0000-1000-8000-00805F9B34FB", shortUuid),
            )
            filters += ScanFilter.Builder()
                .setServiceData(parcelUuid, ByteArray(0))
                .build()
        }

        // Common Inkbird exact names + any explicitly assigned sensor MACs
        filters += ScanFilter.Builder().setDeviceName("sps").build()
        filters += ScanFilter.Builder().setDeviceName("tps").build()
        for (mac in assignedMacs) {
            filters += ScanFilter.Builder().setDeviceAddress(mac).build()
        }
        return filters
    }

    @SuppressLint("MissingPermission")
    private fun processScanResult(cb: ScanCallback, result: ScanResult) {
        // Reject late/queued callbacks after stopListening() or restart
        val isCurrent = synchronized(lock) { activeCallback === cb }
        if (!isCurrent) return

        val record = result.scanRecord ?: return
        val mac = result.device?.address?.uppercase() ?: return
        val name = record.deviceName ?: result.device?.name.orEmpty()

        val mfgMap = hashMapOf<Int, ByteArray>()
        val mfgSparse = record.manufacturerSpecificData
        for (i in 0 until mfgSparse.size()) {
            val id = mfgSparse.keyAt(i)
            val data = mfgSparse.valueAt(i)
            if (data != null) mfgMap[id] = data
        }

        // Route Multi-Operator Beacon (MOB) advertisements directly to MobCoordinator (zero extra scan slot!)
        mfgMap[MobCodec.COMPANY_ID_MOB]?.let { mobBytes ->
            MobCodec.decode(mobBytes)?.let { mobFrame ->
                val stillCurrent = synchronized(lock) { activeCallback === cb }
                if (stillCurrent) {
                    onMobBeaconReceived?.invoke(mobFrame, result.rssi)
                }
                return
            }
        }

        val svcMap = hashMapOf<Int, ByteArray>()
        for ((parcelUuid, data) in record.serviceData) {
            if (data == null) continue
            // Extract 16-bit short UUID from standard Bluetooth Base UUID (0000xxxx-0000-1000-8000-00805F9B34FB)
            val msb = parcelUuid.uuid.mostSignificantBits
            val short16 = ((msb ushr 32) and 0xFFFFL).toInt()
            svcMap[short16] = data
        }

        val decoded = BtEnvSensorDecoder.decode(name, mfgMap, svcMap) ?: return
        val nowMs = System.currentTimeMillis()
        val reading = BtSensorReading(
            mac = mac,
            advertisedName = name.ifBlank { "${decoded.brand.label} (${mac.takeLast(5)})" },
            brand = decoded.brand,
            tempF = decoded.tempF,
            humidityPercent = decoded.humidityPercent,
            pressureHpa = decoded.pressureHpa,
            co2Ppm = decoded.co2Ppm,
            radonBqM3 = decoded.radonBqM3,
            batteryPercent = decoded.batteryPercent,
            rssi = result.rssi,
            timestampMs = nowMs,
            smartHomeDisabledHint = decoded.smartHomeDisabledHint,
        )

        synchronized(lock) {
            if (activeCallback !== cb) return
            // Evict stale passing sensors (> 30 min) and cap map size against unbounded growth
            val iter = readingsMap.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key != mac && (nowMs - entry.value.timestampMs) > STALE_EVICTION_MS) {
                    iter.remove()
                }
            }
            if (mac !in readingsMap && readingsMap.size >= MAX_TRACKED_SENSORS) {
                val oldestKey = readingsMap.entries.minByOrNull { it.value.timestampMs }?.key
                if (oldestKey != null) readingsMap.remove(oldestKey)
            }

            val isNew = mac !in readingsMap
            readingsMap[mac] = reading
            _readings.value = readingsMap.toMap()
            if (isNew) {
                val summary = buildList {
                    reading.tempF?.let { add(String.format("%.1f°F", it)) }
                    reading.co2Ppm?.let { add("CO2=${it}ppm") }
                    reading.radonBqM3?.let { add("Radon=${it}Bq/m³") }
                    if (reading.smartHomeDisabledHint) add("SmartHome=OFF")
                }.joinToString(" ")
                logger.i(
                    LogCategory.BLE,
                    "Detected BT sensor ${reading.advertisedName} [${decoded.brand.label}] $summary",
                )
            }
        }
    }

    companion object {
        private const val STALE_EVICTION_MS = 30 * 60_000L
        private const val MAX_TRACKED_SENSORS = 64

        private val SUPPORTED_MFG_COMPANY_IDS = intArrayOf(
            BtEnvSensorDecoder.COMPANY_ARANET,
            BtEnvSensorDecoder.COMPANY_GOVEE_EC88,
            BtEnvSensorDecoder.COMPANY_GOVEE_8801,
            BtEnvSensorDecoder.COMPANY_RUUVI,
            BtEnvSensorDecoder.COMPANY_SWITCHBOT,
        )

        private val SUPPORTED_SERVICE_UUIDS_16 = intArrayOf(
            BtEnvSensorDecoder.SERVICE_UUID_BTHOME,
            BtEnvSensorDecoder.SERVICE_UUID_SWITCHBOT,
            BtEnvSensorDecoder.SERVICE_UUID_ENV_SENSING,
        )
    }
}
