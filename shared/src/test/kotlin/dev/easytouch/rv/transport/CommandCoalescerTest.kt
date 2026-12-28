package dev.easytouch.rv.transport

import dev.easytouch.rv.protocol.EasyTouchCodec
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CommandCoalescerTest {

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

        val base = EasyTouchCodec.parseStatus(
            """{"SN":"350000002","PRM":[0,8,70,74],"Z_sts":{"0":[66,74,74,68,72,50,0,128,128,128,2,128,75,70,0,2]}}""",
        )!!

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
}
