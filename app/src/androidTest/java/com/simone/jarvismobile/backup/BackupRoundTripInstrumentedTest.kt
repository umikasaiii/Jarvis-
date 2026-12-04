package com.simone.jarvismobile.backup

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.simone.jarvismobile.background.JarvisDatabase
import com.simone.jarvismobile.backup.drive.DriveCredentialStore
import com.simone.jarvismobile.backup.drive.GoogleAuthManager
import com.simone.jarvismobile.backup.drive.GoogleDriveBackupProvider
import com.simone.jarvismobile.backup.drive.GoogleDriveRestClient
import com.simone.jarvismobile.data.SettingsRepository
import com.simone.jarvismobile.memory.VaultRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Exercises the production backup/restore entry points with emulator-only fixtures. */
@RunWith(AndroidJUnit4::class)
class BackupRoundTripInstrumentedTest {
    @Test fun restoresAnEncryptedIncrementalBackupAndRejectsAnAlteredSource() = runBlocking {
        val app: Context = ApplicationProvider.getApplicationContext()
        val fixture = File(app.cacheDir, "backup-fixture-${UUID.randomUUID()}")
        check(fixture.mkdirs())
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = fixture
            override fun getDatabasePath(name: String): File = File(fixture, "never-on-disk/$name")
        }
        val db = Room.inMemoryDatabaseBuilder(app, JarvisDatabase::class.java).build()
        try {
            val settings = SettingsRepository(context)
            // No external destinations or user data are allowed in this test.
            assertTrue(settings.backupFolderUri.first().isBlank())
            assertTrue(settings.vaultUri.first().isBlank())
            assertFalse(settings.backupCloudEnabled.first())
            val crypto = BackupCrypto()
            val credentials = DriveCredentialStore(context)
            val drive = GoogleDriveBackupProvider(
                GoogleAuthManager(context, credentials), GoogleDriveRestClient(), credentials,
            )
            val repository = BackupRepository(
                context, crypto, BackupKeyManager(context, crypto),
                VaultRepository(context, settings), settings, ExternalBackupStore(context, settings),
                CloudSyncManager(context, settings, drive), db,
            )
            val documents = File(fixture, "documents").apply { check(mkdir()) }
            val fixed = File(documents, "fixed.txt").apply { writeText("synthetic alpha") }
            val changed = File(documents, "changed.txt").apply { writeText("synthetic beta one") }
            val full = checkNotNull(repository.runBackup()) { "Fixture backup failed: ${repository.state.value.lastError}" }
            val archive = File(fixture, "backups/${full.id}/backup.enc")
            assertTrue(repository.verify(full.id))
            assertTrue(full.manifestMacVersion > 0)
            assertFalse(File(archive.parentFile, "payload.zip").exists())

            // Backup IDs currently use second precision. Ensure this is a separate generation.
            delay(1_100)
            changed.writeText("synthetic beta two")
            val incremental = checkNotNull(repository.runBackup()) { "Fixture incremental backup failed" }
            assertNotEquals(full.id, incremental.id)
            assertEquals(
                full.id, incremental.entries.single { it.relPath == "documents/fixed.txt" }.storedInBackupId,
            )
            assertTrue(repository.verify(incremental.id))

            fixed.writeText("current alpha")
            changed.writeText("current beta")
            assertTrue("First generation must survive incremental retention", repository.verify(full.id))
            // Positive case has never written any invalid bytes to either archive.
            delay(1_100)
            assertTrue(
                "Fixture restore failed: ${repository.restoreDiagnostic.value}",
                repository.restore(incremental.id),
            )
            assertTrue(repository.restoreDiagnostic.value?.cutoverSucceeded == true)
            assertEquals("synthetic alpha", fixed.readText())
            assertEquals("synthetic beta two", changed.readText())
            assertTrue("Safety snapshot must not prune the selected backup", repository.verify(incremental.id))
            assertTrue("Safety snapshot must not prune the source archive", repository.verify(full.id))

            fixed.writeText("new current alpha")
            changed.writeText("new current beta")
            val altered = archive.readBytes().also {
                it[it.lastIndex] = (it.last().toInt() xor 1).toByte()
            }
            archive.writeBytes(altered)
            assertFalse(repository.verify(full.id))
            assertFalse(repository.restore(incremental.id))
            assertEquals("archive_checksum", repository.restoreDiagnostic.value?.failedAtStage)
            assertEquals("new current alpha", fixed.readText())
            assertEquals("new current beta", changed.readText())
        } finally {
            db.close()
            fixture.deleteRecursively()
        }
    }
}
