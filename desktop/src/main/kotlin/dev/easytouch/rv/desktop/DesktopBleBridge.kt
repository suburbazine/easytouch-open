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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
import java.io.IOException
import java.io.OutputStreamWriter
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
    private val opMutex = Mutex()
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

    @Volatile private var process: Process? = null
    @Volatile private var stdinWriter: BufferedWriter? = null
    @Volatile private var shuttingDown: Boolean = false
    @Volatile private var modelPrefix: String = ""

    @Volatile
    var connectedMac: String? = null
        private set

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
                shuttingDown = false
                val proc = ProcessBuilder(pythonCmd, "-u", scriptFile.absolutePath)
                    .redirectErrorStream(false)
                    .start()
                process = proc
                stdinWriter = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))

                // Drain stderr continuously so OS 4KB pipe buffers never deadlock ble_bridge.py
                launch(Dispatchers.IO) {
                    runCatching {
                        proc.errorStream.bufferedReader(Charsets.UTF_8).useLines { errLines ->
                            for (errLine in errLines) {
                                if (errLine.isNotBlank()) {
                                    logger.d(LogCategory.BLE, "ble_bridge stderr: $errLine")
                                }
                            }
                        }
                    }
                }

                val readyDeferred = CompletableDeferred<String>()
                launch(Dispatchers.IO) {
                    try {
                        proc.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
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
                                    "disconnected" -> {
                                        _connected.value = false
                                        connectedMac = null
                                    }
                                    "ble_adv" -> handleBleAdv(obj)
                                }
                                val id = obj["id"]?.jsonPrimitive?.contentOrNull
                                if (!id.isNullOrEmpty()) {
                                    pending.remove(id)?.complete(obj)
                                }
                            }
                        }
                    } finally {
                        _connected.value = false
                        connectedMac = null
                        _sensorScanActive.value = false
                        failAllPending("BLE helper exited unexpectedly")
                        if (!readyDeferred.isCompleted) {
                            readyDeferred.completeExceptionally(IllegalStateException("BLE helper exited before ready"))
                        }
                        if (!shuttingDown && _availability.value is DesktopBleAvailability.Ready) {
                            _availability.value = DesktopBleAvailability.Unavailable("BLE helper exited unexpectedly")
                            logger.e(LogCategory.BLE, "Desktop BLE helper process exited unexpectedly")
                        }
                    }
                }

                val version = withTimeoutOrNull(5_000L) {
                    runCatching { readyDeferred.await() }.getOrNull()
                }
                if (version != null) {
                    _availability.value = DesktopBleAvailability.Ready(version)
                    logger.i(LogCategory.BLE, "Desktop BLE bridge ready (bleak $version)")
                } else {
                    shuttingDown = true
                    proc.destroyForcibly()
                    process = null
                    stdinWriter = null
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

    private fun failAllPending(reason: String) {
        val errObj = buildJsonObject {
            put("ok", false)
            put("error", reason)
        }
        for (id in pending.keys.toList()) {
            pending.remove(id)?.complete(errObj)
        }
    }

    private fun handleBleAdv(obj: JsonObject) {
        val mac = obj["mac"]?.jsonPrimitive?.contentOrNull?.uppercase() ?: return
        val name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val rssi = obj["rssi"]?.jsonPrimitive?.intOrNull ?: -100
        val now = System.currentTimeMillis()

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
                        lastSeenMs = now,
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
            timestampMs = now,
            smartHomeDisabledHint = decoded.smartHomeDisabledHint,
        )
        val cutoff = now - SENSOR_STALE_PRUNE_MS
        _sensorReadings.update { current ->
            val base = if (current.size > 64 || current.values.any { it.timestampMs < cutoff }) {
                current.filterValues { it.timestampMs >= cutoff }
            } else {
                current
            }
            base + (mac to reading)
        }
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
        try {
            val ok = writeMutex.withLock {
                runCatching {
                    writer.write(withId.toString())
                    writer.newLine()
                    writer.flush()
                    true
                }.getOrDefault(false)
            }
            if (!ok) return null
            return withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pending.remove(id)
        }
    }

    suspend fun scanThermostats(timeoutSec: Int = 6): List<DesktopDiscoveredBle> = opMutex.withLock {
        if (_availability.value !is DesktopBleAvailability.Ready) return@withLock emptyList()
        val resp = sendRequest(
            buildJsonObject {
                put("cmd", "scan_thermostats")
                put("timeout", timeoutSec)
            },
            timeoutMs = (timeoutSec + 5) * 1_000L,
        ) ?: return@withLock emptyList()
        val arr = resp["devices"] as? JsonArray ?: return@withLock emptyList()
        arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            DesktopDiscoveredBle(
                mac = o["mac"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                name = o["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                rssi = o["rssi"]?.jsonPrimitive?.intOrNull ?: -100,
            )
        }
    }

    suspend fun connect(mac: String, passcode: String, preferNoResponse: Boolean, prefix: String): Boolean = opMutex.withLock {
        if (_availability.value !is DesktopBleAvailability.Ready) return@withLock false
        val normalizedMac = mac.uppercase()
        modelPrefix = prefix
        _authFailed.value = false
        try {
            val resp = sendRequest(
                buildJsonObject {
                    put("cmd", "connect")
                    put("mac", normalizedMac)
                    put("passcode", passcode)
                    put("prefer_no_response", preferNoResponse)
                },
                timeoutMs = 20_000L,
            )
            if (resp == null) {
                _connected.value = false
                connectedMac = null
                logger.w(LogCategory.BLE, "Desktop BLE connect timed out for $normalizedMac — sending best-effort disconnect")
                withContext(NonCancellable) {
                    sendRequest(buildJsonObject { put("cmd", "disconnect") }, timeoutMs = 3_000L)
                }
                return@withLock false
            }
            val ok = resp["ok"]?.jsonPrimitive?.booleanOrNull == true
            if (!ok && resp["auth_failed"]?.jsonPrimitive?.booleanOrNull == true) {
                _authFailed.value = true
            }
            _connected.value = ok
            connectedMac = if (ok) normalizedMac else null
            ok
        } catch (ce: CancellationException) {
            _connected.value = false
            connectedMac = null
            withContext(NonCancellable) {
                sendRequest(buildJsonObject { put("cmd", "disconnect") }, timeoutMs = 3_000L)
            }
            throw ce
        }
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

    private suspend fun exchange(payloadJson: String, expectRt: String?): String? = opMutex.withLock {
        if (!_connected.value) return@withLock null
        logger.d(LogCategory.PROTOCOL, "BLE -> $payloadJson")
        val resp = sendRequest(
            buildJsonObject {
                put("cmd", "exchange")
                put("json", payloadJson)
                if (expectRt != null) put("expect_rt", expectRt)
                put("timeout", 6)
            },
            timeoutMs = 9_000L,
        ) ?: return@withLock null
        if (resp["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            logger.w(LogCategory.BLE, "Desktop BLE exchange error: ${resp["error"]?.jsonPrimitive?.contentOrNull}")
            return@withLock null
        }
        val payload = resp["payload"]?.jsonPrimitive?.contentOrNull
        if (payload != null) logger.d(LogCategory.PROTOCOL, "BLE <- $payload")
        payload
    }

    suspend fun disconnect() = opMutex.withLock {
        _connected.value = false
        connectedMac = null
        sendRequest(buildJsonObject { put("cmd", "disconnect") }, timeoutMs = 3_000L)
    }

    fun startSensorScan() {
        scope.launch(Dispatchers.IO) {
            opMutex.withLock {
                sendRequest(buildJsonObject { put("cmd", "start_sensor_scan") }, timeoutMs = 3_000L)
            }
        }
    }

    fun stopSensorScan() {
        scope.launch(Dispatchers.IO) {
            opMutex.withLock {
                sendRequest(buildJsonObject { put("cmd", "stop_sensor_scan") }, timeoutMs = 3_000L)
            }
        }
    }

    fun shutdown() {
        shuttingDown = true
        _connected.value = false
        connectedMac = null
        _sensorScanActive.value = false
        runCatching {
            runBlocking {
                withTimeoutOrNull(1_000L) {
                    writeMutex.withLock {
                        stdinWriter?.write("""{"cmd":"quit"}""" + "\n")
                        stdinWriter?.flush()
                    }
                }
            }
        }
        failAllPending("BLE helper shutting down")
        runCatching { process?.destroy() }
        stdinWriter = null
        process = null
    }

    private fun extractBridgeScript(): File? = runCatching {
        val dir = File(System.getProperty("user.home"), ".easytouch-open")
        dir.mkdirs()
        val target = File(dir, "ble_bridge.py")
        val stream = javaClass.classLoader.getResourceAsStream("ble_bridge.py") ?: return null
        val tmpPath = Files.createTempFile(dir.toPath(), ".ble_bridge.", ".py.tmp")
        try {
            stream.use { input ->
                Files.newOutputStream(tmpPath).use { out -> input.copyTo(out) }
            }
            try {
                Files.move(
                    tmpPath,
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmpPath, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: UnsupportedOperationException) {
                Files.move(tmpPath, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: IOException) {
                Files.move(tmpPath, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmpPath) }
            throw t
        }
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

    companion object {
        private const val SENSOR_STALE_PRUNE_MS = 30 * 60_000L
    }
}
