package dev.easytouch.rv.ble

import dev.easytouch.rv.protocol.EasyTouchConstants

data class DiscoveredEasyTouch(
    val mac: String,
    val name: String,
    val rssi: Int,
    val lastSeenMs: Long,
) {
    val serial: String get() = EasyTouchConstants.extractSerialFromName(name)
    val modelPrefix: String get() = EasyTouchConstants.modelPrefixFromSerial(serial)
    val platformName: String get() = EasyTouchConstants.platformNameForPrefix(modelPrefix)
}

sealed class BleConnectionState {
    data object Idle : BleConnectionState()
    data object BluetoothOff : BleConnectionState()
    data object PermissionRequired : BleConnectionState()
    data object Scanning : BleConnectionState()
    data class Connecting(val attempt: Int) : BleConnectionState()
    data object Negotiating : BleConnectionState()
    data object Authenticating : BleConnectionState()
    data object LoadingConfig : BleConnectionState()
    data class Connected(
        val rssi: Int?,
        val mtu: Int,
        val writeNoResponse: Boolean,
        val notifyEnabled: Boolean,
    ) : BleConnectionState()
    data class AuthFailed(val message: String) : BleConnectionState()
    data class BusyByOtherClient(val detail: String) : BleConnectionState()
    data class OutOfRange(val detail: String) : BleConnectionState()
    data class Error(val detail: String) : BleConnectionState()

    val isConnected: Boolean get() = this is Connected

    fun shortLabel(): String = when (this) {
        Idle -> "BLE Idle"
        BluetoothOff -> "Bluetooth Off"
        PermissionRequired -> "Permission Needed"
        Scanning -> "Scanning BLE…"
        is Connecting -> if (attempt > 1) "Connecting (#$attempt)…" else "Connecting…"
        Negotiating -> "Discovering…"
        Authenticating -> "Authenticating…"
        LoadingConfig -> "Reading Config…"
        is Connected -> if (rssi != null) "BLE · $rssi dBm" else "BLE Connected"
        is AuthFailed -> "Wrong Passcode"
        is BusyByOtherClient -> "BLE Busy"
        is OutOfRange -> "Out of Range"
        is Error -> "BLE Error"
    }
}
