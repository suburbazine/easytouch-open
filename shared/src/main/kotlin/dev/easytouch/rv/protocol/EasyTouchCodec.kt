package dev.easytouch.rv.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Unified EasyTouch RV JSON encoder & decoder (used over both BLE GATT and AWS IoT MQTT).
 * Built on kotlinx.serialization with strict null/bounds safety against firmware schema additions.
 */
object EasyTouchCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private fun JsonElement?.asStringOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull
    private fun JsonElement?.asIntOrNull(): Int? = (this as? JsonPrimitive)?.intOrNull

    fun parseJsonObject(raw: String): JsonObject? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) return null
        return runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull()
    }

    fun classifyResponse(raw: String): ResponseType {
        val obj = parseJsonObject(raw) ?: return ResponseType.UNKNOWN
        if (obj.containsKey("Invalid") && obj.containsKey("Sent_type")) {
            return ResponseType.INVALID
        }
        val rt = obj["RT"].asStringOrNull()
        return when (rt) {
            "Status" -> ResponseType.STATUS
            "Config" -> ResponseType.CONFIG
            "OK" -> ResponseType.OK
            "ExtraData" -> ResponseType.EXTRA_DATA
            "Schedule" -> ResponseType.SCHEDULE
            "SSID" -> ResponseType.SSID
            else -> if (obj.containsKey("Z_sts")) ResponseType.STATUS else ResponseType.UNKNOWN
        }
    }

    // ── Command Builders ────────────────────────────────────────────────────

    fun buildGetStatus(
        zone: Int = 0,
        epochSeconds: Long = System.currentTimeMillis() / 1000L,
        email: String? = null,
        tz: String? = null,
        lat: String? = null,
        lon: String? = null,
        dstMinutes: Int? = null,
    ): String = buildJsonObject {
        put("Type", "Get Status")
        put("Zone", zone)
        put("TM", epochSeconds)
        if (!email.isNullOrBlank()) put("EM", email)
        if (!tz.isNullOrBlank()) put("TZ", tz)
        if (!lat.isNullOrBlank()) put("LAT", lat)
        if (!lon.isNullOrBlank()) put("LON", lon)
        if (dstMinutes != null) put("DST", dstMinutes)
    }.toString()

    fun buildGetConfig(zone: Int): String = buildJsonObject {
        put("Type", "Get Config")
        put("Zone", zone)
    }.toString()

    fun buildExtraData(zone: Int): String = buildJsonObject {
        put("Type", "ExtraData")
        put("Zone", zone)
    }.toString()

    fun buildChange(zone: Int, changes: Map<String, Any>, includeZoneKey: Boolean = true): String {
        val payload = buildJsonObject {
            put("Type", "Change")
            put("Changes", buildJsonObject {
                if (includeZoneKey) put("zone", zone)
                for ((k, v) in changes) {
                    val sanitized = if (k.endsWith("Fan") || k == "fanOnly") {
                        when (v) {
                            is Number -> FanEncoding.sanitizeForWrite(v.toInt())
                            else -> v
                        }
                    } else {
                        v
                    }
                    when (sanitized) {
                        is Int -> put(k, sanitized)
                        is Long -> put(k, sanitized)
                        is Boolean -> put(k, if (sanitized) 1 else 0)
                        is String -> put(k, sanitized)
                        is Number -> put(k, sanitized.toInt())
                    }
                }
            })
        }
        return payload.toString()
    }

    fun buildSystemPowerChange(on: Boolean): String =
        buildChange(zone = 0, changes = mapOf("power" to if (on) 1 else 0))

    fun buildAwayModeChange(away: Boolean): String =
        buildChange(zone = 0, changes = mapOf("hA" to if (away) 1 else 0))

    fun buildScheduleToggle(enabled: Boolean, currentClockFlags: Int? = null): String {
        val changes = linkedMapOf<String, Any>("Schedule" to if (enabled) 1 else 0)
        if (currentClockFlags != null) {
            val nextFlags = if (enabled) currentClockFlags or 0x02 else currentClockFlags and 0x02.inv()
            changes["clockFlags"] = nextFlags
        }
        return buildChange(zone = 0, changes = changes)
    }

    fun buildAlertLimitsChange(pushEnabled: Boolean, upperF: Int, lowerF: Int): String {
        val clampedUpper = upperF.coerceIn(42, 110)
        val clampedLower = lowerF.coerceIn(40, clampedUpper - 2)
        return buildChange(
            zone = 0,
            changes = mapOf(
                "push" to if (pushEnabled) 1 else 0,
                "alertUL" to clampedUpper,
                "alertLL" to clampedLower,
            ),
        )
    }

    fun buildReboot(): String = buildChange(zone = 0, changes = mapOf("reset" to "OK"))

    fun buildCalibrate(): String = buildChange(zone = 0, changes = mapOf("cal" to "OK"))

    fun buildGetSchedule(dayIndex: Int): String = buildJsonObject {
        put("Type", "Get Schedule")
        put("Day", dayIndex.coerceIn(0, 6))
    }.toString()

    fun buildSetSchedule(dayIndex: Int, events: List<ScheduleEvent>): String = buildJsonObject {
        put("Type", "Change")
        put("day", dayIndex.coerceIn(0, 6))
        put("data", buildJsonArray {
            val deadband = EasyTouchConstants.AUTO_DEADBAND_F
            for (ev in events) {
                var heatSp = ev.heatSp.coerceIn(40, 99)
                var coolSp = ev.coolSp.coerceIn(40, 99)
                if (coolSp < heatSp + deadband) {
                    coolSp = (heatSp + deadband).coerceAtMost(99)
                    if (coolSp < heatSp + deadband) {
                        heatSp = (coolSp - deadband).coerceAtLeast(40)
                    }
                }
                add(JsonPrimitive(ev.packedTime()))
                add(JsonPrimitive(heatSp))
                add(JsonPrimitive(coolSp))
                add(JsonPrimitive(ev.packedModeZones()))
                add(JsonPrimitive(FanEncoding.sanitizeForWrite(ev.fanRaw)))
            }
        })
    }.toString()

    fun buildGetSsids(action: Int): String = buildJsonObject {
        put("Type", "Get SSIDs")
        put("Action", action)
    }.toString()

    fun buildWifiProvision(ssid: String, password: String): String =
        buildChange(
            zone = 0,
            changes = mapOf("SSID" to ssid, "PWD" to password),
            includeZoneKey = false,
        )

    // ── Response Parsers ────────────────────────────────────────────────────

    fun parseStatus(
        raw: String,
        modelPrefixHint: String = "",
        receivedAtMs: Long = System.currentTimeMillis(),
    ): ThermostatStatus? {
        val obj = parseJsonObject(raw) ?: return null
        val zSts = obj["Z_sts"] as? JsonObject ?: return null

        val serial = obj["SN"].asStringOrNull().orEmpty()
        val rev = obj["REV"].asStringOrNull()
        val prefix = EasyTouchConstants.modelPrefixFromSerial(serial).ifEmpty { modelPrefixHint }

        // Preserve positional indices in PRM even if an entry is null or non-primitive
        val prm: List<Int?> = (obj["PRM"] as? JsonArray)?.map { it.asIntOrNull() }.orEmpty()
        val displayedZone = prm.getOrNull(0) ?: 0
        val prmFlags = prm.getOrNull(1)
        val weatherTemp = prm.getOrNull(2)?.takeIf { EasyTouchConstants.isValidTempF(it) }
        val faceplateTemp = prm.getOrNull(3)?.takeIf { EasyTouchConstants.isValidTempF(it) }

        // Power can come from top-level "PWR" (BB01 on 350-series) OR PRM[1] bit 0x08
        val pwrStr = obj["PWR"].asStringOrNull()?.trim()
        val systemPower: Boolean? = when {
            pwrStr.equals("On", ignoreCase = true) -> true
            pwrStr.equals("Off", ignoreCase = true) -> false
            else -> prmFlags?.let { (it and EasyTouchConstants.PRM_FLAG_SYSTEM_POWER) != 0 }
        }

        val zones = linkedMapOf<Int, ZoneStatus>()
        for ((key, value) in zSts) {
            val zoneId = key.toIntOrNull() ?: continue
            val arr = value as? JsonArray ?: continue
            if (arr.size < EasyTouchConstants.MIN_ZONE_ARRAY_SIZE) continue
            val nullableInts = arr.map { it.asIntOrNull() }
            val rawOutside = nullableInts[EasyTouchConstants.IDX_OUTSIDE_TEMP]
            val rawInside = nullableInts[EasyTouchConstants.IDX_INSIDE_TEMP]
            val insideValid = EasyTouchConstants.isValidTempF(rawInside)
            val rawFault = nullableInts[EasyTouchConstants.IDX_FAULT] ?: 0
            val effectiveFault = if (!insideValid && rawFault == 0) {
                FaultCode.BAD_INDOOR_SENSOR.code
            } else {
                rawFault
            }
            val effectiveInside = if (insideValid) {
                rawInside!!
            } else {
                // Keep invalid sentinel (e.g. 255) instead of coercing null/bad indoor reading to 0°F
                rawInside?.takeIf { !EasyTouchConstants.isValidTempF(it) } ?: 255
            }
            zones[zoneId] = ZoneStatus(
                zoneId = zoneId,
                autoHeatSp = nullableInts[EasyTouchConstants.IDX_AUTO_HEAT_SP] ?: 0,
                autoCoolSp = nullableInts[EasyTouchConstants.IDX_AUTO_COOL_SP] ?: 0,
                coolSp = nullableInts[EasyTouchConstants.IDX_COOL_SP] ?: 0,
                heatSp = nullableInts[EasyTouchConstants.IDX_HEAT_SP] ?: 0,
                drySp = nullableInts[EasyTouchConstants.IDX_DRY_SP] ?: 0,
                humiditySp = nullableInts[EasyTouchConstants.IDX_HUMIDITY_SP] ?: 0,
                fanOnlyRaw = nullableInts[EasyTouchConstants.IDX_FAN_FAN_ONLY] ?: 0,
                coolFanRaw = nullableInts[EasyTouchConstants.IDX_FAN_COOL] ?: 0,
                eleFanRaw = nullableInts[EasyTouchConstants.IDX_FAN_ELECTRIC] ?: 0,
                autoFanRaw = nullableInts[EasyTouchConstants.IDX_FAN_AUTO] ?: 0,
                modeNum = nullableInts[EasyTouchConstants.IDX_MODE] ?: 0,
                gasFanRaw = nullableInts[EasyTouchConstants.IDX_FAN_GAS] ?: 0,
                insideTempF = effectiveInside,
                outsideTempF = rawOutside?.takeIf { EasyTouchConstants.isValidTempF(it) },
                faultCode = effectiveFault,
                activityRaw = nullableInts[EasyTouchConstants.IDX_ACTIVITY] ?: 0,
            )
        }

        if (zones.isEmpty()) return null

        val flags = prmFlags ?: 0
        return ThermostatStatus(
            serial = serial,
            firmwareRev = rev,
            modelPrefix = prefix,
            displayedZone = displayedZone,
            prmFlags = prmFlags,
            systemPower = systemPower,
            wifiConnected = (flags and EasyTouchConstants.PRM_FLAG_WIFI_CONNECTED) != 0,
            cloudConnected = (flags and EasyTouchConstants.PRM_FLAG_CLOUD_CONNECTED) != 0,
            pushEnabled = (flags and EasyTouchConstants.PRM_FLAG_PUSH_ENABLED) != 0,
            scheduleEnabled = (flags and EasyTouchConstants.PRM_FLAG_SCHEDULE_ENABLED) != 0,
            awayMode = (flags and EasyTouchConstants.PRM_FLAG_AWAY_MODE) != 0,
            supportsAway = obj.containsKey("hA"),
            weatherTempF = weatherTemp,
            faceplateTempF = faceplateTemp,
            alertUpperF = obj["alertUL"].asIntOrNull(),
            alertLowerF = obj["alertLL"].asIntOrNull(),
            zones = zones,
            receivedAtMs = receivedAtMs,
        )
    }

    fun parseZoneConfig(raw: String, expectedZone: Int? = null): ZoneConfig? {
        val obj = parseJsonObject(raw) ?: return null
        if (obj["RT"].asStringOrNull() != "Config" && !obj.containsKey("CFG")) {
            return null
        }
        val cfgElem: JsonElement = obj["CFG"] ?: return null
        val cfg: JsonObject = when (cfgElem) {
            is JsonObject -> cfgElem
            is JsonPrimitive -> {
                val inner = cfgElem.contentOrNull ?: return null
                parseJsonObject(inner) ?: return null
            }
            else -> return null
        }

        val zoneId = cfg["Zone"].asIntOrNull() ?: expectedZone ?: return null
        if (expectedZone != null && zoneId != expectedZone) return null

        val modes = linkedSetOf<Int>()
        val mav = cfg["MAV"].asIntOrNull()
        if (mav != null && mav > 0) {
            for (bit in 0 until 16) {
                if ((mav and (1 shl bit)) != 0) modes += bit
            }
        }
        // Some firmware/captures expose MA as explicit mode list instead of/alongside MAV
        val ma = cfg["MA"] as? JsonArray
        if (modes.isEmpty() && ma != null) {
            for (elem in ma) {
                elem.asIntOrNull()?.let { if (it in 0..16) modes += it }
            }
        }
        if (modes.isNotEmpty()) {
            modes += EasyTouchMode.OFF.code
        }

        // Preserve positional indices in SPL
        val spl = (cfg["SPL"] as? JsonArray)?.map { it.asIntOrNull() }
        val s0 = spl?.getOrNull(0)
        val s1 = spl?.getOrNull(1)
        val s2 = spl?.getOrNull(2)
        val s3 = spl?.getOrNull(3)
        val (minCool, maxCool, minHeat, maxHeat) = if (
            s0 != null && s1 != null && s2 != null && s3 != null && s0 < s1 && s2 < s3
        ) {
            listOf(s0, s1, s2, s3)
        } else {
            listOf(
                EasyTouchConstants.DEFAULT_MIN_COOL_F,
                EasyTouchConstants.DEFAULT_MAX_COOL_F,
                EasyTouchConstants.DEFAULT_MIN_HEAT_F,
                EasyTouchConstants.DEFAULT_MAX_HEAT_F,
            )
        }

        // Preserve positional indices in FA (mode index -> capability byte)
        val fa = (cfg["FA"] as? JsonArray)?.map { it.asIntOrNull() ?: 0 }.orEmpty()
        val rawMap = cfg.mapValues { (_, v) -> v.toString() }

        return ZoneConfig(
            zoneId = zoneId,
            availableModes = modes,
            minCoolF = minCool,
            maxCoolF = maxCool,
            minHeatF = minHeat,
            maxHeatF = maxHeat,
            fanCapabilities = fa,
            rawMavMask = mav,
            rawFields = rawMap,
        )
    }

    fun parseExtraData(
        raw: String,
        modelPrefix: String,
        receivedAtMs: Long = System.currentTimeMillis(),
    ): ExtraData? {
        val obj = parseJsonObject(raw) ?: return null
        if (obj["RT"].asStringOrNull() != "ExtraData") return null

        val zoneId = obj["Zone"].asIntOrNull() ?: 0
        val ss = obj["SS"].asIntOrNull() ?: 0
        val osBits = obj["OS"].asIntOrNull() ?: 0

        fun tempField(key: String, zeroInvalid: Boolean = false, atwood: Boolean = false): Int? {
            val v = obj[key].asIntOrNull() ?: return null
            if (v == 255) return null
            if (zeroInvalid && v == 0) return null
            if (atwood && v >= 200) return null
            return v.takeIf { EasyTouchConstants.isValidTempF(it) }
        }

        var outsideAir: Int? = null
        var insideCoil: Int? = null
        var outsideCoil: Int? = null
        var faceplate: Int? = null
        var roomSensor: Int? = null
        var vdc: Double? = null
        val flags = linkedMapOf<String, Boolean>()

        when (modelPrefix) {
            "347" -> {
                outsideAir = tempField("OAT")
                insideCoil = tempField("InCoil")
                outsideCoil = tempField("OutCoil")
                obj["VDC"].asIntOrNull()?.let { rawVdc ->
                    val volts = rawVdc / 100.0
                    if (volts in 8.0..20.0) vdc = volts
                }
                flags["Remote Sensor"] = (ss and 0x02) != 0
            }
            "350" -> {
                outsideAir = tempField("OAT", zeroInvalid = true)
                flags["Defrost"] = (ss and 0x01) != 0
                flags["Remote Sensor"] = (ss and 0x02) != 0
                flags["EH Override Available"] = (ss and 0x04) != 0
                flags["EH Override Active"] = (ss and 0x08) != 0
                flags["EH Lockout"] = (ss and 0x10) != 0
                flags["Cycle Delay"] = ((obj["Output"].asIntOrNull() ?: 0) and 0x20) != 0
            }
            "351" -> {
                insideCoil = tempField("FS", zeroInvalid = true)
                outsideAir = tempField("OAT", zeroInvalid = true)
                flags["Remote Sensor"] = (ss and 0x200) != 0
                flags["Gas Override Enabled"] = ((obj["GCE"].asIntOrNull() ?: 0) and 0x01) != 0
                flags["Gas Override Active"] = (ss and 0x01) != 0
                flags["Defrost / Gas Lockout"] = (ss and 0x02) != 0
            }
            "352", "359" -> {
                flags["Active"] = (osBits and 0x01) != 0
                flags["Cooling"] = (osBits and 0x02) != 0
                flags["Heating"] = (osBits and 0x04) != 0
                flags["Gas Assist"] = (osBits and 0x08) != 0
                flags["EH Lockout"] = (osBits and 0x10) != 0
                flags["Start Delay"] = (osBits and 0x40) != 0
                flags["Remote Sensor"] = (ss and 0x10) == 0
                flags["Gas Assist Enabled"] = (ss and 0x20) != 0
            }
            "354", "355" -> {
                flags["Remote Sensor"] = (ss and 0x200) == 0
                flags["Gas Relay On"] = (ss and 0x10) != 0
                flags["Gas Lockout"] = (ss and 0x08) != 0
                flags["Gas Assist Enabled"] = (ss and 0x04) != 0
                flags["High Heat Available"] = (ss and 0x01) != 0
                flags["High Heat Active"] = (ss and 0x01) != 0 && (ss and 0x80) != 0
            }
            "356" -> {
                flags["Remote Sensor"] = (ss and 0x10) == 0
                flags["EH Active"] = (ss and 0x01) != 0
                flags["EH Lockout"] = (ss and 0x02) != 0
                flags["EH Disabled"] = (ss and 0x04) != 0
                flags["Active"] = (osBits and 0x01) != 0
                flags["Cooling"] = (osBits and 0x02) != 0
                flags["Heating"] = (osBits and 0x04) != 0
                flags["Start Delay"] = (osBits and 0x40) != 0
            }
            "358" -> {
                flags["Remote Sensor"] = (obj["useFPS"].asIntOrNull() ?: 0) == 0
                faceplate = tempField("fPlate", atwood = true)
                roomSensor = tempField("RMSen", atwood = true)
                insideCoil = tempField("InCoil", atwood = true)
                outsideCoil = tempField("OutCoil", atwood = true)
                outsideAir = tempField("OAT", atwood = true)
            }
        }

        val rawFields = obj
            .filterKeys { it !in setOf("Type", "RT", "Zone") }
            .mapValues { (_, v) -> v.toString() }

        return ExtraData(
            zoneId = zoneId,
            modelPrefix = modelPrefix,
            outsideAirF = outsideAir,
            insideCoilF = insideCoil,
            outsideCoilF = outsideCoil,
            faceplateF = faceplate,
            roomSensorF = roomSensor,
            supplyVolts = vdc,
            flags = flags,
            rawFields = rawFields,
            receivedAtMs = receivedAtMs,
        )
    }

    fun parseScheduleDay(raw: String): ScheduleDay? {
        val obj = parseJsonObject(raw) ?: return null
        if (obj["RT"].asStringOrNull() != "Schedule") return null
        val day = obj["DAY"].asIntOrNull() ?: return null
        val evntObj = obj["EVNT"] as? JsonObject ?: return ScheduleDay(day, emptyList())

        val events = mutableListOf<ScheduleEvent>()
        val sortedKeys = evntObj.keys.sortedBy { it.toIntOrNull() ?: Int.MAX_VALUE }
        for (k in sortedKeys) {
            val arr = evntObj[k] as? JsonArray ?: continue
            // Preserve positional indices in EVNT 5-int tuples
            val ints = arr.map { it.asIntOrNull() }
            val i0 = ints.getOrNull(0)
            val i1 = ints.getOrNull(1)
            val i2 = ints.getOrNull(2)
            val i3 = ints.getOrNull(3)
            val i4 = ints.getOrNull(4)
            if (i0 != null && i1 != null && i2 != null && i3 != null && i4 != null) {
                events += ScheduleEvent.fromFiveInts(i0, i1, i2, i3, i4)
            }
        }
        return ScheduleDay(dayIndex = day, events = events)
    }

    fun parseSsidScan(raw: String): WifiScanState? {
        val obj = parseJsonObject(raw) ?: return null
        if (obj["RT"].asStringOrNull() != "SSID") return null
        val statusText = obj["Status"].asStringOrNull()
            ?: obj["State"].asStringOrNull()
        if (statusText == "START" || statusText == "RUNNING") {
            return WifiScanState(inProgress = true, ssids = emptyList())
        }
        val entries = obj["entries"] as? JsonObject
        val ssidArray = entries?.get("SSIDs") as? JsonArray
            ?: obj["SSIDs"] as? JsonArray
        val ssids = ssidArray
            ?.mapNotNull { it.asStringOrNull()?.takeIf { s -> s.isNotBlank() } }
            ?.distinct()
            .orEmpty()
        val inProgress = ssids.isEmpty() && obj["count"] == null
        return WifiScanState(inProgress = inProgress, ssids = ssids)
    }
}
