package dev.easytouch.rv.desktop

import dev.easytouch.rv.data.LogCategory
import dev.easytouch.rv.data.ProtocolLogger
import dev.easytouch.rv.mob.MobCodec
import dev.easytouch.rv.mob.MobFrameType
import dev.easytouch.rv.mob.MobPeerInfo
import dev.easytouch.rv.protocol.EasyTouchCodec
import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.ExtraData
import dev.easytouch.rv.protocol.ResponseType
import dev.easytouch.rv.protocol.ThermostatStatus
import dev.easytouch.rv.protocol.ZoneConfig
import dev.easytouch.rv.sensors.BtEnvSensorDecoder
import dev.easytouch.rv.sensors.BtSensorReading
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class DesktopDiscoveredBle(
    val mac: String,
    val name: String,
    val rssi: Int,
) {
    val serial: String get() = EasyTouchConstants.extractSerialFromName(name)
    val modelPrefix: String get() = EasyTouchConstants.modelPrefixFromSerial(serial)
    val platformName: String get() = EasyTouchConstants.platformNameForPrefix(modelPrefix)
}

sealed class DesktopBleAvailability {
    data object Checking : DesktopBleAvailability()
    data class Ready(val bleakVersion: String) : DesktopBleAvailability()
    data class Unavailable(val reason: String) : DesktopBleAvailability()
}

/**
 * Optional local BLE transport for macOS, Linux, and Windows using our bundled `ble_bridge.py`
 * (`bleak`). Supports both EasyTouch RV GATT and passive BT env sensors (Aranet4, Aranet Radon,
 * Govee, RuuviTag, BTHome v2, SwitchBot, Inkbird). Gracefully degrades if Python/bleak is absent.
 */
class DesktopBleBridge(
    private val scope: CoroutineScope,
    private val logger: ProtocolLogger,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val writeMutex = Mutex()
    private val seq = AtomicInteger(1)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()

    private val _availability = MutableStateFlow<DesktopBleAvailability>(DesktopBleAvailability.Checking)
    val availability: StateFlow<DesktopBleAvailability> = _availability.asStateFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _authFailed = MutableStateFlow(false)
    val authFailed: StateFlow<Boolean> = _authFailed.asStateFlow()

    private val _sensorReadings = MutableStateFlow<Map<String, BtSensorReading>>(emptyMap())
    val sensorReadings: StateFlow<Map<String, BtSensorReading>> = _sensorReadings.asStateFlow()

    private val _sensorScanActive = MutableStateFlow(false)
    val sensorScanActive: StateFlow<Boolean> = _sensorScanActive.asStateFlow()

    private val _mobPrimaryPeer = MutableStateFlow<MobPeerInfo?>(null)
    val mobPrimaryPeer: StateFlow<MobPeerInfo?> = _mobPrimaryPeer.asStateFlow()

    private var process: Process? = null
    private var stdinWriter: BufferedWriter? = null
    @Volatile private var modelPrefix: String = ""

    fun startIfAvailable() {
        scope.launch(Dispatchers.IO) {
            val scriptFile = extractBridgeScript() ?: run {
                _availability.value = DesktopBleAvailability.Unavailable("Bundled ble_bridge.py missing")
                return@launch
            }
            val pythonCmd = findPythonExecutable()
            if (pythonCmd == null) {
                _availability.value = DesktopBleAvailability.Unavailable(
                    "Local BLE helper optional: install Python 3 + `pip install bleak` (Cloud MQTT works without it).",
                )
                return@launch
            }

            try {
                val proc = ProcessBuilder(pythonCmd, "-u", scriptFile.absolutePath)
                    .redirectErrorStream(false)
                    .start()
                process = proc
                stdinWriter = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))

                val readyDeferred = CompletableDeferred<String>()
                launch(Dispatchers.IO) {
                    proc.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                            when (obj["event"]?.jsonPrimitive?.contentOrNull) {
                                "ready" -> {
                                    val ver = obj["bleak_version"]?.jsonPrimitive?.contentOrNull ?: "ok"
                                    readyDeferred.complete(ver)
                                }
                                "error" -> {
                                    val msg = obj["message"]?.jsonPrimitive?.contentOrNull ?: "BLE bridge error"
                                    readyDeferred.completeExceptionally(IllegalStateException(msg))
                                }
                                "sensor_scan" -> {
                                    _sensorScanActive.value = obj["active"]?.jsonPrimitive?.booleanOrNull == true
                                }
                                "ble_adv" -> handleBleAdv(obj)
                                else -> {
                                    val id = obj["id"]?.jsonPrimitive?.contentOrNull
                                    if (!id.isNullOrEmpty()) {
                                        pending.remove(id)?.complete(obj)
                                    }
                                }
                            }
                        }
                    }
                    _connected.value = false
                    _sensorScanActive.value = false
                }

                val version = withTimeoutOrNull(5_000L) { readyDeferred.await() }
                if (version != null) {
                    _availability.value = DesktopBleAvailability.Ready(version)
                    logger.i(LogCategory.BLE, "Desktop BLE bridge ready (bleak $version)")
                } else {
                    proc.destroyForcibly()
                    _availability.value = DesktopBleAvailability.Unavailable(
                        "Python found ($pythonCmd), but `bleak` is not installed. Run `pip install bleak` for local BLE.",
                    )
                }
            } catch (t: Throwable) {
                _availability.value = DesktopBleAvailability.Unavailable(
                    "Local BLE unavailable: ${t.message}. Run `pip install bleak` (Cloud MQTT works without it).",
                )
            }
        }
    }

    private fun handleBleAdv(obj: JsonObject) {
        val mac = obj["mac"]?.jsonPrimitive?.contentOrNull?.uppercase() ?: return
        val name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val rssi = obj["rssi"]?.jsonPrimitive?.intOrNull ?: -100

        val mfg = hashMapOf<Int, ByteArray>()
        (obj["mfg"] as? JsonObject)?.forEach { (k, v) ->
            val id = k.toIntOrNull() ?: return@forEach
            val hex = v.jsonPrimitive.contentOrNull ?: return@forEach
            mfg[id] = hexToBytes(hex)
        }
        // Passive MOB Mode beacon visibility on Desktop
        mfg[MobCodec.COMPANY_ID_MOB]?.let(MobCodec::decode)?.let { mob ->
            when (mob.type) {
                MobFrameType.PRIMARY_LEASE -> {
                    _mobPrimaryPeer.value = MobPeerInfo(
                        operatorId24 = mob.operatorId24,
                        operatorName = mob.operatorName.ifBlank { "Op-${mob.operatorId24.toString(16).takeLast(3)}" },
                        rssi = rssi,
                        lastSeenMs = System.currentTimeMillis(),
                        virtualControlActive = mob.virtualControlActive,
                        appForeground = mob.appForeground,
                    )
                }
                MobFrameType.YIELDED -> {
                    if (_mobPrimaryPeer.value?.operatorId24 == mob.operatorId24) {
                        _mobPrimaryPeer.value = null
                    }
                }
                else -> Unit
            }
            return
        }
        val svc = hashMapOf<Int, ByteArray>()
        (obj["svc"] as? JsonObject)?.forEach { (k, v) ->
            val id = k.toIntOrNull() ?: return@forEach
            val hex = v.jsonPrimitive.contentOrNull ?: return@forEach
            svc[id] = hexToBytes(hex)
        }

        val decoded = BtEnvSensorDecoder.decode(name, mfg, svc) ?: return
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
            rssi = rssi,
            timestampMs = System.currentTimeMillis(),
            smartHomeDisabledHint = decoded.smartHomeDisabledHint,
        )
        _sensorReadings.value = _sensorReadings.value + (mac to reading)
    }

    private suspend fun sendRequest(body: JsonObject, timeoutMs: Long = 10_000L): JsonObject? {
        val writer = stdinWriter ?: return null
        val id = seq.getAndIncrement().toString()
        val withId = buildJsonObject {
            for ((k, v) in body) put(k, v)
            put("id", id)
        }
        val deferred = CompletableDeferred<JsonObject>()
        pending[id] = deferred
        val ok = writeMutex.withLock {
            runCatching {
                writer.write(withId.toString())
                writer.newLine()
                writer.flush()
                true
            }.getOrDefault(false)
        }
        if (!ok) {
            pending.remove(id)
            return null
        }
        return withTimeoutOrNull(timeoutMs) { deferred.await() }.also {
            if (it == null) pending.remove(id)
        }
    }

    suspend fun scanThermostats(timeoutSec: Int = 6): List<DesktopDiscoveredBle> {
        if (_availability.value !is DesktopBleAvailability.Ready) return emptyList()
        val resp = sendRequest(
            buildJsonObject {
                put("cmd", "scan_thermostats")
                put("timeout", timeoutSec)
            },
            timeoutMs = (timeoutSec + 5) * 1_000L,
        ) ?: return emptyList()
        val arr = resp["devices"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            DesktopDiscoveredBle(
                mac = o["mac"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                name = o["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                rssi = o["rssi"]?.jsonPrimitive?.intOrNull ?: -100,
            )
        }
    }

    suspend fun connect(mac: String, passcode: String, preferNoResponse: Boolean, prefix: String): Boolean {
        if (_availability.value !is DesktopBleAvailability.Ready) return false
        modelPrefix = prefix
        _authFailed.value = false
        val resp = sendRequest(
            buildJsonObject {
                put("cmd", "connect")
                put("mac", mac)
                put("passcode", passcode)
                put("prefer_no_response", preferNoResponse)
            },
            timeoutMs = 18_000L,
        ) ?: return false
        val ok = resp["ok"]?.jsonPrimitive?.booleanOrNull == true
        if (!ok && resp["auth_failed"]?.jsonPrimitive?.booleanOrNull == true) {
            _authFailed.value = true
        }
        _connected.value = ok
        return ok
    }

    suspend fun fetchStatus(email: String? = null): ThermostatStatus? {
        val cmd = EasyTouchCodec.buildGetStatus(zone = 0, email = email)
        val raw = exchange(cmd, "Status") ?: return null
        val parsed = EasyTouchCodec.parseStatus(raw, modelPrefixHint = modelPrefix)
        if (parsed != null && parsed.modelPrefix.isNotEmpty()) modelPrefix = parsed.modelPrefix
        return parsed
    }

    suspend fun fetchZoneConfigs(zones: List<Int> = (0 until EasyTouchConstants.MAX_CONFIG_ZONES).toList()): Map<Int, ZoneConfig> {
        val out = linkedMapOf<Int, ZoneConfig>()
        for (z in zones) {
            val raw = exchange(EasyTouchCodec.buildGetConfig(z), "Config") ?: continue
            val cfg = EasyTouchCodec.parseZoneConfig(raw, expectedZone = z)
            if (cfg != null && cfg.isValid) out[z] = cfg
        }
        return out
    }

    suspend fun sendChangeJson(jsonPayload: String): Boolean {
        val raw = exchange(jsonPayload, "OK") ?: return false
        val rt = EasyTouchCodec.classifyResponse(raw)
        return rt == ResponseType.OK || rt == ResponseType.STATUS
    }

    suspend fun fetchExtraData(zoneId: Int): ExtraData? {
        val raw = exchange(EasyTouchCodec.buildExtraData(zoneId), "ExtraData") ?: return null
        return EasyTouchCodec.parseExtraData(raw, modelPrefix)
    }

    private suspend fun exchange(payloadJson: String, expectRt: String?): String? {
        if (!_connected.value) return null
        logger.d(LogCategory.PROTOCOL, "BLE -> $payloadJson")
        val resp = sendRequest(
            buildJsonObject {
                put("cmd", "exchange")
                put("json", payloadJson)
                if (expectRt != null) put("expect_rt", expectRt)
                put("timeout", 6)
            },
            timeoutMs = 9_000L,
        ) ?: return null
        if (resp["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            logger.w(LogCategory.BLE, "Desktop BLE exchange error: ${resp["error"]?.jsonPrimitive?.contentOrNull}")
            return null
        }
        val payload = resp["payload"]?.jsonPrimitive?.contentOrNull
        if (payload != null) logger.d(LogCategory.PROTOCOL, "BLE <- $payload")
        return payload
    }

    suspend fun disconnect() {
        _connected.value = false
        sendRequest(buildJsonObject { put("cmd", "disconnect") }, timeoutMs = 3_000L)
    }

    fun startSensorScan() {
        scope.launch(Dispatchers.IO) {
            sendRequest(buildJsonObject { put("cmd", "start_sensor_scan") }, timeoutMs = 2_000L)
        }
    }

    fun stopSensorScan() {
        scope.launch(Dispatchers.IO) {
            sendRequest(buildJsonObject { put("cmd", "stop_sensor_scan") }, timeoutMs = 2_000L)
        }
    }

    fun shutdown() {
        runCatching {
            stdinWriter?.write("""{"cmd":"quit"}""" + "\n")
            stdinWriter?.flush()
        }
        runCatching { process?.destroy() }
        process = null
    }

    private fun extractBridgeScript(): File? = runCatching {
        val dir = File(System.getProperty("user.home"), ".easytouch-open")
        dir.mkdirs()
        val target = File(dir, "ble_bridge.py")
        val stream = javaClass.classLoader.getResourceAsStream("ble_bridge.py") ?: return null
        stream.use { input -> target.outputStream().use { input.copyTo(it) } }
        target
    }.getOrNull()

    private fun findPythonExecutable(): String? {
        val candidates = if (System.getProperty("os.name").lowercase().contains("win")) {
            listOf("python", "py", "python3")
        } else {
            listOf("python3", "python")
        }
        for (cmd in candidates) {
            val ok = runCatching {
                val p = ProcessBuilder(cmd, "--version").redirectErrorStream(true).start()
                p.waitFor() == 0
            }.getOrDefault(false)
            if (ok) return cmd
        }
        return null
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = if (hex.length % 2 == 0) hex else "0$hex"
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
