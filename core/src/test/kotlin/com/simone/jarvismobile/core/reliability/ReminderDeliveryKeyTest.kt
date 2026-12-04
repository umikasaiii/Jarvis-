package com.simone.jarvismobile.core.reliability

import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReminderDeliveryKeyTest {
    private val id = "entry-1_ONE_DAY_BEFORE"
    private val original = LocalDateTime.parse("2026-12-03T11:00:00")
    private val moved = original.plusDays(1)
    private val restart = moved.plusMinutes(10)

    @Test fun deliveredOldTimeDoesNotSuppressRescheduledAlertAfterRestart() {
        val receipts = setOf(ReminderDeliveryKey.of(id, original.toString()))
        val key = ReminderDeliveryKey.of(id, moved.toString())
        val candidate = ReminderCandidate(key, moved)
        assertFalse(ReminderDeliveryKey.wasDelivered(receipts, key, id))
        assertEquals(listOf(candidate), MissedReminderPolicy.select(listOf(candidate), receipts, restart))
    }

    @Test fun onTimeAndRecoveredPathsShareOneReceiptForTheSameOccurrence() {
        val alarm = ReminderDeliveryKey.of(id, moved.toString())
        val recovery = ReminderDeliveryKey.of(id, moved.toString())
        assertTrue(ReminderDeliveryKey.isOccurrence(alarm))
        assertTrue(ReminderDeliveryKey.wasDelivered(setOf(alarm), recovery))
        assertTrue(MissedReminderPolicy.select(listOf(ReminderCandidate(recovery, moved)), setOf(alarm), restart).isEmpty())
    }

    @Test fun pendingLegacyAlarmAndLegacyReceiptRemainRecognizable() {
        val bare = ReminderDeliveryKey.of(id, null)
        assertEquals(id, bare)
        assertFalse(ReminderDeliveryKey.isOccurrence(bare))
        val current = ReminderDeliveryKey.of(id, moved.toString())
        assertTrue(ReminderDeliveryKey.wasDelivered(setOf(bare), current, id))
        // A successful time-aware future booking retires the unversioned receipt only.
        assertFalse(ReminderDeliveryKey.wasDelivered(setOf(bare) - id, current, id))
    }
}
