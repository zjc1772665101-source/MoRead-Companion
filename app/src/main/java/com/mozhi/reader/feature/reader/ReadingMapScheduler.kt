package com.mozhi.reader.feature.reader

import android.content.Context
import com.mozhi.reader.ai.client.AiTask
import com.mozhi.reader.ai.knowledge.BookMapWorker
import com.mozhi.reader.core.di.ApplicationScope
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Only the chapter just finished. Never infer coverage from the furthest book position. */
class ReadingMapScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    @ApplicationScope private val scope: CoroutineScope
) {
    private var dispatcher: CoroutineDispatcher = Dispatchers.IO
    private var enqueue: suspend (Context, Long, Int) -> Unit = { ctx, id, chapter ->
        BookMapWorker.enqueueReadChapter(ctx, id, chapter)
    }

    internal constructor(
        context: Context,
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        enqueue: suspend (Context, Long, Int) -> Unit
    ) : this(context, scope) {
        this.dispatcher = dispatcher
        this.enqueue = enqueue
    }

    fun completed(bookId: Long, chapterIndex: Int) {
        if (chapterIndex < 0 || !AiTask.followReading(context)) return
        scope.launch(dispatcher) {
            try {
                enqueue(context, bookId, chapterIndex)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                // Leave the gap available for manual completion. Never log source or provider data.
                android.util.Log.w("ReadingMap", "Could not enqueue chapter: " + error.javaClass.simpleName)
            }
        }
    }
}
