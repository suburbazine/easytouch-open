package dev.easytouch.rv.sensors

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import dev.easytouch.rv.ble.BleScanner
import dev.easytouch.rv.data.LogCategory
import dev.easytouch.rv.data.ProtocolLogger
import dev.easytouch.rv.mob.MobBeaconFrame
import dev.easytouch.rv.mob.MobCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Passive BLE environment-sensor listener. Runs completely connectionless alongside
 * EasyTouch's single GATT link, decoding Govee, RuuviTag, BTHome v2 (Shelly BLU / PVVX),
 * SwitchBot, ATC1441, and Inkbird advertisements into live temperature/humidity/battery readings.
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
    private val _readings = MutableStateFlow<Map<String, BtSensorReading>>(emptyMap())
    val readings: StateFlow<Map<String, BtSensorReading>> = _readings.asStateFlow()

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private var activeCallback: ScanCallback? = null
    private var activeHighDuty: Boolean = false

    @Volatile
    var onMobBeaconReceived: ((MobBeaconFrame, Int) -> Unit)? = null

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
                processScanResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach(::processScanResult)
            }

            override fun onScanFailed(errorCode: Int) {
                logger.w(LogCategory.BLE, "Passive BT sensor scan failed (code=$errorCode)")
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(if (highDuty) ScanSettings.SCAN_MODE_BALANCED else ScanSettings.SCAN_MODE_LOW_POWER)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()

        runCatching {
            scanner.startScan(null, settings, cb)
            activeCallback = cb
            activeHighDuty = highDuty
            _isListening.value = true
            logger.i(LogCategory.BLE, "Started passive BT env sensor listener (highDuty=$highDuty)")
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

    @SuppressLint("MissingPermission")
    private fun processScanResult(result: ScanResult) {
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
                onMobBeaconReceived?.invoke(mobFrame, result.rssi)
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
            timestampMs = System.currentTimeMillis(),
            smartHomeDisabledHint = decoded.smartHomeDisabledHint,
        )

        synchronized(lock) {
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
}
