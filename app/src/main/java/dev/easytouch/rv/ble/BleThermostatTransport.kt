package dev.easytouch.rv.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import dev.easytouch.rv.data.LogCategory
import dev.easytouch.rv.data.ProtocolLogger
import dev.easytouch.rv.protocol.EasyTouchCodec
import dev.easytouch.rv.protocol.EasyTouchConstants
import dev.easytouch.rv.protocol.ExtraData
import dev.easytouch.rv.protocol.ResponseType
import dev.easytouch.rv.protocol.ScheduleDay
import dev.easytouch.rv.protocol.ScheduleEvent
import dev.easytouch.rv.protocol.ThermostatStatus
import dev.easytouch.rv.protocol.WifiScanState
import dev.easytouch.rv.protocol.ZoneConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Coroutine-serialized Android BluetoothGatt transport engineered specifically around
 * Micro-Air EasyTouch RV firmware quirks:
 *
 * 1. Strict single-flight Mutex for every GATT op (prevents overlapping silent drops).
 * 2. Explicit TRANSPORT_LE + guaranteed gatt.disconnect() + gatt.close() + 350ms cooldown
 *    on every teardown (defeats GATT error 133 and ghost single-central locks).
 * 3. MTU 512 negotiation + adaptive WRITE_TYPE_DEFAULT vs WRITE_TYPE_NO_RESPONSE fallback
 *    (defeats GATT 0x0E Unlikely Error prepared-write disconnects on constrained stacks).
 * 4. Explicit DD01 passcode read-back ("Matched" vs "Invalid") so wrong passcodes fail fast
 *    instead of triggering infinite silent disconnect loops.
 * 5. Hybrid FF01 NOTIFY chunk reassembly with automatic RT-correlated READ polling fallback
 *    (handles both notify-capable and read-only firmware cleanly) + optional BB01 fast PWR merge.
 * 6. Safe Android 13+ (API 33-37) and legacy API 26-32 GATT callback/write support.
 */
class BleThermostatTransport(
    private val context: Context,
    private val scanner: BleScanner,
    private val logger: ProtocolLogger,
) {
    private data class TaggedOp<T>(
        val token: Long,
        val gatt: BluetoothGatt,
        val uuid: UUID? = null,
        val charUuid: UUID? = null,
        val deferred: CompletableDeferred<T> = CompletableDeferred(),
    )

    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(BluetoothManager::class.java)

    // Strict lock ordering: sessionMutex -> opMutex -> gattCloseLock -> notifyLock
    private val opMutex = Mutex()
    private val sessionMutex = Mutex()
    private val gattCloseLock = Any()
    private val opTokenGen = AtomicLong(0L)

    private val _state = MutableStateFlow<BleConnectionState>(BleConnectionState.Idle)
    val state: StateFlow<BleConnectionState> = _state.asStateFlow()

    @Volatile private var activeGatt: BluetoothGatt? = null
    @Volatile private var linkAlive: Boolean = false
    @Volatile private var intentionalDisconnect: Boolean = false
    @Volatile private var connectedMac: String? = null
    @Volatile private var negotiatedMtu: Int = 23
    @Volatile private var lastRssi: Int? = null
    @Volatile private var useNoResponseWrite: Boolean = false
    @Volatile private var noResponseSkipsCallback: Boolean = false
    @Volatile private var notifyEnabled: Boolean = false
    @Volatile private var authConfirmedMatched: Boolean = false
    @Volatile private var lastPasscodeWasEmpty: Boolean = true
    @Volatile private var lastDisconnectStatus: Int = 0
    @Volatile private var modelPrefix: String = ""
    @Volatile private var emailForSync: String? = null
    @Volatile private var clockSyncRemaining: Int = 2

    @Volatile private var charStatusOnly: BluetoothGattCharacteristic? = null
    @Volatile private var charPassword: BluetoothGattCharacteristic? = null
    @Volatile private var charJsonCmd: BluetoothGattCharacteristic? = null
    @Volatile private var charJsonReturn: BluetoothGattCharacteristic? = null

    // Single-flight tagged deferreds guarded by opMutex / sessionMutex
    @Volatile private var connectDeferred: CompletableDeferred<Int>? = null
    @Volatile private var mtuOp: TaggedOp<Int>? = null
    @Volatile private var servicesOp: TaggedOp<Int>? = null
    @Volatile private var readOp: TaggedOp<Pair<Int, ByteArray>>? = null
    @Volatile private var writeOp: TaggedOp<Int>? = null
    @Volatile private var descriptorWriteOp: TaggedOp<Int>? = null
    @Volatile private var rssiOp: TaggedOp<Int>? = null

    // Notification chunk accumulator for FF01
    private val notifyLock = Any()
    private val notifyBuffer = ByteArrayOutputStream()
    @Volatile private var notifyJsonDeferred: CompletableDeferred<String>? = null

    @Volatile var onAdaptiveNoResponseDetected: ((mac: String) -> Unit)? = null
    @Volatile var onUnexpectedDisconnect: ((mac: String, status: Int) -> Unit)? = null

    fun isBluetoothEnabled(): Boolean = scanner.isBluetoothEnabled()

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            val isCurrent = synchronized(gattCloseLock) { g === activeGatt }
            if (!isCurrent) {
                // Stale callback from a closed or superseded BluetoothGatt instance.
                // Never allow a leaked GATT to hold the thermostat's single BLE slot.
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    logger.w(LogCategory.BLE, "Closing stale/leaked BluetoothGatt on STATE_CONNECTED (status=$status)")
                    runCatching { g.disconnect() }
                }
                runCatching { g.close() }
                return
            }
            logger.d(LogCategory.BLE, "onConnectionStateChange status=$status newState=$newState")
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        synchronized(gattCloseLock) {
                            if (g === activeGatt) linkAlive = true
                        }
                        connectDeferred?.complete(status)
                    } else {
                        synchronized(gattCloseLock) {
                            if (g === activeGatt) {
                                linkAlive = false
                                lastDisconnectStatus = status
                            }
                        }
                        connectDeferred?.complete(status)
                        failPendingOperations("BLE connect failed (status=$status)")
                        if (!intentionalDisconnect && _state.value is BleConnectionState.Connected) {
                            handleUnexpectedLinkDrop(g, status)
                        }
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    val wasIntentional = synchronized(gattCloseLock) {
                        if (g !== activeGatt) return
                        linkAlive = false
                        lastDisconnectStatus = status
                        intentionalDisconnect
                    }
                    connectDeferred?.complete(if (status == BluetoothGatt.GATT_SUCCESS) -1 else status)
                    failPendingOperations("BLE link disconnected (status=$status)")
                    if (wasIntentional) return
                    val wasConnected = _state.value is BleConnectionState.Connected
                    val mac = connectedMac
                    if (wasConnected && mac != null) {
                        handleUnexpectedLinkDrop(g, status)
                        onUnexpectedDisconnect?.invoke(mac, status)
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (g !== activeGatt) return
            logger.d(LogCategory.BLE, "onMtuChanged mtu=$mtu status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) {
                negotiatedMtu = mtu
            }
            val op = mtuOp
            if (op != null && op.gatt === g) {
                op.deferred.complete(negotiatedMtu)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== activeGatt) return
            logger.d(LogCategory.BLE, "onServicesDiscovered status=$status count=${g.services.size}")
            val op = servicesOp
            if (op != null && op.gatt === g) {
                op.deferred.complete(status)
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (g !== activeGatt) return
            val op = writeOp
            if (op != null && op.gatt === g && op.uuid == characteristic.uuid) {
                op.deferred.complete(status)
            }
        }

        // Android 13+ (API 33+)
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            if (g !== activeGatt) return
            val op = readOp
            if (op != null && op.gatt === g && op.uuid == characteristic.uuid) {
                op.deferred.complete(status to value.copyOf())
            }
        }

        // Android 8-12 (API 26-32)
        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                if (g !== activeGatt) return
                val op = readOp
                if (op != null && op.gatt === g && op.uuid == characteristic.uuid) {
                    op.deferred.complete(status to (characteristic.value?.copyOf() ?: ByteArray(0)))
                }
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (g !== activeGatt) return
            val op = descriptorWriteOp
            if (op != null &&
                op.gatt === g &&
                op.uuid == descriptor.uuid &&
                (op.charUuid == null || op.charUuid == descriptor.characteristic?.uuid)
            ) {
                op.deferred.complete(status)
            }
        }

        // Android 13+ (API 33+)
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (g !== activeGatt) return
            if (characteristic.uuid == EasyTouchConstants.JSON_RETURN_UUID) {
                handleNotifyChunk(g, value)
            }
        }

        // Android 8-12 (API 26-32)
        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                if (g !== activeGatt) return
                if (characteristic.uuid == EasyTouchConstants.JSON_RETURN_UUID) {
                    characteristic.value?.let { handleNotifyChunk(g, it) }
                }
            }
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            if (g !== activeGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                lastRssi = rssi
            }
            val op = rssiOp
            if (op != null && op.gatt === g) {
                op.deferred.complete(rssi)
            }
        }
    }

    private fun handleNotifyChunk(g: BluetoothGatt, chunk: ByteArray) {
        synchronized(notifyLock) {
            val pending = notifyJsonDeferred
            if (pending == null || g !== activeGatt) {
                // Ignore unsolicited chunks when idle so corrupt/unsolicited bytes never poison notifyBuffer
                if (notifyBuffer.size() > 0) notifyBuffer.reset()
                return
            }
            if (notifyBuffer.size() + chunk.size > MAX_NOTIFY_BUFFER_BYTES) {
                logger.w(LogCategory.BLE, "FF01 notify buffer exceeded $MAX_NOTIFY_BUFFER_BYTES bytes; dropping")
                notifyBuffer.reset()
                return
            }
            notifyBuffer.write(chunk)
            val candidate = notifyBuffer.toByteArray().decodeToString().trim()
            if (EasyTouchCodec.parseJsonObject(candidate) != null) {
                notifyBuffer.reset()
                notifyJsonDeferred = null
                pending.complete(candidate)
            }
        }
    }

    private fun failPendingOperations(reason: String) {
        val ex = IllegalStateException(reason)
        mtuOp?.deferred?.completeExceptionally(ex)
        servicesOp?.deferred?.completeExceptionally(ex)
        readOp?.deferred?.completeExceptionally(ex)
        writeOp?.deferred?.completeExceptionally(ex)
        descriptorWriteOp?.deferred?.completeExceptionally(ex)
        rssiOp?.deferred?.completeExceptionally(ex)
        synchronized(notifyLock) {
            notifyJsonDeferred?.completeExceptionally(ex)
            notifyJsonDeferred = null
            notifyBuffer.reset()
        }
    }

    private fun handleUnexpectedLinkDrop(g: BluetoothGatt, status: Int) {
        lastDisconnectStatus = status
        logger.w(LogCategory.BLE, "BLE connection dropped unexpectedly (status=$status)")
        val closed = closeGattSafely(expectedGatt = g)
        if (!closed) return
        if (status == 19 && lastPasscodeWasEmpty && !authConfirmedMatched) {
            _state.value = BleConnectionState.AuthFailed(
                "Thermostat closed the connection (status 19) because it requires your Micro-Air account password.",
            )
            return
        }
        if (status == 19 && authConfirmedMatched && !useNoResponseWrite) {
            logger.w(
                LogCategory.BLE,
                "Peer terminated link (status 19) after auth on WRITE_TYPE_DEFAULT; enabling WRITE_TYPE_NO_RESPONSE for next connect",
            )
            useNoResponseWrite = true
            connectedMac?.let { onAdaptiveNoResponseDetected?.invoke(it) }
        }
        _state.value = BleConnectionState.Error("Connection dropped (GATT $status)")
    }

    /**
     * Atomically detaches [activeGatt] (optionally matching [expectedGatt]) under [gattCloseLock]
     * so `disconnect()` + `close()` is called at most once across Binder & coroutine threads.
     */
    @SuppressLint("MissingPermission")
    private fun closeGattSafely(expectedGatt: BluetoothGatt? = null): Boolean {
        val toClose: BluetoothGatt? = synchronized(gattCloseLock) {
            val cur = activeGatt
            if (expectedGatt != null && cur !== expectedGatt) {
                return false
            }
            activeGatt = null
            linkAlive = false
            charStatusOnly = null
            charPassword = null
            charJsonCmd = null
            charJsonReturn = null
            notifyEnabled = false
            negotiatedMtu = 23
            cur
        }
        failPendingOperations("BLE GATT closed")
        if (toClose != null) {
            runCatching { toClose.disconnect() }
            runCatching { toClose.close() }
            return true
        }
        return false
    }

    private fun isLinkUsable(g: BluetoothGatt): Boolean =
        synchronized(gattCloseLock) { g === activeGatt && linkAlive }

    /**
     * Invoke hidden BluetoothGatt.refresh() via reflection to clear stale Android GATT caches
     * if service discovery returns empty or misses the EasyTouch service.
     */
    private fun refreshGattCache(g: BluetoothGatt): Boolean = runCatching {
        val method = g.javaClass.getMethod("refresh")
        (method.invoke(g) as? Boolean) == true
    }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    suspend fun connect(
        mac: String,
        passcode: String,
        preferNoResponse: Boolean = false,
        knownModelPrefix: String = "",
        email: String? = null,
        scanTimeoutMs: Long = 3_500L,
        maxAttempts: Int = 3,
    ): Boolean = sessionMutex.withLock {
        val normalizedMac = mac.uppercase()
        if (_state.value is BleConnectionState.Connected && connectedMac == normalizedMac && activeGatt != null && linkAlive) {
            return@withLock true
        }

        if (!scanner.hasBlePermissions()) {
            _state.value = BleConnectionState.PermissionRequired
            return@withLock false
        }
        if (!scanner.isBluetoothEnabled()) {
            _state.value = BleConnectionState.BluetoothOff
            return@withLock false
        }

        try {
            disconnectInternal(targetState = BleConnectionState.Idle)
            connectedMac = normalizedMac
            useNoResponseWrite = preferNoResponse
            authConfirmedMatched = false
            lastPasscodeWasEmpty = passcode.isEmpty()
            lastDisconnectStatus = 0
            modelPrefix = knownModelPrefix
            emailForSync = email
            clockSyncRemaining = 2

            val adapter = bluetoothManager?.adapter ?: run {
                _state.value = BleConnectionState.BluetoothOff
                return@withLock false
            }

            // Brief targeted scan first so Android's BLE stack caches fresh address type & RSSI
            // (prevents GATT 133 on uncached/unbonded BLE peripherals).
            _state.value = BleConnectionState.Scanning
            val scanned = withTimeoutOrNull(scanTimeoutMs) {
                scanner.scanDevices(filterMac = normalizedMac).firstOrNull { it.isNotEmpty() }?.firstOrNull()
            }
            if (scanned != null) {
                lastRssi = scanned.rssi
                if (modelPrefix.isEmpty()) modelPrefix = scanned.modelPrefix
            } else {
                logger.w(
                    LogCategory.BLE,
                    "Targeted scan did not see $normalizedMac in ${scanTimeoutMs}ms — trying direct connect (device may be busy or out of range)",
                )
            }

            val remoteDevice: BluetoothDevice = try {
                adapter.getRemoteDevice(normalizedMac)
            } catch (t: Throwable) {
                _state.value = BleConnectionState.Error("Invalid BLE MAC: $normalizedMac")
                return@withLock false
            }

            var lastStatus = -1
            for (attempt in 1..maxAttempts) {
                if (!currentCoroutineContext().isActive) {
                    throw CancellationException("BLE connect cancelled before attempt $attempt")
                }
                _state.value = BleConnectionState.Connecting(attempt)
                logger.i(LogCategory.BLE, "Connecting to $normalizedMac (attempt $attempt/$maxAttempts)")

                val connectStatus = establishRawGatt(remoteDevice)
                val g = activeGatt
                if (connectStatus != BluetoothGatt.GATT_SUCCESS || g == null || !isLinkUsable(g)) {
                    lastStatus = if (connectStatus != BluetoothGatt.GATT_SUCCESS) {
                        connectStatus
                    } else {
                        lastDisconnectStatus.takeIf { it != 0 } ?: -1
                    }
                    closeGattSafely()
                    if (attempt < maxAttempts) {
                        delay(450L * attempt)
                    }
                    continue
                }

                // Negotiate MTU 512 BEFORE service discovery so JSON payloads fit in 1 ATT packet
                _state.value = BleConnectionState.Negotiating
                opMutex.withLock { negotiateMtuLocked(g) }
                if (!isLinkUsable(g)) {
                    lastStatus = lastDisconnectStatus.takeIf { it != 0 } ?: -1
                    logger.w(LogCategory.BLE, "BLE link dropped during MTU negotiation (status=$lastStatus)")
                    closeGattSafely()
                    if (attempt < maxAttempts) delay(450L * attempt)
                    continue
                }

                // Discover services (with GATT cache refresh fallback on empty/missing 0x00FF)
                var discovered = opMutex.withLock { discoverVendorCharacteristicsLocked(g) }
                if (!discovered && isLinkUsable(g)) {
                    logger.w(LogCategory.BLE, "Vendor service 0x00FF missing; refreshing Android GATT cache")
                    refreshGattCache(g)
                    delay(300)
                    if (isLinkUsable(g)) {
                        discovered = opMutex.withLock { discoverVendorCharacteristicsLocked(g) }
                    }
                }
                if (!discovered || !isLinkUsable(g)) {
                    lastStatus = lastDisconnectStatus.takeIf { it != 0 } ?: -1
                    logger.e(LogCategory.BLE, "Service discovery failed to locate EasyTouch GATT characteristics (status=$lastStatus)")
                    closeGattSafely()
                    if (attempt < maxAttempts) delay(500L * attempt)
                    continue
                }

                // Enable NOTIFY on FF01 if supported by this firmware
                opMutex.withLock { enableReturnNotificationsIfSupportedLocked(g) }
                if (!isLinkUsable(g)) {
                    lastStatus = lastDisconnectStatus.takeIf { it != 0 } ?: -1
                    logger.w(LogCategory.BLE, "BLE link dropped during CCCD notify setup (status=$lastStatus)")
                    closeGattSafely()
                    if (attempt < maxAttempts) delay(450L * attempt)
                    continue
                }

                // Mandatory DD01 passcode handshake
                if (charPassword != null) {
                    if (passcode.isNotEmpty()) {
                        _state.value = BleConnectionState.Authenticating
                        logger.d(LogCategory.BLE, "Sending DD01 passcode (length=${passcode.length})")
                        val authOutcome = opMutex.withLock { authenticatePasscodeLocked(g, passcode) }
                        if (!isLinkUsable(g)) {
                            val dropStatus = lastDisconnectStatus
                            closeGattSafely()
                            if (dropStatus == 19) {
                                logger.e(LogCategory.BLE, "Peer closed BLE link (status=19) during DD01 authentication — wrong passcode")
                                _state.value = BleConnectionState.AuthFailed(
                                    "Thermostat closed the connection (status 19) during authentication. Check your Micro-Air account password.",
                                )
                                return@withLock false
                            }
                            lastStatus = dropStatus.takeIf { it != 0 } ?: -1
                            logger.w(LogCategory.BLE, "BLE link dropped during authentication (status=$lastStatus)")
                            if (attempt < maxAttempts) delay(450L * attempt)
                            continue
                        }
                        when (authOutcome) {
                            AuthOutcome.MATCHED -> {
                                authConfirmedMatched = true
                                logger.i(LogCategory.BLE, "DD01 passcode accepted (Matched)")
                            }
                            AuthOutcome.INVALID -> {
                                logger.e(LogCategory.BLE, "DD01 passcode rejected (Invalid) — halting retries")
                                closeGattSafely()
                                _state.value = BleConnectionState.AuthFailed(
                                    "Thermostat rejected passcode. Enter the password linked to your Micro-Air account.",
                                )
                                return@withLock false
                            }
                            AuthOutcome.UNCONFIRMED -> {
                                logger.w(LogCategory.BLE, "DD01 returned no explicit Matched/Invalid; proceeding")
                            }
                        }
                    } else {
                        logger.w(LogCategory.BLE, "No BLE passcode saved; attempting unauthenticated read (account-linked units will drop with status=19)")
                    }
                }

                // Final link-alive verification before publishing Connected
                if (!isLinkUsable(g)) {
                    lastStatus = lastDisconnectStatus.takeIf { it != 0 } ?: -1
                    closeGattSafely()
                    if (attempt < maxAttempts) delay(450L * attempt)
                    continue
                }

                _state.value = BleConnectionState.Connected(
                    rssi = lastRssi,
                    mtu = negotiatedMtu,
                    writeNoResponse = useNoResponseWrite,
                    notifyEnabled = notifyEnabled,
                )
                logger.i(
                    LogCategory.BLE,
                    "Connected to $normalizedMac (MTU=$negotiatedMtu, noResp=$useNoResponseWrite, notify=$notifyEnabled, BB01=${charStatusOnly != null}, DD01=${charPassword != null}, authMatched=$authConfirmedMatched)",
                )
                return@withLock true
            }

            closeGattSafely()
            _state.value = if (scanned == null) {
                BleConnectionState.BusyByOtherClient(
                    "Thermostat not advertising. It may be out of range, unpowered, or held by another phone / Home Assistant (EasyTouch allows 1 BLE client at a time).",
                )
            } else {
                BleConnectionState.Error("Failed to connect after $maxAttempts attempts (lastStatus=$lastStatus)")
            }
            false
        } catch (ce: CancellationException) {
            synchronized(gattCloseLock) { intentionalDisconnect = true }
            closeGattSafely()
            _state.update { cur ->
                if (cur is BleConnectionState.Scanning ||
                    cur is BleConnectionState.Connecting ||
                    cur is BleConnectionState.Negotiating ||
                    cur is BleConnectionState.Authenticating
                ) {
                    BleConnectionState.Idle
                } else {
                    cur
                }
            }
            throw ce
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun establishRawGatt(device: BluetoothDevice): Int {
        val deferred = CompletableDeferred<Int>()
        connectDeferred = deferred
        return try {
            val callerContext = currentCoroutineContext()
            val g: BluetoothGatt? = withContext(Dispatchers.Main + NonCancellable) {
                if (!callerContext.isActive) {
                    null
                } else {
                    val created = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                    if (created == null) {
                        null
                    } else if (!callerContext.isActive) {
                        // Coroutine cancelled while connectGatt was executing — close immediately so slot never leaks
                        runCatching { created.disconnect() }
                        runCatching { created.close() }
                        null
                    } else {
                        synchronized(gattCloseLock) {
                            activeGatt = created
                            linkAlive = false
                            lastDisconnectStatus = 0
                            intentionalDisconnect = false
                        }
                        created
                    }
                }
            }
            if (g == null) {
                if (!callerContext.isActive) throw CancellationException("BLE connect cancelled before GATT creation")
                logger.w(LogCategory.BLE, "device.connectGatt returned null")
                return -1
            }

            val status = withTimeout(10_000L) { deferred.await() }
            if (status == BluetoothGatt.GATT_SUCCESS) {
                BluetoothGatt.GATT_SUCCESS
            } else {
                logger.w(LogCategory.BLE, "GATT connect returned status=$status")
                status
            }
        } catch (t: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw t
            logger.w(LogCategory.BLE, "GATT connect timed out (10s)")
            -2
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            logger.e(LogCategory.BLE, "GATT connect exception: ${t.message}")
            -1
        } finally {
            if (connectDeferred === deferred) connectDeferred = null
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun negotiateMtuLocked(g: BluetoothGatt) {
        if (!isLinkUsable(g)) return
        val op = TaggedOp<Int>(opTokenGen.incrementAndGet(), g)
        mtuOp = op
        try {
            if (g.requestMtu(512)) {
                withTimeoutOrNull(3_000L) { op.deferred.await() }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Keep default MTU 23
        } finally {
            if (mtuOp?.token == op.token) mtuOp = null
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun discoverVendorCharacteristicsLocked(g: BluetoothGatt): Boolean {
        if (!isLinkUsable(g)) return false
        val op = TaggedOp<Int>(opTokenGen.incrementAndGet(), g)
        servicesOp = op
        val status = try {
            if (!g.discoverServices()) return false
            withTimeout(8_000L) { op.deferred.await() }
        } catch (t: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw t
            logger.w(LogCategory.BLE, "discoverServices timed out (8s)")
            return false
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            logger.w(LogCategory.BLE, "discoverServices failed: ${t.message}")
            return false
        } finally {
            if (servicesOp?.token == op.token) servicesOp = null
        }
        if (status != BluetoothGatt.GATT_SUCCESS || !isLinkUsable(g)) return false

        val service = g.getService(EasyTouchConstants.SERVICE_UUID) ?: return false
        val charSummary = service.characteristics.joinToString(", ") { c ->
            val short = c.uuid.toString().substring(4, 8).uppercase()
            val p = c.properties
            val flags = buildString {
                if ((p and BluetoothGattCharacteristic.PROPERTY_READ) != 0) append('R')
                if ((p and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) append('W')
                if ((p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) append("Wnr")
                if ((p and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) append('N')
                if ((p and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) append('I')
            }
            "$short[$flags]"
        }
        logger.i(LogCategory.BLE, "Service 00FF chars: $charSummary")

        val statusChar = service.getCharacteristic(EasyTouchConstants.STATUS_ONLY_UUID)
        val pwChar = service.getCharacteristic(EasyTouchConstants.PASSWORD_UUID)
        val cmdChar = service.getCharacteristic(EasyTouchConstants.JSON_CMD_UUID)
        val retChar = service.getCharacteristic(EasyTouchConstants.JSON_RETURN_UUID)

        synchronized(gattCloseLock) {
            if (g !== activeGatt) return false
            charStatusOnly = statusChar
            charPassword = pwChar
            charJsonCmd = cmdChar
            charJsonReturn = retChar
        }

        // If command char only allows write-without-response, enable adaptive flag immediately
        val cmdProps = cmdChar?.properties ?: 0
        if ((cmdProps and BluetoothGattCharacteristic.PROPERTY_WRITE) == 0 &&
            (cmdProps and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        ) {
            useNoResponseWrite = true
        }

        return cmdChar != null && retChar != null
    }

    @SuppressLint("MissingPermission")
    private suspend fun enableReturnNotificationsIfSupportedLocked(g: BluetoothGatt) {
        if (!isLinkUsable(g)) return
        val retChar = charJsonReturn ?: return
        val supportsNotify = (retChar.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
        if (!supportsNotify) {
            notifyEnabled = false
            return
        }
        val cccd = retChar.getDescriptor(EasyTouchConstants.CCCD_UUID) ?: run {
            notifyEnabled = false
            return
        }
        val op = TaggedOp<Int>(
            token = opTokenGen.incrementAndGet(),
            gatt = g,
            uuid = cccd.uuid,
            charUuid = retChar.uuid,
        )
        descriptorWriteOp = op
        val ok = try {
            if (!g.setCharacteristicNotification(retChar, true)) {
                false
            } else {
                val initiated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                        BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                }
                if (!initiated) {
                    false
                } else {
                    withTimeout(3_000L) { op.deferred.await() } == BluetoothGatt.GATT_SUCCESS
                }
            }
        } catch (t: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw t
            false
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        } finally {
            if (descriptorWriteOp?.token == op.token) descriptorWriteOp = null
        }
        notifyEnabled = ok
        logger.d(LogCategory.BLE, "FF01 notify enabled=$notifyEnabled")
    }

    private enum class AuthOutcome { MATCHED, INVALID, UNCONFIRMED }

    private suspend fun authenticatePasscodeLocked(g: BluetoothGatt, passcode: String): AuthOutcome {
        val pwChar = charPassword ?: return AuthOutcome.UNCONFIRMED
        val bytes = passcode.encodeToByteArray()
        val wrote = writeCharAdaptiveLocked(g, pwChar, bytes)
        if (!wrote || !isLinkUsable(g)) return AuthOutcome.UNCONFIRMED
        delay(250)
        if (!isLinkUsable(g)) return AuthOutcome.UNCONFIRMED
        val replyBytes = readCharLocked(g, pwChar) ?: return AuthOutcome.UNCONFIRMED
        val reply = replyBytes.decodeToString().trim()
        logger.d(LogCategory.BLE, "DD01 auth reply: $reply")
        return when {
            reply.contains("Matched", ignoreCase = true) -> AuthOutcome.MATCHED
            reply.contains("Invalid", ignoreCase = true) -> AuthOutcome.INVALID
            else -> AuthOutcome.UNCONFIRMED
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun writeCharAdaptiveLocked(
        g: BluetoothGatt,
        char: BluetoothGattCharacteristic,
        payload: ByteArray,
    ): Boolean {
        if (!isLinkUsable(g)) return false
        val usableMtu = (negotiatedMtu - 3).coerceAtLeast(20)
        val supportsNoResp = (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        val supportsDefault = (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0

        // Prefer no-response if adaptive flag set, OR if payload > MTU and no-response is available
        val firstNoResp = when {
            useNoResponseWrite && supportsNoResp -> true
            payload.size > usableMtu && supportsNoResp -> true
            !supportsDefault && supportsNoResp -> true
            else -> false
        }

        val firstStatus = writeCharRawLocked(g, char, payload, noResponse = firstNoResp)
        if (firstStatus == BluetoothGatt.GATT_SUCCESS) return true
        if (!isLinkUsable(g)) return false

        // GATT 0x0E (14 = Unlikely Error) or 133 on write-with-response -> auto-switch to NO_RESPONSE!
        if (!firstNoResp && supportsNoResp && (firstStatus == 0x0E || firstStatus == 133 || firstStatus == -1)) {
            logger.w(
                LogCategory.BLE,
                "Write-with-response returned status=$firstStatus (payload=${payload.size}B, MTU=$negotiatedMtu); switching to WRITE_TYPE_NO_RESPONSE",
            )
            useNoResponseWrite = true
            connectedMac?.let { onAdaptiveNoResponseDetected?.invoke(it) }
            val retryStatus = writeCharRawLocked(g, char, payload, noResponse = true)
            return retryStatus == BluetoothGatt.GATT_SUCCESS
        }
        return false
    }

    @SuppressLint("MissingPermission")
    private suspend fun writeCharRawLocked(
        g: BluetoothGatt,
        char: BluetoothGattCharacteristic,
        payload: ByteArray,
        noResponse: Boolean,
    ): Int {
        if (!isLinkUsable(g)) return -3
        val writeType = if (noResponse) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        val op = TaggedOp<Int>(opTokenGen.incrementAndGet(), g, uuid = char.uuid)
        writeOp = op
        return try {
            val initiated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(char, payload, writeType) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                char.writeType = writeType
                @Suppress("DEPRECATION")
                char.value = payload
                @Suppress("DEPRECATION")
                g.writeCharacteristic(char)
            }
            if (!initiated) {
                logger.w(LogCategory.BLE, "writeCharacteristic returned false (noResp=$noResponse)")
                return -1
            }
            if (noResponse && noResponseSkipsCallback) {
                // Known stack that omits onCharacteristicWrite for WRITE_TYPE_NO_RESPONSE
                delay(60L)
                return if (isLinkUsable(g)) BluetoothGatt.GATT_SUCCESS else -3
            }
            val timeoutMs = if (noResponse) NO_RESPONSE_WRITE_TIMEOUT_MS else 5_000L
            withTimeout(timeoutMs) { op.deferred.await() }
        } catch (t: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw t
            // Some Android stacks don't fire onCharacteristicWrite for WRITE_TYPE_NO_RESPONSE
            if (noResponse && isLinkUsable(g)) {
                if (!noResponseSkipsCallback) {
                    noResponseSkipsCallback = true
                    logger.d(LogCategory.BLE, "Stack omitted WRITE_TYPE_NO_RESPONSE callback; enabling fast no-response pacing")
                }
                BluetoothGatt.GATT_SUCCESS
            } else {
                -2
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            logger.w(LogCategory.BLE, "writeCharacteristic error: ${t.message}")
            -3
        } finally {
            if (writeOp?.token == op.token) writeOp = null
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun readCharLocked(g: BluetoothGatt, char: BluetoothGattCharacteristic): ByteArray? {
        if (!isLinkUsable(g)) return null
        val op = TaggedOp<Pair<Int, ByteArray>>(opTokenGen.incrementAndGet(), g, uuid = char.uuid)
        readOp = op
        return try {
            if (!g.readCharacteristic(char)) return null
            val (status, bytes) = withTimeout(5_000L) { op.deferred.await() }
            if (status == BluetoothGatt.GATT_SUCCESS) bytes else null
        } catch (t: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw t
            logger.d(LogCategory.BLE, "readCharacteristic(${char.uuid}) timed out")
            null
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            logger.d(LogCategory.BLE, "readCharacteristic(${char.uuid}) error: ${t.message}")
            null
        } finally {
            if (readOp?.token == op.token) readOp = null
        }
    }

    /**
     * Write JSON command to EE01 and read/await correlated JSON response from FF01.
     */
    private suspend fun exchangeJson(
        commandJson: String,
        expectType: ResponseType?,
        timeoutMs: Long = 6_000L,
    ): String? = opMutex.withLock {
        if (!_state.value.isConnected) return@withLock null
        val (g, cmdChar, retChar) = synchronized(gattCloseLock) {
            val cur = activeGatt
            val c = charJsonCmd
            val r = charJsonReturn
            if (cur == null || !linkAlive || c == null || r == null) return@withLock null
            Triple(cur, c, r)
        }

        logger.d(LogCategory.PROTOCOL, "BLE -> $commandJson")

        val notifyWaiter = if (notifyEnabled) {
            synchronized(notifyLock) {
                notifyBuffer.reset()
                CompletableDeferred<String>().also { notifyJsonDeferred = it }
            }
        } else {
            null
        }

        try {
            val wrote = writeCharAdaptiveLocked(g, cmdChar, commandJson.encodeToByteArray())
            if (!wrote || !isLinkUsable(g)) {
                return@withLock null
            }

            // First try awaiting notification if enabled (fast path)
            if (notifyWaiter != null) {
                val notified = try {
                    withTimeoutOrNull(1_800L) { notifyWaiter.await() }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
                if (notified != null) {
                    val rt = EasyTouchCodec.classifyResponse(notified)
                    if (expectType == null || rt == expectType || rt == ResponseType.INVALID) {
                        logger.d(LogCategory.PROTOCOL, "BLE <- (notify) $notified")
                        return@withLock notified
                    }
                }
                synchronized(notifyLock) {
                    if (notifyJsonDeferred === notifyWaiter) {
                        notifyJsonDeferred = null
                        notifyBuffer.reset()
                    }
                }
            }

            // RT-correlated READ polling fallback (reliable on every firmware revision)
            val deadline = System.currentTimeMillis() + timeoutMs
            delay(220)
            while (System.currentTimeMillis() < deadline) {
                if (!isLinkUsable(g) || !_state.value.isConnected) {
                    logger.d(LogCategory.BLE, "Aborting FF01 read-poll: BLE link no longer active")
                    return@withLock null
                }
                val raw = readCharLocked(g, retChar)
                if (!isLinkUsable(g)) return@withLock null
                if (raw != null && raw.isNotEmpty()) {
                    val text = raw.decodeToString().trim()
                    if (EasyTouchCodec.parseJsonObject(text) != null) {
                        val rt = EasyTouchCodec.classifyResponse(text)
                        if (rt == ResponseType.INVALID) {
                            logger.w(LogCategory.PROTOCOL, "BLE <- INVALID: $text")
                            return@withLock text
                        }
                        if (expectType == null || rt == expectType) {
                            logger.d(LogCategory.PROTOCOL, "BLE <- (read) $text")
                            return@withLock text
                        }
                        logger.d(LogCategory.BLE, "FF01 still holding $rt while awaiting $expectType; retrying")
                    }
                }
                delay(280)
            }
            logger.w(LogCategory.BLE, "Timed out awaiting $expectType reply (${timeoutMs}ms)")
            null
        } finally {
            if (notifyWaiter != null) {
                synchronized(notifyLock) {
                    if (notifyJsonDeferred === notifyWaiter) {
                        notifyJsonDeferred = null
                        notifyBuffer.reset()
                    }
                }
            }
        }
    }

    // ── Public High-Level Operations ────────────────────────────────────────

    suspend fun fetchStatus(syncClock: Boolean = false): ThermostatStatus? {
        if (!_state.value.isConnected || activeGatt == null || !linkAlive) return null

        // Opportunistic BB01 read (fast status + global PWR field on 350-series)
        var bb01Pwr: Boolean? = null
        val rawBb = opMutex.withLock {
            if (!_state.value.isConnected) return@withLock null
            val pair = synchronized(gattCloseLock) {
                val cur = activeGatt
                val bb = charStatusOnly
                if (cur != null && linkAlive && bb != null) cur to bb else null
            } ?: return@withLock null
            readCharLocked(pair.first, pair.second)?.decodeToString()?.trim()
        }
        if (!rawBb.isNullOrEmpty()) {
            val parsedBb = EasyTouchCodec.parseStatus(rawBb, modelPrefixHint = modelPrefix)
            if (parsedBb != null) {
                bb01Pwr = parsedBb.systemPower
                if (!syncClock && clockSyncRemaining <= 0) {
                    refreshRssiQuietly()
                    return parsedBb
                }
            }
        }

        val shouldSyncTime = syncClock || clockSyncRemaining > 0
        val tzString = if (shouldSyncTime) formatPosixTimezone() else null
        val dstMin = if (shouldSyncTime) TimeZone.getDefault().dstSavings / 60_000 else null
        val cmd = EasyTouchCodec.buildGetStatus(
            zone = 0,
            email = emailForSync,
            tz = tzString,
            dstMinutes = dstMin,
        )
        val reply = exchangeJson(cmd, ResponseType.STATUS) ?: return null
        if (clockSyncRemaining > 0) clockSyncRemaining--
        refreshRssiQuietly()

        val parsed = EasyTouchCodec.parseStatus(reply, modelPrefixHint = modelPrefix) ?: return null
        if (parsed.modelPrefix.isNotEmpty()) modelPrefix = parsed.modelPrefix
        return if (bb01Pwr != null && parsed.systemPower == null) {
            parsed.copy(systemPower = bb01Pwr)
        } else {
            parsed
        }
    }

    suspend fun fetchZoneConfigs(zoneIds: Collection<Int> = (0 until EasyTouchConstants.MAX_CONFIG_ZONES).toList()): Map<Int, ZoneConfig> {
        if (!_state.value.isConnected || activeGatt == null || !linkAlive) return emptyMap()
        val result = linkedMapOf<Int, ZoneConfig>()
        for (z in zoneIds) {
            if (!_state.value.isConnected || activeGatt == null || !linkAlive) break
            val reply = exchangeJson(EasyTouchCodec.buildGetConfig(z), ResponseType.CONFIG, timeoutMs = 4_000L)
            if (reply != null) {
                val cfg = EasyTouchCodec.parseZoneConfig(reply, expectedZone = z)
                if (cfg != null && cfg.isValid) {
                    result[z] = cfg
                }
            }
        }
        return result
    }

    suspend fun sendChangeJson(changeJson: String): Boolean {
        if (!_state.value.isConnected || activeGatt == null || !linkAlive) return false
        val reply = exchangeJson(changeJson, ResponseType.OK, timeoutMs = 5_000L) ?: return false
        val rt = EasyTouchCodec.classifyResponse(reply)
        return rt == ResponseType.OK || rt == ResponseType.STATUS
    }

    suspend fun fetchExtraData(zone: Int): ExtraData? {
        if (!_state.value.isConnected || activeGatt == null || !linkAlive) return null
        val reply = exchangeJson(EasyTouchCodec.buildExtraData(zone), ResponseType.EXTRA_DATA, timeoutMs = 4_000L)
            ?: return null
        return EasyTouchCodec.parseExtraData(reply, modelPrefix = modelPrefix)
    }

    suspend fun fetchScheduleDay(dayIndex: Int): ScheduleDay? {
        if (!_state.value.isConnected || activeGatt == null || !linkAlive) return null
        val reply = exchangeJson(EasyTouchCodec.buildGetSchedule(dayIndex), ResponseType.SCHEDULE, timeoutMs = 4_000L)
            ?: return null
        return EasyTouchCodec.parseScheduleDay(reply)
    }

    suspend fun saveScheduleDay(dayIndex: Int, events: List<ScheduleEvent>): Boolean {
        if (!_state.value.isConnected || activeGatt == null || !linkAlive) return false
        return sendChangeJson(EasyTouchCodec.buildSetSchedule(dayIndex, events))
    }

    suspend fun scanWifiSsids(): List<String> {
        if (!_state.value.isConnected || activeGatt == null || !linkAlive) return emptyList()
        exchangeJson(EasyTouchCodec.buildGetSsids(action = 0), ResponseType.SSID, timeoutMs = 4_000L)
        repeat(8) {
            if (!_state.value.isConnected || activeGatt == null || !linkAlive) return emptyList()
            delay(1_200)
            if (!_state.value.isConnected || activeGatt == null || !linkAlive) return emptyList()
            val reply = exchangeJson(EasyTouchCodec.buildGetSsids(action = 1), ResponseType.SSID, timeoutMs = 4_000L)
            val parsed = reply?.let { EasyTouchCodec.parseSsidScan(it) }
            if (parsed != null && !parsed.inProgress) {
                return parsed.ssids
            }
        }
        return emptyList()
    }

    @SuppressLint("MissingPermission")
    private suspend fun refreshRssiQuietly() = opMutex.withLock {
        if (!_state.value.isConnected) return@withLock
        val g = synchronized(gattCloseLock) {
            activeGatt?.takeIf { linkAlive }
        } ?: return@withLock
        val op = TaggedOp<Int>(opTokenGen.incrementAndGet(), g)
        rssiOp = op
        try {
            if (g.readRemoteRssi()) {
                val rssi = withTimeoutOrNull(1_000L) { op.deferred.await() }
                if (rssi != null) {
                    lastRssi = rssi
                    _state.update { cur ->
                        if (cur is BleConnectionState.Connected && g === activeGatt && linkAlive) {
                            cur.copy(rssi = rssi)
                        } else {
                            cur
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
        } finally {
            if (rssiOp?.token == op.token) rssiOp = null
        }
    }

    suspend fun disconnect(reason: String = "manual") = sessionMutex.withLock {
        logger.i(LogCategory.BLE, "Disconnecting BLE cleanly ($reason)")
        disconnectInternal(targetState = BleConnectionState.Idle)
    }

    private suspend fun disconnectInternal(targetState: BleConnectionState? = null) {
        // Mark intentional disconnect and transition _state out of Connected BEFORE closing GATT
        // so async STATE_DISCONNECTED callbacks can NEVER fire handleUnexpectedLinkDrop!
        synchronized(gattCloseLock) {
            intentionalDisconnect = true
            linkAlive = false
        }
        if (targetState != null) {
            _state.value = targetState
        } else {
            _state.update { if (it is BleConnectionState.Connected) BleConnectionState.Idle else it }
        }
        failPendingOperations("Disconnecting")
        val hadGatt = opMutex.withLock {
            closeGattSafely()
        }
        if (hadGatt) {
            // Brief Bluetooth stack cooldown prevents Android GATT 133 on rapid reconnects
            delay(350)
        }
    }

    private fun formatPosixTimezone(): String {
        val tz = TimeZone.getDefault()
        val offsetHours = -(tz.rawOffset / 3_600_000)
        val sign = if (offsetHours >= 0) "+" else ""
        val abbr = tz.getDisplayName(false, TimeZone.SHORT).take(3).uppercase()
        return "$abbr$sign$offsetHours"
    }

    companion object {
        private const val MAX_NOTIFY_BUFFER_BYTES = 8192
        private const val NO_RESPONSE_WRITE_TIMEOUT_MS = 800L
    }
}
