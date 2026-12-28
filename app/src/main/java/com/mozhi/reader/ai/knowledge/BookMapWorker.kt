package com.mozhi.reader.ai.knowledge

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.mozhi.reader.core.library.LibraryRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@EntryPoint @InstallIn(SingletonComponent::class)
interface BookMapEntryPoint {
    fun chapterKnowledge(): ChapterKnowledgeRepository
    fun library(): LibraryRepository
}

/** Durable collection boundary: only a fully stored chapter (and any complete interval)
 * advances the cursor. Old range/source identities never resume blindly at the previous index. */
internal object BookMapPass {
    sealed interface Outcome { data object Done:Outcome; data object Yield:Outcome }
    fun cursor(record:String?,identity:String,total:Int):Int {
        val parts=record.orEmpty().split(':',limit=2)
        return if(parts.firstOrNull()==identity) parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0,total) ?: 0 else 0
    }
    suspend fun run(total:Int,start:Int,progress:suspend(Int)->Unit,step:suspend(Int)->Unit,
        save:(Int)->Unit,shouldYield:()->Boolean):Outcome {
        for(i in start until total) {
            currentCoroutineContext().ensureActive()
            progress(i); step(i); save(i+1)
            if(i+1<total && shouldYield()) return Outcome.Yield
        }
        return Outcome.Done
    }
}

/** Unique per book, persistent, serial. Enqueuing is only reachable after the scope/cost dialog.
 * Finished chapters are committed individually by the normal chapter repository and are reusable by
 * manual generation and both chat surfaces. WorkManager restarts after process loss. */
class BookMapWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getLong("book", -1)
        if (id <= 0) return Result.failure()
        val entry = EntryPointAccessors.fromApplication(applicationContext, BookMapEntryPoint::class.java)
        val library = entry.library()
        val repository = entry.chapterKnowledge()
        val all = inputData.getBoolean("whole", false)
        val stop = inputData.getInt("last", -1)
        val end = inputData.getInt("end", 0)
        var n = 0
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val checkpoints = applicationContext.getSharedPreferences("companion_book_map_cursor", Context.MODE_PRIVATE)
        val cursorKey = "book/$id"
        try {
            val book = library.getBook(id)?.takeIf { it.removedAt == 0L } ?: error("书籍已移除")
            val revision = library.bookTextRevision(id)
            val chapters = library.getChapters(id).filter { it.chapterIndex <= stop }.sortedBy { it.chapterIndex }
            val total = chapters.size
            val identity = ChapterKnowledgeCodec.hash("$id|$revision|$all|$stop|$end|" + ChapterKnowledgeCodec.PROMPT_VERSION)
            n = BookMapPass.cursor(checkpoints.getString(cursorKey,null),identity,total)
            val result=BookMapPass.run(total,n,
                progress={setProgress(workDataOf("n" to it,"total" to total))},step={i ->
                    val chapter=chapters[i]
                    val plan=repository.previewForMap(book.id,chapter.chapterIndex,all,stop,end,revision)
                    if(plan!=null) repository.generate(plan)
                    if((chapter.chapterIndex+1)%8==0) repository.finishBands(id,chapter.chapterIndex,all,stop,end,revision)
                },save={next ->
                    n=next
                    check(checkpoints.edit().putString(cursorKey,identity+":"+n).commit()) { "断点保存失败" }
                },shouldYield={android.os.SystemClock.elapsedRealtime()-startedAt>240_000L})
            if(result==BookMapPass.Outcome.Yield) return Result.retry()
            checkpoints.edit().remove(cursorKey).commit()
            return Result.success(workDataOf("n" to n, "total" to total))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            // Never loop on a partially billed failed chapter. Reader can fix the connection/key
            // and explicitly resume. Do not store provider error bodies (can contain private text).
            return Result.failure(workDataOf("n" to n, "reason" to "第 ${n + 1} 章未完成。请检查模型或网络，再继续。已完成章节已保留。"))
        }
    }
    companion object {
        fun name(id: Long) = "companion-book-map-$id"
        fun start(context: Context, bookId: Long, all: Boolean, last: Int, end: Int) {
            if (bookId <= 0 || last < 0) return
            val request = OneTimeWorkRequestBuilder<BookMapWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
                .setInputData(workDataOf("book" to bookId, "whole" to all, "last" to last, "end" to end))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(name(bookId), ExistingWorkPolicy.KEEP, request)
        }
    }
}
