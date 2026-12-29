package com.mozhi.reader.ai.knowledge

import android.content.Context
import com.google.common.util.concurrent.ListenableFuture
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.mozhi.reader.ai.client.AiJson
import com.mozhi.reader.ai.client.AiTask
import com.mozhi.reader.core.library.LibraryRepository
import com.mozhi.reader.core.library.BookContentMutation
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.ChapterEntity
import com.mozhi.reader.core.retrieval.ReadingScope
import com.mozhi.reader.core.retrieval.LiveReadingCursor
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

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
    val routes: List<Pair<String, String>> = emptyList(),
    val policy: MapBatchPolicy = MapBatchPolicy(),
    val readScope: ReadingScope = LiveReadingCursor.scope(book),
    val fallbackToc: Boolean = false,
    val fallbackAccepted: Boolean = false,
    val ignored: Set<Int> = emptySet(),
    val toc: List<com.mozhi.reader.core.database.entity.BookTocEntryEntity> = emptyList()
)

internal class BookMapConsentChanged : IllegalStateException("正文已变化，请重新确认处理范围")
internal class MapChapterOutputInvalid(message: String) : IllegalStateException(message)

@Serializable
internal data class BookMapJob(val key: String, val selection: BookMapSelection,
    val routes: List<String>, val policy: MapBatchPolicy)

internal object BookMapPass {
    fun confirmedRevision(confirmed: String?, actual: String): String {
        if (confirmed.isNullOrBlank() || actual != confirmed) throw BookMapConsentChanged()
        return confirmed
    }
    fun cursor(record:String?,identity:String,total:Int):Int {
        val parts=record.orEmpty().split(':',limit=2)
        return if(parts.firstOrNull()==identity) parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0,total) ?: 0 else 0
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
        val automatic = inputData.getBoolean("automatic", false)
        val jobKey = inputData.getString("job")
        val stored = jobKey?.let { savedJob(applicationContext, id)?.takeIf { job -> job.key == it } }
        if (jobKey != null && stored == null) return Result.failure()
        val all = stored?.selection?.whole ?: inputData.getBoolean("whole", false)
        val stop = stored?.selection?.last ?: inputData.getInt("last", -1)
        val end = stored?.selection?.end ?: inputData.getInt("end", 0)
        // Jobs confirmed on earlier versions retain the original isolated request contract.
        val policy = stored?.policy ?: MapBatchPolicy(inputData.getInt("batch", 1), inputData.getInt("chars", 32_000),
            inputData.getInt("output", 0).takeIf { it > 0 }, inputData.getBoolean("thinking", false))
        var n = 0
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val checkpoints = applicationContext.getSharedPreferences(CURSOR_PREFS, Context.MODE_PRIVATE)
        val cursorKey = if (automatic) "read/$id/$stop" else "book/$id"
        var total = 0
        val limit = policy.maxParallel.coerceIn(1, AiTask.MAP_MAX)
        var stats = MapRun(limit = limit, initial = policy.parallel)
        var audit: (suspend (Boolean) -> Unit)? = null
        var previousElapsed = 0L
        fun elapsed() = previousElapsed + android.os.SystemClock.elapsedRealtime() - startedAt
        fun yieldSoon() = android.os.SystemClock.elapsedRealtime() - startedAt > 420_000L
        try {
            if (automatic && !AiTask.followReading(applicationContext)) return Result.success()
            val book = library.getBook(id)?.takeIf { it.removedAt == 0L } ?: error("书籍已移除")
            val confirmed = stored?.selection?.revision ?: inputData.getString("revision")
            val revision = BookMapPass.confirmedRevision(confirmed, library.bookTextRevision(id))
            if (!all && !ReadingScope.uptoProgress(book).contains(ReadingScope.upto(stop,end))) throw BookMapConsentChanged()
            val directory = library.getChapters(id)
            val choices = MapBookChoices(applicationContext, id)
            if ((stored != null || automatic) && hasFallbackMapToc(book, directory) && !choices.allowsFallback(revision))
                return if (automatic) Result.success() else Result.failure()
            val chapters = when {
                automatic -> {
                    if (stop in choices.ignored(revision)) return Result.success()
                    if (manualActive(applicationContext, id)) return Result.retry()
                    listOf(directory.firstOrNull { it.chapterIndex == stop && it.charCount == end && end > 0 }
                        ?: throw BookMapConsentChanged())
                }
                stored != null -> stored.selection.resolve(directory)
                else -> BookMapSelection.targets(directory, all, stop, end)
            }
            total = chapters.size
            if (chapters.isEmpty()) return Result.success()
            val selectedScope = if (all) ReadingScope.WholeBook else ReadingScope.upto(stop, end)
            audit = { review -> withContext(stats) {
                repository.checkMapRun(id, revision, chapters, selectedScope, autoReview = review, followReading = automatic) {
                    !automatic || (AiTask.followReading(applicationContext) && !manualActive(applicationContext,id))
                }
            } }
            // A freshly confirmed run rechecks saved rows from the beginning (including deleted
            // or legacy entries); only automatic retries of the same WorkRequest reuse its cursor.
            val identity = ChapterKnowledgeCodec.hash("$id|${this.id}|$revision|$all|$stop|$end|$policy|$jobKey|" + ChapterKnowledgeCodec.PROMPT_VERSION)
            val record = checkpoints.getString(cursorKey,null)
            n = BookMapPass.cursor(record,identity,total)
            val resumed = record?.startsWith("$identity:") == true
            if (resumed) {
                stats = MapRun(MapRun.restore(checkpoints, cursorKey), limit, policy.parallel)
                previousElapsed = checkpoints.getLong("$cursorKey.elapsed", 0)
            }
            stats.routes = stored?.routes ?: inputData.getStringArray("routes")?.toList().orEmpty()
            if (stats.routes.size !in 1..2) throw MapRouteChanged()
            fun checkpoint() {
                if (automatic) return
                val edit = checkpoints.edit().putString(cursorKey,"$identity:$n")
                stats.data(n,total,elapsed()).keyValueMap.forEach { (key, value) ->
                    when (value) {
                        is Int -> edit.putInt("$cursorKey.$key", value)
                        is Long -> edit.putLong("$cursorKey.$key", value)
                        is Boolean -> edit.putBoolean("$cursorKey.$key", value)
                    }
                }
                check(edit.commit()) { "断点保存失败" }
            }
            val result = withContext(stats) {
                MapSelectionPass.run(total, n, policy, length = { index ->
                        val ch = chapters[index]
                        if (!all && ch.chapterIndex == stop) minOf(ch.charCount, end) else ch.charCount
                    }, batchCap = { stats.batchCap }, window = { stats.parallelism }, shouldYield = ::yieldSoon,
                    progress = { count, prefix ->
                        if (prefix != n) { n = prefix; checkpoint() }
                        setProgress(stats.data(count,total,elapsed()))
                    }) { rows, done ->
                    val plans = mutableListOf<KnowledgeGenerationPlan>()
                    val positions = mutableMapOf<Int, Int>()
                    for (i in rows) {
                        val index = chapters[i].chapterIndex
                        val plan = repository.previewForMap(book.id,index,all,stop,end,revision, automatic)
                        if (plan == null) {
                            synchronized(stats) { stats.reused++ }
                            done(i)
                        } else if (plan.localSource != null) {
                            repository.generate(plan)
                            done(i)
                        } else {
                            positions[index] = i
                            plans += plan
                        }
                    }
                    repository.generateMapBatch(plans) { done(positions.getValue(it)) }.map(positions::getValue)
                }
            }
            checkpoint()
            if (result.yielded) return Result.retry()
            audit?.invoke(true)
            if (!automatic) checkpoints.edit().remove(cursorKey).commit()
            return Result.success(stats.data(total - result.missing.size,total,elapsed()))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            // Never loop on a partially billed failed chapter. Reader can fix the connection/key
            // and explicitly resume. Do not store provider error bodies (can contain private text).
            val changed = e is BookMapConsentChanged || try {
                BookMapPass.confirmedRevision(stored?.selection?.revision ?: inputData.getString("revision"),library.bookTextRevision(id)); false
            } catch (cancelled: CancellationException) { throw cancelled } catch (_:Exception) { true }
            if (!changed && e !is MapRouteChanged) try {
                audit?.invoke(false)
            } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
            return Result.failure(stats.data(n,total,elapsed(), if (e is MapRouteChanged)
                "模型配置已变化，请重新确认整理范围和使用的模型。"
                else if (changed)
                "正文已变化或原书已移除，请重新确认范围。已完成且未变化的章节可复用。"
                else "整理中断，请检查模型或网络后继续。已保存的章节不会重复生成。"))
        }
    }
    companion object {
        internal const val CURSOR_PREFS = "companion_book_map_cursor"
        internal const val RUN_TAG = "companion-map-start:"
        internal fun runTagTime(tags: Set<String>): Long? = tags.mapNotNull { tag ->
            tag.takeIf { it.startsWith(RUN_TAG) }?.removePrefix(RUN_TAG)?.toLongOrNull()
        }.maxOrNull()
        fun name(id: Long) = "companion-book-map-$id"
        private fun autoName(id: Long, chapter: Int) = "companion-book-map-read-$id-$chapter"
        private val submissions = Mutex()
        private fun jobs(context: Context) = context.getSharedPreferences("companion_map_job", Context.MODE_PRIVATE)
        internal fun savedJob(context: Context, id: Long): BookMapJob? = jobs(context).getString("book/$id", null)?.let {
            runCatching { AiJson.decodeFromString<BookMapJob>(it) }.getOrNull()
        }

        private suspend fun <T> ListenableFuture<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
            addListener({
                if (!cont.isActive) return@addListener
                try {
                    cont.resume(get())
                } catch (error: ExecutionException) {
                    cont.resumeWithException(error.cause ?: error)
                } catch (error: Throwable) {
                    cont.resumeWithException(error)
                }
            }, { command -> command.run() })
            cont.invokeOnCancellation { cancel(false) }
        }

        private suspend fun manualActive(context: Context, id: Long): Boolean =
            WorkManager.getInstance(context).getWorkInfosForUniqueWork(name(id)).awaitResult().any { !it.state.isFinished }
        // Capture the exact source identity and range that will be displayed in the dialog.
        internal suspend fun preview(context: Context, bookId: Long): BookMapConsent =
            BookContentMutation.withBook(bookId) {
                val entry = EntryPointAccessors.fromApplication(context, BookMapEntryPoint::class.java)
                val library = entry.library()
                val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: error("原书已移除")
                val requestedScope = LiveReadingCursor.scope(book)
                val chapters = library.getChapters(bookId)
                val revision = library.bookTextRevision(bookId)
                val cached = try {
                    entry.chapterKnowledge().verifiedCompleteChapters(bookId, chapters)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    emptySet()
                }
                val latest = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: error("原书已移除")
                val choices = MapBookChoices(context, bookId)
                BookMapConsent(book, chapters, revision, cached, entry.chapterKnowledge().mapRoutes(),
                    entry.chapterKnowledge().mapPolicy(), requestedScope.intersect(LiveReadingCursor.scope(latest)),
                    hasFallbackMapToc(book, chapters), choices.allowsFallback(revision), choices.ignored(revision),
                    library.getTocEntries(bookId))
            }

        internal suspend fun start(context: Context, bookId: Long, selection: BookMapSelection,
            routes: List<String>, policy: MapBatchPolicy) = withContext(Dispatchers.IO) {
            submissions.withLock {
                if (manualActive(context, bookId)) return@withLock
                val job = BookMapJob(UUID.randomUUID().toString(), selection, routes, policy)
                check(jobs(context).edit().putString("book/$bookId", AiJson.encodeToString(job)).commit())
                enqueue(context, name(bookId), workDataOf("book" to bookId,"job" to job.key))
            }
        }

        internal suspend fun resume(context: Context, bookId: Long, job: BookMapJob) = withContext(Dispatchers.IO) {
            submissions.withLock {
                if (savedJob(context, bookId) != job || manualActive(context, bookId)) return@withLock
                enqueue(context, name(bookId), workDataOf("book" to bookId,"job" to job.key))
            }
        }

        /** User opt-in and exact completed chapter are checked again by the worker before sending. */
        suspend fun enqueueReadChapter(context: Context, bookId: Long, chapterIndex: Int) = withContext(Dispatchers.IO) {
            if (bookId <= 0 || chapterIndex < 0 || !AiTask.followReading(context)) return@withContext
            val entry = EntryPointAccessors.fromApplication(context, BookMapEntryPoint::class.java)
            val source = BookContentMutation.withBook(bookId) {
                val library = entry.library()
                val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: return@withBook null
                val chapters = library.getChapters(bookId)
                val chapter = chapters.firstOrNull { it.chapterIndex == chapterIndex && it.charCount > 0 } ?: return@withBook null
                if (!ReadingScope.uptoProgress(book).allowsChunk(chapterIndex, 0, chapter.charCount)) return@withBook null
                val revision = library.bookTextRevision(bookId)
                val choices = MapBookChoices(context, bookId)
                if (chapterIndex in choices.ignored(revision) || hasFallbackMapToc(book, chapters) && !choices.allowsFallback(revision) ||
                    chapterIndex in entry.chapterKnowledge().verifiedCompleteChapters(bookId, listOf(chapter))) return@withBook null
                chapter.charCount to revision
            } ?: return@withContext
            val route = try {
                entry.chapterKnowledge().mapRoutes().first().second
            } catch (_: com.mozhi.reader.ai.client.AiClientException) {
                return@withContext
            }
            enqueue(context, autoName(bookId, chapterIndex), workDataOf("book" to bookId, "automatic" to true,
                "last" to chapterIndex, "end" to source.first, "revision" to source.second, "routes" to arrayOf(route)))
        }

        private suspend fun enqueue(context: Context, name: String, data: androidx.work.Data) {
            val request = OneTimeWorkRequestBuilder<BookMapWorker>()
                .addTag(RUN_TAG + System.currentTimeMillis())
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
                .setInputData(data)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request).result.awaitResult()
        }
    }
}
