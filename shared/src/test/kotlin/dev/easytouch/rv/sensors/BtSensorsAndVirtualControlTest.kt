package dev.easytouch.rv.sensors

import dev.easytouch.rv.protocol.EasyTouchCodec
import dev.easytouch.rv.protocol.EasyTouchMode
import dev.easytouch.rv.protocol.ZoneConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class BtSensorsAndVirtualControlTest {

    @Test
    fun `decodes Govee H5075 positive and negative temperatures accurately`() {
        // Positive: 23.4Â°C, 56.7% RH -> packed = 234567 = 0x039447, battery 92%
        val posBytes = byteArrayOf(0x00, 0x03, 0x94.toByte(), 0x47, 92, 0x00)
        val pos = BtEnvSensorDecoder.decodeGoveeEc88(posBytes)!!
        assertEquals(SensorBrand.GOVEE, pos.brand)
        assertEquals(23.4, pos.tempC!!, 0.05)
        assertEquals(56.7, pos.humidityPercent!!, 0.05)
        assertEquals(92, pos.batteryPercent)

        // Negative: -5.2Â°C, 40.0% RH -> packed = 52400 | 0x800000 = 0x80CCB0, battery 80%
        val negBytes = byteArrayOf(0x00, 0x80.toByte(), 0xCC.toByte(), 0xB0.toByte(), 80, 0x00)
        val neg = BtEnvSensorDecoder.decodeGoveeEc88(negBytes)!!
        assertEquals(-5.2, neg.tempC!!, 0.05)
        assertEquals(40.0, neg.humidityPercent!!, 0.05)
    }

    @Test
    fun `decodes Aranet4 CO2 and Aranet Radon Rn+ advertisements bit-accurately`() {
        // WatchFlower official Aranet4 example (22 bytes, flags=0x21 smart home ON):
        // CO2=560 (0x0230), Temp=22.1C (442=0x01BA), Pres=1013.2hPa (10132=0x2794), Hum=45% (0x2D), Bat=98% (0x62)
        val aranet4 = byteArrayOf(
            0x21, 0x00, 0x02, 0x01, 0x00, 0x00, 0x00, 0x00,
            0x30, 0x02, // CO2 = 560 ppm
            0xBA.toByte(), 0x01, // Temp = 442 / 20 = 22.1 C
            0x94.toByte(), 0x27, // Pressure = 10132 / 10 = 1013.2 hPa
            0x2D, // Hum = 45 %
            0x62, // Bat = 98 %
            0x01, // Color = green
            0x2C, 0x01, // Interval = 300s
            0x2A, 0x00, // Age = 42s
            0x05, // Counter
        )
        val a4 = BtEnvSensorDecoder.decode(
            deviceName = "Aranet4 12345",
            manufacturerData = mapOf(BtEnvSensorDecoder.COMPANY_ARANET to aranet4),
            serviceData16Bit = emptyMap(),
        )!!
        assertEquals(SensorBrand.ARANET4, a4.brand)
        assertEquals(560, a4.co2Ppm)
        assertEquals(22.1, a4.tempC!!, 0.01)
        assertEquals(1013.2, a4.pressureHpa!!, 0.05)
        assertEquals(45.0, a4.humidityPercent!!, 0.01)
        assertEquals(98, a4.batteryPercent)

        // Aranet Radon Plus (AranetRn+, 24 bytes, byte[0]=0x03, flags=0x21):
        // Radon=111 Bq/m3 (3.00 pCi/L), Temp=25.5C (510=0x01FE), Pres=1018.5hPa (10185=0x27C9), Hum=46.2% (462=0x01CE), Bat=100%
        val aranetRn = byteArrayOf(
            0x03, 0x21, 0x01, 0x04, 0x01, 0x00, 0x00, 0x00,
            0x6F, 0x00, // Radon = 111 Bq/m3
            0xFE.toByte(), 0x01, // Temp = 25.5 C
            0xC9.toByte(), 0x27, // Pres = 1018.5 hPa
            0xCE.toByte(), 0x01, // Hum = 46.2 %
            0x00, // unknown
            0x64, // Bat = 100 %
            0x02, // Color = yellow
            0x58, 0x02, // Interval = 600s
            0x1E, 0x00, // Age = 30s
            0x09, // Counter
        )
        val rn = BtEnvSensorDecoder.decode(
            deviceName = "AranetRn+ 54321",
            manufacturerData = mapOf(BtEnvSensorDecoder.COMPANY_ARANET to aranetRn),
            serviceData16Bit = emptyMap(),
        )!!
        assertEquals(SensorBrand.ARANET_RADON, rn.brand)
        assertEquals(111, rn.radonBqM3)
        assertEquals(25.5, rn.tempC!!, 0.01)
        assertEquals(46.2, rn.humidityPercent!!, 0.05)
        assertEquals(1018.5, rn.pressureHpa!!, 0.05)
        assertEquals(100, rn.batteryPercent)

        // Smart Home integration disabled (bit 5 == 0) returns helpful hint!
        val disabled = byteArrayOf(0x01, 0x00, 0x02, 0x01, 0x00, 0x00, 0x00)
        val hint = BtEnvSensorDecoder.decodeAranet("Aranet4 99999", disabled)!!
        assertTrue(hint.smartHomeDisabledHint)
    }

    @Test
    fun `decodes RuuviTag Format 5 and BTHome v2 Shelly BLU advertisements`() {
        // RuuviTag Format 5: 0x05, temp=24.30C (4860=0x12FC), hum=53.49% (21396=0x5394), power=2977mV
        val ruuvi = byteArrayOf(
            0x05, 0x12, 0xFC.toByte(), 0x53, 0x94.toByte(),
            0xC3.toByte(), 0x7C, 0x00, 0x04, 0xFF.toByte(), 0xFC.toByte(), 0x04, 0x0C,
            0xAC.toByte(), 0x36,
        )
        val r = BtEnvSensorDecoder.decodeRuuviV5(ruuvi)!!
        assertEquals(SensorBrand.RUUVI, r.brand)
        assertEquals(24.30, r.tempC!!, 0.01)
        assertEquals(53.49, r.humidityPercent!!, 0.02)

        // BTHome v2 (0x40 unencrypted v2): 0x01 bat=88%, 0x02 temp=25.06C (2506=0x09CA LE -> CA 09), 0x03 hum=50.55% (5055=0x13BF -> BF 13)
        val bthome = byteArrayOf(0x40, 0x01, 88, 0x02, 0xCA.toByte(), 0x09, 0x03, 0xBF.toByte(), 0x13)
        val b = BtEnvSensorDecoder.decodeBTHomeV2(bthome)!!
        assertEquals(SensorBrand.BTHOME, b.brand)
        assertEquals(25.06, b.tempC!!, 0.01)
        assertEquals(50.55, b.humidityPercent!!, 0.01)
        assertEquals(88, b.batteryPercent)
    }

    @Test
    fun `exterior-based hysteresis tightens under heavy outdoor heat load`() {
        val mildGap = ThermalMath.exteriorAdjustedHysteresisF(
            targetTempF = 72.0, exteriorTempF = 78.0, isCooling = true,
            mildGapF = 3.0, extremeGapF = 1.0,
        )
        val midGap = ThermalMath.exteriorAdjustedHysteresisF(
            targetTempF = 72.0, exteriorTempF = 92.0, isCooling = true,
            mildGapF = 3.0, extremeGapF = 1.0,
        )
        val extremeGap = ThermalMath.exteriorAdjustedHysteresisF(
            targetTempF = 72.0, exteriorTempF = 105.0, isCooling = true,
            mildGapF = 3.0, extremeGapF = 1.0,
        )
        assertEquals(3.0, mildGap, 0.01)
        assertEquals(2.0, midGap, 0.01)
        assertEquals(1.0, extremeGap, 0.01)
    }

    @Test
    fun `VirtualZoneController drives bounded wall setpoint and dynamic cooling fan speed`() {
        var now = 1_000_000L
        val ctrl = VirtualZoneController(clockMs = { now })
        // Wall reads 71F (Cool SP=72, Fan=Auto 128), while Bedroom BT sensor reads 76.5F @ 65% RH!
        val status = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,15,99,71],"Z_sts":{"0":[66,74,72,68,72,50,0,128,128,128,2,0,71,99,0,32]}}""",
        )!!
        val zone = status.zones[0]!!
        // 3-speed fan with Cycled + Full Auto allowed on mode 2 (0xE3)
        val zCfg = ZoneConfig(zoneId = 0, availableModes = setOf(0, 1, 2, 4, 5), fanCapabilities = listOf(0, 0x23, 0xE3))
        val vCfg = ZoneVirtualControlConfig(
            enabled = true,
            targetTempF = 72,
            useEffectiveTemp = true,
            dynamicCoolingFan = true,
            exteriorHysteresisEnabled = true,
            mildGapF = 3.0,
            extremeGapF = 1.0,
            maxWallOffsetF = 6,
        )
        val sensorReading = BtSensorReading(
            mac = "AA:BB:CC:DD:EE:01",
            advertisedName = "GVH5075_1234",
            brand = SensorBrand.GOVEE,
            tempF = 76.5,
            humidityPercent = 65.0,
            batteryPercent = 95,
            rssi = -65,
            timestampMs = now - 2_000L,
        )

        val out = ctrl.evaluate(zone, zCfg, "350", vCfg, listOf(sensorReading), exteriorTempF = 99.0)
        assertEquals(VirtualDemandState.CALLING_COOL, out.snapshot.demandState)
        // Wall is 71F -> commands wall cool_sp = 67F (4F cushion, within 72 +/- 6 safe clamp)
        assertEquals(67, out.changesToSend["cool_sp"])
        // High error (>3F) + 99F outside -> Cycled High (0x40 | 3 = 67)!
        assertEquals(67, out.changesToSend["coolFan"])
        assertNotNull(out.snapshot.effectiveTempF)
        assertTrue(out.snapshot.effectiveTempF!! > 76.5)
    }

    @Test
    fun `ZoneDriftMonitor fires thermal runaway alert when temp rises while cooling`() {
        var now = 10_000_000L
        val monitor = ZoneDriftMonitor(clockMs = { now })
        val alertCfg = DriftAlertConfig(
            enabled = true,
            maxDriftFromTargetF = 5.0,
            runawaySlopeWindowMinutes = 15,
            minRunawayDeltaF = 1.5,
        )
        val coolingZone = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,15,100,76],"Z_sts":{"0":[66,74,72,68,72,50,0,128,128,128,2,0,76,100,0,35]}}""",
        )!!.zones[0]!!

        // Start of cooling at 74.0F
        monitor.evaluateZone(
            zone = coolingZone, zoneName = "Living Room", systemPower = true,
            measuredTempF = 74.0, measuredHumidity = 50.0, targetTempF = 72.0,
            sensorStale = false, config = alertCfg,
        )
        // 8 min later: still cooling, climbed to 75.0F
        now += 8 * 60_000L
        monitor.evaluateZone(
            zone = coolingZone, zoneName = "Living Room", systemPower = true,
            measuredTempF = 75.0, measuredHumidity = 50.0, targetTempF = 72.0,
            sensorStale = false, config = alertCfg,
        )
        // 16 min later: still cooling, climbed to 76.4F (+2.4F while cooling!) + Aranet4 CO2 spike 1900 ppm
        now += 8 * 60_000L
        val alerts = monitor.evaluateZone(
            zone = coolingZone,
            zoneName = "Living Room",
            systemPower = true,
            measuredTempF = 76.4,
            measuredHumidity = 50.0,
            co2Ppm = 1900,
            radonBqM3 = 160,
            targetTempF = 72.0,
            sensorStale = false,
            config = alertCfg,
        )

        assertTrue(alerts.any { it.kind == DriftAlertKind.THERMAL_RUNAWAY && it.severity == AlertSeverity.CRITICAL })
        assertTrue(alerts.any { it.kind == DriftAlertKind.HIGH_CO2 && it.severity == AlertSeverity.CRITICAL })
        assertTrue(alerts.any { it.kind == DriftAlertKind.HIGH_RADON && it.severity == AlertSeverity.CRITICAL })
    }

    @Test
    fun `VirtualZoneController in AUTO mode never commands Wall SP below target and completes hysteresis shutoff`() {
        var now = 20_000_000L
        val ctrl = VirtualZoneController(clockMs = { now })
        val zCfg = ZoneConfig.fallbackFor(0, "350")
        val vCfg = ZoneVirtualControlConfig(
            enabled = true,
            targetAutoHeatF = 60,
            targetAutoCoolF = 67,
            useEffectiveTemp = true,
            exteriorHysteresisEnabled = true,
            mildGapF = 3.0,
            extremeGapF = 1.0,
            maxWallOffsetF = 6,
        )

        // Start: Wall 56F, BT 56.4F, Target Heat Min 60F, Outdoor 29F (freezing -> tight 1.0F gap, halfGap=0.5F)
        val zCold = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,12,59,68],"Z_sts":{"0":[58,67,66,62,72,45,0,67,67,67,11,65,56,29,0,60]}}""",
        )!!.zones[0]!!
        val btCold = BtSensorReading("AA:BB:CC:DD:EE:02", "AranetRn+", SensorBrand.ARANET_RADON, 56.4, 45.0, batteryPercent = 90, rssi = -60, timestampMs = now)
        val outCall = ctrl.evaluate(zCold, zCfg, "350", vCfg, listOf(btCold), exteriorTempF = 29.0)
        assertEquals(VirtualDemandState.CALLING_HEAT, outCall.snapshot.demandState)
        assertEquals(1.0, outCall.snapshot.activeGapF, 0.01)
        // Must NEVER drop Wall SP below 60F target (old bug sent 56+3=59F!)
        assertEquals(60, outCall.snapshot.commandedWallSpF)
        assertEquals(60, outCall.changesToSend["autoHeat_sp"])

        // Mid-cycle at 60.8F with midpoint gap (2.0F -> shutoff at 61.0F): must STAY calling heat,
        // and when Wall SP is already 64F (4F cushion), must NOT thrash setpoint on a 1F wall rise!
        now += 60_000L
        val zMid = zCold.copy(insideTempF = 60, autoHeatSp = 64)
        val btMid = btCold.copy(tempF = 60.8, timestampMs = now)
        val outMid = ctrl.evaluate(zMid, zCfg, "350", vCfg, listOf(btMid), exteriorTempF = null)
        assertEquals(VirtualDemandState.CALLING_HEAT, outMid.snapshot.demandState)
        assertTrue("Should not thrash Wall SP mid-cycle when already >= wallTemp+2", outMid.changesToSend.isEmpty())

        // Crosses shutoff threshold (61.2F >= 61.0F) ONLY 2 min into cycle (< 5 min minCycleOnMinutes):
        // Anti-short-cycle guard MUST hold CALLING_HEAT until minCycleOnMinutes elapses!
        now += 60_000L
        val zEarlyWarm = zCold.copy(insideTempF = 61, autoHeatSp = 64)
        val btEarlyWarm = btCold.copy(tempF = 61.2, timestampMs = now)
        val outHeld = ctrl.evaluate(zEarlyWarm, zCfg, "350", vCfg, listOf(btEarlyWarm), exteriorTempF = null)
        assertEquals(VirtualDemandState.CALLING_HEAT, outHeld.snapshot.demandState)
        assertTrue(outHeld.snapshot.summary.contains("Min-On"))

        // Once >= 5 min minCycleOnMinutes have elapsed: transitions cleanly to SATISFIED and commands shutoff SP!
        now += 4 * 60_000L
        val outStop = ctrl.evaluate(zEarlyWarm, zCfg, "350", vCfg, listOf(btEarlyWarm.copy(timestampMs = now)), exteriorTempF = null)
        assertEquals(VirtualDemandState.SATISFIED, outStop.snapshot.demandState)
        assertEquals(58, outStop.changesToSend["autoHeat_sp"])
    }

    @Test
    fun `VirtualZoneController holds wall SP untouched during startup BT sensor warmup`() {
        var now = 30_000_000L
        val ctrl = VirtualZoneController(clockMs = { now })
        val zCfg = ZoneConfig.fallbackFor(0, "350")
        val vCfg = ZoneVirtualControlConfig(enabled = true, targetAutoHeatF = 60, targetAutoCoolF = 67)
        val zHeating = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,12,59,68],"Z_sts":{"0":[64,67,66,62,72,45,0,67,67,67,11,67,61,30,0,60]}}""",
        )!!.zones[0]!!

        // At t=0 (app just launched before first Aranet adv arrives): MUST NOT overwrite autoHeat_sp=64 -> 60!
        val outWarmup = ctrl.evaluate(zHeating, zCfg, "350", vCfg, emptyList(), exteriorTempF = null)
        assertTrue("Must not overwrite wall SP during startup warmup", outWarmup.changesToSend.isEmpty())
        assertEquals(VirtualDemandState.INACTIVE, outWarmup.snapshot.demandState)

        // Past 60s with still zero BT advertisements: now safely falls back to wall target (60F)
        now += 65_000L
        val outFallback = ctrl.evaluate(zHeating, zCfg, "350", vCfg, emptyList(), exteriorTempF = null)
        assertEquals(VirtualDemandState.STALE_FALLBACK, outFallback.snapshot.demandState)
        assertEquals(60, outFallback.changesToSend["autoHeat_sp"])
    }

    @Test
    fun `VirtualZoneController honors systemPower false and clamps coerceIn bounds across mode flips`() {
        var now = 40_000_000L
        val ctrl = VirtualZoneController(clockMs = { now })
        val zCfg = ZoneConfig(
            zoneId = 0,
            availableModes = setOf(0, 1, 2, 4, 5, 10, 11),
            minCoolF = 60,
            maxCoolF = 90,
            minHeatF = 55,
            maxHeatF = 88,
        )
        val coolZone = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,15,90,74],"Z_sts":{"0":[66,74,72,68,72,50,0,128,128,128,2,0,74,90,0,32]}}""",
        )!!.zones[0]!!
        val hotReading = BtSensorReading(
            mac = "AA:BB:CC:DD:EE:10",
            advertisedName = "GVH5075_0010",
            brand = SensorBrand.GOVEE,
            tempF = 78.0,
            humidityPercent = 50.0,
            batteryPercent = 90,
            rssi = -60,
            timestampMs = now,
        )

        // 1. systemPower == false must clear state, return INACTIVE, and emit zero commands
        val vCfgNormal = ZoneVirtualControlConfig(enabled = true, targetTempF = 72, useEffectiveTemp = false)
        val outOn = ctrl.evaluate(coolZone, zCfg, "350", vCfgNormal, listOf(hotReading), exteriorTempF = 90.0, systemPower = true)
        assertEquals(VirtualDemandState.CALLING_COOL, outOn.snapshot.demandState)
        assertTrue(outOn.changesToSend.isNotEmpty())

        now += 30_000L
        val outOff = ctrl.evaluate(coolZone, zCfg, "350", vCfgNormal, listOf(hotReading.copy(timestampMs = now)), exteriorTempF = 90.0, systemPower = false)
        assertEquals(VirtualDemandState.INACTIVE, outOff.snapshot.demandState)
        assertTrue(outOff.changesToSend.isEmpty())

        // 2. targetTempF = 55 (from heating) with maxWallOffsetF = 4 in COOL mode (minCoolF = 60):
        // previously safeMin=60, safeMax=59 threw IllegalArgumentException!
        now += 30_000L
        val vCfgLowCool = ZoneVirtualControlConfig(enabled = true, targetTempF = 55, maxWallOffsetF = 4, useEffectiveTemp = false)
        val outClampedCool = ctrl.evaluate(coolZone, zCfg, "350", vCfgLowCool, listOf(hotReading.copy(timestampMs = now)), exteriorTempF = 90.0, systemPower = true)
        assertNotNull(outClampedCool.snapshot.commandedWallSpF)
        assertTrue(outClampedCool.snapshot.commandedWallSpF!! in zCfg.minCoolF..zCfg.maxCoolF)

        // 3. targetTempF = 95 with maxWallOffsetF = 4 in HEAT mode (maxHeatF = 88): must never crash!
        now += 30_000L
        val heatZone = coolZone.copy(modeNum = EasyTouchMode.FURNACE.code)
        val vCfgHighHeat = ZoneVirtualControlConfig(enabled = true, targetTempF = 95, maxWallOffsetF = 4, useEffectiveTemp = false)
        val outClampedHeat = ctrl.evaluate(heatZone, zCfg, "350", vCfgHighHeat, listOf(hotReading.copy(timestampMs = now, tempF = 65.0)), exteriorTempF = 40.0, systemPower = true)
        assertNotNull(outClampedHeat.snapshot.commandedWallSpF)
        assertTrue(outClampedHeat.snapshot.commandedWallSpF!! in zCfg.minHeatF..zCfg.maxHeatF)
    }

    @Test
    fun `VirtualZoneController direct COOL to HEAT flip does not trigger cooling Min-On for furnace`() {
        var now = 50_000_000L
        val ctrl = VirtualZoneController(clockMs = { now })
        val zCfg = ZoneConfig.fallbackFor(0, "350")
        val vCfg = ZoneVirtualControlConfig(
            enabled = true,
            targetTempF = 72,
            useEffectiveTemp = false,
            minCycleOnMinutes = 5,
            minCycleOffMinutes = 4,
            mildGapF = 2.0,
            exteriorHysteresisEnabled = false,
        )
        val coolZone = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,15,85,74],"Z_sts":{"0":[66,74,72,68,72,50,0,128,128,128,2,0,74,85,0,35]}}""",
        )!!.zones[0]!!

        // Start actively calling COOL at 75.0F
        val rWarm = BtSensorReading("AA:BB:CC:DD:EE:11", "Govee", SensorBrand.GOVEE, 75.0, 45.0, batteryPercent = 90, rssi = -60, timestampMs = now)
        val outCool = ctrl.evaluate(coolZone, zCfg, "350", vCfg, listOf(rWarm), exteriorTempF = 85.0, systemPower = true)
        assertEquals(VirtualDemandState.CALLING_COOL, outCool.snapshot.demandState)

        // 60s later (< 5 min Min-On), user switches directly to HEAT while room is still warm (73.5F, <3F above target):
        // MUST NOT hold CALLING_HEAT via cooling's Min-On!
        now += 60_000L
        val heatZone = coolZone.copy(modeNum = EasyTouchMode.FURNACE.code)
        val outHeat = ctrl.evaluate(heatZone, zCfg, "350", vCfg, listOf(rWarm.copy(tempF = 73.5, timestampMs = now)), exteriorTempF = 85.0, systemPower = true)
        assertEquals(VirtualDemandState.SATISFIED, outHeat.snapshot.demandState)
        assertFalse(outHeat.snapshot.summary.contains("Min-On"))
    }

    @Test
    fun `VirtualZoneController foreground warmup ignores stale pre-background readings and rate-limits STALE_FALLBACK`() {
        var now = 60_000_000L
        val ctrl = VirtualZoneController(clockMs = { now })
        val zCfg = ZoneConfig.fallbackFor(0, "350")
        val vCfg = ZoneVirtualControlConfig(enabled = true, targetAutoHeatF = 60, targetAutoCoolF = 67, useEffectiveTemp = false)
        val zHeating = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,12,59,68],"Z_sts":{"0":[64,67,66,62,72,45,0,67,67,67,11,67,61,30,0,60]}}""",
        )!!.zones[0]!!
        val oldReading = BtSensorReading("AA:BB:CC:DD:EE:12", "Aranet4", SensorBrand.ARANET4, 58.0, 45.0, batteryPercent = 90, rssi = -60, timestampMs = now)

        // Active before backgrounding -> clears initial cold-launch warmup
        val preBg = ctrl.evaluate(zHeating, zCfg, "350", vCfg, listOf(oldReading), exteriorTempF = 30.0, systemPower = true)
        assertEquals(VirtualDemandState.CALLING_HEAT, preBg.snapshot.demandState)

        // App backgrounded 10 minutes (> 5 min stale timeout), then foregrounded -> markWarmupStart()
        now += 10 * 60_000L
        ctrl.markWarmupStart()

        // 5s after foregrounding, scanner still holds stale pre-background reading (zoneReadings is NON-EMPTY):
        // MUST hold wall SP untouched during 60s foreground warmup!
        now += 5_000L
        val inGrace = ctrl.evaluate(zHeating, zCfg, "350", vCfg, listOf(oldReading), exteriorTempF = 30.0, systemPower = true)
        assertEquals(VirtualDemandState.INACTIVE, inGrace.snapshot.demandState)
        assertTrue("Foreground warmup must ignore stale cached reading and hold wall SP", inGrace.changesToSend.isEmpty())

        // 65s after foregrounding with still no new reading -> enters STALE_FALLBACK and sends restore ONCE
        now += 60_000L
        val fallback1 = ctrl.evaluate(zHeating, zCfg, "350", vCfg, listOf(oldReading), exteriorTempF = 30.0, systemPower = true)
        assertEquals(VirtualDemandState.STALE_FALLBACK, fallback1.snapshot.demandState)
        assertEquals(60, fallback1.changesToSend["autoHeat_sp"])

        // 5s later (< 20s MIN_CMD_INTERVAL_MS) -> STALE_FALLBACK rate-limits commands instead of spamming!
        now += 5_000L
        val fallback2 = ctrl.evaluate(zHeating, zCfg, "350", vCfg, listOf(oldReading), exteriorTempF = 30.0, systemPower = true)
        assertEquals(VirtualDemandState.STALE_FALLBACK, fallback2.snapshot.demandState)
        assertTrue("STALE_FALLBACK must rate-limit repeated restore writes", fallback2.changesToSend.isEmpty())
    }

    @Test
    fun `VirtualZoneController AUTO mode guards opposite band, enforces deadband, and uses buildFanChanges`() {
        var now = 70_000_000L
        val ctrl = VirtualZoneController(clockMs = { now })
        val zCfg = ZoneConfig(
            zoneId = 0,
            availableModes = setOf(0, 1, 2, 4, 5, 10, 11),
            minCoolF = 60,
            maxCoolF = 90,
            minHeatF = 55,
            maxHeatF = 90,
            fanCapabilities = listOf(16, 35, 195, 99, 99, 195, 17, 195, 195, 195, 195, 195),
        )
        val vCfg = ZoneVirtualControlConfig(
            enabled = true,
            targetAutoHeatF = 68,
            targetAutoCoolF = 74,
            useEffectiveTemp = false,
            dynamicCoolingFan = true,
            exteriorHysteresisEnabled = false,
            mildGapF = 2.0,
            maxWallOffsetF = 6,
            minCycleOnMinutes = 5,
        )
        val autoZone = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,15,90,73],"Z_sts":{"0":[68,74,74,68,72,50,0,128,128,128,11,128,73,90,0,32]}}""",
        )!!.zones[0]!!

        // 1. Hot BT sensor (78.5F) in AUTO_FURNACE (11): calls cool AND syncs BOTH autoFan & gasFan via buildFanChanges!
        val rHot = BtSensorReading("AA:BB:CC:DD:EE:13", "Govee", SensorBrand.GOVEE, 78.5, 50.0, batteryPercent = 95, rssi = -55, timestampMs = now)
        val outCool = ctrl.evaluate(autoZone, zCfg, "350", vCfg, listOf(rHot), exteriorTempF = 90.0, systemPower = true, autoModeDeadbandF = 4)
        assertEquals(VirtualDemandState.CALLING_COOL, outCool.snapshot.demandState)
        assertEquals(67, outCool.changesToSend["autoFan"])
        assertEquals(67, outCool.changesToSend["gasFan"])

        // 2. 6 min later, BT sensor satisfied at 71.0F, but hallway wall is cold at 64F (autoHeatSp=68):
        // Controller MUST release COOLING band and guard opposite autoHeat_sp so cold wall cannot fire furnace!
        now += 6 * 60_000L
        val coldWallZone = autoZone.copy(insideTempF = 64, autoHeatSp = 68, autoCoolSp = 74)
        val outSatisfied = ctrl.evaluate(coldWallZone, zCfg, "350", vCfg, listOf(rHot.copy(tempF = 71.0, timestampMs = now)), exteriorTempF = 70.0, systemPower = true, autoModeDeadbandF = 4)
        assertEquals(VirtualDemandState.SATISFIED, outSatisfied.snapshot.demandState)
        val guardedHeatSp = outSatisfied.changesToSend["autoHeat_sp"] as? Int
        assertNotNull("Opposite autoHeat_sp must be guarded against cold wall drift", guardedHeatSp)
        assertTrue("Guarded autoHeat_sp ($guardedHeatSp) must be <= 62 to prevent false furnace start", guardedHeatSp!! <= 62)

        // 3. buildRestoreTargetChanges clamps bounds and enforces autoModeDeadbandF
        val badRestoreCfg = vCfg.copy(targetAutoHeatF = 73, targetAutoCoolF = 72)
        val restored = ctrl.buildRestoreTargetChanges(coldWallZone.copy(autoHeatSp = 60, autoCoolSp = 80), badRestoreCfg, zCfg, autoModeDeadbandF = 4)
        val rHeat = restored["autoHeat_sp"] as Int
        val rCool = restored["autoCool_sp"] as Int
        assertTrue("Restored AUTO deadband violated: cool=$rCool heat=$rHeat", rCool - rHeat >= 4)
    }

    @Test
    fun `ZoneDriftMonitor isolates multi-zone dismissals, uses lastOrNull for runaway, and checks AUTO drift`() {
        var now = 80_000_000L
        val monitor = ZoneDriftMonitor(clockMs = { now })
        val cfg = DriftAlertConfig(
            enabled = true,
            maxDriftFromTargetF = 5.0,
            runawaySlopeWindowMinutes = 15,
            minRunawayDeltaF = 1.5,
        )
        val z0Cool = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,15,95,78],"Z_sts":{"0":[68,74,72,68,72,50,0,128,128,128,2,0,78,95,0,32]}}""",
        )!!.zones[0]!!
        val z1Cool = z0Cool.copy(zoneId = 1)

        // Both Zone 0 and Zone 1 have excessive drift (+6F over 72F target)
        val a0Initial = monitor.evaluateZone(z0Cool, "Living", true, 78.0, 50.0, targetTempF = 72.0, sensorStale = false, config = cfg)
        val a1Initial = monitor.evaluateZone(z1Cool, "Bedroom", true, 78.0, 50.0, targetTempF = 72.0, sensorStale = false, config = cfg)
        assertTrue(a0Initial.any { it.id == "drift_0" })
        assertTrue(a1Initial.any { it.id == "drift_1" })

        // Dismiss Zone 0's alert; evaluating Zone 1 MUST NOT wipe Zone 0's dismissal!
        monitor.dismiss("drift_0")
        val a1After = monitor.evaluateZone(z1Cool, "Bedroom", true, 78.0, 50.0, targetTempF = 72.0, sensorStale = false, config = cfg)
        assertTrue(a1After.any { it.id == "drift_1" })
        val a0After = monitor.evaluateZone(z0Cool, "Living", true, 78.0, 50.0, targetTempF = 72.0, sensorStale = false, config = cfg)
        assertFalse("Zone 1 poll must not wipe Zone 0 dismissed alert", a0After.any { it.id == "drift_0" })

        // Thermal runaway with lastOrNull: 30m-old STANDBY sample at deque head must NOT mask 16m of rising COOLING temp!
        val z2Standby = z0Cool.copy(zoneId = 2, activityRaw = 32)
        val z2Cooling = z0Cool.copy(zoneId = 2, activityRaw = 35)
        monitor.evaluateZone(z2Standby, "Garage", true, 74.0, 50.0, targetTempF = 72.0, sensorStale = false, config = cfg)
        now += 10 * 60_000L
        monitor.evaluateZone(z2Cooling, "Garage", true, 74.0, 50.0, targetTempF = 72.0, sensorStale = false, config = cfg)
        now += 8 * 60_000L
        monitor.evaluateZone(z2Cooling, "Garage", true, 75.0, 50.0, targetTempF = 72.0, sensorStale = false, config = cfg)
        now += 8 * 60_000L
        val runawayAlerts = monitor.evaluateZone(z2Cooling, "Garage", true, 76.2, 50.0, targetTempF = 72.0, sensorStale = false, config = cfg)
        assertTrue("Thermal runaway must use lastOrNull baseline and fire after 15m of cooling loss", runawayAlerts.any { it.kind == DriftAlertKind.THERMAL_RUNAWAY })

        // AUTO mode drift check with targetAutoHeatF / targetAutoCoolF
        val z3Auto = z0Cool.copy(zoneId = 3, modeNum = EasyTouchMode.AUTO_HEAT_PUMP.code, autoHeatSp = 68, autoCoolSp = 74)
        val autoHigh = monitor.evaluateZone(z3Auto, "Bunk", true, 80.0, 50.0, targetTempF = null, sensorStale = false, config = cfg, targetAutoHeatF = 68.0, targetAutoCoolF = 74.0)
        assertTrue(autoHigh.any { it.kind == DriftAlertKind.EXCESSIVE_DRIFT })
        val autoLow = monitor.evaluateZone(z3Auto, "Bunk", true, 62.0, 50.0, targetTempF = null, sensorStale = false, config = cfg, targetAutoHeatF = 68.0, targetAutoCoolF = 74.0)
        assertTrue(autoLow.any { it.kind == DriftAlertKind.EXCESSIVE_DRIFT })
        val autoOk = monitor.evaluateZone(z3Auto, "Bunk", true, 71.0, 50.0, targetTempF = null, sensorStale = false, config = cfg, targetAutoHeatF = 68.0, targetAutoCoolF = 74.0)
        assertFalse(autoOk.any { it.kind == DriftAlertKind.EXCESSIVE_DRIFT })
    }

    @Test
    fun `VirtualZoneController and ZoneDriftMonitor survive multi-threaded concurrent stress without exceptions`() {
        val vCtrl = VirtualZoneController()
        val drift = ZoneDriftMonitor()
        val zCfg = ZoneConfig.fallbackFor(0, "350")
        val vCfg = ZoneVirtualControlConfig(enabled = true, targetTempF = 72, targetAutoHeatF = 68, targetAutoCoolF = 74)
        val dCfg = DriftAlertConfig(enabled = true)
        val baseZone = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,15,90,74],"Z_sts":{"0":[68,74,72,68,72,50,0,128,128,128,11,67,74,90,0,35]}}""",
        )!!.zones[0]!!

        val pool = Executors.newFixedThreadPool(6)
        val failure = AtomicReference<Throwable?>(null)
        val latch = CountDownLatch(6)
        try {
            for (t in 0 until 6) {
                pool.submit {
                    try {
                        for (i in 0 until 150) {
                            val now = System.currentTimeMillis()
                            val zId = i % 3
                            val z = baseZone.copy(zoneId = zId, insideTempF = 68 + (i % 10))
                            val reading = BtSensorReading(
                                mac = "AA:BB:CC:DD:EE:0$zId",
                                advertisedName = "Sensor$zId",
                                brand = SensorBrand.GOVEE,
                                tempF = 66.0 + (i % 15),
                                humidityPercent = 55.0,
                                batteryPercent = 90,
                                rssi = -65,
                                timestampMs = now - 1_000L,
                            )
                            when (t % 3) {
                                0 -> vCtrl.evaluate(z, zCfg, "350", vCfg, listOf(reading), exteriorTempF = 88.0, systemPower = (i % 7 != 0))
                                1 -> {
                                    if (i % 10 == 0) vCtrl.markWarmupStart()
                                    if (i % 25 == 0) vCtrl.reset(zId)
                                    drift.evaluateZone(z, "Z$zId", true, 65.0 + (i % 20), 60.0, targetTempF = 72.0, sensorStale = false, config = dCfg, targetAutoHeatF = 68.0, targetAutoCoolF = 74.0)
                                }
                                else -> {
                                    drift.dismiss("drift_$zId")
                                    if (i % 30 == 0) drift.reset()
                                    vCtrl.evaluate(z, zCfg, "350", vCfg, emptyList(), exteriorTempF = null, systemPower = true)
                                }
                            }
                        }
                    } catch (err: Throwable) {
                        failure.compareAndSet(null, err)
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue("Multi-threaded stress test timed out", latch.await(15, TimeUnit.SECONDS))
            assertNull("Unexpected concurrent exception: ${failure.get()}", failure.get())
        } finally {
            pool.shutdownNow()
        }
    }
}
