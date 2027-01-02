package com.mozhi.reader.feature.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mozhi.reader.R
import com.mozhi.reader.ai.client.AiTask
import com.mozhi.reader.ai.provider.AiProviderRepository
import com.mozhi.reader.ai.provider.ProviderProtocolPolicy
import com.mozhi.reader.core.database.entity.AiModelEntity
import com.mozhi.reader.core.database.entity.AiModelType
import com.mozhi.reader.core.database.entity.ModelRole
import com.mozhi.reader.core.datastore.ReaderSettingsRepository
import com.mozhi.reader.ui.components.MoReadSwitchRow
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun SettingsUiState.firstReadingModel() = models.singleOrNull { model ->
    model.type == AiModelType.CHAT && providers.any { provider ->
        provider.id == model.providerId && ProviderProtocolPolicy.isSupported(provider, model)
    }
}?.takeIf {
    isLoaded && taskSources.bound.isEmpty() && !autonomy.anyAnnotationEnabled &&
        listOf(ModelRole.CHAT, ModelRole.CHEAP, ModelRole.PROACTIVE_ANNOTATION).none { role -> role in assignments }
}

/** A partial save can be retried only while its own role assignments still match. */
internal fun SettingsUiState.setupDialogModel(pending: Long?, retrying: Boolean): AiModelEntity? {
    firstReadingModel()?.let { return it }
    if (!retrying || pending == null || assignments[ModelRole.CHAT] != pending ||
        assignments[ModelRole.CHEAP] != pending || assignments[ModelRole.PROACTIVE_ANNOTATION]?.let { it != pending } == true) return null
    return models.firstOrNull { model ->
        model.id == pending && model.type == AiModelType.CHAT && providers.any {
            it.id == model.providerId && ProviderProtocolPolicy.isSupported(it, model)
        }
    }
}

@HiltViewModel
class ReadingSetupViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val providers: AiProviderRepository,
    private val settings: ReaderSettingsRepository
) : ViewModel() {
    private val prefs = context.getSharedPreferences("reading_setup", Context.MODE_PRIVATE)
    private val taskPrefs = context.getSharedPreferences(AiTask.PREFS_NAME, Context.MODE_PRIVATE)
    var finished by mutableStateOf(prefs.getBoolean("answered", false))
        private set
    var busy by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var follow by mutableStateOf(AiTask.followReading(context))
        private set
    private val followListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == AiTask.KEY_FOLLOW_READING) {
            val latest = AiTask.followReading(context)
            if (follow != latest) follow = latest
        }
    }

    init {
        taskPrefs.registerOnSharedPreferenceChangeListener(followListener)
        follow = AiTask.followReading(context)
    }

    override fun onCleared() {
        taskPrefs.unregisterOnSharedPreferenceChangeListener(followListener)
        super.onCleared()
    }

    fun changeFollow(value: Boolean) {
        AiTask.setFollowReading(context, value)
        follow = value
    }

    fun complete(id: Long, automatic: Boolean) {
        if (busy || finished) return
        busy = true
        failed = false
        viewModelScope.launch {
            try {
                providers.assignFirstReadingModel(id)
                if (automatic) {
                    settings.enableReadingDefaults()
                    changeFollow(true)
                }
                prefs.edit().putBoolean("answered", true).apply()
                finished = true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }
}

@Composable
internal fun ReadingSetupPrompt(state: SettingsUiState, vm: ReadingSetupViewModel = hiltViewModel()) {
    if (vm.finished || !state.isLoaded) return
    var pending by rememberSaveable { mutableStateOf<Long?>(null) }
    val model = state.setupDialogModel(pending, vm.busy || vm.failed) ?: return
    LaunchedEffect(model.id) { pending = model.id }
    var automatic by rememberSaveable(model.id) { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = { if (!vm.busy) vm.complete(model.id, false) },
        title = { Text(stringResource(R.string.reading_setup_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.reading_setup_model, model.modelName))
                MoReadSwitchRow(stringResource(R.string.reading_setup_enable), automatic,
                    { automatic = it }, enabled = !vm.busy)
                Text(stringResource(if (automatic) R.string.reading_setup_cost else R.string.reading_setup_manual))
                if (vm.failed) Text(stringResource(R.string.reading_setup_error), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(enabled = !vm.busy, onClick = { vm.complete(model.id, automatic) }) {
            Text(stringResource(android.R.string.ok))
        } },
        dismissButton = { TextButton(enabled = !vm.busy, onClick = { vm.complete(model.id, false) }) {
            Text(stringResource(R.string.reading_setup_skip))
        } }
    )
}

@Composable
internal fun ReadingMapPreference(state: SettingsUiState) {
    StoryMapFollowSwitchRow(state)
}
