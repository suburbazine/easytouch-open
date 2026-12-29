package dev.easytouch.rv.transport

import dev.easytouch.rv.protocol.EasyTouchCodec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class CommandCoalescerTest {

    private fun sampleBaseStatus() = EasyTouchCodec.parseStatus(
        """{"SN":"350000002","PRM":[0,8,70,74],"Z_sts":{"0":[66,74,74,68,72,50,0,128,128,128,2,128,75,70,0,2],"1":[66,74,75,68,72,50,0,128,128,128,4,128,70,70,0,4]}}""",
    )!!

    @Test
    fun `coalesces rapid setpoint adjustments into one Change and applies optimistic overlay`() = runTest {
        var fakeNow = 10_000L
        val dispatched = mutableListOf<Triple<Int, Map<String, Any>, String>>()
        val coalescer = CommandCoalescer(
            scope = this,
            debounceMs = 600L,
            settleSuppressionMs = 2_500L,
            clockMs = { fakeNow },
            onDispatch = { z, map, json ->
                dispatched += Triple(z, map, json)
                true
            },
        )

        val base = sampleBaseStatus()

        // User taps Cool "-" three times quickly: 74 -> 73 -> 72 -> 71
        coalescer.enqueue(0, mapOf("cool_sp" to 73))
        advanceTimeBy(200)
        coalescer.enqueue(0, mapOf("cool_sp" to 72))
        advanceTimeBy(200)
        coalescer.enqueue(0, mapOf("cool_sp" to 71))

        // Optimistic overlay immediately shows 71 before dispatch
        val optimistic = coalescer.applyOptimisticOverlay(base)!!
        assertEquals(71, optimistic.zones[0]!!.coolSp)
        assertTrue(coalescer.shouldIgnoreStaleStatus(fakeNow))
        assertEquals(0, dispatched.size)

        // Advance past debounce -> exactly ONE Change dispatched with cool_sp=71!
        advanceTimeBy(650)
        runCurrent()
        assertEquals(1, dispatched.size)
        assertEquals(71, dispatched[0].second["cool_sp"])

        // During settle window, stale polls are suppressed
        assertTrue(coalescer.shouldIgnoreStaleStatus(fakeNow + 1_000L))
        // After settle window expires, normal polls resume
        assertFalse(coalescer.shouldIgnoreStaleStatus(fakeNow + 3_000L))
    }

    @Test
    fun `never cancels in-flight dispatch preserves overlay and stamps settle window after completion`() = runTest {
        var fakeNow = 50_000L
        val firstDispatchStarted = CompletableDeferred<Unit>()
        val allowFirstFinish = CompletableDeferred<Boolean>()
        val inFlightConcurrency = AtomicInteger(0)
        val maxConcurrency = AtomicInteger(0)
        val dispatched = mutableListOf<Pair<Int, Map<String, Any>>>()

        val coalescer = CommandCoalescer(
            scope = this,
            debounceMs = 500L,
            settleSuppressionMs = 2_500L,
            clockMs = { fakeNow },
            onDispatch = { z, map, _ ->
                val cur = inFlightConcurrency.incrementAndGet()
                maxConcurrency.accumulateAndGet(cur, ::maxOf)
                try {
                    if (dispatched.isEmpty()) {
                        firstDispatchStarted.complete(Unit)
                        val ok = allowFirstFinish.await()
                        dispatched += z to map
                        ok
                    } else {
                        dispatched += z to map
                        true
                    }
                } finally {
                    inFlightConcurrency.decrementAndGet()
                }
            },
        )

        val base = sampleBaseStatus()

        // Queue Z0 and Z1, trigger immediate drain -> Z0 starts in-flight
        coalescer.enqueue(0, mapOf("cool_sp" to 71), immediate = false)
        coalescer.enqueue(1, mapOf("heat_sp" to 66), immediate = true)
        runCurrent()
        firstDispatchStarted.await()

        // While Z0 is in-flight: overlay MUST still show Z0=71 AND Z1=66, syncing=true, stale ignored=true
        assertTrue(coalescer.isSyncing.value)
        assertTrue(coalescer.shouldIgnoreStaleStatus(fakeNow))
        val midOverlay = coalescer.applyOptimisticOverlay(base)!!
        assertEquals(71, midOverlay.zones[0]!!.coolSp)
        assertEquals(66, midOverlay.zones[1]!!.heatSp)

        // Advance time 4s while first write is still in-flight (longer than 2.5s settle window!)
        fakeNow += 4_000L
        assertTrue("In-flight dispatch must still suppress stale polls", coalescer.shouldIgnoreStaleStatus(fakeNow))

        // User taps Z0 again mid-flight -> MUST NOT cancel in-flight Z0, and overlay layers pending 70 over in-flight 71!
        coalescer.enqueue(0, mapOf("cool_sp" to 70), immediate = true)
        runCurrent()
        assertEquals(70, coalescer.applyOptimisticOverlay(base)!!.zones[0]!!.coolSp)
        assertEquals(1, maxConcurrency.get())

        // Allow first dispatch to complete -> Z1 and second Z0 batch drain sequentially without loss!
        allowFirstFinish.complete(true)
        runCurrent()
        coalescer.flushNow()

        assertEquals(1, maxConcurrency.get())
        assertEquals(3, dispatched.size)
        assertEquals(0 to 71, dispatched[0].first to dispatched[0].second["cool_sp"])
        assertEquals(1 to 66, dispatched[1].first to dispatched[1].second["heat_sp"])
        assertEquals(0 to 70, dispatched[2].first to dispatched[2].second["cool_sp"])
        assertFalse(coalescer.isSyncing.value)

        // Settle window stamped AFTER dispatch finished at fakeNow (54_000L)
        assertTrue(coalescer.shouldIgnoreStaleStatus(fakeNow + 2_000L))
        assertFalse(coalescer.shouldIgnoreStaleStatus(fakeNow + 2_600L))
    }

    @Test
    fun `failed dispatch clears settle suppression and overlay handles push alerts and booleans`() = runTest {
        var fakeNow = 10_000L
        val coalescer = CommandCoalescer(
            scope = this,
            debounceMs = 500L,
            settleSuppressionMs = 2_500L,
            clockMs = { fakeNow },
            onDispatch = { _, _, _ -> false },
        )

        val base = sampleBaseStatus()
        coalescer.enqueue(
            0,
            mapOf(
                "power" to false,
                "hA" to true,
                "Schedule" to true,
                "push" to true,
                "alertUL" to 96,
                "alertLL" to 42,
            ),
            immediate = false,
        )

        val overlay = coalescer.applyOptimisticOverlay(base)!!
        assertEquals(false, overlay.systemPower)
        assertTrue(overlay.awayMode)
        assertTrue(overlay.scheduleEnabled)
        assertTrue(overlay.pushEnabled)
        assertEquals(96, overlay.alertUpperF)
        assertEquals(42, overlay.alertLowerF)

        coalescer.flushNow()
        assertFalse("Failed dispatch must clear settle suppression so polls reconcile", coalescer.shouldIgnoreStaleStatus(fakeNow))
        assertFalse(coalescer.isSyncing.value)
    }

    @Test
    fun `multi-threaded concurrent enqueue and flushNow serializes dispatches without dropping final values`() = runBlocking {
        val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val activeDispatches = AtomicInteger(0)
        val maxConcurrentDispatches = AtomicInteger(0)
        val lastZ0 = AtomicInteger(-1)
        val lastZ1 = AtomicInteger(-1)
        val coalescer = CommandCoalescer(
            scope = bgScope,
            debounceMs = 15L,
            settleSuppressionMs = 100L,
            onDispatch = { z, map, _ ->
                val active = activeDispatches.incrementAndGet()
                maxConcurrentDispatches.accumulateAndGet(active, ::maxOf)
                try {
                    delay(5L)
                    (map["cool_sp"] as? Number)?.let { lastZ0.set(it.toInt()) }
                    (map["heat_sp"] as? Number)?.let { lastZ1.set(it.toInt()) }
                    true
                } finally {
                    activeDispatches.decrementAndGet()
                }
            },
        )

        val base = sampleBaseStatus()
        val pool = Executors.newFixedThreadPool(6)
        val failure = AtomicReference<Throwable?>(null)
        val doneLatch = CountDownLatch(6)
        try {
            for (t in 0 until 6) {
                pool.submit {
                    try {
                        for (i in 0 until 40) {
                            when (t % 3) {
                                0 -> coalescer.enqueue(0, mapOf("cool_sp" to (65 + (i % 10))), immediate = (i % 7 == 0))
                                1 -> coalescer.enqueue(1, mapOf("heat_sp" to (60 + (i % 10))), immediate = (i % 5 == 0))
                                else -> {
                                    coalescer.applyOptimisticOverlay(base)
                                    coalescer.shouldIgnoreStaleStatus()
                                }
                            }
                            if (i % 10 == 0) {
                                runBlocking { coalescer.flushNow() }
                            }
                        }
                    } catch (err: Throwable) {
                        failure.compareAndSet(null, err)
                    } finally {
                        doneLatch.countDown()
                    }
                }
            }
            assertTrue("Stress threads timed out", doneLatch.await(15, TimeUnit.SECONDS))
            coalescer.enqueue(0, mapOf("cool_sp" to 72), immediate = true)
            coalescer.enqueue(1, mapOf("heat_sp" to 67), immediate = true)
            coalescer.flushNow()
            assertEquals(null, failure.get())
            assertEquals("Dispatches must never overlap", 1, maxConcurrentDispatches.get())
            assertEquals(72, lastZ0.get())
            assertEquals(67, lastZ1.get())
            assertFalse(coalescer.isSyncing.value)
        } finally {
            pool.shutdownNow()
            bgScope.cancel()
        }
    }
}
