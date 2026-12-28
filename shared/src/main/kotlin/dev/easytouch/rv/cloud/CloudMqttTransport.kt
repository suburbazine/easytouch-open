package dev.easytouch.rv.cloud

import dev.easytouch.rv.data.LogCategory
import dev.easytouch.rv.data.ProtocolLogger
import dev.easytouch.rv.protocol.EasyTouchCodec
import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.ExtraData
import dev.easytouch.rv.protocol.ResponseType
import dev.easytouch.rv.protocol.ScheduleDay
import dev.easytouch.rv.protocol.ScheduleEvent
import dev.easytouch.rv.protocol.ThermostatStatus
import dev.easytouch.rv.protocol.ZoneConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.util.UUID

sealed class CloudConnectionState {
    data object Disconnected : CloudConnectionState()
    data object NotConfigured : CloudConnectionState()
    data object Connecting : CloudConnectionState()
    data object Connected : CloudConnectionState()
    data class Error(val detail: String) : CloudConnectionState()
}

/**
 * Persistent mutual-TLS MQTT v3.1.1 transport to Micro-Air's AWS IoT Core broker (port 8883).
 * Uses the exact same EasyTouch JSON protocol as BLE, powered by the persisted client certificate.
 */
class CloudMqttTransport(
    private val logger: ProtocolLogger,
) {
    private val connectMutex = Mutex()
    private val _state = MutableStateFlow<CloudConnectionState>(CloudConnectionState.Disconnected)
    val state: StateFlow<CloudConnectionState> = _state.asStateFlow()

    @Volatile private var client: MqttClient? = null
    @Volatile private var activeTopic: String = ""
    @Volatile private var accountEmail: String = ""
    @Volatile private var modelPrefix: String = ""

    private val waiterLock = Any()
    private val waiters = mutableMapOf<ResponseType, CompletableDeferred<String>>()

    var onAsyncStatusReceived: ((ThermostatStatus) -> Unit)? = null

    suspend fun connect(
        certPem: String,
        keyPem: String,
        topic: String,
        canonicalEmail: String,
        knownModelPrefix: String = "",
    ): Boolean = connectMutex.withLock {
        if (certPem.isBlank() || keyPem.isBlank() || topic.isBlank()) {
            _state.value = CloudConnectionState.NotConfigured
            return@withLock false
        }
        val existing = client
        if (existing != null && existing.isConnected && activeTopic == topic) {
            _state.value = CloudConnectionState.Connected
            return@withLock true
        }

        disconnectInternal()
        _state.value = CloudConnectionState.Connecting
        activeTopic = topic
        accountEmail = canonicalEmail
        modelPrefix = knownModelPrefix

        return@withLock withContext(Dispatchers.IO) {
            try {
                val uri = "ssl://${EasyTouchConstants.IOT_ENDPOINT}:${EasyTouchConstants.IOT_PORT}"
                val clientId = "easytouch-open-${UUID.randomUUID().toString().take(10)}"
                val socketFactory = PemKeyParser.buildMutualTlsSocketFactory(certPem, keyPem)

                val mqtt = MqttClient(uri, clientId, MemoryPersistence())
                mqtt.setCallback(object : MqttCallbackExtended {
                    override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                        logger.i(LogCategory.CLOUD, "MQTT ${if (reconnect) "re" else ""}connected to AWS IoT")
                        runCatching { mqtt.subscribe(topic, 0) }
                        _state.value = CloudConnectionState.Connected
                    }

                    override fun connectionLost(cause: Throwable?) {
                        logger.w(LogCategory.CLOUD, "MQTT link lost: ${cause?.message}")
                        _state.value = CloudConnectionState.Connecting
                    }

                    override fun messageArrived(msgTopic: String?, message: MqttMessage?) {
                        val text = message?.payload?.decodeToString()?.trim() ?: return
                        handleIncomingPayload(text)
                    }

                    override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
                })

                val opts = MqttConnectOptions().apply {
                    this.socketFactory = socketFactory
                    isCleanSession = true
                    isAutomaticReconnect = true
                    keepAliveInterval = 60
                    connectionTimeout = 12
                }

                logger.i(LogCategory.CLOUD, "Connecting AWS IoT MQTT on topic '$topic'")
                mqtt.connect(opts)
                mqtt.subscribe(topic, 0)
                client = mqtt
                _state.value = CloudConnectionState.Connected
                true
            } catch (t: Throwable) {
                logger.e(LogCategory.CLOUD, "MQTT connect failed: ${t.message}")
                _state.value = CloudConnectionState.Error(t.message ?: "MQTT TLS error")
                disconnectInternal()
                false
            }
        }
    }

    private fun handleIncomingPayload(text: String) {
        val rt = EasyTouchCodec.classifyResponse(text)
        // Ignore echoed outbound commands published by ourselves on the same shared topic
        if (rt == ResponseType.UNKNOWN) return

        logger.d(LogCategory.PROTOCOL, "CLOUD <- ($rt) $text")
        synchronized(waiterLock) {
            waiters.remove(rt)?.complete(text)
        }
        if (rt == ResponseType.STATUS) {
            EasyTouchCodec.parseStatus(text, modelPrefixHint = modelPrefix)?.let { parsed ->
                if (parsed.modelPrefix.isNotEmpty()) modelPrefix = parsed.modelPrefix
                onAsyncStatusReceived?.invoke(parsed)
            }
        }
    }

    private suspend fun publishAndAwait(
        payload: String,
        expect: ResponseType,
        timeoutMs: Long = 12_000L,
    ): String? {
        val mqtt = client ?: return null
        if (!mqtt.isConnected) return null

        val waiter = CompletableDeferred<String>()
        synchronized(waiterLock) {
            waiters[expect] = waiter
        }

        val published = withContext(Dispatchers.IO) {
            runCatching {
                logger.d(LogCategory.PROTOCOL, "CLOUD -> $payload")
                val msg = MqttMessage(payload.toByteArray(Charsets.UTF_8)).apply { qos = 0 }
                mqtt.publish(activeTopic, msg)
                true
            }.onFailure {
                logger.w(LogCategory.CLOUD, "MQTT publish failed: ${it.message}")
            }.getOrDefault(false)
        }
        if (!published) {
            synchronized(waiterLock) { waiters.remove(expect) }
            return null
        }

        val reply = withTimeoutOrNull(timeoutMs) { waiter.await() }
        if (reply == null) {
            synchronized(waiterLock) { waiters.remove(expect) }
        }
        return reply
    }

    suspend fun fetchStatus(timeoutMs: Long = 14_000L): ThermostatStatus? {
        val cmd = EasyTouchCodec.buildGetStatus(zone = 0, email = accountEmail)
        val raw = publishAndAwait(cmd, ResponseType.STATUS, timeoutMs) ?: return null
        return EasyTouchCodec.parseStatus(raw, modelPrefixHint = modelPrefix)
    }

    suspend fun fetchZoneConfigs(zoneIds: Collection<Int> = (0 until EasyTouchConstants.MAX_CONFIG_ZONES).toList()): Map<Int, ZoneConfig> {
        val result = linkedMapOf<Int, ZoneConfig>()
        for (z in zoneIds) {
            val raw = publishAndAwait(EasyTouchCodec.buildGetConfig(z), ResponseType.CONFIG, timeoutMs = 6_000L)
            if (raw != null) {
                val cfg = EasyTouchCodec.parseZoneConfig(raw, expectedZone = z)
                if (cfg != null && cfg.isValid) result[z] = cfg
            }
        }
        return result
    }

    suspend fun sendChangeJson(changeJson: String): Boolean {
        val mqtt = client ?: return false
        if (!mqtt.isConnected) return false
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                logger.d(LogCategory.PROTOCOL, "CLOUD -> $changeJson")
                mqtt.publish(activeTopic, MqttMessage(changeJson.toByteArray(Charsets.UTF_8)).apply { qos = 0 })
                true
            }.getOrDefault(false)
        }
        if (!ok) return false
        delay(1_200)
        // Verify with a fresh status request
        fetchStatus(timeoutMs = 8_000L)
        return true
    }

    suspend fun fetchExtraData(zone: Int): ExtraData? {
        val raw = publishAndAwait(EasyTouchCodec.buildExtraData(zone), ResponseType.EXTRA_DATA, timeoutMs = 8_000L)
            ?: return null
        return EasyTouchCodec.parseExtraData(raw, modelPrefix = modelPrefix)
    }

    suspend fun fetchScheduleDay(dayIndex: Int): ScheduleDay? {
        val raw = publishAndAwait(EasyTouchCodec.buildGetSchedule(dayIndex), ResponseType.SCHEDULE, timeoutMs = 8_000L)
            ?: return null
        return EasyTouchCodec.parseScheduleDay(raw)
    }

    suspend fun saveScheduleDay(dayIndex: Int, events: List<ScheduleEvent>): Boolean =
        sendChangeJson(EasyTouchCodec.buildSetSchedule(dayIndex, events))

    suspend fun disconnect() = connectMutex.withLock {
        disconnectInternal()
        _state.value = CloudConnectionState.Disconnected
    }

    private fun disconnectInternal() {
        val c = client
        client = null
        synchronized(waiterLock) {
            waiters.values.forEach { it.cancel() }
            waiters.clear()
        }
        if (c != null) {
            runCatching { if (c.isConnected) c.disconnectForcibly(1_000, 1_000) }
            runCatching { c.close() }
        }
    }
}
