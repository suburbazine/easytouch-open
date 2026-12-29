package dev.easytouch.rv.mob

import kotlinx.serialization.Serializable
import java.security.SecureRandom

/**
 * Configuration for Multi-Operator Beacon (MOB Mode).
 *
 * Allows multiple phones/tablets in an RV to cooperatively share the EasyTouch thermostat's
 * single BLE slot over pure local BLE advertisements (zero Wi-Fi/cloud required):
 *  - The active Primary operator broadcasts a low-power `PRIMARY_LEASE` beacon.
 *  - Any Secondary operator can request Primary control (`HANDOFF_REQUEST`), alerting the
 *    Primary operator via an immediate high-priority notification + in-app prompt.
 *  - If the Primary operator taps "Stay Primary", control stays put (`DENY_ACTIVE`).
 *  - If the Primary operator taps "Yield Now" — OR is AFK and the short notification timeout
 *    expires — the Primary cleanly releases BLE, broadcasts `YIELDED`, and the requesting
 *    operator automatically takes over!
 */
@Serializable
data class MobConfig(
    val enabled: Boolean = false,
    val operatorName: String = "",
    val operatorId24: Int = 0,
    val handoffTimeoutSeconds: Int = 15,
    val leaseTimeoutSeconds: Int = 25,
    val autoRequestOnBusy: Boolean = false,
)

enum class MobFrameType(val code: Byte) {
    PRIMARY_LEASE(0x01),
    HANDOFF_REQUEST(0x02),
    YIELDED(0x03),
    DENY_ACTIVE(0x04),
    ;

    companion object {
        fun fromCode(code: Byte): MobFrameType? = entries.firstOrNull { it.code == code }
    }
}

data class MobBeaconFrame(
    val thermostatHash24: Int,
    val operatorId24: Int,
    val type: MobFrameType,
    val seq: Int,
    val virtualControlActive: Boolean = false,
    val appForeground: Boolean = true,
    val timeoutSec: Int = 15,
    val operatorName: String = "",
)

/**
 * Compact 20-byte BLE Manufacturer Specific Data codec (Company ID 0xE570).
 * Total legacy BLE AD footprint = 3B flags + 24B mfg AD = 27 bytes (<= 31-byte legacy limit).
 *
 * Layout:
 *  [0]     Magic 'M' (0x4D)
 *  [1]     Protocol version (0x01)
 *  [2..4]  24-bit FNV-1a hash of target thermostat MAC/serial (isolates neighboring RVs)
 *  [5..7]  24-bit operator node ID
 *  [8]     MobFrameType code
 *  [9]     Request sequence nonce (0..255)
 *  [10]    Flags (bit 0 = virtualControlActive, bit 1 = appForeground)
 *  [11]    Requested handoff timeout seconds (5..60)
 *  [12..19] Operator callsign (up to 8 UTF-8 bytes, null-padded)
 */
object MobCodec {
    const val COMPANY_ID_MOB = 0xE570
    private const val MAGIC: Byte = 0x4D // 'M'
    private const val VERSION: Byte = 0x01
    const val FRAME_LENGTH = 20

    const val FLAG_VIRTUAL_CONTROL = 0x01
    const val FLAG_FOREGROUND = 0x02

    fun encode(frame: MobBeaconFrame): ByteArray {
        val out = ByteArray(FRAME_LENGTH)
        out[0] = MAGIC
        out[1] = VERSION
        put24(out, 2, frame.thermostatHash24)
        put24(out, 5, frame.operatorId24)
        out[8] = frame.type.code
        out[9] = (frame.seq and 0xFF).toByte()
        var flags = 0
        if (frame.virtualControlActive) flags = flags or FLAG_VIRTUAL_CONTROL
        if (frame.appForeground) flags = flags or FLAG_FOREGROUND
        out[10] = flags.toByte()
        out[11] = frame.timeoutSec.coerceIn(5, 60).toByte()

        val nameBytes = frame.operatorName.trim().encodeToByteArray()
        val copyLen = minOf(nameBytes.size, 8)
        System.arraycopy(nameBytes, 0, out, 12, copyLen)
        return out
    }

    fun decode(payload: ByteArray): MobBeaconFrame? {
        if (payload.size < 12) return null
        if (payload[0] != MAGIC || payload[1] != VERSION) return null
        val type = MobFrameType.fromCode(payload[8]) ?: return null
        val flags = payload[10].toInt() and 0xFF
        val timeoutSec = (payload[11].toInt() and 0xFF).coerceIn(5, 60)

        val nameEnd = minOf(payload.size, FRAME_LENGTH)
        var actualEnd = 12
        while (actualEnd < nameEnd && payload[actualEnd] != 0.toByte()) {
            actualEnd++
        }
        val name = if (actualEnd > 12) {
            payload.copyOfRange(12, actualEnd).decodeToString().trim()
        } else ""

        return MobBeaconFrame(
            thermostatHash24 = get24(payload, 2),
            operatorId24 = get24(payload, 5),
            type = type,
            seq = payload[9].toInt() and 0xFF,
            virtualControlActive = (flags and FLAG_VIRTUAL_CONTROL) != 0,
            appForeground = (flags and FLAG_FOREGROUND) != 0,
            timeoutSec = timeoutSec,
            operatorName = name,
        )
    }

    /**
     * Deterministic 24-bit FNV-1a hash of the target thermostat MAC or serial
     * so multiple RVs running EasyTouch Open at the same campground never collide.
     */
    fun thermostatHash24(macOrSerial: String): Int {
        val norm = macOrSerial.trim().uppercase()
        if (norm.isEmpty()) return 0
        var hash = 0x811C9DC5.toInt()
        for (b in norm.encodeToByteArray()) {
            hash = hash xor (b.toInt() and 0xFF)
            hash *= 0x01000193
        }
        val h24 = (hash xor (hash ushr 24)) and 0x00FFFFFF
        return if (h24 == 0) 1 else h24
    }

    fun generateOperatorId24(): Int {
        val rng = SecureRandom()
        var id = 0
        while (id == 0) {
            id = rng.nextInt(0x00FFFFFF)
        }
        return id
    }

    private fun put24(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = (value and 0xFF).toByte()
    }

    private fun get24(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 16) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            (buf[offset + 2].toInt() and 0xFF)
}
