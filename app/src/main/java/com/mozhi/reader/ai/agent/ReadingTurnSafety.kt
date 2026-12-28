package com.mozhi.reader.ai.agent

import com.mozhi.reader.ai.client.ChatRole
import com.mozhi.reader.core.database.entity.MessageEntity
import com.mozhi.reader.core.retrieval.ReadingScope

/** Narrowing a running request is not a retry: rebuilding its prompt would also require
 * discarding every partial reply/tool result. Stop it, leaving persisted history intact. */
internal class ReadingPositionChangedException :
    IllegalStateException("阅读位置已经变化，为避免剧透已停止本轮。请在当前位置重新提问。")

class ReadingTurnGuard(
    val frozen: ReadingScope,
    private val liveScope: suspend () -> ReadingScope,
    private val liveSnapshot: () -> ReadingScope? = { null }
) {
    @Volatile private var invalid = false

    private fun check(scope: ReadingScope?) {
        if (scope != null && !scope.contains(frozen)) invalid = true
        if (invalid) throw ReadingPositionChangedException()
    }

    fun validateStream() = check(liveSnapshot())
    suspend fun validate() {
        validateStream()
        check(liveScope())
    }
}

/** Scope belongs to the initiating user turn, not to an isolated assistant or tool row.
 * Legacy/unknown groups cannot declare a spoiler boundary. Keep them on disk, but do not
 * inject them into a bounded conversation or into its suggested replies. */
internal object ReadingTurnHistory {
    fun allows(user: MessageEntity, scope: ReadingScope): Boolean =
        scope.isWholeBook || (
            user.sourceScopeChapterIndex >= 0 && user.sourceScopeCharOffset >= 0 &&
                scope.allowsPosition(user.sourceScopeChapterIndex, user.sourceScopeCharOffset)
        )

    fun filter(history: List<MessageEntity>, scope: ReadingScope): List<MessageEntity> {
        if (scope.isWholeBook) return history
        var allowed = false
        return history.filter { message ->
            when (message.role) {
                ChatRole.SYSTEM.wire -> false
                ChatRole.USER.wire -> allows(message, scope).also { allowed = it }
                else -> allowed
            }
        }
    }

    fun canIncludeSummary(history: List<MessageEntity>, scope: ReadingScope, through: Long): Boolean =
        scope.isWholeBook || through > 0L && history.any { it.id == through } &&
            history.filter { it.role == ChatRole.USER.wire && it.id <= through }.let {
                it.isNotEmpty() && it.all { user -> allows(user, scope) }
            }
}
