package com.mozhi.reader.core.library

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.withTransaction
import com.mozhi.reader.core.database.MoReadDatabase
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Keep the previous inode until the chapter ranges and the publication ID commit together.
 * Recovery runs before a pending library restore, so receipts always refer to the original DB. */
internal object TextPublication {
    val gate = Mutex()
    private fun directory(context: Context) = File(context.noBackupFilesDir, "text-publication")

    suspend fun write(
        context: Context, database: MoReadDatabase, store: BookTextStore, bookId: Long,
        writer: BookTextWriter, chapters: List<ChapterTextInput>,
        index: suspend (List<ChapterTextRange>) -> Unit
    ) = withContext(Dispatchers.IO) {
        val dir = directory(context).apply { mkdirs() }
        val fresh = File.createTempFile("next-", ".part", dir)
        try {
            val ranges = writer.write(fresh, chapters)
            gate.withLock {
                withContext(NonCancellable) {
                    val target = store.textFile(bookId)
                    // A leftover receipt must be reconciled before reusing this book's token.
                    check(checkNotNull(dir.listFiles()).none {
                        it.name.startsWith("$bookId.") && it.extension in setOf("old", "absent")
                    }) { "上次正文保存尚未完成，请重新启动后再试" }
                    val token = UUID.randomUUID().toString()
                    val db = database.openHelper.writableDatabase
                    db.execSQL("CREATE TABLE IF NOT EXISTS text_publications(book INTEGER PRIMARY KEY, token TEXT NOT NULL)")
                    val hadText = target.exists()
                    val receipt = File(dir, "$bookId.$token." + if (hadText) "old" else "absent")
                    if (hadText) {
                        try {
                            Files.createLink(receipt.toPath(), target.toPath())
                        } catch (_: java.io.IOException) {
                            val copy = File(dir, "$token.part")
                            try {
                                target.copyTo(copy)
                                check(copy.renameTo(receipt))
                            } finally { copy.delete() }
                        }
                    } else check(receipt.createNewFile())
                    try {
                        database.withTransaction {
                            index(ranges)
                            db.execSQL("INSERT OR REPLACE INTO text_publications VALUES (?, ?)", arrayOf<Any>(bookId, token))
                            BookTextArchive.replaceAtomically(fresh, target)
                            store.invalidate(bookId)
                        }
                    } catch (failure: Throwable) {
                        val committed = db.query("SELECT token FROM text_publications WHERE book=?", arrayOf(bookId)).use {
                            it.moveToFirst() && it.getString(0) == token
                        }
                        finish(receipt, target, committed)
                        store.invalidate(bookId)
                        throw failure
                    }
                    receipt.delete()
                }
            }
        } finally { fresh.delete() }
    }

    private fun finish(receipt: File, target: File, committed: Boolean) {
        when {
            committed -> check(receipt.delete())
            receipt.extension == "absent" -> {
                check(!target.exists() || target.delete())
                check(receipt.delete())
            }
            target.exists() && Files.isSameFile(receipt.toPath(), target.toPath()) -> check(receipt.delete())
            else -> BookTextArchive.replaceAtomically(receipt, target)
        }
    }

    fun recover(context: Context) {
        val dir = directory(context)
        if (!dir.exists()) return
        val files = checkNotNull(dir.listFiles())
        files.filter { it.extension == "part" }.forEach { it.delete() }
        val pending = files.filter { it.extension == "old" || it.extension == "absent" }
        if (pending.isEmpty()) return
        val store = BookTextStore(context)
        val path = context.getDatabasePath(com.mozhi.reader.core.backup.BackupArchiveManager.DATABASE_NAME)
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            for (receipt in pending) {
                val (id, token) = receipt.nameWithoutExtension.split('.')
                val committed = db.rawQuery("SELECT token FROM text_publications WHERE book=?", arrayOf(id)).use {
                    it.moveToFirst() && it.getString(0) == token
                }
                finish(receipt, store.textFile(id.toLong()), committed)
            }
        }
    }
}
