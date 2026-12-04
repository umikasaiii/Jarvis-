package com.simone.jarvismobile.core.reliability

/** Receipt identity. Notification tags and platform booking keys remain stable across edits. */
object ReminderDeliveryKey {
    private const val PREFIX = "occurrence:"

    /** A pre-update exact alarm has no scheduled wall-clock time in its intent. */
    fun of(alertId: String, scheduledAt: String?): String =
        scheduledAt?.takeIf { it.isNotBlank() }?.let { "$PREFIX$alertId@$it" } ?: alertId

    fun isOccurrence(key: String): Boolean = key.startsWith(PREFIX)

    fun wasDelivered(delivered: Set<String>, key: String, legacyId: String? = null): Boolean =
        key in delivered || (legacyId != null && legacyId in delivered)
}
