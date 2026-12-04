package com.simone.jarvismobile.reminders

import android.content.Context
import com.simone.jarvismobile.core.reliability.ReminderDeliveryKey

/**
 * BETA 7 — a tiny persistent record of what happened to reminder alarms, so "did it ring?" has an answer and a
 * reminder missed while the phone was off can be delivered late exactly once.
 *
 * Holds only occurrence keys (alert ID and scheduled time, no text) and outcome names with timestamps — never reminder content.
 * `POSTED` means the platform call returned; it is not proof that the user saw the notification.
 */
class ReminderDeliveryLedger(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun delivered(): Set<String> = prefs.getStringSet(KEY_DELIVERED, emptySet()).orEmpty()

    /** Both the exact alarm and recovery can race for the same occurrence. Only a posted result closes it. */
    fun postOnce(key: String, legacyId: String? = null, post: () -> ReminderPostOutcome): ReminderPostOutcome? =
        synchronized(LOCK) {
            val delivered = delivered()
            if (ReminderDeliveryKey.wasDelivered(delivered, key, legacyId)) return@synchronized null
            val outcome = post()
            val updated = if (outcome == ReminderPostOutcome.POSTED) delivered + key else delivered
            val log = (recentLog() + "${System.currentTimeMillis()}|${outcome.name}").takeLast(MAX_LOG)
            prefs.edit()
                .putStringSet(KEY_DELIVERED, updated.toList().takeLast(MAX_DELIVERED).toSet())
                .putString(KEY_LOG, log.joinToString("\n"))
                .apply()
            outcome
        }

    /** Legacy receipts have no time. A successfully rebooked future alert has a time-aware intent. */
    fun retireLegacy(alertIds: Collection<String>) = synchronized(LOCK) {
        val receipts = delivered()
        val kept = receipts - alertIds.toSet()
        if (kept.size != receipts.size) prefs.edit().putStringSet(KEY_DELIVERED, kept).apply()
    }

    /** Remove unused legacy IDs. Keep dated receipts bounded by MAX_DELIVERED even when an alert is edited. */
    fun pruneLegacy(known: Set<String>) = synchronized(LOCK) {
        val receipts = delivered()
        val kept = receipts.filterTo(mutableSetOf()) { it in known || ReminderDeliveryKey.isOccurrence(it) }
        if (kept.size != receipts.size) prefs.edit().putStringSet(KEY_DELIVERED, kept).apply()
    }

    /** Most recent outcomes, newest last: `epochMs|OUTCOME`. */
    fun recentLog(): List<String> = prefs.getString(KEY_LOG, "").orEmpty().lines().filter { it.isNotBlank() }

    private companion object {
        val LOCK = Any()
        const val PREFS = "jarvis_reminder_ledger"
        const val KEY_DELIVERED = "delivered_keys"
        const val KEY_LOG = "outcome_log"
        const val MAX_LOG = 30
        const val MAX_DELIVERED = 300
    }
}
