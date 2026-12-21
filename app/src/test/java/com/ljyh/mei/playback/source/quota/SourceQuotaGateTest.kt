package com.ljyh.mei.playback.source.quota

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceQuotaGateTest {

    private class FakeRules(private val map: Map<String, Int>) : SourceQuotaRulesSource {
        override suspend fun rules(): Map<String, Int> = map
    }

    private fun gate(rules: Map<String, Int>, now: () -> Long): SlidingWindowQuotaGate {
        val gate = SlidingWindowQuotaGate(FakeRules(rules))
        gate.nowMs = now
        return gate
    }

    @Test fun missingOrZeroRuleMeansUnlimited() = runBlocking {
        val gate = gate(mapOf("unblock" to 0), now = { 1_000L })
        repeat(50) { assertTrue(gate.tryAcquire(listOf(QuotaKeys.NETEASE, QuotaKeys.UNBLOCK))) }
    }

    @Test fun limitBlocksWithinTheWindowAndRecoversAfterIt() = runBlocking {
        var now = 0L
        val gate = gate(mapOf(QuotaKeys.LX_GROUP to 2), now = { now })
        assertTrue(gate.tryAcquire(listOf(QuotaKeys.LX_GROUP)))
        assertTrue(gate.tryAcquire(listOf(QuotaKeys.LX_GROUP)))
        assertFalse(gate.tryAcquire(listOf(QuotaKeys.LX_GROUP)))
        assertEquals(2, gate.usedLastMinute(QuotaKeys.LX_GROUP))

        now = 30_000L
        assertFalse(gate.tryAcquire(listOf(QuotaKeys.LX_GROUP)))
        now = 60_000L
        assertTrue(gate.tryAcquire(listOf(QuotaKeys.LX_GROUP)))
        assertEquals(1, gate.usedLastMinute(QuotaKeys.LX_GROUP))
    }

    @Test fun keysAreChargedAtomically() = runBlocking {
        var now = 0L
        val gate = gate(mapOf(QuotaKeys.LX_GROUP to 5, "lx:abc" to 1), now = { now })
        assertTrue(gate.tryAcquire(listOf(QuotaKeys.LX_GROUP, "lx:abc")))
        // Second attempt fails on the script key and must not silently consume the group slot.
        assertFalse(gate.tryAcquire(listOf(QuotaKeys.LX_GROUP, "lx:abc")))
        assertEquals(1, gate.usedLastMinute(QuotaKeys.LX_GROUP))
        assertEquals(1, gate.usedLastMinute("lx:abc"))
    }

    @Test fun waitPolicySleepsUntilTheWindowFreesASlotAndReportsTheWait() = runBlocking {
        var now = 0L
        val gate = gate(mapOf(QuotaKeys.LX_GROUP to 1), now = { now })
        assertTrue(gate.tryAcquire(listOf(QuotaKeys.LX_GROUP)))
        var reported: Long? = null
        val pending = async {
            gate.acquire(listOf(QuotaKeys.LX_GROUP), maxWaitMs = 500L) { reported = it }
        }
        delay(150)
        now = 60_000L
        val acquired = withTimeout(3_000) { pending.await() }
        assertTrue(acquired)
        assertNotNull(reported)
        assertTrue(reported!! in 1..60_000)
    }

    @Test fun waitPolicyGivesUpAfterTheDeadline() = runBlocking {
        // Uses the real clock: the deadline must expire while the window is still closed.
        val gate = SlidingWindowQuotaGate(FakeRules(mapOf(QuotaKeys.NETEASE to 1)))
        assertTrue(gate.tryAcquire(listOf(QuotaKeys.NETEASE)))
        val acquired = gate.acquire(listOf(QuotaKeys.NETEASE), maxWaitMs = 250L) { }
        assertFalse(acquired)
    }
}
