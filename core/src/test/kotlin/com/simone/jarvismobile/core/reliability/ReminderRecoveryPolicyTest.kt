package com.simone.jarvismobile.core.reliability

import java.time.Duration
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReminderRecoveryPolicyTest {
    private val now = LocalDateTime.parse("2026-12-04T12:00:00")
    private fun candidate(name: String, minutesAgo: Long) = ReminderCandidate(name, now.minusMinutes(minutesAgo))

    @Test fun recoveryIncludesWindowBoundariesButNotDeliveredExpiredOrFutureReminders() {
        val candidates = listOf(candidate("now", 0), candidate("future", -1),
            candidate("edge", 60), candidate("expired", 61), candidate("delivered", 2))
        val selected = MissedReminderPolicy.select(candidates, setOf("delivered"), now, Duration.ofHours(1))
        assertEquals(listOf("edge", "now"), selected.map { it.key })
    }

    @Test fun recoveryCapsLatestMissedRemindersAndPostsThemInChronologicalOrder() {
        val candidates = (1L..8L).map { candidate(it.toString(), it) }.reversed()
        val selected = MissedReminderPolicy.select(candidates, emptySet(), now, max = 3)
        assertEquals(listOf("3", "2", "1"), selected.map { it.key })
        assertEquals(setOf("2"), MissedReminderPolicy.prune(setOf("2", "removed"), setOf("2", "new")))
    }

    @Test fun duplicateGuardHonorsTheExactGapAndRecoversAfterTheClockMovesBack() {
        val gap = AutomationFireGuard.DEFAULT_MIN_GAP
        assertFalse(AutomationFireGuard.shouldRun(false, null, now))
        assertFalse(AutomationFireGuard.shouldRun(true, now.minus(gap).plusNanos(1), now))
        assertTrue(AutomationFireGuard.shouldRun(true, now.minus(gap), now))
        assertTrue(AutomationFireGuard.shouldRun(true, now.plusSeconds(5), now))
    }
}
