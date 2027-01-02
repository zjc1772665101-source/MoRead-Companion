package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.acp.protocol.*
import java.util.UUID

enum class AcpConnectionStatus { DISCONNECTED, CONNECTING, CONNECTED, FAILED }
enum class AcpTurnState { IDLE, STREAMING, CANCELLING, INTERRUPTED }
enum class AcpHistorySource { NONE, LIVE, REMOTE_REPLAYED, OFFLINE_CACHE, RESUMED_WITH_LOCAL_CACHE }
enum class AcpErrorKind { AUTHENTICATION_REQUIRED, ACCESS_DENIED, RESTORE, UNAVAILABLE, PROTOCOL }
internal fun Throwable.acpKind(): AcpErrorKind? = when {
    this is AcpHttpException && status in setOf(401, 403) -> AcpErrorKind.ACCESS_DENIED
    isAcpAuthenticationRequired() -> AcpErrorKind.AUTHENTICATION_REQUIRED
    this is AcpHttpException && status in setOf(429, 503) -> AcpErrorKind.UNAVAILABLE
    this is AcpVersionException -> AcpErrorKind.PROTOCOL
    else -> null
}
internal fun AcpErrorKind?.toStringRes(): Int = when (this) {
    AcpErrorKind.ACCESS_DENIED -> com.mozhi.reader.R.string.acp_access_denied
    AcpErrorKind.AUTHENTICATION_REQUIRED -> com.mozhi.reader.R.string.acp_authentication_required
    AcpErrorKind.RESTORE -> com.mozhi.reader.R.string.acp_restore_failed
    AcpErrorKind.UNAVAILABLE -> com.mozhi.reader.R.string.acp_service_busy
    AcpErrorKind.PROTOCOL -> com.mozhi.reader.R.string.acp_version_mismatch
    null -> com.mozhi.reader.R.string.acp_error
}
internal fun Throwable.acpErrorStringRes(): Int = acpKind().toStringRes()
data class AcpToolCallState(val toolCallId: String, val title: String = "", val name: String? = null, val kind: String? = null, val status: AcpToolCallStatus = AcpToolCallStatus.UNKNOWN, val rawStatus: String? = null, val rawInputSummary: String? = null, val contentSummary: String? = null)
data class AcpMessageItem(val id: String = UUID.randomUUID().toString(), val role: String, val text: String = "", val thought: String = "", val toolCalls: List<AcpToolCallState> = emptyList(), val planEntries: List<AcpPlanEntry> = emptyList(), val stopReason: String? = null, val isInterrupted: Boolean = false, val createdAt: Long = System.currentTimeMillis())
data class AcpSessionUiState(val draftScope: String? = null, val activeProfileId: String? = null, val activeConnectionId: String? = null, val connectionStatus: AcpConnectionStatus = AcpConnectionStatus.DISCONNECTED, val agentInfo: AcpAgentInfo? = null, val capabilities: AcpAgentCapabilities = AcpAgentCapabilities(), val sessionId: String? = null, val offlineSessionId: String? = null, val sessionTitle: String? = null, val messages: List<AcpMessageItem> = emptyList(), val liveTurn: AcpMessageItem? = null, val turnState: AcpTurnState = AcpTurnState.IDLE, val isLoadingHistory: Boolean = false, val replayNotice: String? = null, val configOptions: List<AcpConfigOption> = emptyList(), val availableCommands: List<AcpAvailableCommand> = emptyList(), val remoteSessions: List<AcpSessionInfo> = emptyList(), val remoteNextCursor: String? = null, val pendingPermissions: List<AcpPermissionRequest> = emptyList(), val errorMessage: String? = null, val updatingConfigIds: Set<String> = emptySet(), val historyBuffer: List<AcpMessageItem> = emptyList(), val errorKind: AcpErrorKind? = null, val isChangingSession: Boolean = false, val isRefreshingSessions: Boolean = false, val historyTitle: String? = null, val historySource: AcpHistorySource = AcpHistorySource.NONE, val isReconnecting: Boolean = false, val reconnectAttempt: Int = 0, val reconnectMaxAttempts: Int = 0, val cachedSessionIds: Set<String> = emptySet(), val completedTurns: Long = 0L)

internal const val FREE_CHAT_WRAP_START = "\u2063【墨知注入开始】\u2063"
internal const val FREE_CHAT_WRAP_END = "\u2063【墨知注入结束】\u2063"
internal const val FREE_CHAT_USER_START = "\u2063【读者原文开始】\u2063"
internal const val FREE_CHAT_USER_END = "\u2063【读者原文结束】\u2063"

private fun extractUserMarkers(segment: String): List<String> {
    var cursor = 0
    val extracted = mutableListOf<String>()
    while (cursor < segment.length) {
        val start = segment.indexOf(FREE_CHAT_USER_START, cursor)
        if (start < 0) break
        val end = segment.indexOf(FREE_CHAT_USER_END, start + FREE_CHAT_USER_START.length)
        if (end < 0) break
        extracted += segment.substring(start + FREE_CHAT_USER_START.length, end)
            .removePrefix("\n")
            .removeSuffix("\n")
        cursor = end + FREE_CHAT_USER_END.length
    }
    return extracted
}

internal fun stripFreeChatInjection(wire: String): String {
    if (wire.contains(FREE_CHAT_WRAP_START)) {
        var cursor = 0
        val parts = mutableListOf<String>()
        var replaced = false
        while (cursor < wire.length) {
            val wrapStart = wire.indexOf(FREE_CHAT_WRAP_START, cursor)
            if (wrapStart < 0) {
                val tail = wire.substring(cursor).trim('\n')
                if (tail.isNotEmpty()) parts += tail
                break
            }
            val wrapEnd = wire.indexOf(FREE_CHAT_WRAP_END, wrapStart + FREE_CHAT_WRAP_START.length)
            if (wrapEnd < 0) {
                val before = wire.substring(cursor, wrapStart).trim('\n')
                if (before.isNotEmpty()) parts += before
                val inner = wire.substring(wrapStart + FREE_CHAT_WRAP_START.length)
                parts += extractUserMarkers(inner)
                replaced = true
                break
            }
            val before = wire.substring(cursor, wrapStart).trim('\n')
            if (before.isNotEmpty()) parts += before
            val inner = wire.substring(wrapStart + FREE_CHAT_WRAP_START.length, wrapEnd)
            parts += extractUserMarkers(inner)
            replaced = true
            cursor = wrapEnd + FREE_CHAT_WRAP_END.length
        }
        return if (replaced) parts.joinToString("\n\n") else ""
    }
    val legacy = extractUserMarkers(wire)
    return if (legacy.isEmpty()) wire else legacy.joinToString("\n\n")
}

internal fun sanitizeAcpSensitiveText(text: String): String =
    com.mozhi.reader.core.acp.sanitizeAcpSecretText(stripFreeChatInjection(text))

object AcpSessionReducer {
    fun beginHistory(state: AcpSessionUiState, sessionId: String, preserveHistory: Boolean = false) =
        state.copy(sessionId = sessionId, offlineSessionId = null, sessionTitle = state.sessionTitle.takeIf { preserveHistory },
            messages = state.messages.takeIf { preserveHistory }.orEmpty(), isLoadingHistory = true,
            historyBuffer = emptyList(), historyTitle = null, liveTurn = null, turnState = AcpTurnState.IDLE,
            pendingPermissions = emptyList(), replayNotice = null, errorMessage = null, configOptions = emptyList(),
            updatingConfigIds = emptySet())
    fun finishHistory(state: AcpSessionUiState, preserveExistingIfEmpty: Boolean = false): AcpSessionUiState {
        val keepExisting = preserveExistingIfEmpty && state.historyBuffer.isEmpty()
        val cleanedHistory = state.historyBuffer.map { item ->
            if (item.role == "user") item.copy(text = stripFreeChatInjection(item.text)) else item
        }
        return state.copy(
            messages = if (keepExisting) state.messages else cleanedHistory,
            sessionTitle = if (keepExisting) (state.historyTitle ?: state.sessionTitle) else state.historyTitle,
            historyBuffer = emptyList(),
            historyTitle = null,
            isLoadingHistory = false,
            liveTurn = null
        )
    }
    fun interrupt(state: AcpSessionUiState, cancelled: Boolean = false): AcpSessionUiState {
        val turn = state.liveTurn?.copy(isInterrupted = !cancelled, stopReason = if (cancelled) "cancelled" else "interrupted")
        return state.copy(messages = state.messages + listOfNotNull(turn), liveTurn = null, turnState = if (cancelled || (turn == null && state.turnState == AcpTurnState.IDLE)) AcpTurnState.IDLE else AcpTurnState.INTERRUPTED, pendingPermissions = emptyList())
    }
    fun update(state: AcpSessionUiState, sessionId: String, update: AcpSessionUpdate): AcpSessionUiState {
        if (state.sessionId != sessionId) return state
        if (update is AcpSessionUpdate.ConfigOptionsUpdate) return state.copy(configOptions = state.configOptions.replaceModernConfig(update.configOptions))
        if (update is AcpSessionUpdate.AvailableCommandsUpdate) return state.copy(availableCommands = update.commands)
        if (update is AcpSessionUpdate.SessionInfoUpdate) return if (state.isLoadingHistory) {
            state.copy(historyTitle = update.title ?: state.historyTitle)
        } else state.copy(sessionTitle = update.title ?: state.sessionTitle)
        if (update is AcpSessionUpdate.CurrentModeUpdate) return state.copy(configOptions = state.configOptions.map { if (it.category == "mode" || it.id == "mode") it.copy(currentValue = update.currentModeId) else it })
        val history = state.isLoadingHistory
        if (!history && update is AcpSessionUpdate.UserMessageChunk) return state
        val items = if (history) state.historyBuffer else state.messages
        val role = if (update is AcpSessionUpdate.UserMessageChunk) "user" else "assistant"
        var turn = if (history) items.lastOrNull()?.takeIf { it.role == role } ?: AcpMessageItem(role = role) else state.liveTurn ?: AcpMessageItem(role = role)
        turn = when (update) {
            is AcpSessionUpdate.AgentMessageChunk -> turn.copy(text = turn.text + update.text)
            is AcpSessionUpdate.AgentThoughtChunk -> turn.copy(thought = turn.thought + update.text)
            is AcpSessionUpdate.UserMessageChunk -> turn.copy(text = turn.text + update.text)
            is AcpSessionUpdate.PlanUpdate -> turn.copy(planEntries = update.entries)
            is AcpSessionUpdate.ToolCallStarted -> { val old = turn.toolCalls.find { it.toolCallId == update.toolCallId }; val tool = AcpToolCallState(update.toolCallId, update.title, update.name, update.kind, update.status, update.rawStatus, update.rawInputSummary, update.contentSummary); turn.copy(toolCalls = if (old == null) turn.toolCalls + tool else turn.toolCalls.map { if (it.toolCallId == tool.toolCallId) tool else it }) }
            is AcpSessionUpdate.ToolCallUpdated -> { val old = turn.toolCalls.find { it.toolCallId == update.toolCallId } ?: AcpToolCallState(update.toolCallId); val tool = old.copy(title = update.title ?: old.title, name = update.name ?: old.name, kind = update.kind ?: old.kind, status = update.status ?: old.status, rawStatus = update.rawStatus ?: old.rawStatus, rawInputSummary = update.rawInputSummary ?: old.rawInputSummary, contentSummary = update.contentSummary ?: old.contentSummary); turn.copy(toolCalls = if (old in turn.toolCalls) turn.toolCalls.map { if (it.toolCallId == tool.toolCallId) tool else it } else turn.toolCalls + tool) }
            else -> return state
        }
        return if (history) state.copy(historyBuffer = if (items.lastOrNull()?.id == turn.id) items.dropLast(1) + turn else items + turn) else state.copy(liveTurn = turn, turnState = if (state.turnState == AcpTurnState.CANCELLING) state.turnState else AcpTurnState.STREAMING)
    }
}
