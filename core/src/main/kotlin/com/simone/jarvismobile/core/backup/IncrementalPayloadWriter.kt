package com.simone.jarvismobile.core.backup

import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Writes changed files and unchanged files whose original archive cannot safely be reused. */
class IncrementalPayloadWriter(
    previous: BackupManifest?,
    private val currentBackupId: String,
    private val zip: ZipOutputStream,
    private val canReuseArchive: (String) -> Boolean,
) {
    private val previousBackupId = previous?.id.orEmpty()
    private val previousFiles = previous?.entries.orEmpty()
        .filter { it.kind == EntryKind.FILE }.associateBy { it.relPath }
    private val reusable = HashMap<String, Boolean>()

    fun addFile(relPath: String, data: ByteArray, sha256: String): BackupEntry {
        val previousFile = previousFiles[relPath]
        val storedIn = previousFile?.takeIf { it.sha256 == sha256 }
            ?.storedInBackupId?.ifBlank { previousBackupId }
            ?.takeIf { it != currentBackupId && BackupId.isValid(it) }

        if (storedIn != null && reusable.getOrPut(storedIn) { canReuseArchive(storedIn) }) {
            return BackupEntry(relPath, relPath, data.size.toLong(), sha256, storedInBackupId = storedIn)
        }
        zip.putNextEntry(ZipEntry(relPath))
        zip.write(data)
        zip.closeEntry()
        return BackupEntry(relPath, relPath, data.size.toLong(), sha256)
    }
}
