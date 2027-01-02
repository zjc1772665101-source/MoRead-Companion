package com.mozhi.reader.feature.acp

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mozhi.reader.ai.acp.AcpConnectionStatus
import com.mozhi.reader.ai.acp.AcpSessionManager
import com.mozhi.reader.ai.acp.protocol.AcpConfigOption
import com.mozhi.reader.ai.acp.protocol.AcpPermissionOutcome
import com.mozhi.reader.ai.acp.protocol.isAcpAuthenticationRequired
import com.mozhi.reader.core.acp.AcpRepository
import com.mozhi.reader.core.acp.AcpTranscriptStore
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@HiltViewModel
class AcpChatViewModel @Inject constructor(
    private val repository: AcpRepository,
    private val manager: AcpSessionManager,
    private val transcriptStore: AcpTranscriptStore
) : ViewModel() {
    val saved = repository.state
    val session = manager.state
    private val _failed = MutableStateFlow(false)
    val failed = _failed.asStateFlow()
    private val _authenticationRequired = MutableStateFlow(false)
    val authenticationRequired = _authenticationRequired.asStateFlow()
    private val drafts = androidx.compose.runtime.mutableStateMapOf<Pair<String?, String?>, String>()
    private val draftLock = Any()
    private val draftVersions = mutableMapOf<Pair<String?, String?>, Long>()
    private val draftWriteMutex = Mutex()
    private var draftsLoaded = false
    private fun draftKey(scope: String?, sessionId: String?): String? =
        if (scope.isNullOrBlank() || sessionId.isNullOrBlank()) null else "$scope::$sessionId"

    init {
        viewModelScope.launch {
            val loaded = runCatching { transcriptStore.loadAllDrafts() }.getOrDefault(emptyMap())
            loaded.forEach { (k, v) ->
                val scope = k.substringBefore("::", "")
                val sid = k.substringAfter("::", "")
                val pair = scope to sid
                val edited = synchronized(draftLock) { pair in draftVersions }
                if (scope.isNotEmpty() && sid.isNotEmpty() && !edited && pair !in drafts) {
                    drafts[pair] = v
                }
            }
            draftsLoaded = true
        }
    }

    fun draft(scope: String?, sessionId: String?) = drafts[scope to sessionId].orEmpty()
    fun setDraft(scope: String?, sessionId: String?, value: String) {
        if (scope == null || sessionId == null) return
        val bounded = value.take(AcpTranscriptStore.MAX_DRAFT_CHARS)
        val pair = scope to sessionId
        val version = synchronized(draftLock) {
            val next = (draftVersions[pair] ?: 0L) + 1L
            draftVersions[pair] = next
            next
        }
        if (bounded.isEmpty()) drafts.remove(pair) else drafts[pair] = bounded
        val key = draftKey(scope, sessionId) ?: return
        val connId = manager.state.value.activeConnectionId.orEmpty()
        val profileId = manager.state.value.activeProfileId.orEmpty()
        viewModelScope.launch {
            withContext(NonCancellable) {
                draftWriteMutex.withLock {
                    val isLatest = synchronized(draftLock) { draftVersions[pair] == version }
                    if (isLatest) runCatching { transcriptStore.saveDraft(key, bounded, connId, profileId) }
                }
            }
        }
    }
    private var initialized = false
    private var initializedArgument: String? = null
    private fun run(action: suspend () -> Unit) = viewModelScope.launch {
        _failed.value = false
        _authenticationRequired.value = false
        try { action() } catch (e: CancellationException) { throw e } catch (e: Exception) { _authenticationRequired.value = e.isAcpAuthenticationRequired(); _failed.value = true }
    }
    fun initialize(profileId: String?) {
        val current = manager.state.value
        if (current.isChangingSession || (initialized && initializedArgument == profileId && current.activeProfileId != null)) return
        val isNewEntry = !initialized || initializedArgument != profileId
        initialized = true
        initializedArgument = profileId
        run {
            val saved = repository.load()
            val selected = saved.profiles.firstOrNull { isNewEntry && it.id == profileId }
                ?: saved.profiles.firstOrNull { it.id == saved.lastActiveProfileId }
                ?: saved.profiles.firstOrNull()
            if (selected != null && manager.state.value.activeProfileId != selected.id) manager.selectProfile(selected.id)
        }
    }
    fun select(id: String) = run {
        val current = manager.state.value
        if (!current.isChangingSession && !(current.activeProfileId == id && current.connectionStatus == AcpConnectionStatus.CONNECTED)) manager.selectProfile(id)
    }
    fun reconnect() = run { manager.state.value.takeUnless { it.isChangingSession }?.activeProfileId?.let { manager.selectProfile(it) } }
    fun onForeground() { manager.onForeground() }
    fun newSession() = run { manager.createNewSession() }
    fun openSession(id: String) = run {
        val current = manager.state.value
        val canRestore = current.connectionStatus == AcpConnectionStatus.CONNECTED &&
            (current.capabilities.loadSession || current.capabilities.supportsResumeSession)
        if (canRestore) manager.openSession(id)
        else manager.openOfflineSession(id)
    }
    fun refresh(more: Boolean = false) = run { manager.refreshRemoteSessions(more) }
    fun update(option: AcpConfigOption, value: String) = run { manager.updateConfigOption(option, value) }
    fun setFreeChatInjectPresets(enabled: Boolean) { manager.updateFreeChatContextOptions(injectPresets = enabled) }
    fun setFreeChatInjectMask(enabled: Boolean) { manager.updateFreeChatContextOptions(injectMask = enabled) }
    fun respond(request: com.mozhi.reader.ai.acp.protocol.AcpPermissionRequest, outcome: AcpPermissionOutcome) = run { manager.respondPermission(request, outcome) }
    fun send(scope: String?, sessionId: String?, text: String): Boolean {
        val current = manager.state.value
        if (scope == null || sessionId == null || current.isChangingSession || current.draftScope != scope || current.sessionId != sessionId) return false
        return try { manager.sendPrompt(text); setDraft(scope, sessionId, ""); true }
        catch (_: Exception) { _failed.value = true; false }
    }
    fun stop() = run { manager.cancelActiveTurn() }
    fun clearError() { _failed.value = false; _authenticationRequired.value = false; manager.clearError() }
}
