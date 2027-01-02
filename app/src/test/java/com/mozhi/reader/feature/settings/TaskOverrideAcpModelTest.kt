package com.mozhi.reader.feature.settings

import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.AcpModelProbeState
import com.mozhi.reader.ai.acp.protocol.AcpConfigOption
import com.mozhi.reader.ai.acp.protocol.AcpConfigOptionChoice
import com.mozhi.reader.ai.client.AcpTaskRoutes
import com.mozhi.reader.ai.client.AiTask
import com.mozhi.reader.core.acp.AcpBookRouteKey
import com.mozhi.reader.core.database.entity.ModelRole
import com.mozhi.reader.ui.theme.AppearanceSettings
import com.mozhi.reader.ui.theme.MoReadTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w411dp-h891dp-mdpi")
class TaskOverrideAcpModelTest {
    @get:Rule val compose = createComposeRule()

    private val route = AcpBookRouteKey("agent-a", "conn-1", 0L, 0L)
    private val modelOption = AcpConfigOption(
        id = "model",
        name = "Model",
        category = "model",
        currentValue = "model-default",
        choices = listOf(
            AcpConfigOptionChoice("model-default", "Model Default"),
            AcpConfigOptionChoice("model-pro", "Model Pro"),
            AcpConfigOptionChoice("model-flash", "Model Flash")
        )
    )

    private fun baseSources(context: Context) = TaskSourceCatalog(
        profiles = mapOf(route to "Agent A"),
        connectionNames = mapOf("conn-1" to "Local Bridge"),
        bound = AcpTaskRoutes.bindings(context),
        boundModels = AcpTaskRoutes.modelBindings(context),
        taskModels = AiTask.entries.associateWith { it.modelId(context) }
    )

    @Test fun routingDialogSelectsIndependentSubModelsAndInheritsToDescendants() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val probed = mutableListOf<Pair<AcpBookRouteKey, Boolean>>()
        var live by mutableStateOf(
            SettingsUiState(
                isLoaded = true,
                taskSources = baseSources(context),
                acpModelProbes = mapOf(route to AcpModelProbeState(option = modelOption, loaded = true))
            )
        )
        fun refresh() {
            live = live.copy(taskSources = baseSources(context))
        }

        compose.setContent {
            MoReadTheme(AppearanceSettings()) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ModelRoutingTree(
                            state = live,
                            onAssign = { _, _, onAssigned -> onAssigned(); refresh() },
                            onProbeAcpModels = { r, force -> probed += r to force }
                        )
                    }
                }
            }
        }

        // Assign Agent A + Model Pro on CHAT.
        compose.onNodeWithTag("routing-edit-CHAT").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.ai_task_model)).performClick()
        compose.onNodeWithText("Agent A").performClick()
        compose.waitForIdle()
        assertTrue(probed.any { it.first == route && !it.second })
        compose.onNodeWithText(context.getString(R.string.acp_task_submodel_title)).performClick()
        compose.onNodeWithText("Model Pro").performClick()
        compose.onNodeWithText(context.getString(android.R.string.ok)).performClick()
        compose.runOnIdle { refresh() }

        // Assign same Agent A + Model Flash on CHEAP.
        compose.onNodeWithTag("routing-edit-CHEAP").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.ai_task_model)).performClick()
        compose.onNodeWithText("Agent A").performClick()
        compose.onNodeWithText(context.getString(R.string.acp_task_submodel_title)).performClick()
        compose.onNodeWithText("Model Flash").performClick()
        compose.onNodeWithText(context.getString(android.R.string.ok)).performClick()
        compose.runOnIdle { refresh() }

        // CHAT shows Model Pro and expands to show DISCUSS inheriting Model Pro; CHEAP shows Model Flash.
        compose.onNode(hasAnyAncestor(hasTestTag("routing-CHAT")) and hasText("Model Pro"), useUnmergedTree = true).assertExists()
        compose.onNode(hasAnyAncestor(hasTestTag("routing-CHEAP")) and hasText("Model Flash"), useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("routing-CHAT").performScrollTo().performClick()
        compose.onNode(hasAnyAncestor(hasTestTag("routing-DISCUSS")) and hasText("Model Pro"), useUnmergedTree = true).assertExists()

        // Verify persisted sub-model keys remain distinct.
        val models = AcpTaskRoutes.modelBindings(context)
        assertEquals("model-pro", models[AcpTaskRoutes.modelKey(ModelRole.CHAT)]?.override?.value)
        assertEquals("model-flash", models[AcpTaskRoutes.modelKey(ModelRole.CHEAP)]?.override?.value)
    }

    @Test fun probeFailureAllowsSavingRouteAndRemovedSubModelBlocksUntilCleared() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val probeErrorState = SettingsUiState(
            isLoaded = true,
            taskSources = baseSources(context),
            acpModelProbes = mapOf(route to AcpModelProbeState(loaded = false, errorRes = R.string.acp_error))
        )
        var live by mutableStateOf(probeErrorState)

        compose.setContent {
            MoReadTheme(AppearanceSettings()) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ModelRoutingTree(
                            state = live,
                            onAssign = { _, _, onAssigned -> onAssigned() }
                        )
                    }
                }
            }
        }

        // Probe error still allows saving the agent route itself.
        compose.onNodeWithTag("routing-edit-CHAT").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.ai_task_model)).performClick()
        compose.onNodeWithText("Agent A").performClick()
        compose.onNodeWithText(context.getString(R.string.acp_task_submodel_retry)).assertExists()
        compose.onNodeWithText(context.getString(android.R.string.ok)).assertIsEnabled().performClick()
        compose.runOnIdle {
            AcpTaskRoutes.saveModelOverride(
                context,
                AcpTaskRoutes.modelKey(ModelRole.CHAT),
                route,
                com.mozhi.reader.core.acp.AcpBookConfigOverride("model", "removed-model", category = "model", displayValue = "Removed")
            )
            live = live.copy(
                taskSources = baseSources(context),
                acpModelProbes = mapOf(route to AcpModelProbeState(option = modelOption, loaded = true))
            )
        }

        // Opening again with the removed sub-model blocks OK until cleared.
        compose.onNodeWithTag("routing-edit-CHAT").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.acp_task_submodel_unavailable)).assertExists()
        compose.onNodeWithText(context.getString(android.R.string.ok)).assertIsNotEnabled()
        compose.onNodeWithText(context.getString(R.string.acp_task_submodel_clear)).performClick()
        compose.onNodeWithText(context.getString(android.R.string.ok)).assertIsEnabled().performClick()
        assertNull(AcpTaskRoutes.modelBindings(context)[AcpTaskRoutes.modelKey(ModelRole.CHAT)])
    }

    @Test fun companionEnginePickerStaysOpenAfterSelectingEngine() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val agentA = com.mozhi.reader.core.acp.AcpAgentProfile("a", "c", "Agent Alpha", "alpha")
        val agentB = com.mozhi.reader.core.acp.AcpAgentProfile("b", "c", "Agent Beta", "beta")
        var selected by mutableStateOf<String?>("a")
        compose.setContent {
            MoReadTheme(AppearanceSettings()) {
                val palette = com.mozhi.reader.feature.reader.readerPalette(
                    com.mozhi.reader.core.datastore.ReaderTheme.LIGHT,
                    false
                )
                com.mozhi.reader.feature.reader.CompanionEnginePicker(
                    profileId = selected,
                    profiles = listOf(agentA, agentB),
                    routeAvailable = true,
                    enabled = true,
                    palette = palette,
                    onSelect = { selected = it },
                    configSummary = "Mock Flash · High",
                    onOpenConfig = {},
                    scopeHint = "scope",
                    lookupStatus = "ok",
                    lookupAction = context.getString(R.string.acp_book_lookup_allow),
                    onLookup = {}
                )
            }
        }
        compose.onNodeWithContentDescription(
            context.getString(R.string.acp_book_engine_label, "Agent Alpha")
        ).performClick()
        compose.onNodeWithText("Agent Beta").performClick()
        compose.waitForIdle()
        assertEquals("b", selected)
        // Sheet stays open so the user can adjust remote model/effort and lookup right below.
        compose.onNodeWithText(context.getString(R.string.acp_companion_remote_config)).assertExists()
        compose.onNodeWithText(context.getString(R.string.acp_book_lookup_allow)).assertExists()
    }

    @Test fun childTaskBlocksFollowingCorruptParentButAllowsIndependentSubModelRepair() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AcpTaskRoutes.save(context, AcpTaskRoutes.key(ModelRole.CHAT), route)
        AcpTaskRoutes.prefs(context).edit()
            .putString(AcpTaskRoutes.modelKey(ModelRole.CHAT), "corrupt-json")
            .apply()
        val state = SettingsUiState(
            isLoaded = true,
            taskSources = baseSources(context),
            acpModelProbes = mapOf(route to AcpModelProbeState(option = modelOption, loaded = true))
        )
        compose.setContent {
            MoReadTheme(AppearanceSettings()) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ModelRoutingTree(
                            state = state,
                            onAssign = { _, _, onAssigned -> onAssigned() }
                        )
                    }
                }
            }
        }
        // CHAT auto-expands because its descendants inherit the corrupt parent sub-model.
        compose.onNodeWithTag("routing-DISCUSS").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.acp_task_submodel_unavailable)).assertExists()
        compose.onNodeWithText(context.getString(android.R.string.ok)).assertIsNotEnabled()
        compose.onNodeWithText(context.getString(R.string.acp_task_submodel_title)).performClick()
        compose.onNodeWithText("Model Pro").performClick()
        compose.onNodeWithText(context.getString(android.R.string.ok)).assertIsEnabled().performClick()
        assertEquals("model-pro", AcpTaskRoutes.modelBindings(context)[AcpTaskRoutes.modelKey(ModelRole.CHAT, AiTask.DISCUSS)]?.override?.value)
    }
}
