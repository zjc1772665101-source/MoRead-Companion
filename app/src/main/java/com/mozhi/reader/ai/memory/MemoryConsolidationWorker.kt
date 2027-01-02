package com.mozhi.reader.ai.memory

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
import com.mozhi.reader.core.acp.bookProfile
import com.mozhi.reader.core.acp.bookRouteKey
import com.mozhi.reader.core.acp.memoryRequiresApi
import com.mozhi.reader.ai.client.AiClientException
import com.mozhi.reader.core.retrieval.ReadingScope
import com.mozhi.reader.core.retrieval.ReadingScopeResolver
import com.mozhi.reader.core.library.LibraryRepository
import com.mozhi.reader.core.database.dao.ChatDao
import com.mozhi.reader.core.datastore.ReaderSettingsRepository
import kotlinx.coroutines.flow.first
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@EntryPoint
@InstallIn(SingletonComponent::class)
interface MemoryConsolidationEntryPoint {
    fun acpRepository(): com.mozhi.reader.core.acp.AcpRepository
    fun memoryConsolidator(): MemoryConsolidator
    fun rollingSummarizer(): RollingSummarizer
    fun chatDao(): ChatDao
    fun libraryRepository(): LibraryRepository
    fun readerSettingsRepository(): ReaderSettingsRepository
    fun bookEmbeddingSettings(): com.mozhi.reader.core.datastore.BookEmbeddingSettingsStore
}

class MemoryConsolidationWorker(
    appContext: Context,
    workerParameters: WorkerParameters
) : CoroutineWorker(appContext, workerParameters) {
    private val entryPoint by lazy {
        EntryPointAccessors.fromApplication(
            applicationContext,
            MemoryConsolidationEntryPoint::class.java
        )
    }

    override suspend fun doWork(): Result {
        val conversationId = inputData.getLong(KEY_CONVERSATION_ID, 0)
        if (conversationId == 0L) return Result.failure()
        // A background summary is not a fresh user authorization to resend later chapters
        // during a reread. Defer to a later turn/close at the original reading frontier.
        val conversation = entryPoint.chatDao().getConversation(conversationId) ?: return Result.success()
        val marker = inputData.getString(KEY_ACP)
        val receiver = marker?.let { runCatching { kotlinx.serialization.json.Json.decodeFromString(com.mozhi.reader.core.acp.AcpBookRouteKey.serializer(),it) }.getOrNull() }
        if (marker != null && receiver == null) return Result.success()
        val book = conversation.bookId?.let { entryPoint.libraryRepository().getBook(it) ?: return Result.success() }
        val capturedRequireApi = inputData.getBoolean(KEY_REQUIRE_API, false)
        val initialMessages = entryPoint.chatDao().getMessages(conversationId)
        val maxMessageId = initialMessages.maxOfOrNull { it.id }

        suspend fun validateScope(requireEmbedding: Boolean = false): Boolean {
            val currentBook = conversation.bookId?.let { entryPoint.libraryRepository().getBook(it) ?: return false }
            var effectiveRequireApi = capturedRequireApi
            if (currentBook != null) {
                val current = entryPoint.acpRepository().load()
                effectiveRequireApi = current.memoryRequiresApi(currentBook.id, effectiveRequireApi)
                if ((effectiveRequireApi && receiver != null) || (receiver == null && current.bookProfile(currentBook.id) != null) ||
                    (receiver != null && current.bookRouteKey(currentBook.id) != receiver)) return false
                if (requireEmbedding && receiver != null && !entryPoint.bookEmbeddingSettings().isEnabled(currentBook.id)) return false
            }
            if (currentBook != null && (receiver != null || entryPoint.readerSettingsRepository().companionSpoilerProtectionEnabled.first())) {
                val scope = ReadingScopeResolver.forLiveReader(true, currentBook)
                val users = entryPoint.chatDao().getMessages(conversationId)
                    .filter { it.role == "user" && (maxMessageId == null || it.id <= maxMessageId) }
                val outside = users.any { user ->
                    if (user.sourceScopeChapterIndex >= 0 && user.sourceScopeCharOffset >= 0)
                        !scope.allowsPosition(user.sourceScopeChapterIndex, user.sourceScopeCharOffset)
                    else !scope.contains(ReadingScope.uptoProgress(currentBook))
                }
                if (outside) return false
            }
            return true
        }

        if (!validateScope()) return Result.success()
        val requireApi = if (book != null) entryPoint.acpRepository().load().memoryRequiresApi(book.id, capturedRequireApi) else capturedRequireApi
        // 固化在前、提要在后：固化推进的水位会让提要把已成为长期记忆的那段丢掉，
        // 否则同一段内容会既在记忆里又在提要里重复占用上下文。
        val embeddingAllowed = receiver == null || (book != null && entryPoint.bookEmbeddingSettings().isEnabled(book.id))
        val outcome = if (!embeddingAllowed) MemoryConsolidationOutcome.NotReady else entryPoint.memoryConsolidator().consolidateAvailable(
            conversationId = conversationId,
            forceOnClose = inputData.getBoolean(KEY_FORCE_ON_CLOSE, false),
            expectedAcp = receiver,
            requireApi = requireApi,
            maxMessageId = maxMessageId,
            validateScope = { validateScope(requireEmbedding = true) }
        )
        // 提要是纯增益：它失败不该让固化的成功结果变成 retry。
        runCatching {
            if (validateScope(requireEmbedding = false)) entryPoint.rollingSummarizer().refresh(
                conversationId, receiver, requireApi, maxMessageId, { validateScope(requireEmbedding = false) }
            )
        }
        return when (outcome) {
            is MemoryConsolidationOutcome.Completed,
            MemoryConsolidationOutcome.NotReady,
            is MemoryConsolidationOutcome.Skipped -> Result.success()
            is MemoryConsolidationOutcome.Failed -> when (outcome.error) {
                is AiClientException.Network,
                is AiClientException.Timeout,
                is AiClientException.RateLimited -> Result.retry()
                else -> Result.failure()
            }
        }
    }

    companion object {
        private const val KEY_CONVERSATION_ID = "conversation_id"
        private const val KEY_FORCE_ON_CLOSE = "force_on_close"

        private const val KEY_ACP = "expected_acp_receiver"
        private const val KEY_REQUIRE_API = "require_api_receiver"

        fun enqueue(context: Context, conversationId: Long, forceOnClose: Boolean,
            receiver: com.mozhi.reader.core.acp.AcpBookRouteKey? = null, requireApi: Boolean = false) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                "memory-consolidation-$conversationId",
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<MemoryConsolidationWorker>()
                    .setInputData(
                        workDataOf(
                            KEY_CONVERSATION_ID to conversationId,
                            KEY_FORCE_ON_CLOSE to forceOnClose,
                            KEY_REQUIRE_API to requireApi,
                            KEY_ACP to receiver?.let { kotlinx.serialization.json.Json.encodeToString(com.mozhi.reader.core.acp.AcpBookRouteKey.serializer(),it) }
                        )
                    )
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED)
                            .build()
                    )
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build()
            )
        }
    }
}

@Singleton
class MemoryConsolidationScheduler @Inject constructor(
    @ApplicationContext private val context: Context
) {
    fun afterTurn(conversationId: Long, receiver: com.mozhi.reader.core.acp.AcpBookRouteKey? = null, requireApi: Boolean = false) {
        MemoryConsolidationWorker.enqueue(context,conversationId,false,receiver,requireApi)
    }

    fun onConversationClosed(conversationId: Long, receiver: com.mozhi.reader.core.acp.AcpBookRouteKey? = null, requireApi: Boolean = false) {
        MemoryConsolidationWorker.enqueue(context,conversationId,true,receiver,requireApi)
    }
}
