package dev.easytouch.rv.mob

enum class MobRole(val label: String) {
    DISABLED("Off"),
    PRIMARY("Primary"),
    YIELD_PENDING("Handoff Requested"),
    STANDBY("Standby"),
    REQUESTING_HANDOFF("Requesting Control"),
}

data class MobPeerInfo(
    val operatorId24: Int,
    val operatorName: String,
    val rssi: Int,
    val lastSeenMs: Long,
    val virtualControlActive: Boolean,
    val appForeground: Boolean,
)

data class MobPendingChallenge(
    val challengerId24: Int,
    val challengerName: String,
    val seq: Int,
    val startedAtMs: Long,
    val timeoutSec: Int,
    val remainingSec: Int,
)

data class MobSnapshot(
    val enabled: Boolean = false,
    val role: MobRole = MobRole.DISABLED,
    val selfName: String = "",
    val activePrimary: MobPeerInfo? = null,
    val incomingChallenge: MobPendingChallenge? = null,
    val outgoingRequestRemainingSec: Int = 0,
    val statusLine: String = "MOB Mode off",
    val canRequestControl: Boolean = false,
)

sealed class MobAction {
    data class StartAdvertising(val frame: MobBeaconFrame) : MobAction()
    data object StopAdvertising : MobAction()
    data class NotifyIncomingChallenge(val challenge: MobPendingChallenge) : MobAction()
    data object DismissChallengeNotification : MobAction()
    data class ReleaseThermostatBle(val reason: String) : MobAction()
    data class AssumePrimaryBle(val reason: String) : MobAction()
    data class Banner(val message: String) : MobAction()
}

/**
 * Pure Kotlin state machine for Multi-Operator Beacon (MOB Mode).
 *
 * Coordinates clean, notification-backed handoffs of EasyTouch's single BLE slot across
 * multiple phones/tablets without requiring Wi-Fi or cloud access, ensuring an AFK operator
 * can never monopolize the thermostat.
 */
class MobCoordinator(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()

    private var config: MobConfig = MobConfig()
    private var targetHash24: Int = 0
    private var bleConnected: Boolean = false
    private var virtualControlActive: Boolean = false
    private var appForeground: Boolean = true

    private var role: MobRole = MobRole.DISABLED
    private var activePrimary: MobPeerInfo? = null
    private var incomingChallenge: MobPendingChallenge? = null
    private var lastHandledChallengeKey: Long = -1L

    private var outgoingSeq: Int = 1
    private var outgoingStartedAtMs: Long = 0L
    private var outgoingTimeoutSec: Int = 15

    // Burst beacon window for YIELDED / DENY_ACTIVE announcements
    private var burstFrame: MobBeaconFrame? = null
    private var burstUntilMs: Long = 0L
    private var yieldedUntilMs: Long = 0L
    private var assumingUntilMs: Long = 0L
    private var lastYieldedPeerId: Int = 0
    private var autoRequestedPeerId: Int = 0

    private var lastAdvertisedFrame: MobBeaconFrame? = null

    fun snapshot(): MobSnapshot = synchronized(lock) { buildSnapshotLocked(clockMs()) }

    /**
     * True when the local arbiter should stay off the thermostat's BLE slot because another
     * operator currently holds the Primary lease, we are actively awaiting a handoff response,
     * or we just yielded the slot to a peer.
     */
    fun shouldDeferBleToPrimary(): Boolean = synchronized(lock) {
        if (!config.enabled) return false
        val now = clockMs()
        if (bleConnected || now < assumingUntilMs) return false
        role == MobRole.REQUESTING_HANDOFF || activePrimary != null || now < yieldedUntilMs
    }

    /**
     * True when Auto-Request When Busy is enabled and the local foreground operator is in
     * Standby behind an active peer lease (not in post-yield cooldown and not already requested
     * against this peer).
     */
    fun shouldAutoRequestNow(): Boolean = synchronized(lock) {
        if (!config.enabled || !config.autoRequestOnBusy || !appForeground) return false
        if (bleConnected || role != MobRole.STANDBY) return false
        val now = clockMs()
        if (now < yieldedUntilMs || now < assumingUntilMs) return false
        val peer = activePrimary ?: return false
        peer.operatorId24 != autoRequestedPeerId
    }

    fun updateContext(
        newConfig: MobConfig,
        thermostatKey: String,
        isBleConnected: Boolean,
        isVirtualControlActive: Boolean,
        isAppForeground: Boolean,
    ): List<MobAction> = synchronized(lock) {
        val now = clockMs()
        val prevEnabled = config.enabled
        val newHash = MobCodec.thermostatHash24(thermostatKey)
        val hashChanged = newHash != targetHash24

        config = newConfig
        targetHash24 = newHash
        bleConnected = isBleConnected
        virtualControlActive = isVirtualControlActive
        appForeground = isAppForeground

        val actions = mutableListOf<MobAction>()

        if (!config.enabled || targetHash24 == 0) {
            if (prevEnabled || role != MobRole.DISABLED) {
                role = MobRole.DISABLED
                activePrimary = null
                incomingChallenge = null
                burstFrame = null
                burstUntilMs = 0L
                yieldedUntilMs = 0L
                assumingUntilMs = 0L
                lastYieldedPeerId = 0
                autoRequestedPeerId = 0
                actions += MobAction.DismissChallengeNotification
                stopAdvIfNeededLocked()?.let { actions += it }
            }
            return actions
        }

        if (hashChanged) {
            activePrimary = null
            incomingChallenge = null
            burstFrame = null
            yieldedUntilMs = 0L
            assumingUntilMs = 0L
            lastYieldedPeerId = 0
            autoRequestedPeerId = 0
            actions += MobAction.DismissChallengeNotification
        }

        if (bleConnected) {
            activePrimary = null
            assumingUntilMs = 0L
            lastYieldedPeerId = 0
            autoRequestedPeerId = 0
            if (role != MobRole.YIELD_PENDING) {
                role = MobRole.PRIMARY
            }
        } else if (role == MobRole.DISABLED) {
            role = MobRole.STANDBY
        } else if ((role == MobRole.PRIMARY || role == MobRole.YIELD_PENDING) && now >= assumingUntilMs) {
            // Lost BLE connection while primary (outside active assume-primary dial grace)
            if (incomingChallenge != null) {
                incomingChallenge = null
                actions += MobAction.DismissChallengeNotification
            }
            role = MobRole.STANDBY
        }

        actions += reconcileAdvertisingLocked(now)
        actions
    }

    fun onBeaconReceived(frame: MobBeaconFrame, rssi: Int): List<MobAction> = synchronized(lock) {
        if (!config.enabled || targetHash24 == 0) return emptyList()
        if (frame.thermostatHash24 != targetHash24) return emptyList()
        if (frame.operatorId24 == config.operatorId24 || frame.operatorId24 == 0) return emptyList()

        val now = clockMs()
        val peerName = frame.operatorName.ifBlank { "Op-${frame.operatorId24.toString(16).takeLast(4).uppercase()}" }
        val actions = mutableListOf<MobAction>()

        when (frame.type) {
            MobFrameType.PRIMARY_LEASE -> {
                val ignoreStaleFromYieldingPeer = now < assumingUntilMs &&
                    (lastYieldedPeerId == 0 || frame.operatorId24 == lastYieldedPeerId)
                if (!bleConnected && !ignoreStaleFromYieldingPeer) {
                    activePrimary = MobPeerInfo(
                        operatorId24 = frame.operatorId24,
                        operatorName = peerName,
                        rssi = rssi,
                        lastSeenMs = now,
                        virtualControlActive = frame.virtualControlActive,
                        appForeground = frame.appForeground,
                    )
                    if (role == MobRole.DISABLED) {
                        role = MobRole.STANDBY
                    }
                }
            }

            MobFrameType.HANDOFF_REQUEST -> {
                if (bleConnected && (role == MobRole.PRIMARY || role == MobRole.YIELD_PENDING)) {
                    val key = (frame.operatorId24.toLong() shl 8) or (frame.seq.toLong() and 0xFFL)
                    if (key == lastHandledChallengeKey) {
                        return emptyList()
                    }
                    // Already tracking this exact challenge? Ignore duplicate adv packets
                    val cur = incomingChallenge
                    if (cur != null && cur.challengerId24 == frame.operatorId24 && cur.seq == frame.seq) {
                        return emptyList()
                    }
                    val effectiveTimeout = minOf(
                        config.handoffTimeoutSeconds.coerceIn(5, 60),
                        frame.timeoutSec.coerceIn(5, 60),
                    )
                    val challenge = MobPendingChallenge(
                        challengerId24 = frame.operatorId24,
                        challengerName = peerName,
                        seq = frame.seq,
                        startedAtMs = now,
                        timeoutSec = effectiveTimeout,
                        remainingSec = effectiveTimeout,
                    )
                    incomingChallenge = challenge
                    role = MobRole.YIELD_PENDING
                    actions += MobAction.NotifyIncomingChallenge(challenge)
                }
            }

            MobFrameType.YIELDED -> {
                if (role == MobRole.REQUESTING_HANDOFF && frame.seq == (outgoingSeq and 0xFF)) {
                    role = MobRole.PRIMARY
                    activePrimary = null
                    yieldedUntilMs = 0L
                    assumingUntilMs = now + ASSUME_GRACE_MS
                    lastYieldedPeerId = frame.operatorId24
                    autoRequestedPeerId = 0
                    stopAdvIfNeededLocked()?.let { actions += it }
                    actions += MobAction.Banner("$peerName yielded BLE slot — assuming Primary control!")
                    actions += MobAction.AssumePrimaryBle("MOB handoff accepted by $peerName")
                } else if (activePrimary?.operatorId24 == frame.operatorId24) {
                    activePrimary = null
                    autoRequestedPeerId = 0
                }
            }

            MobFrameType.DENY_ACTIVE -> {
                if (role == MobRole.REQUESTING_HANDOFF && frame.seq == (outgoingSeq and 0xFF)) {
                    role = MobRole.STANDBY
                    autoRequestedPeerId = frame.operatorId24
                    stopAdvIfNeededLocked()?.let { actions += it }
                    actions += MobAction.Banner("$peerName is actively controlling the thermostat (Stay Primary).")
                }
            }
        }

        actions
    }

    /**
     * Secondary operator requests primary BLE control from the current Primary operator.
     */
    fun requestPrimaryControl(): List<MobAction> = synchronized(lock) {
        if (!config.enabled || targetHash24 == 0) return emptyList()
        if (bleConnected) return emptyList()
        val now = clockMs()
        outgoingSeq = ((outgoingSeq + 1) and 0xFF).let { if (it == 0) 1 else it }
        outgoingStartedAtMs = now
        outgoingTimeoutSec = config.handoffTimeoutSeconds.coerceIn(5, 60)
        role = MobRole.REQUESTING_HANDOFF
        yieldedUntilMs = 0L
        autoRequestedPeerId = activePrimary?.operatorId24 ?: 0

        val actions = mutableListOf<MobAction>()
        actions += reconcileAdvertisingLocked(now)
        val target = activePrimary?.operatorName ?: "current operator"
        actions += MobAction.Banner("Requesting Primary control from $target (${outgoingTimeoutSec}s timeout)…")
        actions
    }

    fun cancelHandoffRequest(): List<MobAction> = synchronized(lock) {
        if (role != MobRole.REQUESTING_HANDOFF) return emptyList()
        role = MobRole.STANDBY
        listOfNotNull(stopAdvIfNeededLocked(), MobAction.Banner("Canceled MOB handoff request."))
    }

    /**
     * Primary operator taps "Stay Primary" on the notification or in-app banner.
     */
    fun stayPrimary(): List<MobAction> = synchronized(lock) {
        val challenge = incomingChallenge ?: return emptyList()
        val now = clockMs()
        lastHandledChallengeKey = (challenge.challengerId24.toLong() shl 8) or (challenge.seq.toLong() and 0xFFL)
        incomingChallenge = null
        role = if (bleConnected) MobRole.PRIMARY else MobRole.STANDBY

        burstFrame = MobBeaconFrame(
            thermostatHash24 = targetHash24,
            operatorId24 = config.operatorId24,
            type = MobFrameType.DENY_ACTIVE,
            seq = challenge.seq,
            virtualControlActive = virtualControlActive,
            appForeground = appForeground,
            timeoutSec = config.handoffTimeoutSeconds,
            operatorName = effectiveSelfNameLocked(),
        )
        burstUntilMs = now + DENY_BURST_MS

        val actions = mutableListOf<MobAction>(
            MobAction.DismissChallengeNotification,
            MobAction.Banner("Kept Primary control (declined ${challenge.challengerName})."),
        )
        actions += reconcileAdvertisingLocked(now)
        actions
    }

    /**
     * Primary operator taps "Yield Now" (or auto-yields when AFK timeout hits 0).
     */
    fun yieldNow(autoExpired: Boolean = false): List<MobAction> = synchronized(lock) {
        val now = clockMs()
        val challenge = incomingChallenge
        val seq = challenge?.seq ?: 0
        val challengerName = challenge?.challengerName ?: "another operator"
        if (challenge != null) {
            lastHandledChallengeKey = (challenge.challengerId24.toLong() shl 8) or (challenge.seq.toLong() and 0xFFL)
        }
        incomingChallenge = null
        bleConnected = false
        role = MobRole.STANDBY
        // Stay yielded long enough for the challenger to connect and start its own PRIMARY_LEASE
        yieldedUntilMs = now + POST_YIELD_COOLDOWN_MS

        burstFrame = MobBeaconFrame(
            thermostatHash24 = targetHash24,
            operatorId24 = config.operatorId24,
            type = MobFrameType.YIELDED,
            seq = seq,
            virtualControlActive = false,
            appForeground = appForeground,
            timeoutSec = config.handoffTimeoutSeconds,
            operatorName = effectiveSelfNameLocked(),
        )
        burstUntilMs = now + YIELD_BURST_MS

        val reason = if (autoExpired) {
            "MOB handoff timeout expired — auto-yielded BLE slot to $challengerName"
        } else {
            "Yielded BLE slot to $challengerName"
        }

        val actions = mutableListOf<MobAction>(
            MobAction.DismissChallengeNotification,
            MobAction.ReleaseThermostatBle(reason),
            MobAction.Banner(reason),
        )
        actions += reconcileAdvertisingLocked(now)
        actions
    }

    /**
     * Periodic 1-second tick advancing challenge countdowns, request timeouts, burst beacons,
     * and stale Primary lease expiration.
     */
    fun tick(): List<MobAction> = synchronized(lock) {
        if (!config.enabled || targetHash24 == 0) return emptyList()
        val now = clockMs()
        val actions = mutableListOf<MobAction>()

        // 1. Expire finished burst beacon (YIELDED / DENY_ACTIVE)
        if (burstFrame != null && now >= burstUntilMs) {
            burstFrame = null
            burstUntilMs = 0L
            actions += reconcileAdvertisingLocked(now)
        }

        // 2. Expire stale peer Primary lease (operator walked away / phone died)
        val peer = activePrimary
        val leaseTtlMs = config.leaseTimeoutSeconds.coerceIn(10, 120) * 1_000L
        if (peer != null && (now - peer.lastSeenMs) > leaseTtlMs) {
            activePrimary = null
            autoRequestedPeerId = 0
        }

        // 2b. If AssumePrimary dial window elapsed without BLE connecting, return to Standby
        if (assumingUntilMs > 0L && now >= assumingUntilMs) {
            assumingUntilMs = 0L
            lastYieldedPeerId = 0
            if (!bleConnected && role == MobRole.PRIMARY) {
                role = MobRole.STANDBY
            }
        }

        // 3. Advance incoming challenge countdown on Primary (auto-yield AFK Primary at 0s!)
        val ch = incomingChallenge
        if (role == MobRole.YIELD_PENDING && ch != null) {
            val elapsedSec = ((now - ch.startedAtMs) / 1_000L).toInt().coerceAtLeast(0)
            val rem = (ch.timeoutSec - elapsedSec).coerceAtLeast(0)
            incomingChallenge = ch.copy(remainingSec = rem)
            if (rem <= 0) {
                actions += yieldNow(autoExpired = true)
                return actions
            }
        }

        // 4. Advance outgoing handoff request timeout on Challenger
        if (role == MobRole.REQUESTING_HANDOFF) {
            val elapsedSec = ((now - outgoingStartedAtMs) / 1_000L).toInt().coerceAtLeast(0)
            // Wait timeoutSec + 2s grace for Primary's YIELDED frame to arrive; if silent, assume slot is free
            if (elapsedSec >= outgoingTimeoutSec + 2) {
                role = MobRole.PRIMARY
                lastYieldedPeerId = activePrimary?.operatorId24 ?: 0
                activePrimary = null
                assumingUntilMs = now + ASSUME_GRACE_MS
                autoRequestedPeerId = 0
                stopAdvIfNeededLocked()?.let { actions += it }
                actions += MobAction.Banner("Handoff timeout elapsed — assuming Primary BLE control!")
                actions += MobAction.AssumePrimaryBle("MOB request timeout elapsed")
                return actions
            }
        }

        actions
    }

    private fun reconcileAdvertisingLocked(now: Long): List<MobAction> {
        val desired: MobBeaconFrame? = when {
            burstFrame != null && now < burstUntilMs -> burstFrame
            role == MobRole.REQUESTING_HANDOFF -> MobBeaconFrame(
                thermostatHash24 = targetHash24,
                operatorId24 = config.operatorId24,
                type = MobFrameType.HANDOFF_REQUEST,
                seq = outgoingSeq,
                virtualControlActive = virtualControlActive,
                appForeground = appForeground,
                timeoutSec = outgoingTimeoutSec,
                operatorName = effectiveSelfNameLocked(),
            )
            bleConnected && (role == MobRole.PRIMARY || role == MobRole.YIELD_PENDING) -> MobBeaconFrame(
                thermostatHash24 = targetHash24,
                operatorId24 = config.operatorId24,
                type = MobFrameType.PRIMARY_LEASE,
                seq = 0,
                virtualControlActive = virtualControlActive,
                appForeground = appForeground,
                timeoutSec = config.handoffTimeoutSeconds,
                operatorName = effectiveSelfNameLocked(),
            )
            else -> null
        }

        if (desired == null) {
            return listOfNotNull(stopAdvIfNeededLocked())
        }
        if (desired == lastAdvertisedFrame) return emptyList()
        lastAdvertisedFrame = desired
        return listOf(MobAction.StartAdvertising(desired))
    }

    private fun stopAdvIfNeededLocked(): MobAction? {
        if (lastAdvertisedFrame == null) return null
        lastAdvertisedFrame = null
        return MobAction.StopAdvertising
    }

    private fun effectiveSelfNameLocked(): String =
        config.operatorName.trim().ifBlank { "Op-${config.operatorId24.toString(16).takeLast(3).uppercase()}" }.take(8)

    private fun buildSnapshotLocked(now: Long): MobSnapshot {
        if (!config.enabled) {
            return MobSnapshot(enabled = false, role = MobRole.DISABLED, statusLine = "MOB Mode off")
        }
        val outRem = if (role == MobRole.REQUESTING_HANDOFF) {
            val elapsed = ((now - outgoingStartedAtMs) / 1_000L).toInt().coerceAtLeast(0)
            (outgoingTimeoutSec - elapsed).coerceAtLeast(0)
        } else 0

        val ch = incomingChallenge
        val peer = activePrimary
        val statusLine = when (role) {
            MobRole.DISABLED -> "MOB Mode off"
            MobRole.PRIMARY -> "MOB Primary (${effectiveSelfNameLocked()}) · Beacon active"
            MobRole.YIELD_PENDING -> "Handoff requested by ${ch?.challengerName ?: "peer"} (${ch?.remainingSec ?: 0}s)"
            MobRole.REQUESTING_HANDOFF -> "Requesting Primary from ${peer?.operatorName ?: "peer"} (${outRem}s)…"
            MobRole.STANDBY -> if (peer != null) {
                "Primary: ${peer.operatorName}${if (peer.virtualControlActive) " · BT Ctrl" else ""}"
            } else if (now < yieldedUntilMs) {
                "Yielded BLE slot — tap Take Control to reclaim"
            } else {
                "MOB Standby — ready to take Primary"
            }
        }
        return MobSnapshot(
            enabled = true,
            role = role,
            selfName = effectiveSelfNameLocked(),
            activePrimary = peer,
            incomingChallenge = ch,
            outgoingRequestRemainingSec = outRem,
            statusLine = statusLine,
            canRequestControl = !bleConnected && role != MobRole.REQUESTING_HANDOFF,
        )
    }

    companion object {
        private const val YIELD_BURST_MS = 5_000L
        private const val DENY_BURST_MS = 4_000L
        private const val POST_YIELD_COOLDOWN_MS = 18_000L
        private const val ASSUME_GRACE_MS = 10_000L
    }
}
