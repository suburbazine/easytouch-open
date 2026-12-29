package dev.easytouch.rv.mob

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobProtocolAndCoordinatorTest {

    private val rvThermostatMac = "AA:BB:CC:DD:EE:01"
    private val neighborRvMac = "AA:BB:CC:DD:EE:99"

    @Test
    fun codecRoundTripFitsLegacyBleAdvAndPreservesFields() {
        val hash = MobCodec.thermostatHash24(rvThermostatMac)
        val frame = MobBeaconFrame(
            thermostatHash24 = hash,
            operatorId24 = 0x1A2B3C,
            type = MobFrameType.HANDOFF_REQUEST,
            seq = 42,
            virtualControlActive = true,
            appForeground = false,
            timeoutSec = 15,
            operatorName = "PixelTabletExtraLong",
        )

        val encoded = MobCodec.encode(frame)
        assertEquals(MobCodec.FRAME_LENGTH, encoded.size)
        // Legacy BLE ADV limit check: 3B flags + (2B header + 2B companyId + 20B payload) = 27B <= 31B
        assertTrue(3 + 4 + encoded.size <= 31)

        val decoded = MobCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals(hash, decoded!!.thermostatHash24)
        assertEquals(0x1A2B3C, decoded.operatorId24)
        assertEquals(MobFrameType.HANDOFF_REQUEST, decoded.type)
        assertEquals(42, decoded.seq)
        assertTrue(decoded.virtualControlActive)
        assertFalse(decoded.appForeground)
        assertEquals(15, decoded.timeoutSec)
        assertEquals("PixelTab", decoded.operatorName)
    }

    @Test
    fun codecRejectsInvalidMagicOrShortPayloadAndIsolatesRvs() {
        assertNull(MobCodec.decode(ByteArray(8)))
        val badMagic = ByteArray(MobCodec.FRAME_LENGTH)
        badMagic[0] = 0x00
        badMagic[1] = 0x01
        assertNull(MobCodec.decode(badMagic))

        val h1 = MobCodec.thermostatHash24(rvThermostatMac)
        val h2 = MobCodec.thermostatHash24(neighborRvMac)
        assertNotEquals(0, h1)
        assertNotEquals(0, h2)
        assertNotEquals(h1, h2)
        assertEquals(h1, MobCodec.thermostatHash24("aa:bb:cc:dd:ee:01"))
    }

    @Test
    fun afkPrimaryAutoYieldsAfterTimeoutAndChallengerAssumesControl() {
        var nowMs = 1_000_000L
        val primary = MobCoordinator(clockMs = { nowMs })
        val challenger = MobCoordinator(clockMs = { nowMs })

        val cfgA = MobConfig(
            enabled = true,
            operatorName = "PhoneA",
            operatorId24 = 0x111111,
            handoffTimeoutSeconds = 15,
            leaseTimeoutSeconds = 25,
        )
        val cfgB = MobConfig(
            enabled = true,
            operatorName = "PhoneB",
            operatorId24 = 0x222222,
            handoffTimeoutSeconds = 15,
            leaseTimeoutSeconds = 25,
        )

        // Primary holds BLE and starts advertising PRIMARY_LEASE
        val aStart = primary.updateContext(cfgA, rvThermostatMac, isBleConnected = true, isVirtualControlActive = true, isAppForeground = false)
        val leaseAdv = aStart.filterIsInstance<MobAction.StartAdvertising>().single().frame
        assertEquals(MobFrameType.PRIMARY_LEASE, leaseAdv.type)
        assertEquals(MobRole.PRIMARY, primary.snapshot().role)

        // Challenger hears PRIMARY_LEASE and defers BLE dialing
        challenger.updateContext(cfgB, rvThermostatMac, isBleConnected = false, isVirtualControlActive = false, isAppForeground = true)
        challenger.onBeaconReceived(leaseAdv, rssi = -62)
        assertTrue(challenger.shouldDeferBleToPrimary())
        assertEquals("PhoneA", challenger.snapshot().activePrimary?.operatorName)

        // Challenger taps "Take Control" -> emits HANDOFF_REQUEST
        val bReq = challenger.requestPrimaryControl()
        val reqFrame = bReq.filterIsInstance<MobAction.StartAdvertising>().single().frame
        assertEquals(MobFrameType.HANDOFF_REQUEST, reqFrame.type)
        assertEquals(MobRole.REQUESTING_HANDOFF, challenger.snapshot().role)

        // Primary receives HANDOFF_REQUEST -> enters YIELD_PENDING and pops notification
        val aChal = primary.onBeaconReceived(reqFrame, rssi = -60)
        assertEquals(MobRole.YIELD_PENDING, primary.snapshot().role)
        assertEquals(1, aChal.filterIsInstance<MobAction.NotifyIncomingChallenge>().size)

        // Duplicate BLE adv packets for the same challenge must not spam notifications
        assertTrue(primary.onBeaconReceived(reqFrame, rssi = -61).isEmpty())

        // 10s elapsed: still waiting (5s left)
        nowMs += 10_000L
        assertTrue(primary.tick().isEmpty())
        assertEquals(5, primary.snapshot().incomingChallenge?.remainingSec)

        // 15s elapsed: AFK Primary auto-yields!
        nowMs += 5_000L
        val aAutoYield = primary.tick()
        assertTrue(aAutoYield.any { it is MobAction.ReleaseThermostatBle })
        assertTrue(aAutoYield.any { it is MobAction.DismissChallengeNotification })
        val yieldedFrame = aAutoYield.filterIsInstance<MobAction.StartAdvertising>().single().frame
        assertEquals(MobFrameType.YIELDED, yieldedFrame.type)
        assertEquals(reqFrame.seq, yieldedFrame.seq)
        assertEquals(MobRole.STANDBY, primary.snapshot().role)
        // Primary stays deferred during post-yield cooldown so it doesn't steal the slot back
        assertTrue(primary.shouldDeferBleToPrimary())

        // Challenger hears YIELDED -> immediately assumes Primary BLE
        val bAssume = challenger.onBeaconReceived(yieldedFrame, rssi = -60)
        assertTrue(bAssume.any { it is MobAction.AssumePrimaryBle })
        assertEquals(MobRole.PRIMARY, challenger.snapshot().role)
        assertFalse(challenger.shouldDeferBleToPrimary())

        // Intermediate Scanning/Connecting BLE updates + stale in-flight lease from PhoneA
        // during the dial grace window must NOT revert Challenger back to Standby!
        nowMs += 500L
        challenger.updateContext(cfgB, rvThermostatMac, isBleConnected = false, isVirtualControlActive = false, isAppForeground = true)
        challenger.onBeaconReceived(leaseAdv, rssi = -64)
        assertEquals(MobRole.PRIMARY, challenger.snapshot().role)
        assertFalse(challenger.shouldDeferBleToPrimary())

        // Challenger completes BLE connection and broadcasts its own PRIMARY_LEASE
        nowMs += 1_000L
        val bConnected = challenger.updateContext(cfgB, rvThermostatMac, isBleConnected = true, isVirtualControlActive = false, isAppForeground = true)
        val bLease = bConnected.filterIsInstance<MobAction.StartAdvertising>().single().frame
        assertEquals(MobFrameType.PRIMARY_LEASE, bLease.type)
        assertEquals("PhoneB", bLease.operatorName)
    }

    @Test
    fun activePrimaryStayPrimaryDeniesChallengerCleanly() {
        var nowMs = 2_000_000L
        val primary = MobCoordinator(clockMs = { nowMs })
        val challenger = MobCoordinator(clockMs = { nowMs })

        val cfgA = MobConfig(enabled = true, operatorName = "Driver", operatorId24 = 0xAAAAAA, handoffTimeoutSeconds = 15)
        val cfgB = MobConfig(enabled = true, operatorName = "CoPilot", operatorId24 = 0xBBBBBB, handoffTimeoutSeconds = 15, autoRequestOnBusy = true)

        val lease = primary.updateContext(cfgA, rvThermostatMac, true, false, true)
            .filterIsInstance<MobAction.StartAdvertising>().single().frame
        challenger.updateContext(cfgB, rvThermostatMac, false, false, true)
        challenger.onBeaconReceived(lease, -55)

        assertTrue(challenger.shouldAutoRequestNow())
        val req = challenger.requestPrimaryControl().filterIsInstance<MobAction.StartAdvertising>().single().frame
        primary.onBeaconReceived(req, -55)

        // Primary taps "Stay Primary"
        val stayActions = primary.stayPrimary()
        assertEquals(MobRole.PRIMARY, primary.snapshot().role)
        assertTrue(stayActions.any { it is MobAction.DismissChallengeNotification })
        val denyFrame = stayActions.filterIsInstance<MobAction.StartAdvertising>().single().frame
        assertEquals(MobFrameType.DENY_ACTIVE, denyFrame.type)

        // Challenger receives DENY_ACTIVE -> back to Standby and does NOT auto-spam again
        val bDeny = challenger.onBeaconReceived(denyFrame, -55)
        assertEquals(MobRole.STANDBY, challenger.snapshot().role)
        assertTrue(bDeny.any { it is MobAction.StopAdvertising })
        assertFalse(challenger.shouldAutoRequestNow())

        // After deny burst finishes (4s), Primary resumes PRIMARY_LEASE beacon
        nowMs += 4_500L
        val afterBurst = primary.tick()
        val resumedLease = afterBurst.filterIsInstance<MobAction.StartAdvertising>().single().frame
        assertEquals(MobFrameType.PRIMARY_LEASE, resumedLease.type)
    }

    @Test
    fun silentPrimaryFallbackAndStaleLeaseExpiration() {
        var nowMs = 3_000_000L
        val challenger = MobCoordinator(clockMs = { nowMs })
        val cfgB = MobConfig(
            enabled = true,
            operatorName = "Tablet",
            operatorId24 = 0x333333,
            handoffTimeoutSeconds = 10,
            leaseTimeoutSeconds = 20,
        )

        challenger.updateContext(cfgB, rvThermostatMac, false, false, true)
        val ghostLease = MobBeaconFrame(
            thermostatHash24 = MobCodec.thermostatHash24(rvThermostatMac),
            operatorId24 = 0x444444,
            type = MobFrameType.PRIMARY_LEASE,
            seq = 0,
            operatorName = "Ghost",
        )
        challenger.onBeaconReceived(ghostLease, -70)
        assertTrue(challenger.shouldDeferBleToPrimary())

        // Case 1: Stale lease expires after >20s silence -> Challenger can freely reclaim BLE
        nowMs += 21_000L
        challenger.tick()
        assertNull(challenger.snapshot().activePrimary)
        assertFalse(challenger.shouldDeferBleToPrimary())

        // Case 2: Requesting handoff when Primary is deaf/killed -> assumes Primary after timeout + 2s grace
        challenger.onBeaconReceived(ghostLease, -70)
        challenger.requestPrimaryControl()
        nowMs += 12_000L
        val fallback = challenger.tick()
        assertTrue(fallback.any { it is MobAction.AssumePrimaryBle })
        assertEquals(MobRole.PRIMARY, challenger.snapshot().role)

        // If BLE still fails to connect after dial grace (10s), safely return to Standby
        nowMs += 10_500L
        challenger.tick()
        assertEquals(MobRole.STANDBY, challenger.snapshot().role)
    }

    @Test
    fun neighboringRvBeaconsAreCompletelyIgnored() {
        val local = MobCoordinator()
        val cfg = MobConfig(enabled = true, operatorName = "MyPhone", operatorId24 = 0x555555)
        local.updateContext(cfg, rvThermostatMac, isBleConnected = true, isVirtualControlActive = false, isAppForeground = true)

        val neighborChallenge = MobBeaconFrame(
            thermostatHash24 = MobCodec.thermostatHash24(neighborRvMac),
            operatorId24 = 0x666666,
            type = MobFrameType.HANDOFF_REQUEST,
            seq = 7,
            operatorName = "Neighbor",
        )
        val actions = local.onBeaconReceived(neighborChallenge, -50)
        assertTrue(actions.isEmpty())
        assertEquals(MobRole.PRIMARY, local.snapshot().role)
        assertNull(local.snapshot().incomingChallenge)
    }
}
