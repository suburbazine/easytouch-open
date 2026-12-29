package dev.easytouch.rv.transport

import dev.easytouch.rv.protocol.AutoHeatCutoffConfig
import dev.easytouch.rv.protocol.EasyTouchCodec
import dev.easytouch.rv.protocol.EasyTouchMode
import dev.easytouch.rv.protocol.FurnaceFuelType
import dev.easytouch.rv.protocol.FurnaceProfile
import dev.easytouch.rv.protocol.FurnaceSystemStyle
import dev.easytouch.rv.protocol.HvacActiveState
import dev.easytouch.rv.protocol.ZoneConfig
import dev.easytouch.rv.sensors.OutdoorTempSource
import dev.easytouch.rv.sensors.ResolvedOutdoorTemp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class CycleAndHysteresisTest {

    @Test
    fun `FurnaceProfile replaces coarse gas and aqua labels cleanly`() {
        val dieselHydronic = FurnaceProfile(FurnaceFuelType.DIESEL, FurnaceSystemStyle.HYDRONIC)
        assertEquals("Diesel Hydronic", dieselHydronic.displayNameFor(EasyTouchMode.FURNACE))
        assertEquals("Diesel Hydronic", dieselHydronic.displayNameFor(EasyTouchMode.GAS_HEAT_AQUA))
        assertEquals("Auto (Diesel)", dieselHydronic.displayNameFor(EasyTouchMode.AUTO_FURNACE))
        assertEquals("Diesel", dieselHydronic.shortNameFor(EasyTouchMode.FURNACE))
        assertEquals("Heat Pump", dieselHydronic.displayNameFor(EasyTouchMode.HEAT_PUMP))

        val electricFurnace = FurnaceProfile(FurnaceFuelType.ELECTRIC, FurnaceSystemStyle.FURNACE)
        assertEquals("Electric Furnace", electricFurnace.displayNameFor(EasyTouchMode.FURNACE))
        assertEquals("Auto Electric", electricFurnace.shortNameFor(EasyTouchMode.AUTO_FURNACE))
    }

    @Test
    fun `CycleTelemetryTracker measures observed cooling hysteresis and cycle duration`() {
        val tracker = CycleTelemetryTracker()
        // Poll 1: Standby at 73F (Cool setpoint 72F)
        tracker.record(
            EasyTouchCodec.parseStatus(
                """{"SN":"350000001","PRM":[0,15,85,73],"Z_sts":{"0":[66,72,72,68,72,50,0,128,128,128,2,0,73,85,0,32]}}""",
                receivedAtMs = 10_000L,
            )!!
        )
        // Poll 2: Cooling cut-in at 74F (+2F above 72F setpoint)
        tracker.record(
            EasyTouchCodec.parseStatus(
                """{"SN":"350000001","PRM":[0,15,85,74],"Z_sts":{"0":[66,72,72,68,72,50,0,128,128,128,2,0,74,85,0,35]}}""",
                receivedAtMs = 70_000L,
            )!!
        )
        // Poll 3: Cooling cut-out back to Standby at 71F (-1F below 72F setpoint) 300s later
        tracker.record(
            EasyTouchCodec.parseStatus(
                """{"SN":"350000001","PRM":[0,15,85,71],"Z_sts":{"0":[66,72,72,68,72,50,0,128,128,128,2,0,71,85,0,32]}}""",
                receivedAtMs = 370_000L,
            )!!
        )

        val t = tracker.telemetry.value[0]!!
        assertEquals(1, t.completedCoolCycles)
        assertEquals(300L, t.lastCycleDurationSec)
        assertEquals(2, t.lastCoolCutInDeltaF)
        assertEquals(-1, t.lastCoolCutOutDeltaF)
        assertEquals(3, t.observedCoolHysteresisF())
        assertEquals(HvacActiveState.COOLING, t.lastCycleType)
    }

    @Test
    fun `CycleTelemetryTracker records cut-in on direct cooling to heating flip and ignores out-of-order frames`() {
        val tracker = CycleTelemetryTracker()
        // Poll 1: Cooling running at 74F (autoCool=72, autoHeat=68)
        tracker.record(
            EasyTouchCodec.parseStatus(
                """{"SN":"350000001","PRM":[0,15,65,74],"Z_sts":{"0":[68,72,72,68,72,50,0,128,128,128,10,0,74,65,0,35]}}""",
                receivedAtMs = 100_000L,
            )!!
        )
        // Out-of-order delayed frame (older timestamp 90_000L): must be completely ignored!
        tracker.record(
            EasyTouchCodec.parseStatus(
                """{"SN":"350000001","PRM":[0,15,65,70],"Z_sts":{"0":[68,72,72,68,72,50,0,128,128,128,10,0,70,65,0,32]}}""",
                receivedAtMs = 90_000L,
            )!!
        )
        assertEquals(0, tracker.telemetry.value[0]!!.completedCoolCycles)
        assertEquals(HvacActiveState.COOLING, tracker.telemetry.value[0]!!.currentState)

        // Direct COOLING -> HEATING transition at 66F (autoHeat=68 -> heat cut-in delta = +2F)
        tracker.record(
            EasyTouchCodec.parseStatus(
                """{"SN":"350000001","PRM":[0,15,50,66],"Z_sts":{"0":[68,72,72,68,72,50,0,128,128,128,10,0,66,50,0,37]}}""",
                receivedAtMs = 220_000L,
            )!!
        )
        val mid = tracker.telemetry.value[0]!!
        assertEquals(1, mid.completedCoolCycles)
        assertEquals(HvacActiveState.HEATING, mid.currentState)
        assertEquals(2, mid.lastHeatCutInDeltaF)

        // Heating stops at 69F (cut-out delta = -1F) -> observed heat hysteresis = 3F
        tracker.record(
            EasyTouchCodec.parseStatus(
                """{"SN":"350000001","PRM":[0,15,50,69],"Z_sts":{"0":[68,72,72,68,72,50,0,128,128,128,10,0,69,50,0,32]}}""",
                receivedAtMs = 400_000L,
            )!!
        )
        val end = tracker.telemetry.value[0]!!
        assertEquals(1, end.completedHeatCycles)
        assertEquals(-1, end.lastHeatCutOutDeltaF)
        assertEquals(3, end.observedHeatHysteresisF())
    }

    @Test
    fun `AutoHeatSourceController enforces cutoff, hysteresis, and dwell time`() {
        var nowMs = 1_000_000L
        val ctrl = AutoHeatSourceController(clockMs = { nowMs })
        val cfg = ZoneConfig(zoneId = 0, availableModes = setOf(0, 2, 4, 5, 10, 11))
        val cutoffCfg = AutoHeatCutoffConfig(enabled = true, cutoffTempF = 40, hysteresisF = 3, minDwellMinutes = 15)
        val profile = FurnaceProfile(FurnaceFuelType.DIESEL, FurnaceSystemStyle.HYDRONIC)

        // Outdoor 38F <= 40F while currently on Heat Pump (mode 5) -> switch to Furnace (4)
        val coldStatus = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,15,38,68],"Z_sts":{"0":[66,72,72,68,72,50,0,128,128,128,5,0,67,38,0,37]}}""",
        )!!
        val d1 = ctrl.evaluate(coldStatus, coldStatus.zones[0]!!, cfg, cutoffCfg, profile)!!
        assertEquals(EasyTouchMode.FURNACE.code, d1.recommendedModeCode)

        // Outdoor rises to 42F (< 40 + 3 hysteresis = 43F) while on Furnace (mode 4) -> stay Furnace
        nowMs += 20 * 60_000L
        val midStatus = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,15,42,68],"Z_sts":{"0":[66,72,72,68,72,50,0,128,128,128,4,0,67,42,0,4]}}""",
        )!!
        val d2 = ctrl.evaluate(midStatus, midStatus.zones[0]!!, cfg, cutoffCfg, profile)!!
        assertNull(d2.recommendedModeCode)

        // Outdoor rises to 44F (>= 43F) after dwell -> switch back to Heat Pump (mode 5)
        val warmStatus = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,15,44,68],"Z_sts":{"0":[66,72,72,68,72,50,0,128,128,128,4,0,67,44,0,4]}}""",
        )!!
        val d3 = ctrl.evaluate(warmStatus, warmStatus.zones[0]!!, cfg, cutoffCfg, profile)!!
        assertEquals(EasyTouchMode.HEAT_PUMP.code, d3.recommendedModeCode)

        // Immediate cold dip 2 minutes later -> blocked by 15 min dwell!
        nowMs += 2 * 60_000L
        val d4 = ctrl.evaluate(coldStatus, coldStatus.zones[0]!!, cfg, cutoffCfg, profile)!!
        assertNull(d4.recommendedModeCode)
    }

    @Test
    fun `AutoHeatSourceController guards offline PRM2 weather, resolves AUTO_HEAT_STRIP, and supports deferred dwell + reset`() {
        var nowMs = 5_000_000L
        val ctrl = AutoHeatSourceController(clockMs = { nowMs })
        val cutoffCfg = AutoHeatCutoffConfig(enabled = true, cutoffTempF = 40, hysteresisF = 3, minDwellMinutes = 15)
        val profile = FurnaceProfile()

        // Offline thermostat (PRM[1]=8 -> systemPower=true, cloudConnected=false) has stale warm PRM[2]=65F and no OAT (255)
        val offlineStatus = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,8,65,68],"Z_sts":{"0":[66,72,72,68,72,50,0,128,128,128,5,0,67,255,0,37]}}""",
        )!!
        val hpCfg = ZoneConfig(zoneId = 0, availableModes = setOf(0, 2, 4, 5, 10, 11))

        // Case 1: outdoorReading != null with tempF == null (e.g. OatAirflowTracker rejected offline PRM[2])
        // MUST NOT fall back to resolveOutdoorTemp()! Falls back safely to Furnace!
        val dOfflineReading = ctrl.evaluate(
            status = offlineStatus,
            zone = offlineStatus.zones[0]!!,
            zoneConfig = hpCfg,
            cutoffConfig = cutoffCfg,
            furnaceProfile = profile,
            outdoorReading = ResolvedOutdoorTemp(tempF = null, source = OutdoorTempSource.NONE, isStagnant = false),
            commitDwellImmediately = false,
        )!!
        assertEquals(HeatSourceTarget.FURNACE, dOfflineReading.target)
        assertEquals(EasyTouchMode.FURNACE.code, dOfflineReading.recommendedModeCode)

        // Case 2: outdoorReading == null with cloudConnected == false -> resolveOutdoorTemp also ignores stale PRM[2]=65F!
        val dOfflineFallback = ctrl.evaluate(
            status = offlineStatus,
            zone = offlineStatus.zones[0]!!,
            zoneConfig = hpCfg,
            cutoffConfig = cutoffCfg,
            furnaceProfile = profile,
            commitDwellImmediately = false,
        )!!
        assertEquals(HeatSourceTarget.FURNACE, dOfflineFallback.target)
        assertEquals(EasyTouchMode.FURNACE.code, dOfflineFallback.recommendedModeCode)

        // Deferred dwell: since commitDwellImmediately = false, still not dwell-locked until recordSwitchApplied(0)
        ctrl.recordSwitchApplied(0)
        nowMs += 60_000L
        val dLocked = ctrl.evaluate(
            status = offlineStatus,
            zone = offlineStatus.zones[0]!!,
            zoneConfig = hpCfg,
            cutoffConfig = cutoffCfg,
            furnaceProfile = profile,
            overrideOutdoorTempF = 35.6, // rounds to 36
        )!!
        assertNull(dLocked.recommendedModeCode)
        assertTrue(dLocked.dwellRemainingSec > 0L)

        // reset() clears dwell and cached outdoor temps across thermostat switches
        ctrl.reset()

        // Heat Strip-only zone in AUTO_FURNACE (11) with warm outdoor 42.6F (rounds to 43F >= 43F return threshold)
        // MUST recommend AUTO_HEAT_STRIP (9), NOT unsupported AUTO_HEAT_PUMP (10)!
        val stripCfg = ZoneConfig(zoneId = 0, availableModes = setOf(0, 2, 4, 7, 9, 11))
        val autoFurnaceSt = EasyTouchCodec.parseStatus(
            """{"SN":"350000001","PRM":[0,15,43,68],"Z_sts":{"0":[66,72,72,68,72,50,0,128,128,128,11,0,67,255,0,4]}}""",
        )!!
        val dStrip = ctrl.evaluate(
            status = autoFurnaceSt,
            zone = autoFurnaceSt.zones[0]!!,
            zoneConfig = stripCfg,
            cutoffConfig = cutoffCfg,
            furnaceProfile = profile,
            overrideOutdoorTempF = 42.6, // roundToInt() == 43 (>= 40+3)
        )!!
        assertEquals(EasyTouchMode.AUTO_HEAT_STRIP.code, dStrip.recommendedModeCode)

        // Multi-threaded stress check on synchronized evaluate / recordSwitchApplied / reset
        val pool = Executors.newFixedThreadPool(4)
        val failure = AtomicReference<Throwable?>(null)
        val latch = CountDownLatch(4)
        try {
            for (t in 0 until 4) {
                pool.submit {
                    try {
                        for (i in 0 until 150) {
                            when (i % 5) {
                                0 -> ctrl.reset()
                                1 -> ctrl.recordSwitchApplied(0)
                                else -> assertNotNull(
                                    ctrl.evaluate(autoFurnaceSt, autoFurnaceSt.zones[0]!!, stripCfg, cutoffCfg, profile, overrideOutdoorTempF = 35.0 + (i % 15))
                                )
                            }
                        }
                    } catch (err: Throwable) {
                        failure.compareAndSet(null, err)
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue(latch.await(10, TimeUnit.SECONDS))
            assertNull(failure.get())
        } finally {
            pool.shutdownNow()
        }
    }
}
