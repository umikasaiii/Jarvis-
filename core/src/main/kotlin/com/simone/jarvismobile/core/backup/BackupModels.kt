package com.simone.jarvismobile.core.backup

/** Where a backup is in its lifecycle. */
enum class BackupStatus { PENDING, RUNNING, COMPLETED, FAILED, UPLOADED }

/**
 * How an item is stored in a backup. [FILE] is copied into the (encrypted)
 * archive; [MANIFEST_ONLY] is a heavy, re-downloadable asset (AI models, offline
 * Wikipedia) that is NOT copied — only its name/version/path/hash are recorded so
 * a restore knows what to fetch again (spec: don't back up heavy re-downloadables).
 */
enum class EntryKind { FILE, MANIFEST_ONLY }

/**
 * One item in a backup manifest: a real file inside the archive, or a
 * manifest-only reference to a heavy asset. [sha256] lets a restore verify
 * integrity and lets the next backup skip unchanged files (incremental).
 */
data class BackupEntry(
    val name: String,
    val relPath: String,
    val sizeBytes: Long,
    val sha256: String,
    val kind: EntryKind = EntryKind.FILE,
    /** For MANIFEST_ONLY: where to re-obtain it (a version tag or source path). */
    val sourceRef: String = "",
    /**
     * For an incremental backup: the id of the backup that actually holds this
     * file's bytes when it was unchanged in this run (empty = this backup).
     */
    val storedInBackupId: String = "",
)

/**
 * The JSON manifest written for every backup (spec): identity, timestamp,
 * version, size, per-entry hashes and status. It is the source of truth for
 * restore and for the incremental diff of the next run.
 */
data class BackupManifest(
    val id: String,
    val createdAt: Long,
    val schemaVersion: Int,
    val appVersion: String,
    val status: BackupStatus,
    val totalSizeBytes: Long,
    /** SHA-256 of the encrypted archive, filled once it is written. */
    val archiveSha256: String = "",
    /**
     * The Room `jarvis.db` schema version (`PRAGMA user_version`) at backup
     * time — separate from [schemaVersion], which versions this manifest's
     * own JSON shape. `0` means "unknown" (no `db/` category included, or a
     * manifest written before this field existed) and must never be treated
     * as compatible by itself — see `BackupCompatibility` (§ JARVIS
     * Implementation Master Plan PASSAGGIO 10 §E/§H): a restore checks this
     * against the app's currently supported Room version range before ever
     * touching live storage, so an unsupported future or too-old database
     * schema is refused up front instead of failing (or silently destructive
     * fallback-migrating) after cutover.
     */
    val dbSchemaVersion: Int = 0,
    /**
     * `0` on every backup written before PASSAGGIO 10.1 (or if authentication
     * ever needs to be disabled) — an explicit LEGACY marker, never silently
     * upgraded to look authenticated. `>=1` names the [ManifestAuthentication]
     * scheme version [manifestMac] was computed with. manifest.json is
     * plaintext, mirrored to external/cloud storage the user controls, and is
     * NOT covered by the archive's own AES-GCM authentication — [manifestMac]
     * is what actually binds [entries]' `relPath`/`sha256`/`storedInBackupId`
     * (the fields a restore trusts to decide what to read and where to write
     * it) to the same content key that encrypts the archive, so tampering
     * with just this plaintext file — e.g. redirecting `storedInBackupId` to
     * a different genuine backup and copying that backup's real sha256 — no
     * longer passes silently. A LEGACY (version 0) manifest has none of this:
     * restore still accepts it (backward compatibility), but never pretends
     * it carries the same integrity guarantee.
     */
    val manifestMacVersion: Int = 0,
    /** HMAC-SHA256 (hex) over [ManifestAuthentication.canonicalBytes] using the backup content key. Empty when [manifestMacVersion] is 0. */
    val manifestMac: String = "",
    val entries: List<BackupEntry> = emptyList(),
) {
    /** relPath → sha256 for the real files, used to diff against the next run. */
    fun fileHashes(): Map<String, String> =
        entries.filter { it.kind == EntryKind.FILE }.associate { it.relPath to it.sha256 }
}

/** Grandfather-father-son retention: how many daily/weekly/monthly to keep. */
data class RetentionPolicy(
    val daily: Int = 7,
    val weekly: Int = 4,
    val monthly: Int = 6,
) {
    /** All zero (or invalid negative) tiers never mean "delete every backup". */
    val enabled: Boolean get() = daily > 0 || weekly > 0 || monthly > 0
}

/** A stored backup as retention sees it. */
data class BackupRef(
    val id: String,
    val createdAt: Long,
    val archiveDependencies: Set<String> = emptySet(),
)

/** Archives this manifest needs to restore its real files. Heavy references carry no archived bytes. */
fun BackupManifest.retentionRef(): BackupRef = BackupRef(
    id,
    createdAt,
    entries.asSequence()
        .filter { it.kind == EntryKind.FILE }
        .map { it.storedInBackupId }
        .filter { it.isNotBlank() && it != id }
        .toSet(),
)
