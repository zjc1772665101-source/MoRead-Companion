package com.mozhi.reader.core.backup

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mozhi.reader.core.database.MoReadDatabase
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CompanionRestoreTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext<Application>()

    private val mapCursor get() = context.getSharedPreferences("companion_book_map_cursor", Context.MODE_PRIVATE)

    @Test fun committedRestoreInvalidatesThePreviousLibraryCursorButNormalStartupKeepsProgress() {
        val stage = BackupArchiveManager.preparedRestoreDirectory(context)
        File(stage, BackupArchiveManager.DATABASE_ENTRY).apply { parentFile!!.mkdirs(); writeText("older-library") }
        mapCursor.edit().putString("book/1", "same-request-and-revision:8").putInt("book/1.band", 1).commit()
        assertTrue(BackupRestoreBootstrap.applyPending(context))
        assertTrue("Restored chapters must be checked again by the same WorkRequest", mapCursor.all.isEmpty())
        mapCursor.edit().putString("book/1", "same-request-and-revision:2").commit()
        assertTrue(BackupRestoreBootstrap.applyPending(context))
        assertEquals("same-request-and-revision:2", mapCursor.getString("book/1", null))
    }

    @Test fun restartFinishesCursorInvalidationAfterDirectoryCommit() {
        val applied = File(context.noBackupFilesDir, "restore/applied").apply { mkdirs() }
        File(applied, ".reset-map-cursors").createNewFile() // still pending after atomic directory commit
        mapCursor.edit().putString("book/1", "same-request-and-revision:8").commit()
        assertTrue(BackupRestoreBootstrap.applyPending(context))
        assertTrue(mapCursor.all.isEmpty())
        assertFalse(applied.exists())
    }

    @Test fun failedReplacementNeverOverwritesSubsequentChangesOnRestart() {
        val stage = BackupArchiveManager.preparedRestoreDirectory(context)
        val db = context.getDatabasePath(BackupArchiveManager.DATABASE_NAME)
        fun put(file: File, value: String) { file.parentFile!!.mkdirs(); file.writeText(value) }
        val stored = File(stage, BackupArchiveManager.DATASTORE_ENTRY)
        val settingsDir = File(context.filesDir, "datastore")
        val book = File(context.filesDir, "books/fixture.txt")
        put(db, "old-db")
        put(book, "old-book")
        put(settingsDir, "blocked-parent")
        put(File(stage, BackupArchiveManager.DATABASE_ENTRY), "new-db")
        put(File(stage, "files/books/fixture.txt"), "new-book")
        put(stored, "new-settings")
        mapCursor.edit().putString("book/1", "original:8").commit()

        BackupRestoreBootstrap.applyPending(context)
        assertEquals("Failed restore must leave original DB readable", "old-db", db.readText())
        assertEquals("old-book", book.readText())
        assertEquals("original:8", mapCursor.getString("book/1", null))
        assertFalse(stage.exists())
        assertTrue(settingsDir.delete())
        put(db, "new local notes")
        BackupRestoreBootstrap.applyPending(context)
        assertEquals("new local notes", db.readText())
        assertEquals("old-book", book.readText())
        assertFalse(File(settingsDir, "reader_settings.preferences_pb").exists())
        assertFalse(stage.exists())
    }


    @Test fun restartRecoversWhenPreviousProcessStoppedAfterInstallingTheDatabase() {
        val stage = BackupArchiveManager.preparedRestoreDirectory(context)
        val db = context.getDatabasePath(BackupArchiveManager.DATABASE_NAME)
        db.parentFile!!.mkdirs()
        db.writeText("new-db")
        // Simulate durable state after old DB was saved and new DB moved into place.
        File(stage, ".previous/db").apply { parentFile!!.mkdirs(); writeText("old-db") }
        File(stage, "files/books/fixture.txt").apply { parentFile!!.mkdirs(); writeText("new-book") }
        BackupRestoreBootstrap.applyPending(context)
        assertEquals("new-db", db.readText())
        assertEquals("new-book", File(context.filesDir, "books/fixture.txt").readText())
        assertFalse(stage.exists())
    }

    @Test fun unrecoverableRollbackPreservesBothCopiesAndBlocksLibraryUntilRetry() {
        val stage = BackupArchiveManager.preparedRestoreDirectory(context)
        val db = context.getDatabasePath(BackupArchiveManager.DATABASE_NAME)
        val incoming = File(stage, BackupArchiveManager.DATABASE_ENTRY)
        val saved = File(stage, ".previous/db")
        for ((f, body) in listOf(db to "unexpected-target", incoming to "incoming", saved to "old")) {
            f.parentFile!!.mkdirs(); f.writeText(body)
        }
        assertFalse(BackupRestoreBootstrap.applyPending(context))
        assertTrue(BackupRestoreBootstrap.recoveryBlocked)
        assertEquals("old", saved.readText())
        assertEquals("incoming", incoming.readText())
        val guarded = com.mozhi.reader.core.di.StorageModule.provideDatabase(context)
        try {
            assertTrue(runCatching { guarded.openHelper.writableDatabase }.isFailure)
            assertEquals("unexpected-target", db.readText())
        } finally { guarded.close() }
        assertTrue(File(context.noBackupFilesDir, "restore/restore-error.txt").isFile)
        assertTrue(db.delete()) // clear synthetic conflict only
        assertTrue(BackupRestoreBootstrap.applyPending(context))
        assertFalse(BackupRestoreBootstrap.recoveryBlocked)
        assertEquals("incoming", db.readText())
    }

    @Test fun invalidLegacyArchiveCannotReplaceCurrentDatabase() {
        val db = context.getDatabasePath(BackupArchiveManager.DATABASE_NAME)
        db.parentFile!!.mkdirs(); db.writeText("original")
        val legacy = BackupArchiveManager.pendingRestoreFile(context)
        legacy.parentFile!!.mkdirs()
        java.util.zip.ZipOutputStream(legacy.outputStream()).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry(BackupArchiveManager.MANIFEST_ENTRY))
            zip.write("""{"createdAt":1,"databaseVersion":1,"appVersion":"old"}""".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(java.util.zip.ZipEntry(BackupArchiveManager.DATABASE_ENTRY))
            zip.closeEntry()
        }
        assertTrue(BackupRestoreBootstrap.applyPending(context))
        assertEquals("original", db.readText())
        assertFalse(BackupArchiveManager.preparedRestoreDirectory(context).exists())
        assertTrue(File(context.noBackupFilesDir, "restore/restore-error.txt").isFile)
    }

    @Test fun unconfirmedDraftCannotApplyAndMissingTableFailsEvenWithOriginalRoomIdentity() = runBlocking {
        val db = Room.databaseBuilder(context, MoReadDatabase::class.java, BackupArchiveManager.DATABASE_NAME)
            .allowMainThreadQueries().build()
        try {
            val archive = BackupArchiveManager(context, db)
            archive.stageRestore(archive.create(BackupMode.LIGHTWEIGHT).inputStream())
            val staged = File(BackupArchiveManager.draftDirectory(context), BackupArchiveManager.DATABASE_ENTRY)
            assertFalse(BackupArchiveManager.preparedRestoreDirectory(context).exists())
            android.database.sqlite.SQLiteDatabase.openDatabase(staged.path, null, 0).use { it.execSQL("DROP TABLE chapters") }
            val failure = runCatching {
                BackupArchiveManager.verifyStagedDatabase(context, staged, MoReadDatabase.VERSION)
            }.exceptionOrNull()
            assertTrue(failure?.cause.toString(), failure?.cause.toString().contains("chapters", ignoreCase = true))
            assertTrue(BackupRestoreBootstrap.applyPending(context))
            db.openHelper.writableDatabase.query("SELECT count(*) FROM chapters").use { assertTrue(it.moveToFirst()) }
        } finally { db.close() }
    }

    @Test fun archiveWithEmptyDatabaseDoesNotDisplacePreparedOrCurrentLibrary() = runBlocking {
        val db = Room.databaseBuilder(context, MoReadDatabase::class.java, BackupArchiveManager.DATABASE_NAME)
            .allowMainThreadQueries().build()
        try {
            val archive = BackupArchiveManager(context, db)
            val valid = archive.create(BackupMode.LIGHTWEIGHT)
            archive.stageRestore(valid.inputStream())
            BackupArchiveManager.confirmRestore(context)
            val staged = File(BackupArchiveManager.preparedRestoreDirectory(context), BackupArchiveManager.DATABASE_ENTRY)
            val before = staged.readBytes()
            val bad = java.io.ByteArrayOutputStream().apply {
                java.util.zip.ZipOutputStream(this).use { zip ->
                    java.util.zip.ZipFile(valid).use { source ->
                        for (entry in source.entries()) {
                            zip.putNextEntry(java.util.zip.ZipEntry(entry.name))
                            if (entry.name != BackupArchiveManager.DATABASE_ENTRY) source.getInputStream(entry).use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                    }
                }
            }
            assertTrue(runCatching { archive.stageRestore(bad.toByteArray().inputStream()) }.isFailure)
            assertArrayEquals(before, staged.readBytes())
            assertTrue(db.openHelper.writableDatabase.isOpen)
        } finally { db.close() }
    }
}
