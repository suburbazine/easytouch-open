package dev.easytouch.rv.sensors

import dev.easytouch.rv.protocol.AutoHeatCutoffConfig
import dev.easytouch.rv.protocol.EasyTouchMode
import dev.easytouch.rv.protocol.FurnaceProfile
import dev.easytouch.rv.protocol.ThermostatStatus
import dev.easytouch.rv.protocol.ZoneConfig
import dev.easytouch.rv.protocol.ZoneStatus
import dev.easytouch.rv.transport.AutoHeatSourceController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OatAirflowAndSweepTest {

    private fun zone(
        zoneId: Int = 0,
        modeNum: Int = EasyTouchMode.HEAT_PUMP.code,
        insideTempF: Int = 68,
        outsideTempF: Int? = 58,
        activityRaw: Int = 0, // Standby / idle
        fanOnlyRaw: Int = 0,
        gasFanRaw: Int = 0,
    ) = ZoneStatus(
        zoneId = zoneId,
        autoHeatSp = 68,
        autoCoolSp = 74,
        coolSp = 72,
        heatSp = 70,
        drySp = 72,
        humiditySp = 50,
        fanOnlyRaw = fanOnlyRaw,
        coolFanRaw = 0x80,
        eleFanRaw = 0x80,
        autoFanRaw = 0x80,
        gasFanRaw = gasFanRaw,
        modeNum = modeNum,
        insideTempF = insideTempF,
        outsideTempF = outsideTempF,
        faultCode = 0,
        activityRaw = activityRaw,
    )

    private fun statusOf(
        zones: Map<Int, ZoneStatus>,
        receivedAtMs: Long,
        weatherTempF: Int? = null,
        systemPower: Boolean = true,
    ) = ThermostatStatus(
        serial = "350000001",
        firmwareRev = "1.0.6.10",
        modelPrefix = "350",
        displayedZone = 0,
        prmFlags = if (systemPower) 0x08 else 0x00,
        systemPower = systemPower,
        wifiConnected = false,
        cloudConnected = false,
        pushEnabled = false,
        scheduleEnabled = false,
        awayMode = false,
        supportsAway = true,
        weatherTempF = weatherTempF,
        faceplateTempF = 68,
        alertUpperF = 95,
        alertLowerF = 45,
        zones = zones,
        receivedAtMs = receivedAtMs,
    )

    @Test
    fun stagnantIdleRoofOatIsFlaggedAndBlockedForControl() {
        var now = 1_000_000L
        val tracker = OatAirflowTracker(clockMs = { now })
        val cfg = OatAirflowConfig(requireAirflowForWallOat = true, minAirflowSeconds = 60, freshnessTtlMinutes = 20)

        // Idle solar-soaked roof OAT reading 118°F on Zone 0
        val st = statusOf(mapOf(0 to zone(zoneId = 0, outsideTempF = 118, activityRaw = 0)), receivedAtMs = now)
        val snaps = tracker.recordStatus(st, cfg)
        assertFalse(snaps[0]!!.isPurgedFresh)
        assertFalse(snaps[0]!!.isAirflowActive)

        val resolved = tracker.resolveForZone(0, st, btExteriorTempF = null, config = cfg)
        assertEquals(OutdoorTempSource.ROOF_OAT_STAGNANT, resolved.source)
        assertTrue(resolved.isStagnant)
        assertNull("Stagnant OAT must not be trusted for control logic", resolved.tempF)
        assertEquals(118.0, resolved.displayTempF!!, 0.01)

        // AutoHeatSourceController must NOT flip modes based on stagnant roof OAT
        val autoCtrl = AutoHeatSourceController(clockMs = { now })
        val zCfg = ZoneConfig.fallbackFor(0, "350")
        val dec = autoCtrl.evaluate(
            status = st,
            zone = st.zones[0]!!,
            zoneConfig = zCfg,
            cutoffConfig = AutoHeatCutoffConfig(enabled = true, cutoffTempF = 40),
            furnaceProfile = FurnaceProfile(),
            outdoorReading = resolved,
        )
        assertNotNull(dec)
        assertNull(dec!!.recommendedModeCode)
        assertTrue(dec.reason.contains("stagnant", ignoreCase = true))
    }

    @Test
    fun perZoneFanAirflowQualifiesOnlyMeasuredZoneAndExpiresAfterTtl() {
        var now = 10_000_000L
        val tracker = OatAirflowTracker(clockMs = { now })
        val cfg = OatAirflowConfig(requireAirflowForWallOat = true, minAirflowSeconds = 60, freshnessTtlMinutes = 20)

        // Zone 0 running Fan Only; Zone 1 idle (stagnant)
        val stStart = statusOf(
            zones = mapOf(
                0 to zone(zoneId = 0, modeNum = EasyTouchMode.FAN_ONLY.code, outsideTempF = 45, activityRaw = 1, fanOnlyRaw = 1),
                1 to zone(zoneId = 1, modeNum = EasyTouchMode.HEAT_PUMP.code, outsideTempF = 58, activityRaw = 0),
            ),
            receivedAtMs = now,
        )
        tracker.recordStatus(stStart, cfg)

        // After 30s — still purging, not yet qualified
        now += 30_000L
        tracker.recordStatus(stStart.copy(receivedAtMs = now), cfg)
        assertFalse(tracker.snapshots(cfg)[0]!!.isPurgedFresh)

        // After 65s — Zone 0 stabilized at 34°F -> verified! Zone 1 still stagnant!
        now += 35_000L
        val stPurged = statusOf(
            zones = mapOf(
                0 to zone(zoneId = 0, modeNum = EasyTouchMode.FAN_ONLY.code, outsideTempF = 34, activityRaw = 1, fanOnlyRaw = 1),
                1 to zone(zoneId = 1, modeNum = EasyTouchMode.HEAT_PUMP.code, outsideTempF = 58, activityRaw = 0),
            ),
            receivedAtMs = now,
        )
        tracker.recordStatus(stPurged, cfg)

        val resZ0 = tracker.resolveForZone(0, stPurged, btExteriorTempF = null, config = cfg)
        val resZ1 = tracker.resolveForZone(1, stPurged, btExteriorTempF = null, config = cfg)
        assertEquals(OutdoorTempSource.ROOF_OAT_SWEPT, resZ0.source)
        assertEquals(34.0, resZ0.tempF!!, 0.01)
        assertFalse(resZ0.isStagnant)

        assertEquals(OutdoorTempSource.ROOF_OAT_STAGNANT, resZ1.source)
        assertNull(resZ1.tempF)
        assertTrue(resZ1.isStagnant)

        // Stop Zone 0 fan; verified 34°F remains trusted for 10 min, then expires past 20 min TTL
        now += 10 * 60_000L
        val stIdle10m = statusOf(
            zones = mapOf(0 to zone(zoneId = 0, modeNum = EasyTouchMode.HEAT_PUMP.code, outsideTempF = 50, activityRaw = 0)),
            receivedAtMs = now,
        )
        tracker.recordStatus(stIdle10m, cfg)
        val resZ0After10m = tracker.resolveForZone(0, stIdle10m, btExteriorTempF = null, config = cfg)
        assertEquals(OutdoorTempSource.ROOF_OAT_SWEPT, resZ0After10m.source)
        assertEquals(34.0, resZ0After10m.tempF!!, 0.01) // Still uses swept 34°F, not solar-soaking 50°F!

        now += 15 * 60_000L // 25m total > 20m TTL
        val resZ0Expired = tracker.resolveForZone(0, stIdle10m.copy(receivedAtMs = now), btExteriorTempF = null, config = cfg)
        assertEquals(OutdoorTempSource.ROOF_OAT_STAGNANT, resZ0Expired.source)
        assertNull(resZ0Expired.tempF)
    }

    @Test
    fun btExteriorSensorAlwaysTakesPriorityWithoutFanSweep() {
        var now = 2_000_000L
        val tracker = OatAirflowTracker(clockMs = { now })
        val cfg = OatAirflowConfig(requireAirflowForWallOat = true, autoFanSweepEnabled = true)
        val st = statusOf(mapOf(0 to zone(zoneId = 0, outsideTempF = 112, activityRaw = 0)), receivedAtMs = now)
        val snaps = tracker.recordStatus(st, cfg)

        val resolved = tracker.resolveForZone(0, st, btExteriorTempF = 73.5, config = cfg)
        assertEquals(OutdoorTempSource.BT_EXTERIOR, resolved.source)
        assertEquals(73.5, resolved.tempF!!, 0.01)
        assertFalse(resolved.isStagnant)

        // Auto sweep coordinator must NOT spin fans when BT Exterior sensor is present
        val coord = OatFanSweepCoordinator(clockMs = { now })
        val action = coord.tick(st, mapOf(0 to ZoneConfig.fallbackFor(0, "350")), "350", snaps, cfg, hasBtExterior = true)
        assertNull(action)
    }

    @Test
    fun subfloorFurnaceWithoutRoofBlowerDoesNotQualifyRoofOat() {
        val furnaceNoRoofFan = zone(
            zoneId = 0,
            modeNum = EasyTouchMode.FURNACE.code,
            outsideTempF = 30,
            activityRaw = 4, // Heating active
            gasFanRaw = 0,   // Subfloor furnace only, roof fan off
        )
        assertFalse(OatAirflowTracker.isZoneMovingAirOverOat(furnaceNoRoofFan, systemPower = true, modelPrefix = "350"))

        val heatPumpHeating = zone(
            zoneId = 0,
            modeNum = EasyTouchMode.HEAT_PUMP.code,
            outsideTempF = 30,
            activityRaw = 4, // Heating active via rooftop heat pump
        )
        assertTrue(OatAirflowTracker.isZoneMovingAirOverOat(heatPumpHeating, systemPower = true, modelPrefix = "350"))
    }

    @Test
    fun fanSweepCoordinatorSweepsAndRestoresPriorModeAndYieldsToUser() {
        var now = 5_000_000L
        val coord = OatFanSweepCoordinator(clockMs = { now })
        val tracker = OatAirflowTracker(clockMs = { now })
        val cfg = OatAirflowConfig(minAirflowSeconds = 45, sweepDurationSeconds = 60, autoFanSweepEnabled = false)
        val zCfgs = mapOf(0 to ZoneConfig.fallbackFor(0, "350"))

        val initialStatus = statusOf(
            zones = mapOf(0 to zone(zoneId = 0, modeNum = EasyTouchMode.AUTO_HEAT_PUMP.code, outsideTempF = 55, activityRaw = 0, fanOnlyRaw = 2)),
            receivedAtMs = now,
        )
        val snaps0 = tracker.recordStatus(initialStatus, cfg)

        // Manual sweep starts Fan Only Low
        coord.requestSweep(0)
        val start = coord.tick(initialStatus, zCfgs, "350", snaps0, cfg, hasBtExterior = false)
        assertTrue(start is OatSweepAction.StartSweep)
        val startAct = start as OatSweepAction.StartSweep
        assertEquals(EasyTouchMode.FAN_ONLY.code, startAct.changes["mode"])
        assertEquals(1, startAct.changes["fanOnly"])

        // Advance 61s while thermostat is in Fan Only -> restores exact prior mode (AUTO_HEAT_PUMP) + fan registers without writing fanOnly
        now += 61_000L
        val fanRunningStatus = statusOf(
            zones = mapOf(0 to zone(zoneId = 0, modeNum = EasyTouchMode.FAN_ONLY.code, outsideTempF = 36, activityRaw = 1, fanOnlyRaw = 1)),
            receivedAtMs = now,
        )
        val snaps1 = tracker.recordStatus(fanRunningStatus, cfg)
        val restore = coord.tick(fanRunningStatus, zCfgs, "350", snaps1, cfg, hasBtExterior = false)
        assertTrue(restore is OatSweepAction.RestoreAfterSweep)
        val restoreAct = restore as OatSweepAction.RestoreAfterSweep
        assertEquals(EasyTouchMode.AUTO_HEAT_PUMP.code, restoreAct.changes["mode"])
        assertEquals(0x80, restoreAct.changes["autoFan"])
        assertEquals(0x80, restoreAct.changes["eleFan"])
        assertNull("Must not send fanOnly alongside non-Fan mode restore", restoreAct.changes["fanOnly"])
        assertEquals(36, restoreAct.capturedOatF)

        // User intervention abort check
        now += 10_000L
        coord.requestSweep(0)
        val start2 = coord.tick(initialStatus.copy(receivedAtMs = now), zCfgs, "350", snaps1, cfg, hasBtExterior = false)
        assertTrue(start2 is OatSweepAction.StartSweep)
        now += 20_000L
        val userSwitchedToCool = statusOf(
            zones = mapOf(0 to zone(zoneId = 0, modeNum = EasyTouchMode.COOL.code, outsideTempF = 75, activityRaw = 2)),
            receivedAtMs = now,
        )
        val abort = coord.tick(userSwitchedToCool, zCfgs, "350", snaps1, cfg, hasBtExterior = false)
        assertTrue(abort is OatSweepAction.AbortedByUser)
        assertNull(coord.activeZoneId)
    }

    @Test
    fun fanSweepNeverInterruptsActiveHeatingAndRestoresCycledAutoFurnace() {
        var now = 9_000_000L
        val coord = OatFanSweepCoordinator(clockMs = { now })
        val tracker = OatAirflowTracker(clockMs = { now })
        val cfg = OatAirflowConfig(minAirflowSeconds = 60, sweepDurationSeconds = 60)
        val zCfgs = mapOf(0 to ZoneConfig.fallbackFor(0, "350"))

        // Active Auto-Furnace heating with Cycled High (0x43 = 67)
        val heatingZone = zone(
            zoneId = 0,
            modeNum = EasyTouchMode.AUTO_FURNACE.code,
            outsideTempF = 31,
            activityRaw = 60,
            fanOnlyRaw = 0,
            gasFanRaw = 67,
        ).copy(autoFanRaw = 67)
        val heatingSt = statusOf(mapOf(0 to heatingZone), receivedAtMs = now)
        val snapsHot = tracker.recordStatus(heatingSt, cfg)

        // Manual sweep request during active heating must NOT switch to Fan Only!
        coord.requestSweep(0)
        val skipped = coord.tick(heatingSt, zCfgs, "350", snapsHot, cfg, hasBtExterior = false)
        assertTrue(skipped is OatSweepAction.SkippedAlreadyActive)
        assertNull(coord.activeZoneId)

        // Idle Auto-Furnace with Cycled High -> sweep runs and restores BOTH autoFan=67 & gasFan=67 without fanOnly=0
        val idleZone = heatingZone.copy(activityRaw = 48)
        val idleSt = statusOf(mapOf(0 to idleZone), receivedAtMs = now)
        val snapsIdle = tracker.recordStatus(idleSt, cfg)
        coord.requestSweep(0)
        val start = coord.tick(idleSt, zCfgs, "350", snapsIdle, cfg, hasBtExterior = false)
        assertTrue(start is OatSweepAction.StartSweep)
        val startAct = start as OatSweepAction.StartSweep
        assertTrue("Default 60s sweep must extend >= minAirflowSeconds + 15", startAct.durationSec >= 75)

        // Poll at 5s confirms FAN_ONLY started (airflow tracking begins)
        now += 5_000L
        val fanOnlySt5 = statusOf(
            mapOf(0 to idleZone.copy(modeNum = EasyTouchMode.FAN_ONLY.code, fanOnlyRaw = 1, activityRaw = 1)),
            receivedAtMs = now,
        )
        assertNull(coord.tick(fanOnlySt5, zCfgs, "350", tracker.recordStatus(fanOnlySt5, cfg), cfg, hasBtExterior = false))

        // At 61s total (56s airflow < 60s minAirflow) the sweep must still be running
        now += 56_000L
        val fanOnlySt61 = fanOnlySt5.copy(receivedAtMs = now)
        assertNull(coord.tick(fanOnlySt61, zCfgs, "350", tracker.recordStatus(fanOnlySt61, cfg), cfg, hasBtExterior = false))

        // At 76s total (71s airflow >= 60s, verified fresh), restores BOTH autoFan=67 & gasFan=67 without fanOnly=0
        now += 15_000L
        val fanOnlySt76 = fanOnlySt61.copy(receivedAtMs = now)
        val restore = coord.tick(fanOnlySt76, zCfgs, "350", tracker.recordStatus(fanOnlySt76, cfg), cfg, hasBtExterior = false)
        assertTrue(restore is OatSweepAction.RestoreAfterSweep)
        val r = restore as OatSweepAction.RestoreAfterSweep
        assertEquals(EasyTouchMode.AUTO_FURNACE.code, r.changes["mode"])
        assertEquals(67, r.changes["autoFan"])
        assertEquals(67, r.changes["gasFan"])
        assertNull(r.changes["fanOnly"])
    }

    @Test
    fun offlineStaleCloudWeatherIsIgnoredInFavorOfZoneOat() {
        val now = 8_000_000L
        val tracker = OatAirflowTracker(clockMs = { now })
        val cfg = OatAirflowConfig(requireAirflowForWallOat = true, minAirflowSeconds = 60)

        // Thermostat offline (cloudConnected=false) has frozen PRM[2]=59F while real zone OAT is 29F!
        val stOffline = statusOf(
            zones = mapOf(0 to zone(zoneId = 0, outsideTempF = 29, activityRaw = 60)),
            receivedAtMs = now,
            weatherTempF = 59,
        )
        assertFalse(stOffline.cloudConnected)
        assertEquals(29, stOffline.outdoorTempF)

        tracker.recordStatus(stOffline, cfg)
        val resolved = tracker.resolveForZone(0, stOffline, btExteriorTempF = null, config = cfg)
        // Must NOT return stale 59F cloud weather!
        assertEquals(OutdoorTempSource.ROOF_OAT_STAGNANT, resolved.source)
        assertEquals(29.0, resolved.displayTempF!!, 0.01)
        assertNull(resolved.tempF)
    }

    @Test
    fun stalePreSweepPollDoesNotPrematurelyAbortAndDefaultSweepVerifiesOat() {
        var now = 12_000_000L
        val coord = OatFanSweepCoordinator(clockMs = { now })
        val tracker = OatAirflowTracker(clockMs = { now })
        val cfg = OatAirflowConfig() // Default: minAirflowSeconds=60, sweepDurationSeconds=60
        val zCfgs = mapOf(0 to ZoneConfig.fallbackFor(0, "350"))

        val idleSt = statusOf(
            zones = mapOf(0 to zone(zoneId = 0, modeNum = EasyTouchMode.HEAT_PUMP.code, outsideTempF = 95, activityRaw = 0)),
            receivedAtMs = now,
        )
        coord.requestSweep(0)
        val start = coord.tick(idleSt, zCfgs, "350", tracker.recordStatus(idleSt, cfg), cfg, hasBtExterior = false)
        assertTrue(start is OatSweepAction.StartSweep)

        // At T=20s (stale 30s Cloud poll still reports pre-sweep HEAT_PUMP): MUST NOT abort or strand zone!
        now += 20_000L
        val stalePoll = idleSt.copy(receivedAtMs = now)
        val at20 = coord.tick(stalePoll, zCfgs, "350", tracker.recordStatus(stalePoll, cfg), cfg, hasBtExterior = false)
        assertNull("Stale pre-sweep poll must not trigger AbortedByUser", at20)
        assertEquals(0, coord.activeZoneId)

        // At T=25s, FAN_ONLY is finally confirmed by thermostat -> airflow clock starts
        now += 5_000L
        val fanSt25 = statusOf(
            zones = mapOf(0 to zone(zoneId = 0, modeNum = EasyTouchMode.FAN_ONLY.code, outsideTempF = 55, activityRaw = 1, fanOnlyRaw = 1)),
            receivedAtMs = now,
        )
        assertNull(coord.tick(fanSt25, zCfgs, "350", tracker.recordStatus(fanSt25, cfg), cfg, hasBtExterior = false))

        // At T=75s (50s of confirmed airflow < 60s minAirflowSeconds): waits until OAT is actually verified!
        now += 50_000L
        val fanSt75 = fanSt25.copy(receivedAtMs = now)
        assertNull(coord.tick(fanSt75, zCfgs, "350", tracker.recordStatus(fanSt75, cfg), cfg, hasBtExterior = false))

        // At T=86s (61s of confirmed airflow >= 60s): OAT verified at 41F -> restores cleanly with verifiedOatF=41!
        now += 11_000L
        val fanSt86 = statusOf(
            zones = mapOf(0 to zone(zoneId = 0, modeNum = EasyTouchMode.FAN_ONLY.code, outsideTempF = 41, activityRaw = 1, fanOnlyRaw = 1)),
            receivedAtMs = now,
        )
        val snaps86 = tracker.recordStatus(fanSt86, cfg)
        assertTrue(snaps86[0]!!.isPurgedFresh)
        assertEquals(41, snaps86[0]!!.verifiedOatF)
        val restore = coord.tick(fanSt86, zCfgs, "350", snaps86, cfg, hasBtExterior = false)
        assertTrue(restore is OatSweepAction.RestoreAfterSweep)
        assertEquals(41, (restore as OatSweepAction.RestoreAfterSweep).capturedOatF)
        assertEquals(EasyTouchMode.HEAT_PUMP.code, restore.changes["mode"])

        // Retry-safe restore: if write dropped and zone is STILL in FAN_ONLY 16s later, coordinator retries restore!
        now += 16_000L
        val stuckFanSt = fanSt86.copy(receivedAtMs = now)
        val retry = coord.tick(stuckFanSt, zCfgs, "350", tracker.recordStatus(stuckFanSt, cfg), cfg, hasBtExterior = false)
        assertTrue("Dropped restore write must retry when zone stays stuck in FAN_ONLY", retry is OatSweepAction.RestoreAfterSweep)
    }

    @Test
    fun autoFurnaceWithZeroGasFanDoesNotCountAsMovingAirAndZoneOffNormalizesToOff() {
        // AUTO_FURNACE (11) with gasFanRaw=0 and autoFanRaw=0x80 (normal cooling auto fan) must NOT move roof air
        val autoFurnaceNoGasFan = zone(
            zoneId = 0,
            modeNum = EasyTouchMode.AUTO_FURNACE.code,
            outsideTempF = 30,
            activityRaw = 60,
            gasFanRaw = 0,
        ).copy(autoFanRaw = 0x80)
        assertFalse(OatAirflowTracker.isZoneMovingAirOverOat(autoFurnaceNoGasFan, systemPower = true, modelPrefix = "350"))

        val autoFurnaceCycledAutoFan = autoFurnaceNoGasFan.copy(autoFanRaw = 0x43)
        assertFalse(OatAirflowTracker.isZoneMovingAirOverOat(autoFurnaceCycledAutoFan, systemPower = true, modelPrefix = "350"))

        // Manual sweep respects systemPower=false and normalizes ZONE_OFF(16) -> OFF(0)
        var now = 15_000_000L
        val coord = OatFanSweepCoordinator(clockMs = { now })
        val cfg = OatAirflowConfig(minAirflowSeconds = 10, sweepDurationSeconds = 25)
        val zCfgs = mapOf(0 to ZoneConfig.fallbackFor(0, "350"))

        val poweredOffSt = statusOf(
            zones = mapOf(0 to zone(zoneId = 0, modeNum = EasyTouchMode.ZONE_OFF.code, outsideTempF = 50, activityRaw = 0)),
            receivedAtMs = now,
            systemPower = false,
        )
        coord.requestSweep(0)
        val skipped = coord.tick(poweredOffSt, zCfgs, "350", emptyMap(), cfg, hasBtExterior = false)
        assertTrue(skipped is OatSweepAction.SkippedAlreadyActive)

        val zoneOffPowerOn = poweredOffSt.copy(systemPower = true, prmFlags = 0x08)
        coord.requestSweep(0)
        val start = coord.tick(zoneOffPowerOn, zCfgs, "350", emptyMap(), cfg, hasBtExterior = false)
        assertTrue(start is OatSweepAction.StartSweep)

        // Simulate backward clock jump -> monotonic guard must prevent negative/rewound elapsed time
        now -= 60_000L
        assertTrue(coord.remainingSeconds() <= 25L)

        // Advance past sweep duration -> restores mode=0 (OFF), not 16 (ZONE_OFF)
        now += 90_000L
        val fanSt = statusOf(
            zones = mapOf(0 to zone(zoneId = 0, modeNum = EasyTouchMode.FAN_ONLY.code, outsideTempF = 40, activityRaw = 1, fanOnlyRaw = 1)),
            receivedAtMs = now,
        )
        val restore = coord.tick(fanSt, zCfgs, "350", emptyMap(), cfg, hasBtExterior = false)
        assertTrue(restore is OatSweepAction.RestoreAfterSweep)
        assertEquals(EasyTouchMode.OFF.code, (restore as OatSweepAction.RestoreAfterSweep).changes["mode"])
    }
}
