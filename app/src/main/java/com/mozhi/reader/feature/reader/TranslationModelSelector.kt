package com.mozhi.reader.feature.reader

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mozhi.reader.ai.provider.AiProviderRepository
import com.mozhi.reader.ai.provider.ProviderProtocolPolicy
import com.mozhi.reader.core.database.entity.*
import com.mozhi.reader.feature.settings.*
import com.mozhi.reader.ai.client.AiTask
import com.mozhi.reader.R
import com.mozhi.reader.ui.components.MoReadRow
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

data class TranslationModelState(
    val providers: Map<Long, AiProviderEntity> = emptyMap(), val eligible: List<AiModelEntity> = emptyList(),
    val assignedId: Long? = null, val fallback: AiModelEntity? = null, val loaded: Boolean = false,
    val settings: SettingsUiState = SettingsUiState()
)

@HiltViewModel
class TranslationModelViewModel @Inject constructor(private val repository: AiProviderRepository,
    @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context,
    acpRepository: com.mozhi.reader.core.acp.AcpRepository,
    private val acpSessionManager: com.mozhi.reader.ai.acp.AcpSessionManager) : ViewModel() {
    private val mutableError = MutableStateFlow<String?>(null)
    val error = mutableError.asStateFlow()
    val state = combine(repository.observeProviders(), repository.observeModels(), repository.observeAssignments()) { providers, models, assignments ->
        val byId = providers.associateBy { it.id }
        val eligible = models.filter { it.type == AiModelType.CHAT && byId[it.providerId]?.let { provider -> ProviderProtocolPolicy.isSupported(provider, it) } == true }
        TranslationModelState(byId, eligible, assignments.firstOrNull { it.role == ModelRole.TRANSLATION }?.modelId,
            eligible.firstOrNull { it.id == assignments.firstOrNull { it.role == ModelRole.CHAT }?.modelId }, true,
            SettingsUiState(isLoaded = true, providers = providers, models = models, assignments = assignments.associate { it.role to it.modelId }))
    }.combine(taskSources(context, acpRepository)) { raw, sources ->
        raw.copy(settings = raw.settings.copy(taskSources = sources))
    }.combine(acpSessionManager.probedModels) { raw, probes ->
        raw.copy(settings = raw.settings.copy(acpModelProbes = probes.filterKeys { it in raw.settings.taskSources.profiles }))
    }.catch { error -> mutableError.value = error.message ?: "无法读取模型配置" }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TranslationModelState())

    fun probeAcpModels(route: com.mozhi.reader.core.acp.AcpBookRouteKey, forceRefresh: Boolean = false) {
        acpSessionManager.probeProfileModels(route, forceRefresh)
    }

    fun select(id: Long?, onSaved: () -> Unit) { viewModelScope.launch {
        try { repository.assign(ModelRole.TRANSLATION, id); mutableError.value = null; onSaved() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { mutableError.value = error.message ?: "模型配置未保存" }
    } }
}

@Composable
internal fun TranslationModelSelector(enabled: Boolean, viewModel: TranslationModelViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    Column {
        var editing by remember { mutableStateOf(false) }
        val sources = state.settings.taskSources
        val resolution = sources.resolve(ModelRole.TRANSLATION, AiTask.TRANSLATE, state.settings.assignments)
        val route = resolution?.route
        val explicit = state.assignedId
        val apiName = if (explicit == null) state.fallback?.modelName else state.eligible.find { it.id == explicit }?.modelName
        val label = if (route == null) {
            apiName ?: stringResource(R.string.ai_missing)
        } else if (resolution.modelCorrupt) {
            stringResource(R.string.ai_routing_invalid)
        } else {
            sources.profiles[route]?.let { agentName ->
                val base = stringResource(R.string.acp_task_profile_label, agentName)
                val model = resolution.modelOverride ?: sources.profileModels[route]
                model?.let { "$base · ${it.displayValue?.takeIf(String::isNotBlank) ?: it.value}" } ?: base
            } ?: stringResource(R.string.ai_routing_invalid)
        }
        MoReadRow(title = stringResource(AiTask.TRANSLATE.title), subtitle = label,
            onClick = if (enabled && state.loaded) ({ editing = true }) else null)
        if (editing) TaskOverrideDialog(AiTask.TRANSLATE, state.settings, false,
            RoutingDialogAssignment(stringResource(AiTask.TRANSLATE.title), explicit, state.fallback?.id,
                stringResource(R.string.ai_task_inherit, state.fallback?.modelName ?: stringResource(R.string.ai_missing)),
                null, viewModel::select, ModelRole.TRANSLATION),
            onDismiss = { editing = false },
            onProbeAcpModels = viewModel::probeAcpModels)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        if (state.loaded && state.eligible.isEmpty() && sources.profiles.isEmpty()) Text(stringResource(R.string.acp_task_add_source), style = MaterialTheme.typography.bodySmall)
    }
}
