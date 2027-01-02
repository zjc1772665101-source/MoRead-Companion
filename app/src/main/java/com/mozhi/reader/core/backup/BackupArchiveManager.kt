package com.mozhi.reader.core.backup

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.mozhi.reader.ai.client.AiTask
import com.mozhi.reader.ai.client.UsageLedger
import com.mozhi.reader.ai.knowledge.BookMapWorker
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import com.mozhi.reader.BuildConfig
import com.mozhi.reader.core.database.MoReadDatabase
import com.mozhi.reader.core.datastore.ReaderImageImporter
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import com.mozhi.reader.core.library.TextPublication
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class BackupMode { LIGHTWEIGHT, FULL }

@Serializable
data class BackupManifest(
    val formatVersion: Int = 1,
    val createdAt: Long,
    val appVersion: String,
    val databaseVersion: Int,
    val packageName: String = BuildConfig.APPLICATION_ID,
    /** 老备份没有该字段时按完整包处理。 */
    val mode: BackupMode = BackupMode.FULL
)

/**
 * 备份包：Room + DataStore 必含。自动同步使用轻量模式，只带小型个性化资源；
 * 手动完整备份再包含原始书籍、正文缓存、媒体、插图与附件。
 */
@Singleton
class BackupArchiveManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: MoReadDatabase
) {
    suspend fun create(
        mode: BackupMode = BackupMode.FULL,
        onProgress: (processedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): File = TextPublication.gate.withLock {
        withContext(Dispatchers.IO) { createSnapshot(mode, onProgress) }
    }

    private fun createSnapshot(mode: BackupMode, onProgress: (Long, Long) -> Unit): File {
        val outputDir = File(context.noBackupFilesDir, "backups").apply { mkdirs() }
        outputDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(WebDavClient.BACKUP_EXTENSION) }
            ?.forEach(File::delete)
        val output = File(outputDir, backupFileName(mode = mode)).apply { delete() }
        val db = database.openHelper.writableDatabase
        db.query("PRAGMA wal_checkpoint(FULL)").use { cursor ->
            // SQLite cursors are lazy: read the result to flush committed WAL rows into the file.
            check(cursor.moveToFirst() && cursor.getInt(0) == 0) {
                "数据库忙碌，请稍后重试备份"
            }
        }
        val databaseFile = context.getDatabasePath(DATABASE_NAME)
        val dataStore = File(context.filesDir, "datastore/reader_settings.preferences_pb")
        val directories = directoriesFor(mode)
        val sourceFiles = buildList {
            if (databaseFile.isFile) add(databaseFile)
            if (dataStore.isFile) add(dataStore)
            directories.forEach { directory ->
                val root = File(context.filesDir, directory)
                if (root.isDirectory) addAll(root.walkTopDown().filter(File::isFile))
            }
        }
        val totalBytes = sourceFiles.sumOf(File::length).coerceAtLeast(1L)
        val requiredBytes = totalBytes + MIN_FREE_SPACE_BYTES
        val usableBytes = outputDir.usableSpace
        require(usableBytes <= 0L || usableBytes >= requiredBytes) {
            "存储空间不足：完整生成备份约需 ${requiredBytes / (1024 * 1024)} MB 可用空间"
        }
        var processedBytes = 0L
        fun report(delta: Long) {
            processedBytes += delta
            onProgress(processedBytes.coerceAtMost(totalBytes), totalBytes)
        }

        return try {
            ZipOutputStream(output.outputStream().buffered()).use { zip ->
                zip.writeText(
                    MANIFEST_ENTRY,
                    JSON.encodeToString(
                        BackupManifest.serializer(),
                        BackupManifest(
                            createdAt = System.currentTimeMillis(),
                            appVersion = BuildConfig.VERSION_NAME,
                            databaseVersion = db.version,
                            mode = mode
                        )
                    )
                )
                zip.writeText(TASK_ENTRY, AiTask.backupSettings(context).toString())
                if (mode == BackupMode.FULL) {
                    val snapshot = File.createTempFile("usage-", ".db", context.cacheDir)
                    try {
                        UsageLedger.get(context).writeBackup(snapshot)
                        zip.addFile(snapshot, USAGE_ENTRY) { }
                    } finally { snapshot.delete() }
                }
                database.runInTransaction {
                    zip.addFile(databaseFile, DATABASE_ENTRY, ::report)
                }
                zip.addFile(dataStore, DATASTORE_ENTRY, ::report)
                directories.forEach { directoryName ->
                    zip.addTree(File(context.filesDir, directoryName), "files/$directoryName", ::report)
                }
            }
            onProgress(totalBytes, totalBytes)
            output
        } catch (error: Throwable) {
            output.delete()
            throw error
        }
    }

    /**
     * 在用户确认重启前就于 IO 线程完成校验与解压。Application.onCreate 只负责同分区替换，
     * 避免旧实现把几百 MB zip 在主线程解压造成 ANR。
     */
    suspend fun stageRestore(input: InputStream): BackupManifest = withContext(Dispatchers.IO) {
        val root = restoreRoot(context).apply { mkdirs() }
        val archive = File(root, "incoming.moread.zip.part")
        val preparing = File(root, "$PREPARED_RESTORE_DIRECTORY.part")
        try {
            input.use { source ->
                archive.outputStream().buffered().use { sink -> source.copyTo(sink) }
            }
            val manifest = validateArchive(archive)
            check(preparing.deleteRecursively() && preparing.mkdirs()) { "无法准备恢复数据" }
            extractArchive(archive, preparing)
            verifyStagedDatabase(context, File(preparing, DATABASE_ENTRY), manifest.databaseVersion)
            readTaskSettings(preparing) // Reject malformed metadata before replacing a prepared restore.
            File(preparing, USAGE_ENTRY).takeIf(File::isFile)?.let {
                UsageLedger.prepareBackup(it, File(preparing, CLEAN_USAGE))
                it.delete()
            }
            val draft = draftDirectory(context)
            check(draft.deleteRecursively() && preparing.renameTo(draft)) {
                "无法准备恢复数据"
            }
            manifest
        } finally {
            preparing.deleteRecursively()
            archive.delete()
        }
    }

    suspend fun validate(file: File): BackupManifest = withContext(Dispatchers.IO) {
        validateArchive(file)
    }

    private fun ZipOutputStream.writeText(path: String, value: String) {
        putNextEntry(ZipEntry(path))
        write(value.toByteArray())
        closeEntry()
    }

    private fun ZipOutputStream.addFile(
        file: File,
        path: String,
        onBytes: (Long) -> Unit
    ) {
        if (!file.isFile) return
        putNextEntry(ZipEntry(path).apply { time = file.lastModified() })
        file.inputStream().buffered().use { source ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = source.read(buffer)
                if (count < 0) break
                write(buffer, 0, count)
                onBytes(count.toLong())
            }
        }
        closeEntry()
    }

    private fun ZipOutputStream.addTree(
        root: File,
        archiveRoot: String,
        onBytes: (Long) -> Unit
    ) {
        if (!root.isDirectory) return
        root.walkTopDown().filter(File::isFile).forEach { file ->
            val relative = file.relativeTo(root).invariantSeparatorsPath
            addFile(file, "$archiveRoot/$relative", onBytes)
        }
    }

    companion object {
        // Opening a partial SQLite file as a live Room database can destroy the only good copy.
        // Verify the actual staged payload, not just its ZIP entry and the manifest's claimed version.
        internal fun verifyStagedDatabase(context: Context, file: File, expectedVersion: Int) {
            require(file.isFile && file.length() >= 100) { "备份数据库为空或不完整" }
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                require(db.version == expectedVersion && db.version > 0) { "备份数据库版本与清单不一致" }
                db.rawQuery("PRAGMA quick_check(1)", null).use {
                    require(it.moveToFirst() && it.getString(0) == "ok") { "备份数据库损坏" }
                }
                db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='books'", null).use {
                    require(it.moveToFirst()) { "备份缺少书库数据表" }
                }
            }
            // Exercise the production migration chain on a disposable copy. A cached Room
            // identity alone does not prove the tables and indices still match the schema.
            val name = "restore-schema-probe.db"
            val probe = context.getDatabasePath(name)
            try {
                context.deleteDatabase(name)
                file.copyTo(probe)
                SQLiteDatabase.openDatabase(probe.path, null, SQLiteDatabase.OPEN_READWRITE).use {
                    it.execSQL("DROP TABLE IF EXISTS room_master_table")
                }
                val room = com.mozhi.reader.core.di.StorageModule.libraryBuilder(context, name)
                    .setJournalMode(androidx.room.RoomDatabase.JournalMode.TRUNCATE).build()
                try {
                    check(room.openHelper.writableDatabase.version == CURRENT_DATABASE_VERSION)
                } finally { room.close() }
            } catch (e: Exception) {
                throw IllegalArgumentException("备份数据库无法通过结构或升级检查，请检查存储空间和备份版本", e)
            } finally { context.deleteDatabase(name) }
        }

        internal fun validateArchive(file: File): BackupManifest {
            require(file.isFile) { "备份文件不存在" }
            var entryCount = 0
            var expandedBytes = 0L
            var manifest: BackupManifest? = null
            var hasDatabase = false
            ZipFile(file).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    entryCount++
                    require(entryCount <= MAX_ENTRIES) { "备份文件包含过多条目" }
                    require(isSafeBackupEntry(entry.name)) { "备份文件包含非法路径" }
                    entry.size.takeIf { it > 0 }?.let {
                        expandedBytes += it
                        require(expandedBytes <= MAX_EXPANDED_BYTES) { "备份文件过大" }
                    }
                    if (entry.name == DATABASE_ENTRY) hasDatabase = true
                    if (entry.name == MANIFEST_ENTRY) {
                        manifest = zip.getInputStream(entry).bufferedReader().use { reader ->
                            JSON.decodeFromString(BackupManifest.serializer(), reader.readText())
                        }
                    }
                }
            }
            val value = manifest ?: error("不是墨知备份：缺少清单")
            require(value.formatVersion <= CURRENT_FORMAT_VERSION) { "备份格式来自更新版本，请先升级应用" }
            require(value.databaseVersion <= CURRENT_DATABASE_VERSION) { "数据库来自更新版本，请先升级应用" }
            require(value.packageName == BuildConfig.APPLICATION_ID) { "备份不属于墨知" }
            require(hasDatabase) { "备份缺少数据库" }
            return value
        }

        internal const val TASK_ENTRY = "files/.companion-backup/tasks.json"
        internal const val USAGE_ENTRY = "files/.companion-backup/usage.db"
        internal const val CLEAN_USAGE = "usage-restored.db"
        internal fun readTaskSettings(stage: File): JsonObject? {
            val file = File(stage, TASK_ENTRY)
            if (!file.exists()) return null
            require(file.isFile && file.length() <= 65_536) { "任务配置过大" }
            return Json.parseToJsonElement(file.readText()).jsonObject
        }
        const val DATABASE_NAME = "moread.db"
        const val DATABASE_ENTRY = "database/moread.db"
        const val DATASTORE_ENTRY = "datastore/reader_settings.preferences_pb"
        const val MANIFEST_ENTRY = "manifest.json"
        const val CURRENT_FORMAT_VERSION = 1
        const val CURRENT_DATABASE_VERSION = MoReadDatabase.VERSION
        const val PENDING_RESTORE_NAME = "pending-restore.moread.zip"
        const val PREPARED_RESTORE_DIRECTORY = "prepared"
        val LIGHTWEIGHT_FILE_DIRECTORIES = listOf(
            "image-vibes",
            "covers",
            "avatars",
            "reader-custom",
            ReaderImageImporter.IMAGE_LIBRARY_DIRECTORY
        )
        val MANAGED_FILE_DIRECTORIES = listOf(
            "image-vibes",
            "books",
            "book-text",
            "book-media",
            "covers",
            "illustrations",
            "attachments",
            "avatars",
            "reader-custom",
            ReaderImageImporter.IMAGE_LIBRARY_DIRECTORY
        )
        private const val MAX_ENTRIES = 100_000
        private const val MIN_FREE_SPACE_BYTES = 64L * 1024 * 1024
        private const val MAX_EXPANDED_BYTES = 16L * 1024 * 1024 * 1024
        private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun directoriesFor(mode: BackupMode): List<String> = when (mode) {
            BackupMode.LIGHTWEIGHT -> LIGHTWEIGHT_FILE_DIRECTORIES
            BackupMode.FULL -> MANAGED_FILE_DIRECTORIES
        }

        fun pendingRestoreFile(context: Context): File =
            File(restoreRoot(context), PENDING_RESTORE_NAME)

        fun preparedRestoreDirectory(context: Context): File =
            File(restoreRoot(context), PREPARED_RESTORE_DIRECTORY)

        internal fun draftDirectory(context: Context) = File(restoreRoot(context), "draft")

        internal fun detachAbandonedDrafts(context: Context): List<File> {
            val root = restoreRoot(context)
            val transient = setOf("draft", "$PREPARED_RESTORE_DIRECTORY.part", "incoming.moread.zip.part",
                "download.moread.zip.part", "legacy-stage.part")
            return root.listFiles().orEmpty().mapNotNull { file ->
                when {
                    file.name.startsWith("discarded-") || file.name.startsWith("rolled-back-") -> file
                    file.name in transient -> File(root, "discarded-${java.util.UUID.randomUUID()}").takeIf { file.renameTo(it) }
                    else -> null
                }
            }
        }

        internal fun confirmRestore(context: Context) {
            val prepared = preparedRestoreDirectory(context)
            check(!prepared.exists() && draftDirectory(context).renameTo(prepared)) { "无法确认恢复，请重新选择备份" }
        }

        private fun restoreRoot(context: Context): File = File(context.noBackupFilesDir, "restore")

        fun backupFileName(
            now: Long = System.currentTimeMillis(),
            mode: BackupMode = BackupMode.FULL
        ): String {
            val formatter = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).apply {
                timeZone = TimeZone.getDefault()
            }
            val kind = if (mode == BackupMode.LIGHTWEIGHT) "lite" else "full"
            return "backup-$kind-${formatter.format(Date(now))}${WebDavClient.BACKUP_EXTENSION}"
        }
    }
}

/** Zip Slip 防护；恢复只接受本格式定义的三个根目录。 */
internal fun isSafeBackupEntry(name: String): Boolean {
    if (name.isBlank() || name.startsWith('/') || name.startsWith('\\')) return false
    val normalized = name.replace('\\', '/')
    if (normalized.split('/').any { it == ".." }) return false
    return normalized == BackupArchiveManager.MANIFEST_ENTRY ||
        normalized == BackupArchiveManager.DATABASE_ENTRY ||
        normalized == BackupArchiveManager.DATASTORE_ENTRY ||
        normalized.startsWith("files/")
}

private fun extractArchive(archive: File, stage: File) {
    var total = 0L
    ZipFile(archive).use { zip ->
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory) continue
            check(isSafeBackupEntry(entry.name)) { "恢复包路径非法" }
            val target = File(stage, entry.name).canonicalFile
            check(target.toPath().startsWith(stage.canonicalFile.toPath())) { "恢复包路径越界" }
            target.parentFile?.mkdirs()
            zip.getInputStream(entry).use { source ->
                target.outputStream().buffered().use { sink ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        total += read
                        check(total <= 16L * 1024 * 1024 * 1024) { "恢复包解压后过大" }
                        sink.write(buffer, 0, read)
                    }
                }
            }
        }
    }
}

/** 在任何 Hilt/Room/DataStore 单例创建之前应用上次确认的恢复数据。 */
object BackupRestoreBootstrap {
    private data class Swap(val name: String, val source: File?, val target: File)

    // All payloads, rollback slots and targets live on the same app-private volume.
    // Renaming a whole book directory is constant-time and doesn't duplicate the library.
    private fun move(from: File, to: File) {
        to.parentFile?.mkdirs()
        check(!to.exists() && from.renameTo(to)) { "无法移动 ${from.name} 到 ${to.name}" }
    }

    private fun swaps(context: Context, stage: File): List<Swap> = buildList {
        val db = context.getDatabasePath(BackupArchiveManager.DATABASE_NAME)
        add(Swap("db-wal", null, File("${db.path}-wal")))
        add(Swap("db-shm", null, File("${db.path}-shm")))
        add(Swap("db", File(stage, BackupArchiveManager.DATABASE_ENTRY), db))
        val usage = context.getDatabasePath(UsageLedger.FILE_NAME)
        val incomingUsage = File(stage, BackupArchiveManager.CLEAN_USAGE)
        // Keep local accounting for a lightweight/legacy backup without a ledger.
        if (incomingUsage.exists() || File(stage, ".previous/usage").exists() ||
            File(stage, ".previous/usage.absent").exists()) {
            add(Swap("usage-wal", null, File("${usage.path}-wal")))
            add(Swap("usage-shm", null, File("${usage.path}-shm")))
            add(Swap("usage-journal", null, File("${usage.path}-journal")))
            add(Swap("usage", incomingUsage, usage))
        }
        BackupArchiveManager.MANAGED_FILE_DIRECTORIES.forEach { name ->
            add(Swap("dir-$name", File(stage, "files/$name"), File(context.filesDir, name)))
        }
        add(Swap("settings", File(stage, BackupArchiveManager.DATASTORE_ENTRY),
            File(context.filesDir, BackupArchiveManager.DATASTORE_ENTRY)))
    }

    // Each receipt is recorded before its incoming item is installed. Rolling back twice is safe,
    // including a process death between either rename. Absent entries in an old/light backup do
    // not clear local book directories.
    private fun rollback(context: Context, slots: List<Swap>, journal: File) {
        val oldSettings = File(journal, "task-settings.json")
        if (oldSettings.isFile) {
            AiTask.restoreSettings(context, Json.parseToJsonElement(oldSettings.readText()).jsonObject)
            check(oldSettings.delete())
        }
        for ((name, source, target) in slots.asReversed()) {
            val old = File(journal, name)
            val absent = File(journal, "$name.absent")
            if (!old.exists() && !absent.exists()) continue
            if (source != null && !source.exists() && target.exists()) move(target, source)
            if (old.exists()) move(old, target)
            if (absent.exists()) check(absent.delete()) { "无法清除恢复记录" }
        }
    }

    @Volatile var recoveryBlocked: Boolean = false
        private set

    fun applyPending(context: Context, credentialGuardReady: Boolean = true): Boolean {
        if (!credentialGuardReady) {
            recoveryBlocked = true
            android.util.Log.w("BackupRestore", "Restore paused: credential protection could not be saved")
            return false
        }
        recoveryBlocked = try {
            TextPublication.recover(context)
            applyPendingOrThrow(context)
            false
        } catch (error: Exception) {
            // Only reach here when we cannot establish a coherent library. Leave the journal
            // and both copies alone; writing diagnostics must not itself abort startup.
            runCatching { File(context.noBackupFilesDir, "restore/restore-error.txt").writeText(error.stackTraceToString()) }
            android.util.Log.e("BackupRestore", "Restore paused; library unavailable until retry")
            true
        }
        return !recoveryBlocked
    }

    // This marker follows the staged directory across its atomic commit and is never acted
    // on during rollback. The WorkRequest stays queued; it rechecks restored rows from zero.
    private const val RESET_MAP_CURSORS = ".reset-map-cursors"
    private const val RESET_ACP_BOOK_STATE = ".reset-acp-book-state"

    private fun finishCommitted(context: Context, applied: File, legacy: File): Boolean {
        val pending = File(applied, RESET_MAP_CURSORS)
        if (pending.exists()) {
            check(context.getSharedPreferences(BookMapWorker.CURSOR_PREFS, Context.MODE_PRIVATE).edit().clear().commit())
            check(pending.delete())
        }
        val pendingAcp = File(applied, RESET_ACP_BOOK_STATE)
        if (pendingAcp.exists()) {
            com.mozhi.reader.core.acp.AcpRepository.clearBookScopedStateOnDisk(context)
            check(pendingAcp.delete())
        }
        return (!legacy.exists() || legacy.delete()) && applied.deleteRecursively()
    }

    private fun applyPendingOrThrow(context: Context) {
        val root = File(context.noBackupFilesDir, "restore")
        val prepared = BackupArchiveManager.preparedRestoreDirectory(context)
        val legacy = BackupArchiveManager.pendingRestoreFile(context)
        val applied = File(root, "applied")
        // The directory rename below is the commit point. Never undo a committed restore.
        if (applied.exists() && !finishCommitted(context, applied, legacy)) return
        if (!prepared.isDirectory && legacy.isFile) {
            val unpacking = File(root, "legacy-stage.part")
            try {
                unpacking.deleteRecursively()
                unpacking.mkdirs()
                val manifest = BackupArchiveManager.validateArchive(legacy)
                extractArchive(legacy, unpacking)
                BackupArchiveManager.verifyStagedDatabase(context, File(unpacking, BackupArchiveManager.DATABASE_ENTRY), manifest.databaseVersion)
                move(unpacking, prepared)
            } catch (error: Exception) {
                move(legacy, File(root, "rejected-${java.util.UUID.randomUUID()}.zip"))
                File(root, "restore-error.txt").writeText(error.message ?: "恢复失败")
                return
            }
        }
        if (!prepared.isDirectory) return
        UsageLedger.closeForRestore()
        val journal = File(prepared, ".previous")
        // A prior process may have stopped after installing the DB, so recover the staged
        // originals *before* checking for that file. Continuing with a mixed library is unsafe.
        if (journal.exists()) rollback(context, swaps(context, prepared), journal)
        if (!File(prepared, BackupArchiveManager.DATABASE_ENTRY).isFile) return

        var slots = swaps(context, prepared)
        try {
            val cleaned = File(prepared, BackupArchiveManager.CLEAN_USAGE)
            if (!cleaned.exists()) {
                val temp = File(prepared, "usage-local.part")
                if (temp.exists()) check(temp.delete())
                UsageLedger.preserveLocalUsage(context.getDatabasePath(UsageLedger.FILE_NAME),
                    context.getDatabasePath(BackupArchiveManager.DATABASE_NAME),
                    File(prepared, BackupArchiveManager.DATABASE_ENTRY), temp)
                if (temp.exists()) { move(temp, cleaned); slots = swaps(context, prepared) }
            }
            check(journal.isDirectory || journal.mkdir()) { "无法创建恢复记录" }
            for ((name, source, target) in slots) {
                if (source != null && !source.exists()) continue
                if (target.exists()) move(target, File(journal, name))
                else if (source == null) continue
                else check(File(journal, "$name.absent").createNewFile())
                if (source != null) move(source, target)
            }
            val rollbackSettings = File(journal, "task-settings.json")
            val temp = File(journal, "snapshot.part")
            temp.writeText(AiTask.backupSettings(context).toString())
            move(temp, rollbackSettings)
            AiTask.restoreSettings(context, BackupArchiveManager.readTaskSettings(prepared))
            val pending = File(prepared, RESET_MAP_CURSORS)
            check(pending.isFile || pending.createNewFile())
            val pendingAcp = File(prepared, RESET_ACP_BOOK_STATE)
            check(pendingAcp.isFile || pendingAcp.createNewFile())
            move(prepared, applied)
        } catch (error: Exception) {
            rollback(context, slots, journal)
            // Once normal writes resume, a later restart must never replay this request.
            if (legacy.exists()) move(legacy, File(root, "rejected-${java.util.UUID.randomUUID()}.zip"))
            val rejected = File(root, "rolled-back-${java.util.UUID.randomUUID()}")
            move(prepared, rejected)
            File(root, "restore-error.txt").writeText(error.stackTraceToString())
            rejected.deleteRecursively()
            return
        }
        finishCommitted(context, applied, legacy)
        File(root, "restore-error.txt").delete()
    }
}
