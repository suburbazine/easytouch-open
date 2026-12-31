package dev.easytouch.rv.sensors

import dev.easytouch.rv.protocol.EasyTouchCodec
import dev.easytouch.rv.protocol.EasyTouchMode
import dev.easytouch.rv.protocol.ZoneConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SensorAutomationControllerTest {

    private val easyTouch350Config = ZoneConfig(
        zoneId = 0,
        availableModes = setOf(0, 1, 2, 4, 5, 10, 11),
        minCoolF = 55,
        maxCoolF = 90,
        minHeatF = 40,
        maxHeatF = 90,
        fanCapabilities = listOf(16, 35, 195, 99, 99, 195, 17, 195, 195, 195, 195, 195),
    )

    private val aranet4Sensor = AssignedBtSensor(
        mac = "AA:BB:CC:DD:EE:01",
        customName = "Aranet4 Living",
        brand = SensorBrand.ARANET4,
        role = SensorRole.MONITOR_ONLY,
        zoneId = null,
    )

    private val aranetRadonSensor = AssignedBtSensor(
        mac = "AA:BB:CC:DD:EE:02",
        customName = "AranetRn+ Front",
        brand = SensorBrand.ARANET_RADON,
        role = SensorRole.ZONE_CONTROL,
        zoneId = 0,
    )

    @Test
    fun `CO2 mitigation variably ramps continuous AC fan Low to Med to High and restores prior fan on clear`() {
        var now = 10_000_000L
        val ctrl = SensorAutomationController(clockMs = { now })
        val rule = SensorAutomationPresets.co2MitigationFan(warningPpm = 1200, id = "co2_rule")
        // Start=850, High=1200, Clear=750, StepDownDwell=90s, MinRun=60s

        // Z0 in AUTO_FURNACE (11) with Cycled Low (65) on autoFan & gasFan; Z2 is OFF (0)
        var status = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,12,59,68],"Z_sts":{"0":[60,67,66,62,72,45,0,67,67,65,11,65,67,43,0,0],"2":[60,67,62,60,72,45,0,128,128,67,0,65,62,42,0,0]}}""",
        )!!
        val configs = mapOf(0 to easyTouch350Config, 2 to easyTouch350Config.copy(zoneId = 2))

        fun reading(co2: Int) = mapOf(
            aranet4Sensor.mac to BtSensorReading(
                mac = aranet4Sensor.mac,
                advertisedName = "Aranet4",
                brand = SensorBrand.ARANET4,
                tempF = 68.0,
                humidityPercent = 45.0,
                co2Ppm = co2,
                batteryPercent = 95,
                rssi = -60,
                timestampMs = now,
            ),
        )

        // 1. Below threshold (780 ppm): Monitoring, no commands sent
        val outMonitor = ctrl.evaluate(
            status = status, zoneConfigs = configs, modelPrefix = "350",
            rules = listOf(rule), assignedSensors = listOf(aranet4Sensor), readingsByMac = reading(780),
        )
        assertEquals(AutomationRuleState.MONITORING, outMonitor.ruleStatuses.single().state)
        assertTrue(outMonitor.changesByZone.isEmpty())

        // 2. Climbs to 900 ppm (above 850 start, < 35% of span) -> Low continuous fan (1)
        // Z0 stays in AUTO_FURNACE (11) with autoFan=1 & gasFan=1; Z2 wakes from OFF into FAN_ONLY (mode=1, fanOnly=1)!
        now += 30_000L
        val outLow = ctrl.evaluate(
            status = status, zoneConfigs = configs, modelPrefix = "350",
            rules = listOf(rule), assignedSensors = listOf(aranet4Sensor), readingsByMac = reading(900),
        )
        assertEquals(AutomationRuleState.ACTIVE, outLow.ruleStatuses.single().state)
        assertEquals("Low", outLow.ruleStatuses.single().activeFanLabel)
        assertEquals(1, outLow.changesByZone[0]?.get("autoFan"))
        assertEquals(1, outLow.changesByZone[0]?.get("gasFan"))
        assertFalse("Z0 must stay in AUTO_FURNACE rather than switching mode", outLow.changesByZone[0]!!.containsKey("mode"))
        assertEquals(EasyTouchMode.FAN_ONLY.code, outLow.changesByZone[2]?.get("mode"))
        assertEquals(1, outLow.changesByZone[2]?.get("fanOnly"))
        assertTrue(outLow.zoneLocks[0]?.ownsFan == true)
        assertFalse(outLow.zoneLocks[0]?.ownsMode == true)
        assertTrue(outLow.zoneLocks[2]?.ownsMode == true)

        // Simulate thermostat acknowledging Low fan
        status = status.copy(
            zones = mapOf(
                0 to status.zones[0]!!.copy(autoFanRaw = 1, gasFanRaw = 1),
                2 to status.zones[2]!!.copy(modeNum = EasyTouchMode.FAN_ONLY.code, fanOnlyRaw = 1),
            ),
        )

        // 3. Climbs to 1020 ppm (~49% of 850..1200 span) -> steps UP immediately to Medium (2)
        now += 20_000L
        val outMed = ctrl.evaluate(
            status = status, zoneConfigs = configs, modelPrefix = "350",
            rules = listOf(rule), assignedSensors = listOf(aranet4Sensor), readingsByMac = reading(1020),
        )
        assertEquals("Medium", outMed.ruleStatuses.single().activeFanLabel)
        assertEquals(2, outMed.changesByZone[0]?.get("autoFan"))
        assertEquals(2, outMed.changesByZone[2]?.get("fanOnly"))

        status = status.copy(
            zones = mapOf(
                0 to status.zones[0]!!.copy(autoFanRaw = 2, gasFanRaw = 2),
                2 to status.zones[2]!!.copy(modeNum = EasyTouchMode.FAN_ONLY.code, fanOnlyRaw = 2),
            ),
        )

        // 4. Climbs to 1180 ppm (approaching 1200 ppm warning, >= 75% span) -> steps UP to High (3)
        now += 20_000L
        val outHigh = ctrl.evaluate(
            status = status, zoneConfigs = configs, modelPrefix = "350",
            rules = listOf(rule), assignedSensors = listOf(aranet4Sensor), readingsByMac = reading(1180),
        )
        assertEquals("High", outHigh.ruleStatuses.single().activeFanLabel)
        assertEquals(3, outHigh.changesByZone[0]?.get("autoFan"))
        assertEquals(3, outHigh.changesByZone[2]?.get("fanOnly"))

        status = status.copy(
            zones = mapOf(
                0 to status.zones[0]!!.copy(autoFanRaw = 3, gasFanRaw = 3),
                2 to status.zones[2]!!.copy(modeNum = EasyTouchMode.FAN_ONLY.code, fanOnlyRaw = 3),
            ),
        )

        // 5. Dips slightly to 1040 ppm only 30s later (< 90s step-down dwell) -> MUST hold High (anti-hunt!)
        now += 30_000L
        val outHoldHigh = ctrl.evaluate(
            status = status, zoneConfigs = configs, modelPrefix = "350",
            rules = listOf(rule), assignedSensors = listOf(aranet4Sensor), readingsByMac = reading(1040),
        )
        assertEquals("High", outHoldHigh.ruleStatuses.single().activeFanLabel)
        assertTrue(outHoldHigh.changesByZone.isEmpty())

        // 6. After 95s dwell at 1040 ppm (well below 1112.5 - margin) -> steps DOWN cleanly to Medium (2)
        now += 65_000L
        val outStepDown = ctrl.evaluate(
            status = status, zoneConfigs = configs, modelPrefix = "350",
            rules = listOf(rule), assignedSensors = listOf(aranet4Sensor), readingsByMac = reading(1040),
        )
        assertEquals("Medium", outStepDown.ruleStatuses.single().activeFanLabel)
        assertEquals(2, outStepDown.changesByZone[0]?.get("autoFan"))
        assertEquals(2, outStepDown.changesByZone[2]?.get("fanOnly"))

        status = status.copy(
            zones = mapOf(
                0 to status.zones[0]!!.copy(autoFanRaw = 2, gasFanRaw = 2),
                2 to status.zones[2]!!.copy(modeNum = EasyTouchMode.FAN_ONLY.code, fanOnlyRaw = 2),
            ),
        )

        // 7. Clears to 740 ppm (<= 750 clear threshold) -> cleanly restores Z0 to Cycled Low (65) and Z2 back to OFF (0)!
        now += 30_000L
        val outClear = ctrl.evaluate(
            status = status, zoneConfigs = configs, modelPrefix = "350",
            rules = listOf(rule), assignedSensors = listOf(aranet4Sensor), readingsByMac = reading(740),
        )
        assertEquals(AutomationRuleState.MONITORING, outClear.ruleStatuses.single().state)
        assertEquals(65, outClear.changesByZone[0]?.get("autoFan"))
        assertEquals(65, outClear.changesByZone[0]?.get("gasFan"))
        assertEquals(EasyTouchMode.OFF.code, outClear.changesByZone[2]?.get("mode"))
        assertTrue(outClear.zoneLocks.isEmpty())
    }

    @Test
    fun `multi-rule arbitration picks highest fan speed and dehumidify falls back to Cool Low when Dry unavailable`() {
        var now = 20_000_000L
        val ctrl = SensorAutomationController(clockMs = { now })
        val co2Rule = SensorAutomationPresets.co2MitigationFan(warningPpm = 1200, targetZoneIds = listOf(0), id = "co2")
        val radonRule = SensorAutomationPresets.radonVentilationFan(warningBqM3 = 100, criticalBqM3 = 148, targetZoneIds = listOf(0), id = "radon")
        val humRule = SensorAutomationPresets.humidityDehumidify(startRh = 70.0, targetZoneIds = listOf(0), id = "hum")

        val status = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,12,59,68],"Z_sts":{"0":[60,67,66,62,72,45,0,128,128,65,11,65,67,43,0,0]}}""",
        )!!
        val configs = mapOf(0 to easyTouch350Config) // NOTE: mode 6 (DRY) NOT in availableModes

        val readings = mapOf(
            aranet4Sensor.mac to BtSensorReading(
                mac = aranet4Sensor.mac, advertisedName = "Aranet4", brand = SensorBrand.ARANET4,
                tempF = 72.0, humidityPercent = 55.0, co2Ppm = 880, // Low CO2 demand (speed 1)
                batteryPercent = 90, rssi = -60, timestampMs = now,
            ),
            aranetRadonSensor.mac to BtSensorReading(
                mac = aranetRadonSensor.mac, advertisedName = "AranetRn+", brand = SensorBrand.ARANET_RADON,
                tempF = 72.0, humidityPercent = 55.0, radonBqM3 = 155, // High Radon demand (speed 3!)
                batteryPercent = 90, rssi = -60, timestampMs = now,
            ),
        )

        // 1. Both CO2 (Low=1) and Radon (High=3) active -> highest speed (3) wins!
        val outMax = ctrl.evaluate(
            status = status, zoneConfigs = configs, modelPrefix = "350",
            rules = listOf(co2Rule, radonRule),
            assignedSensors = listOf(aranet4Sensor, aranetRadonSensor),
            readingsByMac = readings,
        )
        assertEquals(3, outMax.changesByZone[0]?.get("autoFan"))

        // 2. High humidity (76% RH) triggers DEHUMIDIFY -> higher priority than VARIABLE_FAN,
        // and because EasyTouch 350 lacks DRY (mode 6), falls back cleanly to COOL (2) + Cycled Low (65)!
        now += 30_000L
        val humidReadings = readings.mapValues { (_, r) -> r.copy(humidityPercent = 76.0, timestampMs = now) }
        val outDehum = ctrl.evaluate(
            status = status, zoneConfigs = configs, modelPrefix = "350",
            rules = listOf(co2Rule, humRule),
            assignedSensors = listOf(aranet4Sensor, aranetRadonSensor),
            readingsByMac = humidReadings,
        )
        assertEquals(EasyTouchMode.COOL.code, outDehum.changesByZone[0]?.get("mode"))
        assertEquals(65, outDehum.changesByZone[0]?.get("coolFan"))
        assertTrue(outDehum.zoneLocks[0]?.ownsMode == true)
    }

    @Test
    fun `manual user override auto-snoozes conflicting rule and VirtualZoneController yields fan lock cleanly`() {
        var now = 30_000_000L
        val autoCtrl = SensorAutomationController(clockMs = { now })
        val vCtrl = VirtualZoneController(clockMs = { now })
        val rule = SensorAutomationPresets.co2MitigationFan(warningPpm = 1200, targetZoneIds = listOf(0), id = "co2")

        val status = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,15,92,72],"Z_sts":{"0":[66,74,72,68,72,50,0,128,128,128,2,0,72,92,0,35]}}""",
        )!!
        val configs = mapOf(0 to easyTouch350Config)
        val readings = mapOf(
            aranet4Sensor.mac to BtSensorReading(
                mac = aranet4Sensor.mac, advertisedName = "Aranet4", brand = SensorBrand.ARANET4,
                tempF = 77.0, humidityPercent = 55.0, co2Ppm = 1250,
                batteryPercent = 90, rssi = -60, timestampMs = now,
            ),
        )

        val autoOut = autoCtrl.evaluate(
            status = status, zoneConfigs = configs, modelPrefix = "350",
            rules = listOf(rule), assignedSensors = listOf(aranet4Sensor), readingsByMac = readings,
        )
        assertEquals(3, autoOut.changesByZone[0]?.get("coolFan"))
        val zoneLock = autoOut.zoneLocks[0]
        assertNotNull(zoneLock)
        assertTrue(zoneLock!!.ownsFan)

        // VirtualZoneController still commands cool_sp for temperature, but YIELDS coolFan to automation!
        val vCfg = ZoneVirtualControlConfig(enabled = true, targetTempF = 72, dynamicCoolingFan = true, useEffectiveTemp = false)
        val vOut = vCtrl.evaluate(
            zone = status.zones[0]!!,
            zoneConfig = easyTouch350Config,
            modelPrefix = "350",
            virtualCfg = vCfg,
            zoneReadings = listOf(readings.values.single()),
            exteriorTempF = 92.0,
            automationLock = zoneLock,
        )
        assertEquals(68, vOut.changesToSend["cool_sp"])
        assertFalse("VirtualZoneController must not fight automation for coolFan", vOut.changesToSend.containsKey("coolFan"))
        assertTrue(vOut.snapshot.summary.contains("Fan held by Automation"))

        // User manually overrides fan -> auto-snoozes rule for 15 minutes and emits no restoring write
        val snoozed = autoCtrl.notifyUserManualOverride(0, setOf("coolFan"), listOf(rule), snoozeMinutes = 15)
        assertEquals(listOf("CO₂ Mitigation Fan"), snoozed)

        now += 30_000L
        val afterSnooze = autoCtrl.evaluate(
            status = status, zoneConfigs = configs, modelPrefix = "350",
            rules = listOf(rule), assignedSensors = listOf(aranet4Sensor),
            readingsByMac = readings.mapValues { (_, r) -> r.copy(timestampMs = now) },
        )
        assertEquals(AutomationRuleState.SNOOZED, afterSnooze.ruleStatuses.single().state)
        assertTrue(afterSnooze.changesByZone.isEmpty())
    }

    @Test
    fun `sensor offline warnings calculate silence strictly from active thermostat connection time`() {
        var now = 40_000_000L
        val vCtrl = VirtualZoneController(clockMs = { now })
        val autoCtrl = SensorAutomationController(clockMs = { now })
        val vCfg = ZoneVirtualControlConfig(enabled = true, targetAutoHeatF = 60, targetAutoCoolF = 67, useEffectiveTemp = false)
        val co2Rule = SensorAutomationPresets.co2MitigationFan(warningPpm = 1200, id = "co2")
        val status = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,12,59,68],"Z_sts":{"0":[64,67,66,62,72,45,0,67,67,65,11,65,61,30,0,0]}}""",
        )!!
        val zone = status.zones[0]!!
        val staleTimeoutMs = 5 * 60_000L

        // Old cached reading from 20 minutes ago (before disconnect/reconnect)
        val staleCachedReading = BtSensorReading(
            mac = aranetRadonSensor.mac,
            advertisedName = "AranetRn+",
            brand = SensorBrand.ARANET_RADON,
            tempF = 62.0,
            humidityPercent = 45.0,
            co2Ppm = 600,
            batteryPercent = 90,
            rssi = -60,
            timestampMs = now - 20 * 60_000L,
        )

        // 1. Thermostat disconnected -> NEVER stale / NEVER triggers offline warning!
        val outDisconnected = vCtrl.evaluate(
            zone = zone, zoneConfig = easyTouch350Config, modelPrefix = "350",
            virtualCfg = vCfg, zoneReadings = listOf(staleCachedReading), exteriorTempF = null,
            staleTimeoutMs = staleTimeoutMs,
            isThermostatConnected = false,
            activeConnectionStartedAtMs = null,
        )
        assertFalse("Disconnected thermostat must never report BT sensor offline", outDisconnected.snapshot.isStale)
        assertTrue(outDisconnected.changesToSend.isEmpty())

        // 2. Thermostat just connected at connStart = now -> even 2 minutes in (past legacy 60s warmup!),
        // elapsed connection time (2m) < staleTimeoutMs (5m) -> MUST NOT fire false BT Sensor Offline warning!
        val connStart = now
        now += 2 * 60_000L
        val outEarlyConn = vCtrl.evaluate(
            zone = zone, zoneConfig = easyTouch350Config, modelPrefix = "350",
            virtualCfg = vCfg, zoneReadings = listOf(staleCachedReading), exteriorTempF = null,
            staleTimeoutMs = staleTimeoutMs,
            isThermostatConnected = true,
            activeConnectionStartedAtMs = connStart,
        )
        assertFalse("2 min after connecting must NOT trigger 5-min sensor offline warning", outEarlyConn.snapshot.isStale)
        assertEquals(VirtualDemandState.INACTIVE, outEarlyConn.snapshot.demandState)
        assertTrue(outEarlyConn.changesToSend.isEmpty())

        val autoEarlyConn = autoCtrl.evaluate(
            status = status, zoneConfigs = mapOf(0 to easyTouch350Config), modelPrefix = "350",
            rules = listOf(co2Rule), assignedSensors = listOf(aranetRadonSensor),
            readingsByMac = mapOf(aranetRadonSensor.mac to staleCachedReading),
            staleTimeoutMs = staleTimeoutMs,
            isThermostatConnected = true,
            activeConnectionStartedAtMs = connStart,
        )
        assertEquals(AutomationRuleState.WARMING_UP, autoEarlyConn.ruleStatuses.single().state)

        // 3. Full 5+ min elapsed WHILE actively connected with still no beacon -> NOW legitimately offline!
        now = connStart + staleTimeoutMs + 5_000L
        val outLegitOffline = vCtrl.evaluate(
            zone = zone, zoneConfig = easyTouch350Config, modelPrefix = "350",
            virtualCfg = vCfg, zoneReadings = listOf(staleCachedReading), exteriorTempF = null,
            staleTimeoutMs = staleTimeoutMs,
            isThermostatConnected = true,
            activeConnectionStartedAtMs = connStart,
        )
        assertTrue("After full 5 min of active connection with no beacon, sensor should report offline", outLegitOffline.snapshot.isStale)
        assertEquals(VirtualDemandState.STALE_FALLBACK, outLegitOffline.snapshot.demandState)
        assertEquals(60, outLegitOffline.changesToSend["autoHeat_sp"])

        // 4. Thermostat reconnects later (new connStart2 = now) -> offline timer resets cleanly from new connection!
        now += 10 * 60_000L
        val connStart2 = now
        now += 15_000L
        val outReconnect = vCtrl.evaluate(
            zone = zone, zoneConfig = easyTouch350Config, modelPrefix = "350",
            virtualCfg = vCfg, zoneReadings = listOf(staleCachedReading), exteriorTempF = null,
            staleTimeoutMs = staleTimeoutMs,
            isThermostatConnected = true,
            activeConnectionStartedAtMs = connStart2,
        )
        assertFalse("Fresh reconnect must reset offline grace window to eliminate false warnings", outReconnect.snapshot.isStale)
    }
}
