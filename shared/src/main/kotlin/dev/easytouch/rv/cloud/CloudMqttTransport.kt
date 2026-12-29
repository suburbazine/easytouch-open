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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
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
@OptIn(ExperimentalCoroutinesApi::class)
class CloudMqttTransport(
    private val logger: ProtocolLogger,
) {
    private data class MqttSession(
        val client: MqttClient,
        val topic: String,
    )

    private class InvalidCommandResponseException(val raw: String) :
        Exception("Thermostat rejected command with Invalid response")

    private val connectMutex = Mutex()
    private val ioMutex = Mutex()
    private val callbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val statusDispatchDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val _state = MutableStateFlow<CloudConnectionState>(CloudConnectionState.Disconnected)
    val state: StateFlow<CloudConnectionState> = _state.asStateFlow()

    @Volatile private var session: MqttSession? = null
    @Volatile private var accountEmail: String = ""
    @Volatile private var modelPrefix: String = ""

    private val waiterLock = Any()
    private val waiters = mutableMapOf<ResponseType, CompletableDeferred<String>>()

    @Volatile var onAsyncStatusReceived: ((ThermostatStatus) -> Unit)? = null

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
        val existing = session
        if (existing != null && existing.client.isConnected && existing.topic == topic) {
            _state.value = CloudConnectionState.Connected
            return@withLock true
        }

        disconnectInternal()
        _state.value = CloudConnectionState.Connecting
        accountEmail = canonicalEmail
        modelPrefix = knownModelPrefix

        return@withLock withContext(Dispatchers.IO) {
            var mqtt: MqttClient? = null
            try {
                val uri = "ssl://${EasyTouchConstants.IOT_ENDPOINT}:${EasyTouchConstants.IOT_PORT}"
                val clientId = "easytouch-open-${UUID.randomUUID().toString().take(10)}"
                val socketFactory = PemKeyParser.buildMutualTlsSocketFactory(certPem, keyPem)

                val created = MqttClient(uri, clientId, MemoryPersistence())
                mqtt = created
                val newSession = MqttSession(created, topic)
                session = newSession

                created.setCallback(object : MqttCallbackExtended {
                    override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                        if (session?.client !== created) return
                        if (!reconnect) return // Initial connect() performs subscribe + Connected state transition
                        logger.i(LogCategory.CLOUD, "MQTT reconnected to AWS IoT — re-subscribing to '$topic'")
                        _state.value = CloudConnectionState.Connecting
                        // Never call blocking mqtt.subscribe() directly on Paho's callback thread!
                        callbackScope.launch {
                            resubscribeAfterReconnect(created, topic)
                        }
                    }

                    override fun connectionLost(cause: Throwable?) {
                        if (session?.client !== created) return
                        logger.w(LogCategory.CLOUD, "MQTT link lost: ${cause?.message}")
                        _state.value = CloudConnectionState.Connecting
                    }

                    override fun messageArrived(msgTopic: String?, message: MqttMessage?) {
                        if (session?.client !== created) return
                        val text = message?.payload?.decodeToString()?.trim() ?: return
                        handleIncomingPayload(text, sourceClient = created)
                    }

                    override fun deliveryComplete(token: IMqttDeliveryToken?) {
                        if (session?.client !== created) return
                    }
                })

                val opts = MqttConnectOptions().apply {
                    this.socketFactory = socketFactory
                    isCleanSession = true
                    isAutomaticReconnect = true
                    keepAliveInterval = 60
                    connectionTimeout = 12
                }

                logger.i(LogCategory.CLOUD, "Connecting AWS IoT MQTT on topic '$topic'")
                created.connect(opts)
                created.subscribe(topic, 0)
                if (session !== newSession) {
                    closeClientSafely(created)
                    return@withContext false
                }
                _state.value = CloudConnectionState.Connected
                true
            } catch (ce: CancellationException) {
                withContext(NonCancellable + Dispatchers.IO) {
                    val current = mqtt
                    if (current != null && session?.client === current) {
                        session = null
                        clearAllWaiters()
                    }
                    closeClientSafely(current)
                    _state.value = CloudConnectionState.Disconnected
                }
                throw ce
            } catch (t: Throwable) {
                logger.e(LogCategory.CLOUD, "MQTT connect failed: ${t.message}")
                withContext(NonCancellable + Dispatchers.IO) {
                    val current = mqtt
                    if (current != null && session?.client === current) {
                        session = null
                        clearAllWaiters()
                    }
                    closeClientSafely(current)
                }
                _state.value = CloudConnectionState.Error(t.message ?: "MQTT TLS error")
                false
            }
        }
    }

    private suspend fun resubscribeAfterReconnect(mqtt: MqttClient, topic: String) {
        var subscribed = false
        for (attempt in 1..2) {
            if (session?.client !== mqtt) return
            subscribed = withContext(Dispatchers.IO) {
                if (session?.client !== mqtt) return@withContext false
                runCatching {
                    mqtt.subscribe(topic, 0)
                    true
                }.onFailure { err ->
                    logger.e(LogCategory.CLOUD, "MQTT re-subscribe attempt $attempt failed after reconnect: ${err.message}")
                }.getOrDefault(false)
            }
            if (subscribed) break
            if (attempt == 1) delay(1_000L)
        }
        if (session?.client !== mqtt) return
        if (subscribed && mqtt.isConnected) {
            _state.value = CloudConnectionState.Connected
        } else {
            _state.value = CloudConnectionState.Error("MQTT re-subscribe failed")
            withContext(Dispatchers.IO) {
                if (session?.client === mqtt) {
                    // Disconnect first so reconnect() doesn't fail with REASON_CODE_CLIENT_CONNECTED
                    runCatching { if (mqtt.isConnected) mqtt.disconnectForcibly(500, 500) }
                    runCatching { mqtt.reconnect() }.onFailure { err ->
                        logger.w(LogCategory.CLOUD, "MQTT reconnect retry failed: ${err.message}")
                    }
                }
            }
        }
    }

    internal fun handleIncomingPayload(text: String, sourceClient: MqttClient? = null) {
        val rt = EasyTouchCodec.classifyResponse(text)
        // Ignore echoed outbound commands published by ourselves on the same shared topic
        if (rt == ResponseType.UNKNOWN) return

        if (rt == ResponseType.INVALID) {
            logger.w(LogCategory.PROTOCOL, "CLOUD <- (INVALID) $text")
            synchronized(waiterLock) {
                val ex = InvalidCommandResponseException(text)
                waiters.values.forEach { it.completeExceptionally(ex) }
                waiters.clear()
            }
            return
        }

        logger.d(LogCategory.PROTOCOL, "CLOUD <- ($rt) $text")
        synchronized(waiterLock) {
            waiters.remove(rt)?.complete(text)
        }
        if (rt == ResponseType.STATUS) {
            EasyTouchCodec.parseStatus(text, modelPrefixHint = modelPrefix)?.let { parsed ->
                if (parsed.modelPrefix.isNotEmpty()) modelPrefix = parsed.modelPrefix
                val listener = onAsyncStatusReceived
                if (listener != null) {
                    callbackScope.launch(statusDispatchDispatcher) {
                        if (sourceClient != null && session?.client !== sourceClient) return@launch
                        runCatching { listener.invoke(parsed) }.onFailure { err ->
                            logger.w(LogCategory.CLOUD, "Async status callback failed: ${err.message}")
                        }
                    }
                }
            }
        }
    }

    private suspend fun publishAndAwait(
        payload: String,
        expect: ResponseType,
        timeoutMs: Long = 12_000L,
    ): String? = ioMutex.withLock {
        publishAndAwaitLocked(payload, expect, timeoutMs)
    }

    private suspend fun publishAndAwaitLocked(
        payload: String,
        expect: ResponseType,
        timeoutMs: Long = 12_000L,
    ): String? {
        val active = session ?: return null
        if (!active.client.isConnected) return null

        val waiter = CompletableDeferred<String>()
        synchronized(waiterLock) {
            waiters.put(expect, waiter)?.cancel()
        }

        try {
            val published = withContext(Dispatchers.IO) {
                runCatching {
                    logger.d(LogCategory.PROTOCOL, "CLOUD -> $payload")
                    val msg = MqttMessage(payload.toByteArray(Charsets.UTF_8)).apply { qos = 0 }
                    active.client.publish(active.topic, msg)
                    true
                }.onFailure {
                    logger.w(LogCategory.CLOUD, "MQTT publish failed: ${it.message}")
                }.getOrDefault(false)
            }
            if (!published) return null

            return try {
                withTimeoutOrNull(timeoutMs) { waiter.await() }
            } catch (_: InvalidCommandResponseException) {
                null
            }
        } finally {
            synchronized(waiterLock) {
                if (waiters[expect] === waiter) {
                    waiters.remove(expect)
                }
            }
        }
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

    suspend fun sendChangeJson(changeJson: String): Boolean = ioMutex.withLock {
        val active = session ?: return@withLock false
        if (!active.client.isConnected) return@withLock false
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                logger.d(LogCategory.PROTOCOL, "CLOUD -> $changeJson")
                active.client.publish(
                    active.topic,
                    MqttMessage(changeJson.toByteArray(Charsets.UTF_8)).apply { qos = 0 },
                )
                true
            }.onFailure {
                logger.w(LogCategory.CLOUD, "MQTT change publish failed: ${it.message}")
            }.getOrDefault(false)
        }
        if (!ok) return@withLock false
        delay(1_200)
        // Verify with a fresh status request serialized under ioMutex; incoming STATUS also fires onAsyncStatusReceived
        val statusCmd = EasyTouchCodec.buildGetStatus(zone = 0, email = accountEmail)
        publishAndAwaitLocked(statusCmd, ResponseType.STATUS, timeoutMs = 8_000L)
        true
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

    private suspend fun disconnectInternal() {
        val prev = session
        session = null
        clearAllWaiters()
        if (prev != null) {
            withContext(NonCancellable + Dispatchers.IO) {
                closeClientSafely(prev.client)
            }
        }
    }

    private fun clearAllWaiters() {
        synchronized(waiterLock) {
            waiters.values.forEach { it.cancel() }
            waiters.clear()
        }
    }

    private fun closeClientSafely(client: MqttClient?) {
        if (client == null) return
        runCatching { client.setCallback(null) }
        runCatching { if (client.isConnected) client.disconnectForcibly(1_000, 1_000) }
        runCatching { client.close(true) }.onFailure { runCatching { client.close() } }
    }
}
