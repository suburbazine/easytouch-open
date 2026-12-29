package dev.easytouch.rv.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EasyTouchCodecTest {

    @Test
    fun `parses real EasyTouch 350 sparse multi-zone status fixture`() {
        // Real captured 350-series status: physical zones 1 (key "0") and 3 (key "2"), no zone 1
        val raw = """
            {
              "Type": "Response",
              "RT": "Status",
              "REV": "1.0.7.0",
              "SN": "350000002",
              "PRM": [0, 15, 55, 80],
              "Z_sts": {
                "0": [70, 72, 69, 72, 72, 45, 0, 66, 128, 128, 10, 0, 69, 49, 0, 37],
                "2": [65, 70, 71, 72, 72, 45, 1, 66, 128, 128, 10, 0, 68, 50, 0, 0]
              },
              "alertUL": 100,
              "alertLL": 40
            }
        """.trimIndent()

        val status = EasyTouchCodec.parseStatus(raw, receivedAtMs = 123456L)
        assertNotNull(status)
        status!!

        assertEquals("350000002", status.serial)
        assertEquals("350", status.modelPrefix)
        assertEquals("1.0.7.0", status.firmwareRev)
        assertEquals(listOf(0, 2), status.sortedZoneIds)
        assertEquals(true, status.systemPower)
        assertTrue(status.wifiConnected)
        assertTrue(status.cloudConnected)
        assertTrue(status.pushEnabled)
        assertEquals(55, status.weatherTempF)
        assertEquals(80, status.faceplateTempF)
        assertEquals(100, status.alertUpperF)
        assertEquals(40, status.alertLowerF)

        val z0 = status.zones[0]!!
        assertEquals(69, z0.insideTempF)
        assertEquals(49, z0.outsideTempF)
        assertEquals(70, z0.autoHeatSp)
        assertEquals(72, z0.autoCoolSp)
        assertEquals(EasyTouchMode.AUTO_HEAT_PUMP, z0.mode)
        assertEquals(HvacActiveState.HEATING, z0.activeState(status.systemPower))
        assertEquals(66, z0.coolFanRaw)

        val z2 = status.zones[2]!!
        assertEquals(68, z2.insideTempF)
        assertEquals(HvacActiveState.STANDBY, z2.activeState(status.systemPower))
    }

    @Test
    fun `parses BB01 PWR Off override and cycle delay activity code 97`() {
        val raw = """
            {
              "SN": "350000002",
              "PWR": "Off",
              "PRM": [0, 15, 55, 72],
              "Z_sts": {
                "0": [70, 72, 69, 72, 72, 45, 0, 66, 128, 128, 2, 0, 70, 255, 0, 97]
              }
            }
        """.trimIndent()

        val status = EasyTouchCodec.parseStatus(raw)!!
        assertEquals(false, status.systemPower)
        val z0 = status.zones[0]!!
        assertNull(z0.outsideTempF) // 255 is invalid sentinel
        assertEquals(HvacActiveState.OFF, z0.activeState(status.systemPower))
        assertEquals(HvacActiveState.CYCLE_DELAY, z0.activeState(true))
    }

    @Test
    fun `parses both stringified and nested Get Config payloads`() {
        val stringified = """
            {"Type":"Response","RT":"Config","CFG":"{\"Zone\":0,\"MAV\":2103,\"SPL\":[60,90,55,88],\"FA\":[0,34,226,0,226,226,0,0,0,0,226,226]}"}
        """.trimIndent()

        val cfg1 = EasyTouchCodec.parseZoneConfig(stringified, expectedZone = 0)
        assertNotNull(cfg1)
        cfg1!!
        assertTrue(cfg1.isValid)
        assertEquals(60, cfg1.minCoolF)
        assertEquals(90, cfg1.maxCoolF)
        assertEquals(55, cfg1.minHeatF)
        assertEquals(88, cfg1.maxHeatF)
        assertTrue(cfg1.supportsCategory(ModeCategory.COOL))
        assertTrue(cfg1.supportsCategory(ModeCategory.HEAT))
        assertTrue(cfg1.supportsCategory(ModeCategory.AUTO))
        assertFalse(cfg1.supportsCategory(ModeCategory.DRY)) // bit 6 not in 2103 (0x837 = bits 0,1,2,4,5,11)

        // Nested object variant + unused zone
        val unused = """{"Type":"Response","RT":"Config","CFG":{"Zone":1}}"""
        val cfgUnused = EasyTouchCodec.parseZoneConfig(unused, expectedZone = 1)
        assertNotNull(cfgUnused)
        assertFalse(cfgUnused!!.isValid)
    }

    @Test
    fun `fan capability decoding and write masking match EasyTouch spec`() {
        // 0xE3 = 0x80 (Full Auto) | 0x40 (Cycled) | 0x20 (Off) | 3 (3-speed Low/Med/High)
        val opts3 = FanEncoding.availableOptions(0xE3)
        assertEquals(
            listOf("Auto", "Cycled Low", "Cycled Medium", "Cycled High", "Low", "Medium", "High", "Off"),
            opts3.map { it.label }
        )
        assertEquals(0x80, opts3[0].rawValue)
        assertEquals(0x42, opts3[2].rawValue) // 66 = Cycled Medium

        // Fixed speed bit 0x10 locks options to max speed only
        val fixed = FanEncoding.availableOptions(0x12)
        assertEquals(1, fixed.size)
        assertEquals(2, fixed[0].rawValue)

        // Masking strips 0x10 and 0x20 before writing
        assertEquals(0xC2, FanEncoding.sanitizeForWrite(0xF2))
        // Mode 5 (Heat Pump) uses eleFan (index 8) on all models including EasyTouch 350
        assertEquals("eleFan", FanEncoding.fanChangeKeyForMode(5, modelPrefix = "350"))
        assertEquals("eleFan", FanEncoding.fanChangeKeyForMode(5, modelPrefix = "352"))
        assertEquals("autoFan", FanEncoding.fanChangeKeyForMode(11, modelPrefix = "350"))
        assertEquals("gasFan", FanEncoding.fanChangeKeyForMode(3, modelPrefix = "350"))
        assertEquals("gasFan", FanEncoding.fanChangeKeyForMode(4, modelPrefix = "350"))

        // Auto Furnace (11) syncs gasFan for speeds permitted by FA[4]=99 (0x63: Cycled/Manual/Off, no Full Auto)
        val cfg350 = ZoneConfig(
            zoneId = 0,
            availableModes = setOf(0, 1, 2, 4, 5, 10, 11),
            fanCapabilities = listOf(16, 35, 195, 99, 99, 195, 17, 195, 195, 195, 195, 195),
        )
        assertEquals(
            mapOf("autoFan" to 67, "gasFan" to 67),
            FanEncoding.buildFanChanges(11, cfg350, "350", 67),
        )
        // Full Auto (128) is NOT permitted by FA[4]=99, so only autoFan is written
        assertEquals(
            mapOf("autoFan" to 128),
            FanEncoding.buildFanChanges(11, cfg350, "350", 128),
        )
        // Auto Heat Pump (10) syncs eleFan alongside autoFan
        assertEquals(
            mapOf("autoFan" to 66, "eleFan" to 66),
            FanEncoding.buildFanChanges(10, cfg350, "350", 66),
        )
    }

    @Test
    fun `builds Change JSON cleanly with fan masking and without accidental global power off`() {
        val zoneOff = EasyTouchCodec.buildChange(zone = 2, changes = mapOf("mode" to 0))
        assertTrue(zoneOff.contains("\"zone\":2"))
        assertTrue(zoneOff.contains("\"mode\":0"))
        assertFalse(zoneOff.contains("\"power\""))

        val fanMasked = EasyTouchCodec.buildChange(zone = 0, changes = mapOf("coolFan" to 0xF2))
        assertTrue(fanMasked.contains("\"coolFan\":194")) // 0xC2 = 194

        val wifi = EasyTouchCodec.buildWifiProvision("CampgroundWiFi", "secret123")
        assertFalse(wifi.contains("\"zone\""))
        assertTrue(wifi.contains("\"SSID\":\"CampgroundWiFi\""))
    }

    @Test
    fun `parses model-specific ExtraData diagnostics`() {
        val ge347 = """{"Type":"Response","RT":"ExtraData","Zone":0,"OAT":78,"InCoil":44,"OutCoil":108,"VDC":1342,"SS":2}"""
        val ed = EasyTouchCodec.parseExtraData(ge347, modelPrefix = "347")!!
        assertEquals(78, ed.outsideAirF)
        assertEquals(44, ed.insideCoilF)
        assertEquals(108, ed.outsideCoilF)
        assertEquals(13.42, ed.supplyVolts!!, 0.001)
        assertEquals(true, ed.flags["Remote Sensor"])

        val dom350 = """{"Type":"Response","RT":"ExtraData","Zone":0,"OAT":0,"SS":17,"Output":32}"""
        val ed350 = EasyTouchCodec.parseExtraData(dom350, modelPrefix = "350")!!
        assertNull(ed350.outsideAirF) // 0 invalid on 350
        assertEquals(true, ed350.flags["Defrost"])
        assertEquals(true, ed350.flags["EH Lockout"])
        assertEquals(true, ed350.flags["Cycle Delay"])
    }

    @Test
    fun `round trips packed 5-int schedule events`() {
        val original = ScheduleEvent(
            enabled = true,
            hour = 7,
            minute = 30,
            heatSp = 68,
            coolSp = 74,
            modeNum = 11,
            zoneMask = 0b0101,
            fanRaw = 0x80,
        )
        val decoded = ScheduleEvent.fromFiveInts(
            original.packedTime(),
            original.heatSp,
            original.coolSp,
            original.packedModeZones(),
            original.fanRaw,
        )
        assertEquals(original, decoded)
    }

    @Test
    fun `preserves positional indices on malformed arrays, flags invalid indoor temp, and handles case-insensitive PWR`() {
        // Non-primitive / null entries in PRM and Z_sts must not throw or shift positional indices!
        val raw = """
            {
              "SN": "350000009",
              "PWR": "off",
              "PRM": [0, null, 64, 71],
              "Z_sts": {
                "0": [68, 74, 72, 68, 72, 50, 0, 128, 128, 128, 2, 0, 255, 64, 0, 32]
              }
            }
        """.trimIndent()
        val st = EasyTouchCodec.parseStatus(raw)!!
        assertEquals(false, st.systemPower)
        assertNull(st.prmFlags)
        // Positional index 2 and 3 preserved despite PRM[1] == null!
        assertEquals(64, st.weatherTempF)
        assertEquals(71, st.faceplateTempF)

        val z0 = st.zones[0]!!
        assertFalse(z0.hasValidInsideTemp)
        assertEquals(FaultCode.BAD_INDOOR_SENSOR.code, z0.faultCode)

        // Positional index preservation in FA / SPL when null/object elements appear
        val cfgRaw = """
            {"Type":"Response","RT":"Config","CFG":{"Zone":0,"MAV":2103,"SPL":[60,90,null,88],"FA":[0,null,226,{},99]}}
        """.trimIndent()
        val cfg = EasyTouchCodec.parseZoneConfig(cfgRaw, expectedZone = 0)!!
        // SPL had null at index 2 -> falls back to safe defaults rather than shifting 88 into minHeat!
        assertEquals(EasyTouchConstants.DEFAULT_MIN_HEAT_F, cfg.minHeatF)
        // FA[2] stays 226 and FA[4] stays 99!
        assertEquals(226, cfg.fanCapabilities[2])
        assertEquals(0, cfg.fanCapabilities[3])
        assertEquals(99, cfg.fanCapabilities[4])

        // buildScheduleToggle omits clockFlags when null, includes updated bit when provided
        val toggleNoFlags = EasyTouchCodec.buildScheduleToggle(true)
        assertTrue(toggleNoFlags.contains("\"Schedule\":1"))
        assertFalse(toggleNoFlags.contains("clockFlags"))

        val toggleWithFlags = EasyTouchCodec.buildScheduleToggle(true, currentClockFlags = 0x05)
        assertTrue(toggleWithFlags.contains("\"clockFlags\":7"))

        // buildSetSchedule enforces coolSp >= heatSp + 2 deadband
        val schedJson = EasyTouchCodec.buildSetSchedule(
            dayIndex = 1,
            events = listOf(ScheduleEvent(true, 8, 0, heatSp = 74, coolSp = 72, modeNum = 11, zoneMask = 1, fanRaw = 0x80)),
        )
        assertTrue("Expected clamped coolSp >= 76 in $schedJson", schedJson.contains("[32,74,76,27,128]"))

        // FanEncoding: mode 13 (GAS_HEAT) maps to gasFan, and mode 8 (AUTO) syncs gasFan in buildFanChanges
        assertEquals("gasFan", FanEncoding.fanChangeKeyForMode(EasyTouchMode.GAS_HEAT.code))
        val zGas = z0.copy(modeNum = EasyTouchMode.GAS_HEAT.code, gasFanRaw = 65)
        assertEquals(65, FanEncoding.fanStatusValueForMode(zGas))
        val autoCfg = ZoneConfig(
            zoneId = 0,
            availableModes = setOf(0, 1, 2, 3, 8),
            fanCapabilities = listOf(0, 35, 195, 99, 0, 0, 0, 0, 195),
        )
        assertEquals(
            mapOf("autoFan" to 65, "gasFan" to 65),
            FanEncoding.buildFanChanges(EasyTouchMode.AUTO.code, autoCfg, "350", 65),
        )
    }
}
