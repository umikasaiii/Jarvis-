package com.simone.jarvismobile.core.tools

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class PendingToolConfirmationTest {
    private data class FakeAction(val id: String, val value: String)
    private var nowMs = 10_000L
    private val pending = PendingToolConfirmation<FakeAction> { nowMs }

    @Test fun staleAffirmationCannotReachTheFakeTool() {
        val invoked = mutableListOf<FakeAction>()
        pending.offer(FakeAction("one", "synthetic"))
        nowMs += SlotAnswerPolicy.TTL_MS + 1
        val decision = pending.take()
        if (decision is PendingToolDecision.Current) invoked += decision.action
        assertEquals(PendingToolDecision.Expired, decision)
        assertEquals(emptyList<FakeAction>(), invoked)
        assertEquals(PendingToolDecision.None, pending.take())
    }

    @Test fun timelyReplyCanUseOnlyTheExactOfferAndOnlyOnce() {
        val latest = FakeAction("two", "exact arguments")
        pending.offer(FakeAction("one", "superseded arguments"))
        pending.offer(latest)
        nowMs += SlotAnswerPolicy.TTL_MS
        assertEquals(PendingToolDecision.Current(latest), pending.take())
        assertEquals(PendingToolDecision.None, pending.take())
        assertFalse(pending.hasOffer)
    }

    @Test fun resetOrModeInvalidationDropsTheOfferAndBackwardTimeFailsClosed() {
        val action = FakeAction("one", "synthetic")
        pending.offer(action)
        pending.clear()
        assertEquals(PendingToolDecision.None, pending.take())
        pending.offer(action)
        nowMs -= 1
        assertEquals(PendingToolDecision.Expired, pending.take())
    }
}
