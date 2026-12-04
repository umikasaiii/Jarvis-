package com.simone.jarvismobile.core.backup

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class RetentionDependenciesTest {
    private val now = Instant.parse("2026-12-04T12:00:00Z").toEpochMilli()
    private val day = 86_400_000L
    private val policy = RetentionPolicy(daily = 1, weekly = 0, monthly = 0)

    @Test fun keptIncrementalRetainsItsCompleteArchiveChain() {
        val backups = listOf(
            BackupRef("base", now - 30 * day),
            BackupRef("unrelated", now - 14 * day),
            BackupRef("parent", now - 7 * day, setOf("base")),
            BackupRef("recent", now, setOf("parent")),
        )
        assertEquals(setOf("recent", "parent", "base"), Retention.keep(backups, policy))
        assertEquals(listOf("unrelated"), Retention.prune(backups, policy))
    }

    @Test fun cyclesAndReferencesOutsideTheDestinationDoNotHangOrPruneTheChain() {
        val backups = listOf(
            BackupRef("parent", now - day, setOf("recent")),
            BackupRef("recent", now, setOf("parent", "missing")),
        )
        assertEquals(setOf("recent", "parent"), Retention.keep(backups, policy))
        assertEquals(emptyList(), Retention.prune(backups, policy))
    }

    @Test fun noEnabledTierDoesNotDeleteAnything() {
        val backups = listOf(BackupRef("older", now - day), BackupRef("newer", now))
        assertEquals(emptyList(), Retention.prune(backups, RetentionPolicy(0, 0, 0)))
    }

    @Test fun onlyFileEntriesInOtherArchivesBecomeDependencies() {
        val manifest = BackupManifest(
            id = "recent", createdAt = now, schemaVersion = 1, appVersion = "1",
            status = BackupStatus.COMPLETED, totalSizeBytes = 9,
            entries = listOf(
                BackupEntry("notes", "notes", 1, "h", storedInBackupId = "base"),
                BackupEntry("copy", "copy", 1, "h", storedInBackupId = "base"),
                BackupEntry("self", "self", 1, "h", storedInBackupId = "recent"),
                BackupEntry("new", "new", 1, "h"),
                BackupEntry("model", "model", 5, "h", EntryKind.MANIFEST_ONLY, storedInBackupId = "assets"),
            ),
        )
        assertEquals(BackupRef("recent", now, setOf("base")), manifest.retentionRef())
    }
}
