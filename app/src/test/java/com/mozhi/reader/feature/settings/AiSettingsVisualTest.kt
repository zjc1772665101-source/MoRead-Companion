package com.mozhi.reader.feature.settings

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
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
        show { AiServiceContent(state, {}, {}, { _, _ -> }) }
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
        show { AiServiceContent(state, {}, {}, { role, id -> selection = role to id }) }
        compose.onNodeWithText("模型供应商").assertIsDisplayed()
        capture("ai-services.png")
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("主动段评"))
        capture("model-assignments.png")
        compose.onNodeWithText("主动段评").performClick()
        compose.onNodeWithText("google/gemini-2.5-pro").performClick()
        assertEquals(ModelRole.PROACTIVE_ANNOTATION to 2L, selection)
    }

    @Test fun aiServiceScreenDoesNotRenderStandaloneMapFollowSwitch() {
        show { AiServiceContent(state, {}, {}, { _, _ -> }) }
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
        show { ModelAssignmentCard(providers, models,
            mapOf(ModelRole.CHEAP to 3L, ModelRole.PROACTIVE_ANNOTATION to 999L),
            { role, id -> selection = role to id }) }
        compose.onNodeWithText("已分配模型不可用").assertIsDisplayed()
        compose.onNodeWithText("主动段评").performClick()
        compose.onNodeWithText("跟随轻量 / 批量模型").performClick()
        assertEquals(ModelRole.PROACTIVE_ANNOTATION to null, selection)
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

    private fun capture(name: String, dialog: Boolean = false) {
        compose.waitForIdle()
        compose.runOnIdle {
            val content = if (dialog) requireNotNull(ShadowDialog.getLatestDialog().window).decorView else root
            val bitmap = Bitmap.createBitmap(content.width, content.height, Bitmap.Config.ARGB_8888)
            content.draw(Canvas(bitmap))
            val file = File("build/reports/ui-qa/$name").apply { parentFile.mkdirs() }
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }
}
