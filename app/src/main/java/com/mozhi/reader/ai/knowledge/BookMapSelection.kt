package com.mozhi.reader.ai.knowledge

import android.content.Context
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.BookSourceType
import com.mozhi.reader.core.database.entity.ChapterEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable
internal data class BookMapSelection(
    val revision: String,
    val whole: Boolean,
    val last: Int,
    val end: Int,
    val indices: List<Int>
) {
    fun resolve(chapters: List<ChapterEntity>): List<ChapterEntity> {
        val eligible = targets(chapters, whole, last, end).associateBy { it.chapterIndex }
        if (indices.isEmpty() || indices != indices.distinct().sorted() || indices.any { it !in eligible })
            throw BookMapConsentChanged()
        return indices.map(eligible::getValue)
    }

    companion object {
        fun targets(chapters: List<ChapterEntity>, whole: Boolean, last: Int, end: Int): List<ChapterEntity> =
            chapters.asSequence().filter { it.chapterIndex in 0..last &&
                (whole || it.chapterIndex != last || it.charCount == 0 || end > 0) }
                .distinctBy { it.chapterIndex }.sortedBy { it.chapterIndex }.toList()
    }
}

internal fun hasFallbackMapToc(book: BookEntity, chapters: List<ChapterEntity>): Boolean {
    if (book.sourceType != BookSourceType.TXT || chapters.isEmpty()) return false
    return chapters.all { chapter ->
        chapter.title == if (chapter.chapterIndex == 0) "正文" else "第 ${chapter.chapterIndex + 1} 节"
    }
}

/** Choices are revision-bound. A changed directory never inherits chapter numbers by accident. */
internal class MapBookChoices(context: Context, private val bookId: Long) {
    private val prefs = context.getSharedPreferences("companion_map_choices", Context.MODE_PRIVATE)
    fun allowsFallback(revision: String) = prefs.getString("fallback/$bookId", null) == revision
    fun allowFallback(revision: String) = prefs.edit().putString("fallback/$bookId", revision).apply()
    fun ignored(revision: String): Set<Int> = if (prefs.getString("ignored-revision/$bookId", null) == revision)
        prefs.getStringSet("ignored/$bookId", emptySet()).orEmpty().mapNotNull(String::toIntOrNull).toSet() else emptySet()

    fun ignore(revision: String, indices: Set<Int>) = prefs.edit().putString("ignored-revision/$bookId", revision)
        .putStringSet("ignored/$bookId", indices.map(Int::toString).toSet()).apply()
}

/** One coordinator owns progress. First misses may share an unsent batch with spare room.
 * Repeated misses and a trailing backlog are isolated. Every saved row leaves the queue. */
internal object MapSelectionPass {
    data class Outcome(val yielded: Boolean, val missing: Set<Int>)
    private sealed interface Event {
        data class Saved(val row: Int) : Event
        data class Finished(val rows: List<Int>, val missing: List<Int>, val isolated: Boolean) : Event
        data class Failed(val cause: Exception) : Event
    }

    suspend fun run(
        size: Int, start: Int, policy: MapBatchPolicy, length: (Int) -> Int,
        batchCap: () -> Int, window: () -> Int, shouldYield: () -> Boolean,
        progress: suspend (count: Int, prefix: Int) -> Unit,
        process: suspend (rows: List<Int>, save: suspend (Int) -> Unit) -> List<Int>
    ): Outcome = coroutineScope {
        val events = Channel<Event>(32)
        val saved = BooleanArray(size) { it < start }
        val deferred = ArrayDeque<Int>()
        val isolated = ArrayDeque<Int>()
        val triedTogether = mutableSetOf<Int>()
        val missing = linkedSetOf<Int>()
        var next = start
        var prefix = start
        var count = start
        var active = 0
        var yielded = false
        var failure: Exception? = null
        progress(count, prefix)
        while (true) {
            while (!yielded && failure == null && active < window().coerceIn(1, 8)) {
                ensureActive()
                val rows: List<Int> = when {
                    isolated.isNotEmpty() -> listOf(isolated.removeFirst())
                    next < size -> {
                        val first = next++
                        val cap = batchCap()
                        val group = mutableListOf(first)
                        var used = length(first)
                        if (policy.fits(0, 0, used, cap)) {
                            // Pack new work first, then fill unused room with a compatible miss.
                            while (next < size && policy.fits(group.size, used, length(next), cap)) {
                                used += length(next)
                                group.add(next++)
                            }
                            val candidates = deferred.iterator()
                            while (candidates.hasNext()) {
                                val row = candidates.next()
                                if (policy.fits(group.size, used, length(row), cap)) {
                                    used += length(row)
                                    triedTogether.add(row)
                                    group.add(row)
                                    candidates.remove()
                                }
                            }
                        }
                        group.sorted()
                    }
                    deferred.isNotEmpty() -> listOf(deferred.removeFirst())
                    else -> break
                }
                active++
                launch {
                    try {
                        val unfinished = process(rows) { events.send(Event.Saved(it)) }
                        events.send(Event.Finished(rows, unfinished, rows.size == 1))
                    } catch (cancelled: CancellationException) {
                        ensureActive()
                        events.send(Event.Failed(cancelled))
                    } catch (error: Exception) {
                        events.send(Event.Failed(error))
                    }
                }
            }
            if (active == 0) break
            when (val event = events.receive()) {
                is Event.Saved -> if (!saved[event.row]) {
                    saved[event.row] = true
                    count++
                    while (prefix < size && saved[prefix]) prefix++
                    progress(count, prefix)
                }
                is Event.Finished -> {
                    active--
                    event.missing.filterNot { saved[it] }.forEach { row ->
                        when {
                            event.isolated -> missing.add(row)
                            row in triedTogether -> isolated.addLast(row)
                            else -> deferred.addLast(row)
                        }
                    }
                    check(event.rows.all { saved[it] || it in event.missing })
                }
                is Event.Failed -> {
                    active--
                    val error = event.cause
                    if (error is CancellationException || error is BookMapConsentChanged || error is MapRouteChanged ||
                        error is com.mozhi.reader.ai.client.AiClientException || error is java.io.IOException) throw error
                    if (failure == null) failure = error
                }
            }
            yielded = yielded || shouldYield()
        }
        failure?.let { throw it }
        Outcome(yielded && (next < size || deferred.isNotEmpty() || isolated.isNotEmpty()), missing)
    }
}
