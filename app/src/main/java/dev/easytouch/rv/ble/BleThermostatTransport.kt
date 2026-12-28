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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.TimeZone

/**
 * Coroutine-serialized Android BluetoothGatt transport engineered specifically around
 * Micro-Air EasyTouch RV firmware quirks:
 *
 * 1. Strict single-flight Mutex for every GATT op (prevents overlapping silent drops).
 * 2. Explicit TRANSPORT_LE + guaranteed gatt.disconnect() + gatt.close() + 400ms cooldown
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
    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(BluetoothManager::class.java)

    private val opMutex = Mutex()
    private val sessionMutex = Mutex()

    private val _state = MutableStateFlow<BleConnectionState>(BleConnectionState.Idle)
    val state: StateFlow<BleConnectionState> = _state.asStateFlow()

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var connectedMac: String? = null
    @Volatile private var negotiatedMtu: Int = 23
    @Volatile private var lastRssi: Int? = null
    @Volatile private var useNoResponseWrite: Boolean = false
    @Volatile private var notifyEnabled: Boolean = false
    @Volatile private var authConfirmedMatched: Boolean = false
    @Volatile private var lastPasscodeWasEmpty: Boolean = true
    @Volatile private var lastDisconnectStatus: Int = 0
    @Volatile private var modelPrefix: String = ""
    @Volatile private var emailForSync: String? = null
    @Volatile private var clockSyncRemaining: Int = 2

    private var charStatusOnly: BluetoothGattCharacteristic? = null
    private var charPassword: BluetoothGattCharacteristic? = null
    private var charJsonCmd: BluetoothGattCharacteristic? = null
    private var charJsonReturn: BluetoothGattCharacteristic? = null

    // Single-flight deferreds guarded by opMutex
    @Volatile private var connectDeferred: CompletableDeferred<Int>? = null
    @Volatile private var mtuDeferred: CompletableDeferred<Int>? = null
    @Volatile private var servicesDeferred: CompletableDeferred<Int>? = null
    @Volatile private var readDeferred: CompletableDeferred<Pair<Int, ByteArray>>? = null
    @Volatile private var writeDeferred: CompletableDeferred<Int>? = null
    @Volatile private var descriptorWriteDeferred: CompletableDeferred<Int>? = null
    @Volatile private var rssiDeferred: CompletableDeferred<Int>? = null

    // Notification chunk accumulator for FF01
    private val notifyLock = Any()
    private val notifyBuffer = ByteArrayOutputStream()
    @Volatile private var notifyJsonDeferred: CompletableDeferred<String>? = null

    var onAdaptiveNoResponseDetected: ((mac: String) -> Unit)? = null
    var onUnexpectedDisconnect: ((mac: String, status: Int) -> Unit)? = null

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt && gatt != null) {
                // Stale callback from an already-closed BluetoothGatt instance
                runCatching { g.close() }
                return
            }
            logger.d(LogCategory.BLE, "onConnectionStateChange status=$status newState=$newState")
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        connectDeferred?.complete(status)
                    } else {
                        connectDeferred?.complete(status)
                        handleUnexpectedLinkDrop(status)
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    connectDeferred?.complete(if (status == 0) -1 else status)
                    failPendingOperations("BLE link disconnected (status=$status)")
                    val wasConnected = _state.value is BleConnectionState.Connected
                    val mac = connectedMac
                    if (wasConnected && mac != null) {
                        handleUnexpectedLinkDrop(status)
                        onUnexpectedDisconnect?.invoke(mac, status)
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            logger.d(LogCategory.BLE, "onMtuChanged mtu=$mtu status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) {
                negotiatedMtu = mtu
            }
            mtuDeferred?.complete(negotiatedMtu)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            logger.d(LogCategory.BLE, "onServicesDiscovered status=$status count=${g.services.size}")
            servicesDeferred?.complete(status)
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            writeDeferred?.complete(status)
        }

        // Android 13+ (API 33+)
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            readDeferred?.complete(status to value.copyOf())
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
                readDeferred?.complete(status to (characteristic.value?.copyOf() ?: ByteArray(0)))
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            descriptorWriteDeferred?.complete(status)
        }

        // Android 13+ (API 33+)
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (characteristic.uuid == EasyTouchConstants.JSON_RETURN_UUID) {
                handleNotifyChunk(value)
            }
        }

        // Android 8-12 (API 26-32)
        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU &&
                characteristic.uuid == EasyTouchConstants.JSON_RETURN_UUID
            ) {
                characteristic.value?.let(::handleNotifyChunk)
            }
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                lastRssi = rssi
            }
            rssiDeferred?.complete(rssi)
        }
    }

    private fun handleNotifyChunk(chunk: ByteArray) {
        synchronized(notifyLock) {
            notifyBuffer.write(chunk)
            val candidate = notifyBuffer.toByteArray().decodeToString().trim()
            if (EasyTouchCodec.parseJsonObject(candidate) != null) {
                val pending = notifyJsonDeferred
                notifyBuffer.reset()
                notifyJsonDeferred = null
                pending?.complete(candidate)
            }
        }
    }

    private fun failPendingOperations(reason: String) {
        val ex = IllegalStateException(reason)
        mtuDeferred?.completeExceptionally(ex)
        servicesDeferred?.completeExceptionally(ex)
        readDeferred?.completeExceptionally(ex)
        writeDeferred?.completeExceptionally(ex)
        descriptorWriteDeferred?.completeExceptionally(ex)
        rssiDeferred?.completeExceptionally(ex)
        synchronized(notifyLock) {
            notifyJsonDeferred?.completeExceptionally(ex)
            notifyJsonDeferred = null
            notifyBuffer.reset()
        }
    }

    private fun handleUnexpectedLinkDrop(status: Int) {
        lastDisconnectStatus = status
        logger.w(LogCategory.BLE, "BLE connection dropped unexpectedly (status=$status)")
        closeGattInternal()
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

    @SuppressLint("MissingPermission")
    private fun closeGattInternal() {
        val g = gatt
        gatt = null
        charStatusOnly = null
        charPassword = null
        charJsonCmd = null
        charJsonReturn = null
        notifyEnabled = false
        negotiatedMtu = 23
        if (g != null) {
            runCatching { g.disconnect() }
            runCatching { g.close() }
        }
    }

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
        if (_state.value is BleConnectionState.Connected && connectedMac == normalizedMac && gatt != null) {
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

        disconnectInternal()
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
            _state.value = BleConnectionState.Connecting(attempt)
            logger.i(LogCategory.BLE, "Connecting to $normalizedMac (attempt $attempt/$maxAttempts)")

            val connected = establishRawGatt(remoteDevice)
            if (!connected) {
                lastStatus = -1
                closeGattInternal()
                if (attempt < maxAttempts) {
                    delay(450L * attempt)
                }
                continue
            }

            // Negotiate MTU 512 BEFORE service discovery so JSON payloads fit in 1 ATT packet
            _state.value = BleConnectionState.Negotiating
            negotiateMtu()

            // Discover services (with GATT cache refresh fallback on empty/missing 0x00FF)
            var discovered = discoverVendorCharacteristics()
            if (!discovered) {
                logger.w(LogCategory.BLE, "Vendor service 0x00FF missing; refreshing Android GATT cache")
                gatt?.let { refreshGattCache(it) }
                delay(300)
                discovered = discoverVendorCharacteristics()
            }
            if (!discovered) {
                logger.e(LogCategory.BLE, "Service discovery failed to locate EasyTouch GATT characteristics")
                closeGattInternal()
                if (attempt < maxAttempts) delay(500L * attempt)
                continue
            }

            // Enable NOTIFY on FF01 if supported by this firmware
            enableReturnNotificationsIfSupported()

            // Mandatory DD01 passcode handshake
            if (charPassword != null) {
                if (passcode.isNotEmpty()) {
                    _state.value = BleConnectionState.Authenticating
                    logger.d(LogCategory.BLE, "Sending DD01 passcode (length=${passcode.length})")
                    when (authenticatePasscode(passcode)) {
                        AuthOutcome.MATCHED -> {
                            authConfirmedMatched = true
                            logger.i(LogCategory.BLE, "DD01 passcode accepted (Matched)")
                        }
                        AuthOutcome.INVALID -> {
                            logger.e(LogCategory.BLE, "DD01 passcode rejected (Invalid) — halting retries")
                            closeGattInternal()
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

        closeGattInternal()
        _state.value = if (scanned == null) {
            BleConnectionState.BusyByOtherClient(
                "Thermostat not advertising. It may be out of range, unpowered, or held by another phone / Home Assistant (EasyTouch allows 1 BLE client at a time).",
            )
        } else {
            BleConnectionState.Error("Failed to connect after $maxAttempts attempts (lastStatus=$lastStatus)")
        }
        false
    }

    @SuppressLint("MissingPermission")
    private suspend fun establishRawGatt(device: BluetoothDevice): Boolean {
        val deferred = CompletableDeferred<Int>()
        connectDeferred = deferred
        return try {
            val g = withContext(Dispatchers.Main) {
                device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            }
            gatt = g
            val status = withTimeout(10_000L) { deferred.await() }
            if (status == BluetoothGatt.GATT_SUCCESS) {
                true
            } else {
                logger.w(LogCategory.BLE, "GATT connect returned status=$status")
                false
            }
        } catch (t: TimeoutCancellationException) {
            logger.w(LogCategory.BLE, "GATT connect timed out (10s)")
            false
        } catch (t: Throwable) {
            logger.e(LogCategory.BLE, "GATT connect exception: ${t.message}")
            false
        } finally {
            connectDeferred = null
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun negotiateMtu() {
        val g = gatt ?: return
        val deferred = CompletableDeferred<Int>()
        mtuDeferred = deferred
        try {
            if (g.requestMtu(512)) {
                withTimeoutOrNull(3_000L) { deferred.await() }
            }
        } catch (_: Throwable) {
            // Keep default MTU 23
        } finally {
            mtuDeferred = null
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun discoverVendorCharacteristics(): Boolean {
        val g = gatt ?: return false
        val deferred = CompletableDeferred<Int>()
        servicesDeferred = deferred
        val status = try {
            if (!g.discoverServices()) return false
            withTimeout(8_000L) { deferred.await() }
        } catch (t: Throwable) {
            logger.w(LogCategory.BLE, "discoverServices failed: ${t.message}")
            return false
        } finally {
            servicesDeferred = null
        }
        if (status != BluetoothGatt.GATT_SUCCESS) return false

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

        charStatusOnly = service.getCharacteristic(EasyTouchConstants.STATUS_ONLY_UUID)
        charPassword = service.getCharacteristic(EasyTouchConstants.PASSWORD_UUID)
        charJsonCmd = service.getCharacteristic(EasyTouchConstants.JSON_CMD_UUID)
        charJsonReturn = service.getCharacteristic(EasyTouchConstants.JSON_RETURN_UUID)

        // If command char only allows write-without-response, enable adaptive flag immediately
        val cmdProps = charJsonCmd?.properties ?: 0
        if ((cmdProps and BluetoothGattCharacteristic.PROPERTY_WRITE) == 0 &&
            (cmdProps and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        ) {
            useNoResponseWrite = true
        }

        return charJsonCmd != null && charJsonReturn != null
    }

    @SuppressLint("MissingPermission")
    private suspend fun enableReturnNotificationsIfSupported() {
        val g = gatt ?: return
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
        val ok = runCatching {
            if (!g.setCharacteristicNotification(retChar, true)) return@runCatching false
            val deferred = CompletableDeferred<Int>()
            descriptorWriteDeferred = deferred
            val initiated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
            if (!initiated) return@runCatching false
            withTimeout(3_000L) { deferred.await() } == BluetoothGatt.GATT_SUCCESS
        }.getOrDefault(false)
        descriptorWriteDeferred = null
        notifyEnabled = ok
        logger.d(LogCategory.BLE, "FF01 notify enabled=$notifyEnabled")
    }

    private enum class AuthOutcome { MATCHED, INVALID, UNCONFIRMED }

    private suspend fun authenticatePasscode(passcode: String): AuthOutcome {
        val pwChar = charPassword ?: return AuthOutcome.UNCONFIRMED
        val bytes = passcode.encodeToByteArray()
        val wrote = writeCharAdaptive(pwChar, bytes)
        if (!wrote) return AuthOutcome.UNCONFIRMED
        delay(250)
        val replyBytes = readChar(pwChar) ?: return AuthOutcome.UNCONFIRMED
        val reply = replyBytes.decodeToString().trim()
        logger.d(LogCategory.BLE, "DD01 auth reply: $reply")
        return when {
            reply.contains("Matched", ignoreCase = true) -> AuthOutcome.MATCHED
            reply.contains("Invalid", ignoreCase = true) -> AuthOutcome.INVALID
            else -> AuthOutcome.UNCONFIRMED
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun writeCharAdaptive(
        char: BluetoothGattCharacteristic,
        payload: ByteArray,
    ): Boolean {
        val g = gatt ?: return false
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

        val firstStatus = writeCharRaw(g, char, payload, noResponse = firstNoResp)
        if (firstStatus == BluetoothGatt.GATT_SUCCESS) return true

        // GATT 0x0E (14 = Unlikely Error) or 133 on write-with-response -> auto-switch to NO_RESPONSE!
        if (!firstNoResp && supportsNoResp && (firstStatus == 0x0E || firstStatus == 133 || firstStatus == -1)) {
            logger.w(
                LogCategory.BLE,
                "Write-with-response returned status=$firstStatus (payload=${payload.size}B, MTU=$negotiatedMtu); switching to WRITE_TYPE_NO_RESPONSE",
            )
            useNoResponseWrite = true
            connectedMac?.let { onAdaptiveNoResponseDetected?.invoke(it) }
            val retryStatus = writeCharRaw(g, char, payload, noResponse = true)
            return retryStatus == BluetoothGatt.GATT_SUCCESS
        }
        return false
    }

    @SuppressLint("MissingPermission")
    private suspend fun writeCharRaw(
        g: BluetoothGatt,
        char: BluetoothGattCharacteristic,
        payload: ByteArray,
        noResponse: Boolean,
    ): Int {
        val writeType = if (noResponse) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        val deferred = CompletableDeferred<Int>()
        writeDeferred = deferred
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
            withTimeout(5_000L) { deferred.await() }
        } catch (t: TimeoutCancellationException) {
            // Some Android stacks don't fire onCharacteristicWrite for WRITE_TYPE_NO_RESPONSE
            if (noResponse) BluetoothGatt.GATT_SUCCESS else -2
        } catch (t: Throwable) {
            logger.w(LogCategory.BLE, "writeCharacteristic error: ${t.message}")
            -3
        } finally {
            writeDeferred = null
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun readChar(char: BluetoothGattCharacteristic): ByteArray? {
        val g = gatt ?: return null
        val deferred = CompletableDeferred<Pair<Int, ByteArray>>()
        readDeferred = deferred
        return try {
            if (!g.readCharacteristic(char)) return null
            val (status, bytes) = withTimeout(5_000L) { deferred.await() }
            if (status == BluetoothGatt.GATT_SUCCESS) bytes else null
        } catch (t: Throwable) {
            logger.d(LogCategory.BLE, "readCharacteristic(${char.uuid}) error: ${t.message}")
            null
        } finally {
            readDeferred = null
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
        val cmdChar = charJsonCmd ?: return@withLock null
        val retChar = charJsonReturn ?: return@withLock null

        logger.d(LogCategory.PROTOCOL, "BLE -> $commandJson")

        val notifyWaiter = if (notifyEnabled) {
            synchronized(notifyLock) {
                notifyBuffer.reset()
                CompletableDeferred<String>().also { notifyJsonDeferred = it }
            }
        } else {
            null
        }

        val wrote = writeCharAdaptive(cmdChar, commandJson.encodeToByteArray())
        if (!wrote) {
            synchronized(notifyLock) { notifyJsonDeferred = null }
            return@withLock null
        }

        // First try awaiting notification if enabled (fast path)
        if (notifyWaiter != null) {
            val notified = withTimeoutOrNull(1_800L) { notifyWaiter.await() }
            if (notified != null) {
                val rt = EasyTouchCodec.classifyResponse(notified)
                if (expectType == null || rt == expectType || rt == ResponseType.INVALID) {
                    logger.d(LogCategory.PROTOCOL, "BLE <- (notify) $notified")
                    return@withLock notified
                }
            }
            synchronized(notifyLock) { notifyJsonDeferred = null }
        }

        // RT-correlated READ polling fallback (reliable on every firmware revision)
        val deadline = System.currentTimeMillis() + timeoutMs
        delay(220)
        while (System.currentTimeMillis() < deadline) {
            val raw = readChar(retChar)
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
    }

    // ── Public High-Level Operations ────────────────────────────────────────

    suspend fun fetchStatus(syncClock: Boolean = false): ThermostatStatus? {
        if (gatt == null) return null

        // Opportunistic BB01 read (fast status + global PWR field on 350-series)
        var bb01Pwr: Boolean? = null
        charStatusOnly?.let { bbChar ->
            val rawBb = opMutex.withLock { readChar(bbChar) }?.decodeToString()?.trim()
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
        if (gatt == null) return emptyMap()
        val result = linkedMapOf<Int, ZoneConfig>()
        for (z in zoneIds) {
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
        if (gatt == null) return false
        val reply = exchangeJson(changeJson, ResponseType.OK, timeoutMs = 5_000L) ?: return false
        val rt = EasyTouchCodec.classifyResponse(reply)
        return rt == ResponseType.OK || rt == ResponseType.STATUS
    }

    suspend fun fetchExtraData(zone: Int): ExtraData? {
        if (gatt == null) return null
        val reply = exchangeJson(EasyTouchCodec.buildExtraData(zone), ResponseType.EXTRA_DATA, timeoutMs = 4_000L)
            ?: return null
        return EasyTouchCodec.parseExtraData(reply, modelPrefix = modelPrefix)
    }

    suspend fun fetchScheduleDay(dayIndex: Int): ScheduleDay? {
        if (gatt == null) return null
        val reply = exchangeJson(EasyTouchCodec.buildGetSchedule(dayIndex), ResponseType.SCHEDULE, timeoutMs = 4_000L)
            ?: return null
        return EasyTouchCodec.parseScheduleDay(reply)
    }

    suspend fun saveScheduleDay(dayIndex: Int, events: List<ScheduleEvent>): Boolean {
        if (gatt == null) return false
        return sendChangeJson(EasyTouchCodec.buildSetSchedule(dayIndex, events))
    }

    suspend fun scanWifiSsids(): List<String> {
        if (gatt == null) return emptyList()
        exchangeJson(EasyTouchCodec.buildGetSsids(action = 0), ResponseType.SSID, timeoutMs = 4_000L)
        repeat(8) {
            delay(1_200)
            val reply = exchangeJson(EasyTouchCodec.buildGetSsids(action = 1), ResponseType.SSID, timeoutMs = 4_000L)
            val parsed = reply?.let { EasyTouchCodec.parseSsidScan(it) }
            if (parsed != null && !parsed.inProgress) {
                return parsed.ssids
            }
        }
        return emptyList()
    }

    @SuppressLint("MissingPermission")
    private suspend fun refreshRssiQuietly() {
        val g = gatt ?: return
        val deferred = CompletableDeferred<Int>()
        rssiDeferred = deferred
        try {
            if (g.readRemoteRssi()) {
                val rssi = withTimeoutOrNull(1_000L) { deferred.await() }
                if (rssi != null) {
                    lastRssi = rssi
                    val cur = _state.value
                    if (cur is BleConnectionState.Connected) {
                        _state.value = cur.copy(rssi = rssi)
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            rssiDeferred = null
        }
    }

    suspend fun disconnect(reason: String = "manual") = sessionMutex.withLock {
        logger.i(LogCategory.BLE, "Disconnecting BLE cleanly ($reason)")
        disconnectInternal()
        _state.value = BleConnectionState.Idle
    }

    private suspend fun disconnectInternal() {
        failPendingOperations("Disconnecting")
        val hadGatt = gatt != null
        closeGattInternal()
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
}
