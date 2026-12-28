package dev.easytouch.rv.sensors

/**
 * Pure Kotlin passive BLE advertisement decoder supporting popular RV environment sensors
 * with ZERO GATT connections required:
 *  - Govee H5075 / H5100 / H5101 / H5102 / H5177 (0xEC88, 6-byte packed)
 *  - Govee H5074 (0xEC88, 7-byte int16/uint16)
 *  - Govee H5179 (0x8801, 9-byte)
 *  - RuuviTag Data Format 5 / RAWv2 (0x0499)
 *  - BTHome v2 unencrypted (Service Data 0xFCD2 — Shelly BLU H&T, PVVX, ESPHome)
 *  - SwitchBot Meter / Meter Plus / Outdoor (Service Data 0xFD3D / Manufacturer 0x0969)
 *  - ATC1441 & PVVX Xiaomi LYWSD03MMC (Service Data 0x181A)
 *  - Inkbird IBS-TH1 / IBS-TH2 (9-byte manufacturer data)
 */
object BtEnvSensorDecoder {
    const val COMPANY_ARANET = 0x0702
    const val COMPANY_GOVEE_EC88 = 0xEC88
    const val COMPANY_GOVEE_8801 = 0x8801
    const val COMPANY_RUUVI = 0x0499
    const val COMPANY_SWITCHBOT = 0x0969

    const val SERVICE_UUID_BTHOME = 0xFCD2
    const val SERVICE_UUID_SWITCHBOT = 0xFD3D
    const val SERVICE_UUID_ENV_SENSING = 0x181A

    data class DecodedSample(
        val brand: SensorBrand,
        val tempC: Double?,
        val humidityPercent: Double?,
        val batteryPercent: Int?,
        val pressureHpa: Double? = null,
        val co2Ppm: Int? = null,
        val radonBqM3: Int? = null,
        val smartHomeDisabledHint: Boolean = false,
    ) {
        val tempF: Double? get() = tempC?.let { it * 9.0 / 5.0 + 32.0 }
    }

    fun decode(
        deviceName: String?,
        manufacturerData: Map<Int, ByteArray>,
        serviceData16Bit: Map<Int, ByteArray>,
    ): DecodedSample? {
        // 0. SAF Tehnika Aranet (0x0702 — Aranet4 CO2, Aranet Radon / Rn+, Aranet2)
        manufacturerData[COMPANY_ARANET]?.let { bytes ->
            decodeAranet(deviceName, bytes)?.let { return it }
        }
        // 1. Govee 0xEC88 (H5075/H5100/H5101/H5102/H5177/H5074)
        manufacturerData[COMPANY_GOVEE_EC88]?.let { bytes ->
            decodeGoveeEc88(bytes)?.let { return it }
        }
        // 2. Govee H5179 (0x8801)
        manufacturerData[COMPANY_GOVEE_8801]?.let { bytes ->
            decodeGovee8801(bytes)?.let { return it }
        }
        // 3. RuuviTag Format 5 (0x0499)
        manufacturerData[COMPANY_RUUVI]?.let { bytes ->
            decodeRuuviV5(bytes)?.let { return it }
        }
        // 4. BTHome v2 (0xFCD2 — Shelly BLU H&T, PVVX, ESPHome)
        serviceData16Bit[SERVICE_UUID_BTHOME]?.let { bytes ->
            decodeBTHomeV2(bytes)?.let { return it }
        }
        // 5. SwitchBot (Service Data 0xFD3D or Company ID 0x0969)
        serviceData16Bit[SERVICE_UUID_SWITCHBOT]?.let { bytes ->
            decodeSwitchBotServiceData(bytes)?.let { return it }
        }
        manufacturerData[COMPANY_SWITCHBOT]?.let { bytes ->
            decodeSwitchBotMfgData(bytes)?.let { return it }
        }
        // 6. ATC1441 / PVVX custom Xiaomi firmware (Service Data 0x181A)
        serviceData16Bit[SERVICE_UUID_ENV_SENSING]?.let { bytes ->
            decodeAtcOrPvvx(bytes)?.let { return it }
        }
        // 7. Inkbird IBS-TH1 / IBS-TH2 (identified by name "sps" / "tps" / "IBS-TH")
        val name = deviceName.orEmpty()
        if (name.equals("sps", ignoreCase = true) ||
            name.equals("tps", ignoreCase = true) ||
            name.startsWith("IBS-TH", ignoreCase = true)
        ) {
            for ((companyId, bytes) in manufacturerData) {
                decodeInkbird(companyId, bytes)?.let { return it }
            }
        }
        return null
    }

    /**
     * SAF Tehnika Aranet passive BLE advertisement (Company ID 0x0702):
     * - Aranet4: 22-byte payload (no leading device-type byte); CO2, Temp, Pressure, Humidity, Battery.
     * - Aranet2: 24-byte payload (byte[0] == 0x01); Temp, Humidity, Battery.
     * - Aranet Radon / AranetRn+: 24-byte payload (byte[0] == 0x03); Radon (Bq/m3), Temp (Rn+), Pressure, Humidity (Rn+), Battery.
     * Requires "Smart Home integration" enabled (flags bit 5 == 0x20); if disabled, returns a hint sample.
     */
    fun decodeAranet(deviceName: String?, raw: ByteArray): DecodedSample? {
        if (raw.size < 5) return null
        val name = deviceName.orEmpty()
        val isKnownPrefix = name.startsWith("Aranet4") ||
            name.startsWith("Aranet2") ||
            name.startsWith("AranetRn") ||
            name.startsWith("Aranet\u2622")
        val isAranet4 = name.startsWith("Aranet4") || (!isKnownPrefix && (raw.size == 7 || raw.size == 22))

        // Normalize so buf[0] is always device type (0=Aranet4, 1=Aranet2, 3=Aranet Radon)
        val buf = if (isAranet4) byteArrayOf(0x00) + raw else raw
        val deviceType = buf[0].toInt() and 0xFF
        val flags = buf[1].toInt() and 0xFF
        val smartHomeEnabled = (flags and 0x20) != 0

        val brand = when (deviceType) {
            0x00 -> SensorBrand.ARANET4
            0x01 -> SensorBrand.ARANET2
            0x03 -> SensorBrand.ARANET_RADON
            else -> return null
        }

        if (!smartHomeEnabled) {
            return DecodedSample(
                brand = brand,
                tempC = null,
                humidityPercent = null,
                batteryPercent = null,
                smartHomeDisabledHint = true,
            )
        }

        return when (deviceType) {
            0x00 -> { // Aranet4: normalized len >= 22 (raw 21..22)
                if (buf.size < 22) return null
                val rawCo2 = uint16LE(buf, 9)
                val rawTemp = uint16LE(buf, 11)
                val rawPres = uint16LE(buf, 13)
                val rawHum = buf[15].toInt() and 0xFF
                val bat = (buf[16].toInt() and 0xFF).coerceIn(0, 100)

                val co2 = if ((rawCo2 and 0x8000) == 0) rawCo2 else null
                val tempC = if ((rawTemp and 0x4000) == 0) rawTemp * 0.05 else null
                val presHpa = if ((rawPres and 0x8000) == 0) rawPres * 0.1 else null
                val hum = rawHum.toDouble().takeIf { it in 0.0..100.0 }

                if (co2 == null && tempC == null) return null
                DecodedSample(
                    brand = SensorBrand.ARANET4,
                    tempC = tempC,
                    humidityPercent = hum,
                    batteryPercent = bat,
                    pressureHpa = presHpa,
                    co2Ppm = co2,
                )
            }
            0x01 -> { // Aranet2: len >= 24
                if (buf.size < 24) return null
                val rawTemp = uint16LE(buf, 10)
                val rawHum = uint16LE(buf, 14)
                val bat = (buf[17].toInt() and 0xFF).coerceIn(0, 100)

                val tempC = if ((rawTemp and 0x4000) == 0) rawTemp * 0.05 else null
                val hum = if ((rawHum and 0x8000) == 0) (rawHum * 0.1).coerceIn(0.0, 100.0) else null
                if (tempC == null && hum == null) return null
                DecodedSample(
                    brand = SensorBrand.ARANET2,
                    tempC = tempC,
                    humidityPercent = hum,
                    batteryPercent = bat,
                )
            }
            0x03 -> { // Aranet Radon (Rn1 & Rn+): len >= 24
                if (buf.size < 24) return null
                val rawRadon = uint16LE(buf, 8)
                val rawTemp = uint16LE(buf, 10)
                val rawPres = uint16LE(buf, 12)
                val rawHum = uint16LE(buf, 14)
                val bat = (buf[17].toInt() and 0xFF).coerceIn(0, 100)

                val isRn1 = name.startsWith("AranetRn1")
                // 0x1F00+ are Aranet Radon error/no-data/high-humidity sentinels
                val radon = if (rawRadon < 0x1F00) rawRadon else null
                val tempC = if (!isRn1 && rawTemp != 0 && (rawTemp and 0x4000) == 0) rawTemp * 0.05 else null
                val presHpa = if ((rawPres and 0x8000) == 0) rawPres * 0.1 else null
                val hum = if (!isRn1 && rawHum != 0 && (rawHum and 0x8000) == 0) (rawHum * 0.1).coerceIn(0.0, 100.0) else null

                if (radon == null && tempC == null && presHpa == null) return null
                DecodedSample(
                    brand = SensorBrand.ARANET_RADON,
                    tempC = tempC,
                    humidityPercent = hum,
                    batteryPercent = bat,
                    pressureHpa = presHpa,
                    radonBqM3 = radon,
                )
            }
            else -> null
        }
    }

    /**
     * Govee 0xEC88:
     * - 6 bytes (H5075, H5100, H5101, H5102, H5177):
     *   bytes[1..3] = 24-bit BE; bit 0x800000 = negative; value = tempC*10000 + hum*10
     *   bytes[4] = battery %
     * - 7 bytes (H5074):
     *   bytes[1..2] = int16 LE tempC*100, bytes[3..4] = uint16 LE hum*100, bytes[5] = battery %
     */
    fun decodeGoveeEc88(bytes: ByteArray): DecodedSample? {
        if (bytes.size == 6) {
            val raw = ((bytes[1].toInt() and 0xFF) shl 16) or
                ((bytes[2].toInt() and 0xFF) shl 8) or
                (bytes[3].toInt() and 0xFF)
            val isNegative = (raw and 0x800000) != 0
            val magnitude = raw and 0x7FFFFF
            val tempC = (magnitude / 1000) / 10.0 * (if (isNegative) -1.0 else 1.0)
            val hum = (magnitude % 1000) / 10.0
            val battery = (bytes[4].toInt() and 0xFF).coerceIn(0, 100)
            if (tempC !in -50.0..85.0 || hum !in 0.0..100.0) return null
            return DecodedSample(SensorBrand.GOVEE, tempC, hum, battery)
        }
        if (bytes.size == 7) {
            val tempRaw = int16LE(bytes, 1)
            val humRaw = uint16LE(bytes, 3)
            val tempC = tempRaw / 100.0
            val hum = humRaw / 100.0
            val battery = (bytes[5].toInt() and 0xFF).coerceIn(0, 100)
            if (tempC !in -50.0..85.0 || hum !in 0.0..100.0) return null
            return DecodedSample(SensorBrand.GOVEE, tempC, hum, battery)
        }
        return null
    }

    /** Govee H5179 (0x8801, 9 bytes): bytes[4..5] = int16 LE temp/100, bytes[6..7] = uint16 LE hum/100, bytes[8] = battery */
    fun decodeGovee8801(bytes: ByteArray): DecodedSample? {
        if (bytes.size < 9) return null
        val tempC = int16LE(bytes, 4) / 100.0
        val hum = uint16LE(bytes, 6) / 100.0
        val battery = (bytes[8].toInt() and 0xFF).coerceIn(0, 100)
        if (tempC !in -50.0..85.0 || hum !in 0.0..100.0) return null
        return DecodedSample(SensorBrand.GOVEE, tempC, hum, battery)
    }

    /** RuuviTag Format 5 (RAWv2): [0]=0x05, [1..2]=int16 BE * 0.005C, [3..4]=uint16 BE * 0.0025%, [13..14]=powerInfo */
    fun decodeRuuviV5(bytes: ByteArray): DecodedSample? {
        if (bytes.size < 15 || (bytes[0].toInt() and 0xFF) != 0x05) return null
        val tempRaw = int16BE(bytes, 1)
        if (tempRaw == -32768) return null // invalid sentinel 0x8000
        val tempC = tempRaw * 0.005
        val humRaw = uint16BE(bytes, 3)
        val hum = if (humRaw == 0xFFFF) null else (humRaw * 0.0025).coerceIn(0.0, 100.0)
        val powerInfo = uint16BE(bytes, 13)
        val voltageMv = (powerInfo shr 5) + 1600
        val battery = (((voltageMv - 2000).toDouble() / 1000.0) * 100.0).toInt().coerceIn(0, 100)
        if (tempC !in -50.0..85.0) return null
        return DecodedSample(SensorBrand.RUUVI, tempC, hum, battery)
    }

    /**
     * BTHome v2 unencrypted (Service Data 0xFCD2):
     * byte[0] device info: bits 7..5 == 0b010 (version 2), bit 0 == 0 (unencrypted).
     * Followed by (objectId, little-endian payload) pairs.
     */
    fun decodeBTHomeV2(bytes: ByteArray): DecodedSample? {
        if (bytes.size < 3) return null
        val info = bytes[0].toInt() and 0xFF
        val version = (info shr 5) and 0x07
        val encrypted = (info and 0x01) != 0
        if (version != 2 || encrypted) return null

        var i = 1
        var tempC: Double? = null
        var hum: Double? = null
        var battery: Int? = null

        while (i < bytes.size) {
            val objId = bytes[i].toInt() and 0xFF
            i++
            when (objId) {
                0x00 -> i += 1 // packet id (uint8)
                0x01 -> { // battery uint8 %
                    if (i >= bytes.size) break
                    battery = (bytes[i].toInt() and 0xFF).coerceIn(0, 100)
                    i += 1
                }
                0x02 -> { // temperature sint16 LE * 0.01 C
                    if (i + 1 >= bytes.size) break
                    tempC = int16LE(bytes, i) * 0.01
                    i += 2
                }
                0x45 -> { // temperature sint16 LE * 0.1 C
                    if (i + 1 >= bytes.size) break
                    tempC = int16LE(bytes, i) * 0.1
                    i += 2
                }
                0x03 -> { // humidity uint16 LE * 0.01 %
                    if (i + 1 >= bytes.size) break
                    hum = uint16LE(bytes, i) * 0.01
                    i += 2
                }
                0x2E -> { // humidity uint8 %
                    if (i >= bytes.size) break
                    hum = (bytes[i].toInt() and 0xFF).toDouble()
                    i += 1
                }
                0x04 -> i += 3 // pressure uint24
                0x0C -> i += 2 // voltage uint16
                else -> break  // unknown object length; stop safely
            }
        }
        val t = tempC ?: return null
        if (t !in -50.0..85.0) return null
        return DecodedSample(SensorBrand.BTHOME, t, hum?.coerceIn(0.0, 100.0), battery)
    }

    /** SwitchBot WoSensorTH Service Data (0xFD3D, 6 bytes): [2]=bat, [3]=dec(0..3), [4]=sign(7)+int(0..6), [5]=hum(0..6) */
    fun decodeSwitchBotServiceData(bytes: ByteArray): DecodedSample? {
        if (bytes.size < 6) return null
        val model = (bytes[0].toInt() and 0x7F).toChar()
        if (model != 'T' && model != 'i' && model != 'w') return null
        val battery = (bytes[2].toInt() and 0x7F).coerceIn(0, 100)
        val dec = (bytes[3].toInt() and 0x0F) / 10.0
        val whole = (bytes[4].toInt() and 0x7F).toDouble()
        val positive = (bytes[4].toInt() and 0x80) != 0
        val tempC = (whole + dec) * (if (positive) 1.0 else -1.0)
        val hum = (bytes[5].toInt() and 0x7F).toDouble().coerceIn(0.0, 100.0)
        if (tempC !in -50.0..85.0) return null
        return DecodedSample(SensorBrand.SWITCHBOT, tempC, hum, battery)
    }

    /** SwitchBot Outdoor Meter / Meter Plus Manufacturer Data (0x0969, >= 11 bytes) */
    fun decodeSwitchBotMfgData(bytes: ByteArray): DecodedSample? {
        if (bytes.size < 11) return null
        val dec = (bytes[8].toInt() and 0x0F) / 10.0
        val whole = (bytes[9].toInt() and 0x7F).toDouble()
        val positive = (bytes[9].toInt() and 0x80) != 0
        val tempC = (whole + dec) * (if (positive) 1.0 else -1.0)
        val hum = (bytes[10].toInt() and 0x7F).toDouble().coerceIn(0.0, 100.0)
        if (tempC !in -50.0..85.0) return null
        return DecodedSample(SensorBrand.SWITCHBOT, tempC, hum, null)
    }

    /** ATC1441 (13B BE) & PVVX (15B LE) Xiaomi LYWSD03MMC Service Data 0x181A */
    fun decodeAtcOrPvvx(bytes: ByteArray): DecodedSample? {
        if (bytes.size == 13) {
            val tempC = int16BE(bytes, 6) / 10.0
            val hum = (bytes[8].toInt() and 0xFF).toDouble()
            val battery = (bytes[9].toInt() and 0xFF).coerceIn(0, 100)
            if (tempC !in -50.0..85.0 || hum !in 0.0..100.0) return null
            return DecodedSample(SensorBrand.ATC_PVVX, tempC, hum, battery)
        }
        if (bytes.size >= 15) {
            val tempC = int16LE(bytes, 6) / 100.0
            val hum = uint16LE(bytes, 8) / 100.0
            val battery = (bytes[12].toInt() and 0xFF).coerceIn(0, 100)
            if (tempC !in -50.0..85.0 || hum !in 0.0..100.0) return null
            return DecodedSample(SensorBrand.ATC_PVVX, tempC, hum, battery)
        }
        return null
    }

    /** Inkbird IBS-TH1 / IBS-TH2 encodes temp in the 2-byte company ID (LE int16 / 100) + payload[0..1]=hum/100 + payload[5]=battery */
    fun decodeInkbird(companyId: Int, payload: ByteArray): DecodedSample? {
        if (payload.size < 7) return null
        val tempSigned = companyId.toShort().toInt()
        val tempC = tempSigned / 100.0
        val hum = uint16LE(payload, 0) / 100.0
        val battery = (payload[5].toInt() and 0xFF).coerceIn(0, 100)
        if (tempC !in -40.0..85.0 || hum !in 0.0..100.0) return null
        return DecodedSample(SensorBrand.INKBIRD, tempC, hum, battery)
    }

    private fun int16LE(b: ByteArray, offset: Int): Int {
        val lo = b[offset].toInt() and 0xFF
        val hi = b[offset + 1].toInt()
        return (hi shl 8) or lo
    }

    private fun uint16LE(b: ByteArray, offset: Int): Int {
        val lo = b[offset].toInt() and 0xFF
        val hi = b[offset + 1].toInt() and 0xFF
        return (hi shl 8) or lo
    }

    private fun int16BE(b: ByteArray, offset: Int): Int {
        val hi = b[offset].toInt()
        val lo = b[offset + 1].toInt() and 0xFF
        return (hi shl 8) or lo
    }

    private fun uint16BE(b: ByteArray, offset: Int): Int {
        val hi = b[offset].toInt() and 0xFF
        val lo = b[offset + 1].toInt() and 0xFF
        return (hi shl 8) or lo
    }
}
