package com.mozhi.reader.feature.acp

import android.content.Context
import androidx.lifecycle.ViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import com.mozhi.reader.ai.client.AcpTaskRoutes
import com.mozhi.reader.ai.client.AiTask
import com.mozhi.reader.core.acp.AcpBookRouteKey
import com.mozhi.reader.core.acp.routeKey
import com.mozhi.reader.core.database.entity.ModelRole
import androidx.lifecycle.viewModelScope
import com.mozhi.reader.ai.acp.AcpBridgeDiscoveryClient
import com.mozhi.reader.ai.acp.AcpSessionManager
import com.mozhi.reader.ai.acp.AcpConnectionTestResult
import com.mozhi.reader.ai.acp.isModelOption
import com.mozhi.reader.ai.acp.protocol.isAcpAuthenticationRequired
import com.mozhi.reader.core.acp.AcpAgentProfile
import com.mozhi.reader.core.acp.AcpConnectionConfig
import com.mozhi.reader.core.acp.AcpDiscoveredAgent
import com.mozhi.reader.core.acp.AcpRepository
import com.mozhi.reader.core.acp.sameRoute
import com.mozhi.reader.ai.acp.acpKind
import com.mozhi.reader.ai.acp.AcpErrorKind
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class DiscoveredAgents(val connection: AcpConnectionConfig, val agents: List<AcpDiscoveredAgent>)

@HiltViewModel
class AcpConnectionsViewModel @Inject constructor(
    private val repository: AcpRepository,
    private val discovery: AcpBridgeDiscoveryClient,
    private val manager: AcpSessionManager,
    @ApplicationContext private val context: Context
) : ViewModel() {
    val state = repository.state
    val profileConfig = manager.profileConfig
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()
    private val _failed = MutableStateFlow(false)
    val failed = _failed.asStateFlow()
    private val _authenticationRequired = MutableStateFlow(false)
    val authenticationRequired = _authenticationRequired.asStateFlow()
    private val _discovered = MutableStateFlow<DiscoveredAgents?>(null)
    private val _errorKind = MutableStateFlow<AcpErrorKind?>(null)
    val errorKind = _errorKind.asStateFlow()
    val discovered = _discovered.asStateFlow()
    private val _testResult = MutableStateFlow<AcpConnectionTestResult?>(null)
    val testResult = _testResult.asStateFlow()
    private val _testedProfileName = MutableStateFlow("")
    val testedProfileName = _testedProfileName.asStateFlow()
    private var testedRoute: AcpBookRouteKey? = null

    init { run { repository.load() } }

    private fun run(action: suspend () -> Unit) = viewModelScope.launch {
        if (!_busy.compareAndSet(false, true)) return@launch
        _errorKind.value = null
        _failed.value = false
        _authenticationRequired.value = false
        try { action() } catch (e: CancellationException) { throw e } catch (e: Exception) { _authenticationRequired.value = e.isAcpAuthenticationRequired(); _errorKind.value = e.acpKind(); _failed.value = true }
        finally { _busy.value = false }
    }
    fun saveConnection(config: AcpConnectionConfig, token: String, clear: Boolean, done: () -> Unit) = run {
        val old = state.value.connections.find { it.id == config.id }
        val changed = old != null && (!old.sameRoute(config) || clear || token.isNotBlank())
        manager.changeRoute(connectionId = config.id.takeIf { changed }) {
            repository.saveConnection(config, token.takeIf { it.isNotBlank() }, clear)
            if (changed && _discovered.value?.connection?.id == config.id) _discovered.value = null
        }
        done()
    }
    fun deleteConnection(id: String) = run { manager.changeRoute(connectionId = id) { repository.deleteConnection(id) } }
    fun saveProfile(profile: AcpAgentProfile, done: () -> Unit) = run {
        val changed = state.value.profiles.find { it.id == profile.id }?.sameRoute(profile) == false
        manager.changeRoute(profileId = profile.id.takeIf { changed }) { repository.saveProfile(profile) }
        done()
    }
    fun deleteProfile(id: String) = run { manager.changeRoute(profileId = id) { repository.deleteProfile(id) } }
    fun discover(connection: AcpConnectionConfig) = run {
        _discovered.value = null
        val agents = discovery.discoverAgents(connection.endpointUrl, repository.getToken(connection.id), connection.allowCleartext).getOrThrow()
        _discovered.value = DiscoveredAgents(connection, agents)
    }
    fun import(result: DiscoveredAgents, selection: Set<String>) = run {
        require(result === _discovered.value && state.value.connections.any { it.id == result.connection.id && it.sameRoute(result.connection) })
        val agents = result.agents.filter { it.id in selection }
        require(agents.isNotEmpty())
        repository.upsertDiscoveredProfiles(result.connection.id, agents)
        _discovered.value = null
    }
    fun dismissDiscovery() { _discovered.value = null }
    fun test(id: String) = run {
        testedRoute = null
        val route = requireNotNull(repository.load().routeKey(id))
        _testedProfileName.value = repository.state.value.profiles.find { it.id == id }?.name.orEmpty()
        val result = manager.testProfileConnection(id).getOrThrow()
        require(repository.load().routeKey(id) == route)
        testedRoute = route
        _testResult.value = result
    }
    fun useTestedAsCompanion(done: () -> Unit) = run {
        val result = requireNotNull(_testResult.value)
        require(result.sessionReady && !result.authRequired)
        val route = requireNotNull(testedRoute)
        require(repository.load().routeKey(route.profileId) == route)
        // No prompt, no role-wide activation of background jobs, no replacement of the saved API model.
        AcpTaskRoutes.save(context, AcpTaskRoutes.key(ModelRole.CHAT), route,
            AiTask.CHAT, AiTask.CHAT.modelId(context), null)
        dismissTest()
        done()
    }
    fun dismissTest() { testedRoute = null; _testResult.value = null }
    fun dismissError() { _failed.value = false }
    fun setDefaultAllowBookLookup(enabled: Boolean) = run { repository.setDefaultAllowBookLookup(enabled) }
    fun openProfileConfig(profileId: String) { viewModelScope.launch { manager.loadProfileConfig(profileId) } }
    fun updateProfileConfig(option: com.mozhi.reader.ai.acp.protocol.AcpConfigOption, value: String) {
        val cfg = profileConfig.value ?: return
        val profileId = cfg.profileId
        viewModelScope.launch {
            manager.updateProfileConfig(profileId, option, value)
            if (option.isModelOption()) {
                val live = manager.state.value
                val alreadyConfirmedLive = live.connectionStatus == com.mozhi.reader.ai.acp.AcpConnectionStatus.CONNECTED &&
                    live.activeProfileId == profileId &&
                    live.activeConnectionId == cfg.route.connectionId &&
                    live.configOptions.any { it.id == option.id && it.currentValue == value }
                if (!alreadyConfirmedLive) {
                    manager.loadProfileConfig(profileId)
                }
            }
        }
    }
    fun resetProfileConfig() {
        val profileId = profileConfig.value?.profileId ?: return
        viewModelScope.launch { manager.resetProfileConfig(profileId) }
    }
    fun dismissProfileConfig() { manager.dismissProfileConfig() }
}
