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
import com.mozhi.reader.core.library.BookContentMutation
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.ChapterEntity
import com.mozhi.reader.core.retrieval.ReadingScope
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

@EntryPoint @InstallIn(SingletonComponent::class)
interface BookMapEntryPoint {
    fun chapterKnowledge(): ChapterKnowledgeRepository
    fun library(): LibraryRepository
}

/** Scope and routes shown to the reader before a paid run. */
internal data class BookMapConsent(
    val book: BookEntity,
    val chapters: List<ChapterEntity>,
    val revision: String,
    val cachedCompleteChapters: Set<Int> = emptySet(),
    val routes: List<Pair<String, String>> = emptyList()
)

internal class BookMapConsentChanged : IllegalStateException("正文已变化，请重新确认处理范围")

internal object BookMapPass {
    fun confirmedRevision(confirmed: String?, actual: String): String {
        if (confirmed.isNullOrBlank() || actual != confirmed) throw BookMapConsentChanged()
        return confirmed
    }
    sealed interface Outcome { data object Done:Outcome; data object Yield:Outcome }
    fun cursor(record:String?,identity:String,total:Int):Int {
        val parts=record.orEmpty().split(':',limit=2)
        return if(parts.firstOrNull()==identity) parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0,total) ?: 0 else 0
    }
    suspend fun run(total:Int,start:Int,progress:suspend(Int)->Unit,step:suspend(Int)->Unit,
        save:(Int)->Unit,shouldYield:()->Boolean, window:()->Int = { 1 }):Outcome {
        var i = start
        while (i < total) {
            currentCoroutineContext().ensureActive()
            progress(i)
            val end = minOf(total, i + window().coerceIn(1, com.mozhi.reader.ai.client.AiTask.MAP_MAX))
            // Each request sees just one chapter. Advance only across a contiguous committed prefix.
            val results = coroutineScope {
                (i until end).map { index -> async {
                    try { step(index); null }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { e }
                } }.awaitAll()
            }
            val failedAt = results.indexOfFirst { it != null }
            i += if (failedAt < 0) results.size else failedAt
            // Persist the completed prefix and attempt statistics even if this window failed.
            // Chapters after a hole remain stored individually and are rechecked on resume.
            save(i)
            if (failedAt >= 0) throw checkNotNull(results[failedAt])
            if(i<total && shouldYield()) return Outcome.Yield
        }
        return Outcome.Done
    }
}

/** Unique per book, persistent, bounded. Enqueuing is only reachable after the scope/cost dialog.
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
        val checkpoints = applicationContext.getSharedPreferences(CURSOR_PREFS, Context.MODE_PRIVATE)
        val cursorKey = "book/$id"
        var total = 0
        val limit = com.mozhi.reader.ai.client.AiTask.mapLimit(applicationContext)
        var stats = MapRun(limit = limit)
        var previousElapsed = 0L
        fun elapsed() = previousElapsed + android.os.SystemClock.elapsedRealtime() - startedAt
        fun yieldSoon() = android.os.SystemClock.elapsedRealtime() - startedAt > 420_000L
        try {
            val book = library.getBook(id)?.takeIf { it.removedAt == 0L } ?: error("书籍已移除")
            val confirmed = inputData.getString("revision")
            val revision = BookMapPass.confirmedRevision(confirmed, library.bookTextRevision(id))
            if (!all && !ReadingScope.uptoProgress(book).contains(ReadingScope.upto(stop,end))) throw BookMapConsentChanged()
            val chapters = library.getChapters(id).filter { it.chapterIndex <= stop &&
                (all || it.chapterIndex != stop || it.charCount == 0 || end > 0) }.sortedBy { it.chapterIndex }
            total = chapters.size
            // A freshly confirmed run rechecks saved rows from the beginning (including deleted
            // or legacy entries); only automatic retries of the same WorkRequest reuse its cursor.
            val identity = ChapterKnowledgeCodec.hash("$id|${this.id}|$revision|$all|$stop|$end|" + ChapterKnowledgeCodec.PROMPT_VERSION)
            val record = checkpoints.getString(cursorKey,null)
            n = BookMapPass.cursor(record,identity,total)
            val resumed = record?.startsWith("$identity:") == true
            if (resumed) {
                stats = MapRun(MapRun.restore(checkpoints, cursorKey), limit)
                previousElapsed = checkpoints.getLong("$cursorKey.elapsed", 0)
            }
            var bandIndex = if (resumed) checkpoints.getInt("$cursorKey.band", 0) else 0
            stats.routes = inputData.getStringArray("routes")?.toList().orEmpty()
            if (stats.routes.size != 2) throw MapRouteChanged()
            fun checkpoint() {
                val edit = checkpoints.edit().putString(cursorKey,"$identity:$n").putInt("$cursorKey.band", bandIndex)
                stats.data(n,total,elapsed()).keyValueMap.forEach { (key, value) ->
                    when (value) {
                        is Int -> edit.putInt("$cursorKey.$key", value)
                        is Long -> edit.putLong("$cursorKey.$key", value)
                        is Boolean -> edit.putBoolean("$cursorKey.$key", value)
                    }
                }
                check(edit.commit()) { "断点保存失败" }
            }
            val result = withContext(stats) { BookMapPass.run(total,n,
                progress={setProgress(stats.data(it,total,elapsed()))},step={i ->
                    val chapter=chapters[i]
                    val plan=repository.previewForMap(book.id,chapter.chapterIndex,all,stop,end,revision)
                    if(plan!=null) repository.generate(plan)
                    else synchronized(stats) { stats.reused++ }
                },save={next ->
                    n=next
                    checkpoint()
                },shouldYield=::yieldSoon, window={stats.parallelism}) }
            if(result==BookMapPass.Outcome.Yield) return Result.retry()
            // Summaries never block a reader request or delay extracting the next chapter.
            if (total >= 8 && repository.needsBands(id,stop,end,all,revision)) {
                val boundaries = chapters.filter { (it.chapterIndex + 1) % 8 == 0 }
                while (bandIndex < boundaries.size) {
                    if (yieldSoon()) return Result.retry()
                    setProgress(stats.data(n,total,elapsed()))
                    withContext(stats) { repository.finishBands(id,boundaries[bandIndex].chapterIndex,all,stop,end,revision) }
                    bandIndex++
                    checkpoint()
                }
            }
            checkpoints.edit().remove(cursorKey).commit()
            return Result.success(stats.data(n,total,elapsed()))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            // Never loop on a partially billed failed chapter. Reader can fix the connection/key
            // and explicitly resume. Do not store provider error bodies (can contain private text).
            val changed = e is BookMapConsentChanged || try {
                BookMapPass.confirmedRevision(inputData.getString("revision"),library.bookTextRevision(id)); false
            } catch (cancelled: CancellationException) { throw cancelled } catch (_:Exception) { true }
            return Result.failure(stats.data(n,total,elapsed(), if (e is MapRouteChanged)
                "模型配置已变化，请重新确认整理范围和使用的模型。"
                else if (changed)
                "正文已变化或原书已移除，请重新确认范围。已完成且未变化的章节可复用。"
                else if (n == total && total > 0) "多章总结未完成，单章内容已保留。请检查总结模型或网络后继续。"
                else "整理中断，请检查模型或网络后继续。已保存的章节不会重复生成。"))
        }
    }
    companion object {
        internal const val CURSOR_PREFS = "companion_book_map_cursor"
        fun name(id: Long) = "companion-book-map-$id"
        // Capture the exact source identity and range that will be displayed in the dialog.
        internal suspend fun preview(context: Context, bookId: Long): BookMapConsent =
            BookContentMutation.withBook(bookId) {
                val entry = EntryPointAccessors.fromApplication(context, BookMapEntryPoint::class.java)
                val library = entry.library()
                val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: error("原书已移除")
                val chapters = library.getChapters(bookId)
                val revision = library.bookTextRevision(bookId)
                val cached = try {
                    entry.chapterKnowledge().verifiedCompleteChapters(bookId, chapters)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    emptySet()
                }
                BookMapConsent(book, chapters, revision, cached, entry.chapterKnowledge().mapRoutes())
            }

        fun start(context: Context, bookId: Long, all: Boolean, last: Int, end: Int, revision: String, routes: List<String>) {
            if (bookId <= 0 || last < 0 || revision.isBlank()) return
            val request = OneTimeWorkRequestBuilder<BookMapWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
                .setInputData(workDataOf("book" to bookId, "whole" to all, "last" to last, "end" to end,
                    "revision" to revision, "routes" to routes.toTypedArray()))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(name(bookId), ExistingWorkPolicy.KEEP, request)
        }
    }
}
