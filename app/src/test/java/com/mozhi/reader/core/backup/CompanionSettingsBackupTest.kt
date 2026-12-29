package com.mozhi.reader.core.backup

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mozhi.reader.ai.client.*
import com.mozhi.reader.core.database.MoReadDatabase
import java.io.File
import java.math.BigDecimal
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CompanionSettingsBackupTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext<Application>()

    @org.junit.Before fun startFreshProcess() = UsageLedger.closeForRestore()
    @org.junit.After fun stopProcess() = UsageLedger.closeForRestore()

    @Test fun fullBackupRestoresSelectedTaskRoutesCustomPricesAndMatchingUsage() = runBlocking {
        val db = Room.databaseBuilder(context, MoReadDatabase::class.java, BackupArchiveManager.DATABASE_NAME)
            .allowMainThreadQueries().build()
        val archive = BackupArchiveManager(context, db)
        val model = UsageModel(17L, "fixture")
        val price = ModelPrice("USD", BigDecimal("2"), BigDecimal("5"))
        val ledger = UsageLedger.get(context)
        try {
            AiTask.MAP.save(context, 17L, "high")
            AiTask.setMapLimit(context, 5)
            AiTask.setMapPreset(context, "fast")
            AiTask.setFollowReading(context, true)
            ledger.setPrice(model, price)
            ledger.record(model, AiTask.MAP, ChatUsageAccumulator().apply { accept(ChatDelta.Usage(10, 2, 12)) })
            fun snapshotPrice(file: File): String? = android.database.sqlite.SQLiteDatabase.openDatabase(
                file.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { sqlite ->
                sqlite.rawQuery("SELECT input FROM prices WHERE provider=17 AND model='fixture'", null).use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            }
            val backup = archive.create(BackupMode.FULL)
            val copied = File(context.cacheDir, "fixture-export.db")
            java.util.zip.ZipFile(backup).use { zip -> zip.getInputStream(zip.getEntry(BackupArchiveManager.USAGE_ENTRY)).use { input ->
                copied.outputStream().use { output -> input.copyTo(output) }
            } }
            assertEquals("export", "2", snapshotPrice(copied))
            AiTask.MAP.save(context, 44L, "low")
            AiTask.setMapLimit(context, 1)
            AiTask.setMapPreset(context, "fine")
            ledger.setPrice(model, null)
            ledger.record(model, AiTask.MAP, ChatUsageAccumulator())
            archive.stageRestore(backup.inputStream())
            assertFalse(BackupArchiveManager.preparedRestoreDirectory(context).exists())
            BackupArchiveManager.confirmRestore(context)
            val stagedLedger = File(BackupArchiveManager.preparedRestoreDirectory(context), BackupArchiveManager.CLEAN_USAGE)
            assertEquals("prepared", "2", snapshotPrice(stagedLedger))
            db.close()
            ledger.close() // production applies on a new process before the ledger is opened
            BackupRestoreBootstrap.applyPending(context)
            assertEquals("installed", "2", snapshotPrice(context.getDatabasePath(UsageLedger.FILE_NAME)))
            assertEquals(17L, AiTask.MAP.modelId(context))
            assertEquals("high", AiTask.MAP.effort(context))
            assertEquals(5, AiTask.mapLimit(context))
            assertEquals("fast", AiTask.mapPreset(context))
            assertFalse(AiTask.followReading(context))
            val report = UsageLedger.get(context).observe(LocalDate.now()).first()
            assertEquals(price, report.prices[model])
            val count = report.rows.single { it.model == model && it.task == AiTask.MAP }.count
            assertEquals(1L, count.calls)
            assertEquals(12L, count.total)
        } finally { db.close() }
    }

    @Test fun oldBackupNeverAssignsALocalSupplierWithACollidingIdOrDropsPastCounts() = runBlocking {
        val db = Room.databaseBuilder(context, MoReadDatabase::class.java, BackupArchiveManager.DATABASE_NAME)
            .allowMainThreadQueries().build()
        val archives = BackupArchiveManager(context, db)
        val ledger = UsageLedger.get(context)
        val model = UsageModel(17L, "fixture")
        val price = ModelPrice("USD", BigDecimal("3"), BigDecimal("6"))
        val original = com.mozhi.reader.core.database.entity.AiProviderEntity(
            17L, "restored", "https://a.example.invalid", "", com.mozhi.reader.core.database.entity.AiProviderType.CHAT, createdAt = 1L)
        try {
            db.aiProviderDao().insertProvider(original)
            val lite = archives.create(BackupMode.LIGHTWEIGHT)
            val legacy = java.io.ByteArrayOutputStream().apply {
                java.util.zip.ZipOutputStream(this).use { zip ->
                    java.util.zip.ZipFile(lite).use { source ->
                        assertNull(source.getEntry(BackupArchiveManager.USAGE_ENTRY))
                        for (entry in source.entries()) {
                            if (entry.name == BackupArchiveManager.TASK_ENTRY) continue
                            zip.putNextEntry(java.util.zip.ZipEntry(entry.name))
                            source.getInputStream(entry).use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                    }
                }
            }
            db.aiProviderDao().updateProvider(original.copy(name="local", baseUrl="https://b.example.invalid", createdAt=2L))
            AiTask.MAP.save(context, 17L,"high")
            ledger.setPrice(model, price)
            ledger.record(model, AiTask.CHAT, ChatUsageAccumulator().apply { accept(ChatDelta.Usage(12,3,15)) })
            archives.stageRestore(legacy.toByteArray().inputStream())
            BackupArchiveManager.confirmRestore(context)
            db.close()
            ledger.close()
            BackupRestoreBootstrap.applyPending(context)
            assertNull(AiTask.MAP.modelId(context))
            assertEquals("high", AiTask.MAP.effort(context))
            val report = UsageLedger.get(context).observe(LocalDate.now()).first()
            assertNull(report.prices[model])
            val old = report.rows.single { it.model.name == model.name }
            assertTrue(old.model.provider < 0)
            assertEquals(15L, old.count.total)
            assertEquals(price, report.prices[old.model])
        } finally { db.close() }
    }
}
