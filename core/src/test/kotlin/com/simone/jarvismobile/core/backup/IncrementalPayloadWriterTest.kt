package com.simone.jarvismobile.core.backup

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IncrementalPayloadWriterTest {
    private val older = "backup-20261202-120000"
    private val previousId = "backup-20261203-120000"
    private val newId = "backup-20261204-120000"
    private val data = "snapshot fixture".toByteArray()
    private val hash = MessageDigest.getInstance("SHA-256").digest(data)
        .joinToString("") { "%02x".format(it) }

    @Test fun missingInheritedArchiveIsReplacedWithCurrentBytes() = withArchiveDirectory { root ->
        fixtureArchive(root, previousId)
        val (entries, payload) = write(listOf(entry("notes", older))) { archiveExists(root, it) }
        assertEquals("", entries.single().storedInBackupId)
        assertContentEquals(data, payload.getValue("notes"))
    }

    @Test fun missingDirectArchiveIsReplacedWithCurrentBytes() = withArchiveDirectory { root ->
        File(root, previousId).mkdirs() // manifest folder survives, archive does not
        val (entries, payload) = write(listOf(entry("notes"))) { archiveExists(root, it) }
        assertEquals("", entries.single().storedInBackupId)
        assertContentEquals(data, payload.getValue("notes"))
    }

    @Test fun unchangedFilesReuseOnlyAvailableArchivesAndCheckEachArchiveOnce() = withArchiveDirectory { root ->
        fixtureArchive(root, older)
        fixtureArchive(root, previousId)
        val checked = mutableListOf<String>()
        val (entries, payload) = write(listOf(entry("a", older), entry("b", older), entry("c"))) {
            checked += it
            archiveExists(root, it)
        }
        assertEquals(listOf(older, older, previousId), entries.map { it.storedInBackupId })
        assertEquals(listOf(older, previousId), checked)
        assertTrue(payload.isEmpty())
    }

    @Test fun alteredArchiveIsNotReusedAndCurrentBytesAreWrittenInstead() = withArchiveDirectory { root ->
        fixtureArchive(root, older)
        fixtureArchive(root, previousId)
        val files = listOf(older, previousId).associateWith { File(File(root, it), "backup.enc") }
        val digests = files.mapValues { BackupArchiveIntegrity.sha256(it.value) }
        val badArchive = files.getValue(older)
        badArchive.writeText("fixturE") // bit-level change at the same length
        val validated = mutableListOf<String>()
        val (entries, payload) = write(listOf(entry("a", older), entry("b", older), entry("c"))) {
            validated += it
            BackupArchiveIntegrity.matches(files.getValue(it), digests.getValue(it))
        }
        assertEquals(listOf("", "", previousId), entries.map { it.storedInBackupId })
        assertEquals(listOf(older, previousId), validated)
        assertEquals(setOf("a", "b"), payload.keys)
        payload.values.forEach { assertContentEquals(data, it) }
        assertEquals("fixturE", badArchive.readText()) // no attempt to mutate or remove the previous archive
    }

    @Test fun integrityCheckRejectsMissingEmptyAndUnknownDigests() = withArchiveDirectory { root ->
        fixtureArchive(root, older)
        val valid = File(File(root, older), "backup.enc")
        val empty = File(root, "empty").apply { writeText("") }
        val digest = BackupArchiveIntegrity.sha256(valid)
        assertEquals("f16d05ec6b29248d2c61adb1e9263f78e4f7bace1b955014a2d17872cfe4064d", digest)
        assertTrue(BackupArchiveIntegrity.matches(valid, digest.uppercase()))
        assertFalse(BackupArchiveIntegrity.matches(valid, ""))
        assertFalse(BackupArchiveIntegrity.matches(empty, BackupArchiveIntegrity.sha256(empty)))
        assertFalse(BackupArchiveIntegrity.matches(File(root, "missing"), digest))
    }

    @Test fun changedManifestOnlyAndInvalidReferencesNeverTriggerArchiveLookup() {
        val (entries, payload) = write(listOf(
            entry("changed", older).copy(sha256 = "old"),
            entry("model", older).copy(kind = EntryKind.MANIFEST_ONLY),
            entry("invalid", "not-a-backup-id"),
            entry("current", newId),
        )) { error("No previous payload should be looked up") }
        assertTrue(entries.all { it.storedInBackupId.isEmpty() })
        assertEquals(setOf("changed", "model", "invalid", "current"), payload.keys)
        payload.values.forEach { assertContentEquals(data, it) }
    }

    private fun entry(path: String, storedIn: String = "") =
        BackupEntry(path, path, data.size.toLong(), hash, storedInBackupId = storedIn)

    private fun write(previous: List<BackupEntry>, lookup: (String) -> Boolean):
        Pair<List<BackupEntry>, Map<String, ByteArray>> {
        val manifest = BackupManifest(previousId, 0, 1, "test", BackupStatus.COMPLETED, 0, entries = previous)
        val bytes = ByteArrayOutputStream()
        val entries = ZipOutputStream(bytes).use { zip ->
            val writer = IncrementalPayloadWriter(manifest, newId, zip, lookup)
            previous.map { writer.addFile(it.relPath, data, hash) }
        }
        val payload = ZipInputStream(ByteArrayInputStream(bytes.toByteArray())).use { zip ->
            buildMap {
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, zip.readBytes())
                }
            }
        }
        return entries to payload
    }

    private fun fixtureArchive(root: File, id: String) {
        File(root, id).mkdirs()
        File(File(root, id), "backup.enc").writeText("fixture")
    }

    private fun archiveExists(root: File, id: String): Boolean =
        File(File(root, id), "backup.enc").isFile

    private fun withArchiveDirectory(test: (File) -> Unit) {
        val root = Files.createTempDirectory("incremental-backup-test").toFile()
        try {
            test(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
