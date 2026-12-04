package com.simone.jarvismobile.core.backup

import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Writes changed files and unchanged files whose original archive is no longer available. */
class IncrementalPayloadWriter(
    previous: BackupManifest?,
    private val currentBackupId: String,
    private val zip: ZipOutputStream,
    private val hasLocalArchive: (String) -> Boolean,
) {
    private val previousBackupId = previous?.id.orEmpty()
    private val previousFiles = previous?.entries.orEmpty()
        .filter { it.kind == EntryKind.FILE }.associateBy { it.relPath }
    private val available = HashMap<String, Boolean>()

    fun addFile(relPath: String, data: ByteArray, sha256: String): BackupEntry {
        val previousFile = previousFiles[relPath]
        val storedIn = previousFile?.takeIf { it.sha256 == sha256 }
            ?.storedInBackupId?.ifBlank { previousBackupId }
            ?.takeIf { it != currentBackupId && BackupId.isValid(it) }

        if (storedIn != null && available.getOrPut(storedIn) { hasLocalArchive(storedIn) }) {
            return BackupEntry(relPath, relPath, data.size.toLong(), sha256, storedInBackupId = storedIn)
        }
        zip.putNextEntry(ZipEntry(relPath))
        zip.write(data)
        zip.closeEntry()
        return BackupEntry(relPath, relPath, data.size.toLong(), sha256)
    }
}
