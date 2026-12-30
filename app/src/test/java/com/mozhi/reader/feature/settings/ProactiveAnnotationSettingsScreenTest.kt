package com.mozhi.reader.feature.settings

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.mozhi.reader.R
import com.mozhi.reader.core.datastore.AnnotationContextMode
import com.mozhi.reader.core.datastore.AnnotationDisplay
import com.mozhi.reader.core.datastore.AnnotationGenerationMode
import com.mozhi.reader.core.datastore.AnnotationOpenTrigger
import com.mozhi.reader.core.datastore.AnnotationPreparation
import com.mozhi.reader.core.datastore.BookProactiveAnnotationLimits
import com.mozhi.reader.core.datastore.ProactiveAnnotationContextSettings
import com.mozhi.reader.core.datastore.ProactiveAnnotationLimits
import com.mozhi.reader.core.datastore.ProactiveAnnotationTiming
import com.mozhi.reader.ui.theme.MoReadTheme
import java.io.File
import org.junit.Assert.*
import org.robolectric.annotation.GraphicsMode
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import com.mozhi.reader.core.datastore.CompanionAutonomySettings
import com.mozhi.reader.core.datastore.ProactiveAnnotationNotice
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProactiveAnnotationSettingsScreenTest {
    @get:Rule val compose = createComposeRule()
    private var state by mutableStateOf(SettingsUiState())

    private lateinit var rootView: View
    private fun mount(bookId: Long? = null) = compose.setContent {
        val view = LocalView.current
        SideEffect { rootView = view.rootView }
        MoReadTheme {
            ProactiveAnnotationSettingsContent(bookId, state, {}, { limits ->
                state = state.copy(autonomy = state.autonomy.copy(annotationLimits = limits))
            }, { id, limits ->
                val activation = state.autonomy.annotationLimitsByBook[id]?.activation
                val next = limits?.copy(activation = activation) ?: BookProactiveAnnotationLimits(activation = activation)
                state = state.copy(autonomy = state.autonomy.copy(annotationLimitsByBook =
                    if (!next.enabled && next.activation == null) state.autonomy.annotationLimitsByBook - id
                    else state.autonomy.annotationLimitsByBook + (id to next)))
            }, {}, {}, onSetLiveDecision = { enabled ->
                state = state.copy(autonomy = state.autonomy.copy(annotationLiveDecision = enabled))
            }, onDecisionLimits = { cap, seconds ->
                state = state.copy(
                    autonomy = state.autonomy.copy(
                        dailyDecisionLimit = cap ?: state.autonomy.dailyDecisionLimit,
                        decisionSeconds = seconds ?: state.autonomy.decisionSeconds
                    )
                )
            }, onSetDisplay = { display ->
                state = state.copy(autonomy = state.autonomy.copy(annotationDisplay = display))
            }, onSetBarColor = { color ->
                state = state.copy(autonomy = state.autonomy.copy(inlineNoteBarColor = color))
            }, onSetInlineNoteFontScale = { scale ->
                state = state.copy(autonomy = state.autonomy.copy(inlineNoteFontScale = scale))
            }, onSetBookActivation = { id, enabled ->
                val existing = state.autonomy.annotationLimitsByBook[id] ?: BookProactiveAnnotationLimits()
                val next = existing.copy(activation = enabled)
                state = state.copy(autonomy = state.autonomy.copy(annotationLimitsByBook =
                    if (!next.enabled && next.activation == null) state.autonomy.annotationLimitsByBook - id
                    else state.autonomy.annotationLimitsByBook + (id to next)))
            }, onSetOpenTrigger = { trigger ->
                state = state.copy(autonomy = state.autonomy.copy(annotationOpenTrigger = trigger))
            }, onSetGenerationMode = { mode ->
                state = state.copy(autonomy = state.autonomy.copy(annotationGenerationMode = mode))
            })
        }
    }

    @Test fun presetsAndCustomBudgetUpdateGlobalSettings() {
        state = SettingsUiState(isLoaded = true)
        mount()
        compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(rootView.width, rootView.height, Bitmap.Config.ARGB_8888)
            rootView.draw(Canvas(bitmap))
            File("build/reports/ui-qa/annotation-overview.png").apply { parentFile!!.mkdirs() }.outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
        }
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("前文与上下文"))
        compose.onNodeWithText("前文与上下文").performClick()
        compose.onNodeWithText("充分").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(32_000, state.autonomy.annotationLimits.context.budgetChars) }
        compose.onNodeWithText("每次 32000 字符").assertExists()
        compose.onNodeWithText("自定义").performClick()
        compose.onNodeWithText("自定义上限").performScrollTo().assertExists()
        compose.onNodeWithContentDescription("自定义上限 增大").performClick()
        compose.runOnIdle { assertEquals(25_000, state.autonomy.annotationLimits.context.budgetChars) }
        compose.onNodeWithContentDescription("自定义上限 减小").performClick()
        compose.onNodeWithContentDescription("自定义上限 数值，点按输入")
            .performClick().performTextReplacement("23456")
        compose.onNodeWithContentDescription("自定义上限 数值，点按输入").performImeAction()
        compose.runOnIdle { assertEquals(23_456, state.autonomy.annotationLimits.context.budgetChars) }
        compose.runOnIdle {
            assertEquals(AnnotationContextMode.CUSTOM, state.autonomy.annotationLimits.context.mode)
            val image = Bitmap.createBitmap(rootView.width, rootView.height, Bitmap.Config.ARGB_8888)
            rootView.draw(Canvas(image))
            File("build/reports/ui-qa/annotation-context-settings.png").apply { requireNotNull(parentFile).mkdirs() }
                .outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            image.recycle()
        }
    }

    @Test fun disabledBookOverrideFollowsGlobalAndEnabledChangesStayInBook() {
        val global = ProactiveAnnotationLimits(context = ProactiveAnnotationContextSettings(AnnotationContextMode.FULL))
        val book = BookProactiveAnnotationLimits(false,
            ProactiveAnnotationLimits(context = ProactiveAnnotationContextSettings(AnnotationContextMode.ECONOMY)))
        state = SettingsUiState(isLoaded = true, autonomy = CompanionAutonomySettings(
            annotationLimits = global, annotationLimitsByBook = mapOf(7L to book)))
        mount(7)
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("前文与上下文"))
        compose.onNodeWithText("前文与上下文").performClick()
        compose.onNodeWithText("每次 32000 字符").assertExists()
        compose.onNodeWithText("均衡").performScrollTo().performClick()
        // First edit automatically creates the book-only parameter override.
        compose.onNodeWithText("每次 16000 字符").assertExists()
        compose.runOnIdle {
            assertEquals(16_000, state.autonomy.annotationLimitsFor(7).context.budgetChars)
            assertEquals(global, state.autonomy.annotationLimits)
        }
    }

    @Test fun bookActivationWorksWhenDefaultOffWithoutCreatingParameterOverride() {
        state = SettingsUiState(isLoaded=true)
        mount(7)
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("在本书中随读段评"))
        compose.onNodeWithText("在本书中随读段评").performClick()
        compose.runOnIdle {
            assertTrue(state.autonomy.annotationEnabledFor(7))
            assertFalse(state.autonomy.annotationEnabledFor(8))
            assertFalse(state.autonomy.annotationLimitsByBook.getValue(7).enabled)
        }
        compose.onNodeWithText("恢复默认开关").assertDoesNotExist()
        compose.onNodeWithText("在本书中随读段评").performClick()
        compose.runOnIdle { assertEquals(null, state.autonomy.annotationLimitsByBook[7]?.activation) }
        compose.runOnIdle { assertFalse(state.autonomy.annotationEnabledFor(7)) }
    }

    @Config(qualifiers = "+zh-rCN")
    @Test fun limitsAcceptTypedNumbersAndUnlimited() {
        state = SettingsUiState(isLoaded = true)
        mount()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("数量与额度"))
        compose.onNodeWithText("数量与额度").performClick()
        val context = ApplicationProvider.getApplicationContext<Context>()
        fun typeInto(label: Int, text: String) {
            val field = compose.onNodeWithContentDescription(
                context.getString(R.string.number_stepper_input, context.getString(label)))
            field.performScrollTo().performClick()
            field.performTextReplacement(text)
            field.performImeAction()
        }
        typeInto(R.string.annotation_limits_max, "25")
        compose.runOnIdle { assertEquals(25, state.autonomy.annotationLimits.maxPerChapter) }
        // 下限填得比上限高：上限跟着推高，而不是把下限悄悄压回去。
        typeInto(R.string.annotation_limits_min, "30")
        compose.runOnIdle {
            assertEquals(30, state.autonomy.annotationLimits.minPerChapter)
            assertEquals(30, state.autonomy.annotationLimits.maxPerChapter)
        }
        typeInto(R.string.annotation_limits_daily_comments, "200")
        compose.runOnIdle { assertEquals(200, state.autonomy.annotationLimits.dailyMax) }
        compose.onNodeWithContentDescription(context.getString(R.string.number_stepper_increase,
            context.getString(R.string.annotation_limits_daily_voice))).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(4, state.autonomy.annotationLimits.dailyVoiceMax) }

        val unlimited = context.getString(R.string.number_stepper_unlimited)
        compose.onAllNodesWithText(unlimited)[1].performScrollTo().performClick()
        compose.runOnIdle { assertTrue(state.autonomy.annotationLimits.dailyUnlimited) }
        compose.onAllNodesWithText(unlimited)[1].performClick()
        compose.runOnIdle { assertEquals(200, state.autonomy.annotationLimits.dailyMax) }
        compose.onAllNodesWithText(unlimited)[0].performScrollTo().performClick()
        compose.runOnIdle { assertTrue(state.autonomy.annotationLimits.chapterUnlimited) }

        compose.onNodeWithTag("secondary-page-list").performScrollToIndex(0)
        compose.runOnIdle {
            val image = Bitmap.createBitmap(rootView.width, rootView.height, Bitmap.Config.ARGB_8888)
            rootView.draw(Canvas(image))
            File("build/reports/ui-qa/annotation-limits.png").apply { requireNotNull(parentFile).mkdirs() }
                .outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            image.recycle()
        }
    }

    @Test fun coldEntryDoesNotRenderDefaultsBeforeSavedSettings() {
        mount()
        compose.onNodeWithText("默认设置").assertDoesNotExist()
        compose.runOnIdle {
            state = SettingsUiState(isLoaded = true, autonomy = CompanionAutonomySettings(proactiveAnnotationsEnabled = true))
        }
        compose.onNodeWithText("默认设置").assertExists()
    }

    @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    @Test fun narrowPhoneBookCompanionKeepsActivationAndCustomLimitsIndependent() {
        state = SettingsUiState(isLoaded = true)
        mount(7)
        assertTrue(compose.onAllNodesWithText("本书共读").fetchSemanticsNodes().isNotEmpty())
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("本书提前准备"))
        compose.onNodeWithText("本书提前准备").assertExists()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("展示与即兴互动（全局）"))
        compose.onNodeWithText("展示与即兴互动（全局）").assertExists()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("在本书中随读段评"))
        compose.onNodeWithText("在本书中随读段评").performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("前文与上下文"))
        compose.onNodeWithText("前文与上下文").performClick()
        compose.onNodeWithText("充分").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(state.autonomy.annotationEnabledFor(7))
            assertEquals(32_000, state.autonomy.annotationLimitsFor(7).context.budgetChars)
        }
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("恢复默认段评参数"))
        compose.onNodeWithText("恢复默认段评参数").performClick()
        compose.runOnIdle {
            assertTrue(state.autonomy.annotationEnabledFor(7))
            assertEquals(state.autonomy.annotationLimits, state.autonomy.annotationLimitsFor(7))
        }
    }

    @Test fun fastModelPreviewIsCharacterSpeechNotACompletionCount() {
        state = SettingsUiState(isLoaded = true,
            autonomy = CompanionAutonomySettings(annotationNotice = ProactiveAnnotationNotice.FAST_MODEL))
        mount()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("伴读弹幕"))
        compose.onNodeWithText("伴读弹幕").performClick()
        compose.onNodeWithText("还挺有意思，你怎么看？").assertExists()
        compose.onNodeWithText("知墨 写了 3 条段评").assertDoesNotExist()
    }

    @Test fun inlinePreparationDisplayAndLiveControlsWorkWithoutSubpages() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        state = SettingsUiState(isLoaded = true)
        mount()

        // 提前准备原地切换
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("本＋下"))
        compose.onNodeWithText("本＋下").performClick()
        compose.onNodeWithText(context.getString(R.string.annotation_unread_consent, 2)).assertExists()
        compose.onNodeWithText(context.getString(android.R.string.cancel)).performClick()
        compose.runOnIdle { assertEquals(AnnotationPreparation.FOLLOW_READING, AnnotationPreparation.from(state.autonomy.annotationLimits)) }
        compose.onNodeWithText("本＋下").performClick()
        compose.onNodeWithText(context.getString(android.R.string.ok)).performClick()
        compose.runOnIdle {
            assertEquals(
                AnnotationPreparation.CURRENT_AND_NEXT,
                AnnotationPreparation.from(state.autonomy.annotationLimits)
            )
            assertEquals(
                ProactiveAnnotationTiming.ON_CHAPTER_ENTRY,
                state.autonomy.annotationLimits.timing
            )
        }
        compose.onNodeWithText("自定义").performClick()
        compose.onNodeWithText(context.getString(android.R.string.ok)).performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(context.getString(R.string.annotation_ahead_title)))
        compose.onNodeWithText(context.getString(R.string.annotation_ahead_title)).assertExists()

        // 展示方式原地切换（三档：字里行间 / 完整夹批 / 仅留标记）
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("夹批竖线颜色"))
        compose.onNodeWithText("夹批竖线颜色").assertExists()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("夹批字号"))
        compose.onNodeWithText("夹批字号").assertExists()
        compose.onNodeWithContentDescription("增大夹批字号").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(0.79f, state.autonomy.inlineNoteFontScale, 0.001f) }
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("仅留标记"))
        compose.onNodeWithText("仅留标记").performClick()
        compose.runOnIdle {
            assertEquals(AnnotationDisplay.COLLAPSED, state.autonomy.annotationDisplay)
        }
        compose.onNodeWithText("夹批竖线颜色").assertDoesNotExist()
        compose.onNodeWithText("夹批字号").assertDoesNotExist()

        // 批注打开方式默认双击，可原地切换为单击
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("批注打开方式"))
        compose.runOnIdle { assertEquals(AnnotationOpenTrigger.DOUBLE_TAP, state.autonomy.annotationOpenTrigger) }
        compose.onNodeWithText("单击").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(AnnotationOpenTrigger.SINGLE_TAP, state.autonomy.annotationOpenTrigger) }
        compose.onNodeWithText("双击").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(AnnotationOpenTrigger.DOUBLE_TAP, state.autonomy.annotationOpenTrigger) }

        // 批注生成方式默认整章一次，可切换缓存逐段/经典逐段
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("批注生成方式"))
        compose.runOnIdle { assertEquals(AnnotationGenerationMode.CHAPTER_BATCH, state.autonomy.annotationGenerationMode) }
        compose.onNodeWithText("缓存逐段").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(AnnotationGenerationMode.CACHED_PER_PARAGRAPH, state.autonomy.annotationGenerationMode) }
        compose.onNodeWithText("经典逐段").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(AnnotationGenerationMode.PER_PARAGRAPH, state.autonomy.annotationGenerationMode) }
        compose.onNodeWithText("整章一次").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(AnnotationGenerationMode.CHAPTER_BATCH, state.autonomy.annotationGenerationMode) }

        // 即兴互动原地展开（含 5 秒最短间隔与模型选择行）
        val liveTitle = context.getString(R.string.dwell_improv)
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(liveTitle))
        compose.onNodeWithText(liveTitle).performClick()
        compose.runOnIdle { assertTrue(state.autonomy.annotationLiveDecision) }

        val intervalLabel = context.getString(R.string.annotation_upgrade_interval)
        val intervalInput = compose.onNodeWithContentDescription(
            context.getString(R.string.number_stepper_input, intervalLabel)
        )
        intervalInput.performScrollTo().performClick()
        intervalInput.performTextReplacement("5")
        intervalInput.performImeAction()
        compose.runOnIdle { assertEquals(5, state.autonomy.decisionSeconds) }

        compose.onNode(hasScrollAction()).performScrollToNode(hasText("即兴模型与思考强度"))
        compose.onNodeWithText("即兴模型与思考强度").performClick()
        compose.onNodeWithText(context.getString(R.string.ai_task_live)).assertExists()
        compose.onNodeWithText(context.getString(android.R.string.cancel)).performClick()

        // 全局页故事地图设置入口可原地弹窗
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("整理档位与参数"))
        compose.onNodeWithText("整理档位与参数").performClick()
        compose.onNodeWithText("展开高级参数").assertExists()
        compose.onNodeWithText("完成").performClick()
        compose.onNodeWithText("展开高级参数").assertDoesNotExist()
    }
}
