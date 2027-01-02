package com.mozhi.reader.feature.settings

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.mozhi.reader.R
import com.mozhi.reader.ai.client.AiTask
import com.mozhi.reader.ai.provider.AiModelDraft
import com.mozhi.reader.ai.search.WebSearchProvider
import com.mozhi.reader.core.database.entity.*
import com.mozhi.reader.ui.components.MoReadSecondaryPage
import com.mozhi.reader.ui.theme.AppearanceSettings
import com.mozhi.reader.ui.theme.MoReadTheme
import com.mozhi.reader.ui.theme.ThemeMode
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AiSettingsVisualTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var root: View
    private val providers = listOf(
        AiProviderEntity(1, "OpenRouter", "https://openrouter.ai/api/v1", "", AiProviderType.CHAT, adapter = AiProviderAdapter.OPENROUTER, createdAt = 0),
        AiProviderEntity(2, "DeepSeek", "https://api.deepseek.com", "", AiProviderType.CHAT, adapter = AiProviderAdapter.DEEPSEEK, createdAt = 0)
    )
    private val models = listOf(
        AiModelEntity(1, 1, "anthropic/claude-sonnet-4", createdAt = 0),
        AiModelEntity(2, 1, "google/gemini-2.5-pro", createdAt = 0),
        AiModelEntity(3, 2, "deepseek-chat", extraJson = "{\"temperature\":0.7,\"max_tokens\":2048}", createdAt = 0)
    )
    private val state = SettingsUiState(isLoaded = true, providers = providers, models = models,
        assignments = mapOf(ModelRole.CHAT to 1L, ModelRole.CHEAP to 3L))

    private fun show(dark: Boolean = false, content: @Composable () -> Unit) {
        compose.setContent {
            val view = LocalView.current
            SideEffect { root = view.rootView }
            MoReadTheme(AppearanceSettings(themeMode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT), content)
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun usageAndRatesAreReachableWithoutEditingJson() {
        show { AiServiceContent(state, {}, {}, { _, _, _ -> }) }
        compose.onNodeWithText("Token 用量与费用").performClick()
        compose.onNodeWithText("本月").assertIsDisplayed()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("deepseek-chat"))
        compose.onNodeWithText("deepseek-chat").performClick()
        compose.onNodeWithText("USD").performClick()
        compose.onNode(hasSetTextAction() and hasText("1")).performTextReplacement("0.125")
        compose.onNodeWithText("确定").performClick()
        compose.waitUntil(5000) {
            compose.onAllNodesWithText("USD · 每百万输入 0.125 / 输出 4").fetchSemanticsNodes().isNotEmpty()
        }
        capture("usage-prices-narrow.png")
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun acpManagementIsReachableWithoutProvidersOrModelAssignments() {
        var opened = 0
        show { AiServiceContent(SettingsUiState(), {}, {}, { _, _, _ -> }, onOpenAcpConnections = { opened++ }) }
        val context = ApplicationProvider.getApplicationContext<Application>()
        compose.onNodeWithText(context.getString(R.string.acp_settings_title)).performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @Test fun readingSetupOnlyOffersOneCompatibleUnassignedModel() {
        val first = state.copy(models = models.take(1), assignments = emptyMap())
        assertEquals(1L, first.firstReadingModel()?.id)
        assertNull(first.copy(isLoaded = false).firstReadingModel())
        assertNull(first.copy(providers = emptyList()).firstReadingModel())
        assertNull(first.copy(models = models).firstReadingModel())
        assertNull(first.copy(assignments = mapOf(ModelRole.CHAT to null)).firstReadingModel())
        assertNull(first.copy(assignments = mapOf(ModelRole.CHEAP to 1L)).firstReadingModel())
        assertNull(first.copy(autonomy = first.autonomy.copy(proactiveAnnotationsEnabled = true)).firstReadingModel())
    }

    @Test fun providerCardsAndAssignmentPickerShowModelIdentities() {
        var selection: Pair<ModelRole, Long?>? = null
        show {
            AiServiceContent(state, {}, {}, { role, id, onAssigned ->
                selection = role to id
                onAssigned()
            })
        }
        compose.onNodeWithText("模型供应商").assertIsDisplayed()
        capture("ai-services.png")
        compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag("routing-CHEAP"))
        capture("model-assignments.png")
        compose.onNodeWithTag("routing-filter-COMMENTS").performScrollTo().performClick()
        compose.onNodeWithTag("routing-edit-PROACTIVE_ANNOTATION").performScrollTo().performClick()
        modelField().performClick()
        compose.onNodeWithText("google/gemini-2.5-pro").performClick()
        compose.onNodeWithText("确定").performClick()
        assertEquals(ModelRole.PROACTIVE_ANNOTATION to 2L, selection)
    }

    @Test fun aiServiceScreenDoesNotRenderStandaloneMapFollowSwitch() {
        show { AiServiceContent(state, {}, {}, { _, _, _ -> }) }
        compose.onNodeWithText("读完自动整理前情").assertDoesNotExist()
    }

    @Test fun modelSettingsHaveIconsAndEditableParametersWithoutJson() {
        var saved: AiModelDraft? = null
        show { ModelEditorContent(providers[1], models[2], {}, { saved = it }, null) }
        compose.onNodeWithContentDescription("DeepSeek 模型图标").assertIsDisplayed()
        compose.onNodeWithText("保存模型").assertIsDisplayed()
        capture("model-settings.png")
        compose.onNodeWithText("温度").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("0.7")).performTextReplacement("0.5")
        compose.onNodeWithText("确定").performClick()
        compose.onNodeWithText("保存模型").performClick()
        assertEquals("0.5", parameterValue(requireNotNull(saved).extraJson, "temperature"))
        assertEquals("2048", parameterValue(requireNotNull(saved).extraJson, "max_tokens"))
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun taskOverridesAreIndependentOnNarrowScreens() {
        show { TaskSettings(state) }
        compose.onNodeWithText("故事地图").performClick()
        compose.onNodeWithText("思考强度").performClick()
        compose.onNodeWithText("低").performClick()
        compose.onNodeWithText("确定").performClick()
        compose.onNodeWithText("deepseek-chat · 低").assertExists()
        val context = root.context
        assertEquals("low", com.mozhi.reader.ai.client.AiTask.MAP.effort(context))
        assertNull(com.mozhi.reader.ai.client.AiTask.BAND.effort(context))
    }

    @Test fun roleEffortRefreshesAfterPreferencesChangeWhileTheScreenStaysOpen() {
        val task = com.mozhi.reader.ai.client.AiTask.CHAT
        show { RoleEffort(task, models.first(), providers.first()) }
        compose.runOnIdle { task.save(root.context, null, "high") }
        compose.onNodeWithText("高").assertIsDisplayed()
        compose.runOnIdle { task.save(root.context, null, "medium") }
        compose.onNodeWithText("中").assertIsDisplayed()
        compose.onNodeWithText("高").assertDoesNotExist()
    }

    @Test fun removedProviderCannotBeSavedFromAnAlreadyOpenRoutingDialog() {
        val task = com.mozhi.reader.ai.client.AiTask.MAP
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        task.save(ctx, models.first().id, null)
        var live by mutableStateOf(state)
        show { TaskSettings(live) }
        compose.onNodeWithText(ctx.getString(task.title)).performClick()
        val save = compose.onNodeWithText(ctx.getString(android.R.string.ok))
        save.assertIsEnabled()
        compose.runOnIdle { live = state.copy(providers = listOf(providers.last())) }
        save.assertIsNotEnabled()
        compose.onNodeWithText(ctx.getString(com.mozhi.reader.R.string.ai_task_model)).performClick()
        compose.onNodeWithText(ctx.getString(com.mozhi.reader.R.string.ai_task_inherit, models.last().modelName)).performClick()
        save.assertIsEnabled().performClick()
        assertNull(task.modelId(ctx))
    }

    @Test fun invalidExplicitAssignmentDoesNotAppearToFollowCheap() {
        var selection: Pair<ModelRole, Long?>? = null
        showRouting {
            ModelRoutingTree(state.copy(assignments = state.assignments + (ModelRole.PROACTIVE_ANNOTATION to 999L))) {
                role, id, onAssigned ->
                selection = role to id
                onAssigned()
            }
        }
        assertRoutingText("PROACTIVE_ANNOTATION", "已分配模型不可用")
        assertRoutingText("PROACTIVE_ANNOTATION", "独立")
        compose.onNodeWithTag("routing-edit-PROACTIVE_ANNOTATION").performClick()
        compose.onNodeWithText("确定").assertIsNotEnabled()
        compose.onNodeWithText("恢复跟随").performClick()
        assertEquals(ModelRole.PROACTIVE_ANNOTATION to null, selection)
    }

    @Test fun routingStartsWithTwoCollapsedRolesAndEditsWithoutExpanding() {
        showRouting { ModelAssignmentCard(state) { _, _, _ -> } }
        compose.onNodeWithTag("routing-CHAT").assertIsDisplayed()
        compose.onNodeWithTag("routing-CHEAP").assertIsDisplayed()
        compose.onNodeWithTag("routing-DISCUSS").assertDoesNotExist()
        compose.onNodeWithTag("routing-PROACTIVE_ANNOTATION").assertDoesNotExist()
        assertRoutingText("CHAT", "9 项关联 · 全部跟随")
        assertRoutingText("CHEAP", "20 项关联 · 全部跟随")
        capture("ai-routing-collapsed.png", routingReport = true)

        compose.onNodeWithTag("routing-edit-CHAT").performClick()
        compose.onNodeWithText("更换此模型将联动 9 项下级任务，0 项沿独立分配使用各自的模型。").assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithTag("routing-DISCUSS").assertDoesNotExist()
        clickRouting("CHAT")
        compose.onNodeWithTag("routing-DISCUSS").assertIsDisplayed()
        clickRouting("CHAT")
        compose.onNodeWithTag("routing-DISCUSS").assertDoesNotExist()
    }

    @Test fun changingChatModelUpdatesFollowersAndKeepsIndependentAssignments() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        AiTask.DISCUSS.save(context, 3L, null)
        var live by mutableStateOf(state)
        var commitAssignment: (() -> Unit)? = null
        showRouting {
            ModelRoutingTree(live) { role, id, onAssigned ->
                commitAssignment = {
                    live = live.copy(assignments = live.assignments + (role to id))
                    onAssigned()
                }
            }
        }
        clickRouting("CHAT")
        assertRoutingText("CHAT", "8 项跟随 · 1 项独立")
        assertRoutingText("TRANSLATION", models.first().modelName)
        assertRoutingText("RESEARCH", models.first().modelName)
        assertRoutingText("DISCUSS", models.last().modelName)
        compose.onNodeWithTag("routing-edit-CHAT").performClick()
        modelField().performClick()
        compose.onNodeWithText(models[1].modelName).performClick()
        compose.onNodeWithText("思考强度").performClick()
        compose.onNodeWithText("高").performClick()
        compose.onNodeWithText("确定").performClick()
        compose.runOnIdle {
            assertNull(AiTask.CHAT.effort(context))
            requireNotNull(commitAssignment).invoke()
        }
        assertRoutingText("TRANSLATION", models[1].modelName)
        assertRoutingText("RESEARCH", models[1].modelName)
        assertRoutingText("DISCUSS", models.last().modelName)
        assertRoutingText("CHAT", "OpenRouter · 高")

        compose.runOnIdle { AiTask.CHAT.save(context, null, "medium") }
        assertRoutingText("CHAT", "OpenRouter · 中")
        compose.runOnIdle { AiTask.DISCUSS.save(context, null, "low") }
        assertRoutingText("DISCUSS", models[1].modelName)
        assertRoutingText("DISCUSS", "OpenRouter · 低")
        assertRoutingText("CHAT", "9 项关联 · 全部跟随")
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun storyMapModelAndItsParametersRemainEditableAndBandCanOverride() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        showRouting { ModelRoutingTree(state) { _, _, _ -> } }
        compose.onNodeWithTag("routing-filter-MAP").performClick()
        assertRoutingText("BAND", models.last().modelName)
        compose.onNodeWithTag("routing-edit-MAP").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.map_preset_title)).assertExists()
        compose.onNodeWithText(context.getString(R.string.map_show_parameters)).performScrollTo().performClick()
        for (label in listOf(R.string.map_parallel, R.string.map_chapter_limit, R.string.map_char_limit)) {
            compose.onNodeWithText(context.getString(label)).assertExists()
        }
        modelField().performScrollTo().performClick()
        compose.onNodeWithText(models[1].modelName).performClick()
        compose.onNodeWithText("确定").performClick()
        assertEquals(2L, AiTask.MAP.modelId(context))
        assertNull(AiTask.BAND.modelId(context))
        assertRoutingText("BAND", models[1].modelName)

        clickRouting("BAND")
        modelField().performClick()
        compose.onNodeWithText(models.first().modelName).performClick()
        compose.onNodeWithText("确定").performClick()
        assertRoutingText("BAND", models.first().modelName)
        assertRoutingText("MAP", "0 项跟随 · 1 项独立")
        assertRoutingText("CHEAP", "18 项跟随 · 2 项独立")

        clickRouting("BAND")
        compose.onNodeWithText("恢复跟随").performScrollTo().performClick()
        assertNull(AiTask.BAND.modelId(context))
        assertRoutingText("BAND", models[1].modelName)
        assertRoutingText("MAP", "1 项关联 · 全部跟随")
    }

    @Test fun routingFiltersShowOnlyMatchingPathsAndReturnToCollapsedRoots() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        showRouting { ModelRoutingTree(state) { _, _, _ -> } }
        compose.onNodeWithTag("routing-filter-COMMENTS").performClick()
        for (key in listOf("CHAT", "DISCUSS", "CHEAP", "PROACTIVE_ANNOTATION", "LIVE", "PEER", "NOTICE")) {
            compose.onNodeWithTag("routing-$key").assertExists()
        }
        compose.onNodeWithTag("routing-MAP").assertDoesNotExist()
        compose.onNodeWithTag("routing-TRANSLATION").assertDoesNotExist()
        compose.onNodeWithTag("routing-filter-INDEPENDENT").performClick()
        compose.onNodeWithText("没有独立覆盖或失效分配。").assertIsDisplayed()
        compose.runOnIdle { AiTask.PEER.save(context, 1L, null) }
        compose.onNodeWithText("没有独立覆盖或失效分配。").assertDoesNotExist()
        compose.onNodeWithTag("routing-CHAT").assertDoesNotExist()
        compose.onNodeWithTag("routing-LIVE").assertDoesNotExist()
        compose.onNodeWithTag("routing-PROACTIVE_ANNOTATION").assertExists()
        assertRoutingText("PEER", "独立")
        compose.onNodeWithTag("routing-filter-ALL").performClick()
        compose.onNodeWithTag("routing-CHAT").assertIsDisplayed()
        compose.onNodeWithTag("routing-PROACTIVE_ANNOTATION").assertDoesNotExist()
    }

    @Test fun invalidTaskAssignmentsExpandNestedAndMoreBranchesWhileOpen() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        AiTask.BAND.save(context, 999L, null)
        showRouting { ModelRoutingTree(state) { _, _, _ -> } }
        assertRoutingText("BAND", "已分配模型不可用")
        compose.onNodeWithTag("routing-LIVE").assertDoesNotExist()
        compose.onNodeWithTag("routing-VOICE").assertDoesNotExist()
        compose.runOnIdle { AiTask.VOICE.save(context, 999L, null) }
        assertRoutingText("VOICE", "已分配模型不可用")
        assertRoutingText("VOICE", "独立")
    }

    @Test fun suggestionFallsBackToChatOnlyWhenLightweightIsUnassigned() {
        var live by mutableStateOf(state.copy(assignments = mapOf(ModelRole.CHAT to 1L)))
        showRouting { ModelRoutingTree(live) { _, _, _ -> } }
        clickRouting("CHEAP")
        assertRoutingText("SUGGESTION", models.first().modelName)
        assertRoutingText("SUGGESTION", "跟随主对话模型")
        compose.runOnIdle { live = state }
        assertRoutingText("SUGGESTION", models.last().modelName)
    }

    @Test fun removedProviderCannotBeSavedFromAnAlreadyOpenRoleDialog() {
        var live by mutableStateOf(state)
        var assigned = false
        showRouting { ModelRoutingTree(live) { _, _, _ -> assigned = true } }
        compose.onNodeWithTag("routing-edit-CHAT").performClick()
        val save = compose.onNodeWithText("确定")
        save.assertIsEnabled()
        compose.runOnIdle { live = state.copy(providers = providers.takeLast(1)) }
        save.assertIsNotEnabled()
        assertFalse(assigned)
    }

    @Test fun expandedRoutingInLightMode() = captureExpandedRouting(dark = false, "ai-routing-expanded.png")

    @Test fun expandedRoutingInDarkMode() = captureExpandedRouting(dark = true, "ai-routing-dark.png")

    private fun captureExpandedRouting(dark: Boolean, name: String) {
        AiTask.PEER.save(ApplicationProvider.getApplicationContext(), 1L, null)
        showRouting(dark) { ModelAssignmentCard(state) { _, _, _ -> } }
        clickRouting("CHEAP")
        clickRouting("PROACTIVE_ANNOTATION")
        clickRouting("MAP")
        assertRoutingText("PEER", "独立")
        assertRoutingText("CHEAP", "19 项跟随 · 1 项独立")
        compose.onNodeWithTag("routing-filter-ALL").performScrollTo()
        capture(name, routingReport = true)
    }

    private fun showRouting(dark: Boolean = false, content: @Composable () -> Unit) = show(dark) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) { content() }
        }
    }

    private fun clickRouting(key: String) = compose.onNodeWithTag("routing-$key").performScrollTo().performClick()

    private fun modelField() = compose.onNodeWithText(root.context.getString(R.string.ai_task_model))

    private fun assertRoutingText(key: String, text: String) {
        compose.onNode(hasAnyAncestor(hasTestTag("routing-$key")) and hasText(text), useUnmergedTree = true).assertExists()
    }

    @Test fun providerConfigurationUsesStructuredRows() {
        show { ProviderForm(ProviderDetailState(providers[1], listOf(models[2])), {}, {}, {}, {}, {}, {}, {}) }
        compose.onNodeWithText("保存配置").assertIsDisplayed()
        capture("provider-settings.png")
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("deepseek-chat"))
        compose.onNodeWithContentDescription("DeepSeek 模型图标").assertIsDisplayed()
    }

    @Test fun searchEngineCardsAreSelectableAndHaveDistinctIcons() {
        var selected by mutableStateOf(WebSearchProvider.FIRECRAWL)
        show { MoReadSecondaryPage("网络搜索", {}, subtitle = "选择搜索引擎，让伴读查资料、读网页。") {
            item { SearchEngineChoices(selected, mapOf(WebSearchProvider.FIRECRAWL to true)) { selected = it } }
        } }
        capture("search-engines.png")
        compose.onNodeWithText("Tavily").performClick()
        assertEquals(WebSearchProvider.TAVILY, selected)
        compose.onNode(hasText("Tavily") and isSelectable()).assertIsSelected()
    }

    @Test @Config(qualifiers = "w320dp-h640dp-mdpi") fun longModelNamesRemainUsableOnSmallDarkScreens() {
        show(dark = true) { ModelEditorContent(providers[0], models[0].copy(modelName = "anthropic/claude-sonnet-4-long-context-model"), {}, {}, null) }
        compose.onNodeWithContentDescription("Claude 模型图标").assertIsDisplayed()
        compose.onNodeWithText("保存模型").assertIsDisplayed().assertIsEnabled()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("温度"))
        compose.onNodeWithText("温度").assertIsDisplayed()
        capture("model-settings-small-dark.png")
    }

    private val correctedBrands get() = listOf(
        SettingChoice("glm", "GLM-4.6", "智谱 · Z.ai", brand = modelBrand("glm-4.6")),
        SettingChoice("minimax", "MiniMax-M2.7", "MiniMax", brand = modelBrand("minimax-m2.7")),
        SettingChoice("gemini", "gemini-3.1-flash-lite", "Gemini", brand = modelBrand("gemini-3.1-flash-lite")),
        SettingChoice("ark", "火山方舟", "OpenAI 兼容", brand = providerBrand(AiProviderAdapter.CUSTOM, "火山方舟")),
        SettingChoice("silicon", "硅基流动", "OpenAI 兼容", brand = providerBrand(AiProviderAdapter.CUSTOM, "硅基流动"))
    )

    @Test fun correctedBrandShapesAndColorsInTheRealSelectionDialog() {
        show { SettingChoiceDialog("模型与供应商", correctedBrands, "", {}, {}) }
        compose.onNodeWithText("gemini-3.1-flash-lite").assertIsDisplayed()
        capture("ai-icons-corrected.png", dialog = true)
    }

    @Test fun correctedBrandShapesRemainVisibleInDarkMode() {
        show(dark = true) { SettingChoiceDialog("模型与供应商", correctedBrands, "", {}, {}) }
        compose.onNodeWithText("MiniMax-M2.7").assertIsDisplayed()
        capture("ai-icons-corrected-dark.png", dialog = true)
    }

    private fun capture(name: String, dialog: Boolean = false, routingReport: Boolean = false) {
        compose.waitForIdle()
        compose.runOnIdle {
            val content = if (dialog) requireNotNull(ShadowDialog.getLatestDialog().window).decorView else root
            val bitmap = Bitmap.createBitmap(content.width, content.height, Bitmap.Config.ARGB_8888)
            content.draw(Canvas(bitmap))
            val output = if (routingReport && !File("gradlew.bat").isFile) "../build" else "build"
            val file = File("$output/reports/ui-qa/$name").apply { parentFile.mkdirs() }
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }
}
