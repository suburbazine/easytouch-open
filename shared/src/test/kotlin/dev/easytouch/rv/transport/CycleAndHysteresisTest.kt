package dev.easytouch.rv.transport

import dev.easytouch.rv.protocol.AutoHeatCutoffConfig
import dev.easytouch.rv.protocol.EasyTouchCodec
import dev.easytouch.rv.protocol.EasyTouchMode
import dev.easytouch.rv.protocol.FurnaceFuelType
import dev.easytouch.rv.protocol.FurnaceProfile
import dev.easytouch.rv.protocol.FurnaceSystemStyle
import dev.easytouch.rv.protocol.HvacActiveState
import dev.easytouch.rv.protocol.ZoneConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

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
}
