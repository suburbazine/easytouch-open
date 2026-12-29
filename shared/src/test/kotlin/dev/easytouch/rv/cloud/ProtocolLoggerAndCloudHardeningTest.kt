package dev.easytouch.rv.cloud

import dev.easytouch.rv.data.LogCategory
import dev.easytouch.rv.data.LogSeverity
import dev.easytouch.rv.data.ProtocolLogger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ProtocolLoggerAndCloudHardeningTest {

    @Test
    fun `ProtocolLogger redacts escaped-quote JSON secrets, AWS keys, PEM blocks, and free-text emails`() {
        val escapedPwd = """{"Type":"Change","Changes":{"SSID":"Camp","PWD":"foo\"bar\\baz","EM":"driver@example.com"}}"""
        val redactedPwd = ProtocolLogger.redact(escapedPwd)
        assertEquals("""{"Type":"Change","Changes":{"SSID":"Camp","PWD":"***","EM":"***"}}""", redactedPwd)
        assertFalse(redactedPwd.contains("bar"))
        assertFalse(redactedPwd.contains("driver@example.com"))

        val awsJson = """{"PrivateKey":"-----BEGIN RSA PRIVATE KEY-----\nabc\n-----END RSA PRIVATE KEY-----","SECRET_HASH":"abc123==","Session":"sess-xyz","SecretKey":"topsecret"}"""
        val redactedAws = ProtocolLogger.redact(awsJson)
        assertFalse(redactedAws.contains("abc123"))
        assertFalse(redactedAws.contains("sess-xyz"))
        assertFalse(redactedAws.contains("topsecret"))

        val freeText = "Starting Cognito SRP sign-in for camper.owner@example.org"
        val redactedEmail = ProtocolLogger.redact(freeText)
        assertFalse(redactedEmail.contains("camper.owner"))
        assertTrue(redactedEmail.contains("c***@example.org"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `ProtocolLogger rejects non-positive maxEntries`() {
        ProtocolLogger(maxEntries = 0)
    }

    @Test
    fun `ProtocolLogger preserves onEntry callback, monotonic timestamps, and thread-safe formatting under load`() {
        val observedCount = java.util.concurrent.atomic.AtomicInteger(0)
        val logger = ProtocolLogger(maxEntries = 200) {
            observedCount.incrementAndGet()
        }
        val pool = Executors.newFixedThreadPool(6)
        val failure = AtomicReference<Throwable?>(null)
        val latch = CountDownLatch(6)
        try {
            for (t in 0 until 6) {
                pool.submit {
                    try {
                        for (i in 0 until 80) {
                            logger.i(LogCategory.CLOUD, "Thread $t event $i user$t@example.com")
                            if (i % 10 == 0) {
                                val exported = logger.exportPlainText()
                                assertFalse(exported.contains("user$t@example.com"))
                            }
                        }
                    } catch (err: Throwable) {
                        failure.compareAndSet(null, err)
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue(latch.await(15, TimeUnit.SECONDS))
            assertNull(failure.get())
            assertEquals(480, observedCount.get())
            val entries = logger.entries.value
            assertEquals(200, entries.size)
            for (i in 1 until entries.size) {
                assertTrue(
                    "Timestamps must be monotonically non-decreasing in ring buffer",
                    entries[i].timestampMs >= entries[i - 1].timestampMs,
                )
            }
            // Verify formattedTime matches HH:mm:ss.SSS
            assertTrue(Regex("""\d{2}:\d{2}:\d{2}\.\d{3}""").matches(entries.last().formattedTime()))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `CloudMqttTransport dispatches onAsyncStatusReceived off caller thread and isolates listener exceptions`() {
        val logger = ProtocolLogger(maxEntries = 50)
        val transport = CloudMqttTransport(logger)
        val callerThreadName = Thread.currentThread().name
        val callbackThread = AtomicReference<String?>(null)
        val receivedLatch = CountDownLatch(2)
        val count = java.util.concurrent.atomic.AtomicInteger(0)

        transport.onAsyncStatusReceived = { _ ->
            callbackThread.set(Thread.currentThread().name)
            val n = count.incrementAndGet()
            receivedLatch.countDown()
            if (n == 1) {
                throw IllegalStateException("Simulated downstream listener bug")
            }
        }

        val statusJson = """{"Type":"Response","RT":"Status","SN":"350000001","PRM":[0,15,70,72],"Z_sts":{"0":[66,74,72,68,72,50,0,128,128,128,2,0,72,70,0,32]}}"""
        transport.handleIncomingPayload(statusJson)
        transport.handleIncomingPayload(statusJson)

        assertTrue("Expected async status callbacks to run", receivedLatch.await(5, TimeUnit.SECONDS))
        assertEquals(2, count.get())
        assertNotEquals("onAsyncStatusReceived must dispatch off Paho callback thread", callerThreadName, callbackThread.get())
        // First callback's exception was caught & logged rather than crashing the second delivery
        assertTrue(logger.entries.value.any { it.severity == LogSeverity.WARN && it.message.contains("Async status callback failed") })
    }
}
