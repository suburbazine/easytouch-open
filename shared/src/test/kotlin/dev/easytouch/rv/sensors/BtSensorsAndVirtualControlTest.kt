package dev.easytouch.rv.sensors

import dev.easytouch.rv.protocol.EasyTouchCodec
import dev.easytouch.rv.protocol.ZoneConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
