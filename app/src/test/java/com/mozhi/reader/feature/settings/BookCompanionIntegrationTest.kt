package com.mozhi.reader.feature.settings

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertHasNoClickAction
import com.mozhi.reader.ai.embedding.BookEmbeddingProgress
import com.mozhi.reader.ai.embedding.EmbeddingIndexStage
import com.mozhi.reader.ai.knowledge.BookStoryCoverage
import com.mozhi.reader.core.database.entity.AiModelEntity
import com.mozhi.reader.core.database.entity.AiModelType
import com.mozhi.reader.core.database.entity.AiProviderEntity
import com.mozhi.reader.core.database.entity.AiProviderType
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.BookSourceType
import com.mozhi.reader.core.database.entity.ModelRole
import com.mozhi.reader.core.database.entity.PersonaEntity
import com.mozhi.reader.core.datastore.BookProactiveAnnotationLimits
import com.mozhi.reader.core.datastore.CompanionAutonomySettings
import com.mozhi.reader.core.datastore.ReaderSettings
import com.mozhi.reader.feature.bookdetail.BookCompanionEntry
import com.mozhi.reader.feature.reader.EmbeddingProgressCapsule
import com.mozhi.reader.feature.reader.readerPalette
import com.mozhi.reader.ui.theme.MoReadTheme
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BookCompanionIntegrationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun disabledEmbeddingDoesNotRenderQuickEnableCapsuleInChat() {
        var clicks = 0
        compose.setContent {
            MoReadTheme {
                EmbeddingProgressCapsule(
                    progress = BookEmbeddingProgress(bookId = 1, stage = EmbeddingIndexStage.DISABLED),
                    palette = readerPalette(ReaderSettings(), false),
                    onRetry = { clicks++ }
                )
            }
        }
        compose.onNodeWithText("启用").assertDoesNotExist()
        compose.onNodeWithText("可选向量索引未启用").assertDoesNotExist()
        assertEquals(0, clicks)
    }

    @Test fun bookDetailEntryReflectsVerifiedCoverageAndRemovedState() {
        var opens = 0
        val autonomy = CompanionAutonomySettings(
            annotationLimitsByBook = mapOf(7L to BookProactiveAnnotationLimits(activation = true))
        )
        compose.setContent {
            MoReadTheme {
                BookCompanionEntry(
                    autonomy = autonomy,
                    bookId = 7L,
                    storyCoverage = BookStoryCoverage(total = 10, complete = 4, partial = 1, availableAtCursor = 4, stale = 0),
                    removed = false,
                    onOpen = { opens++ }
                )
            }
        }
        compose.onNodeWithText("本书共读").assertExists()
        compose.onNodeWithText("前情 4/10 章 · 段评已开启").assertExists()
        compose.onNodeWithText("本书共读").performClick()
        assertEquals(1, opens)
    }

    @Test fun semanticSearchRequiresConfirmationToEnableAndAllowsDirectDisable() {
        val vm = mockk<BookCompanionViewModel>(relaxed = true)
        val book = BookEntity(
            id = 7, title = "空铃", author = "示例", coverPath = null, epubPath = "",
            sourceType = BookSourceType.TXT, importedAt = 1, totalChapters = 8
        )
        every { vm.book } returns MutableStateFlow(book)
        every { vm.working } returns MutableStateFlow(false)
        val progress = MutableStateFlow(BookEmbeddingProgress(bookId = 7, stage = EmbeddingIndexStage.DISABLED, totalChapters = 8))
        every { vm.embedding } returns progress
        compose.setContent {
            MoReadTheme { BookCompanionSearch(vm) }
        }
        compose.onNodeWithText("为本书开启向量模糊搜索").assertHasNoClickAction()
        compose.onNodeWithText("未配置 Embedding 模型，无需理会。", substring = true).assertExists()
        compose.runOnIdle { progress.value = progress.value.copy(modelName = "fixture") }
        compose.onNodeWithText("为本书开启向量模糊搜索").performClick()
        compose.onNodeWithText("开启向量模糊搜索？").assertExists()
        compose.onNodeWithText("取消").performClick()
        verify(exactly = 0) { vm.setEmbedding(true) }

        compose.onNodeWithText("为本书开启向量模糊搜索").performClick()
        compose.onNodeWithText("确认").performClick()
        verify(exactly = 1) { vm.setEmbedding(true) }
    }

    @Test fun bookCompanionStatusShowsRetryForAnyRetryableFailedJobAndQuickShowAnnotationsAction() {
        val vm = mockk<BookCompanionViewModel>(relaxed = true)
        val book = BookEntity(
            id = 7, title = "空铃", author = "示例", coverPath = null, epubPath = "",
            sourceType = BookSourceType.TXT, importedAt = 1, totalChapters = 8
        )
        every { vm.book } returns MutableStateFlow(book)
        every { vm.chapters } returns MutableStateFlow(emptyList())
        every { vm.coverage } returns MutableStateFlow(BookStoryCoverage(total = 8, complete = 2, availableAtCursor = 2))
        every { vm.latestJob } returns MutableStateFlow(null)
        every { vm.retryableFailedCount } returns MutableStateFlow(2)
        every { vm.message } returns MutableStateFlow(null)
        every { vm.working } returns MutableStateFlow(false)

        val provider = AiProviderEntity(
            id = 1,
            name = "示例服务",
            baseUrl = "https://example.invalid",
            apiKeyAlias = "test-alias",
            type = AiProviderType.CHAT,
            createdAt = 1L
        )
        val model = AiModelEntity(
            id = 10,
            providerId = 1,
            modelName = "test-model",
            type = AiModelType.CHAT,
            createdAt = 1L
        )
        val persona = PersonaEntity(id = 3, name = "知墨", personality = "", isRoleplay = false, createdAt = 1)
        val settings = SettingsUiState(
            isLoaded = true,
            providers = listOf(provider),
            models = listOf(model),
            assignments = mapOf(ModelRole.CHAT to 10L, ModelRole.CHEAP to 10L),
            personas = listOf(persona),
            showAiAnnotations = false,
            autonomy = CompanionAutonomySettings(
                annotationLimitsByBook = mapOf(7L to BookProactiveAnnotationLimits(activation = true))
            )
        )
        var enabledShow = 0
        compose.setContent {
            MoReadTheme {
                BookCompanionStatus(vm = vm, settings = settings, onEnableShowAiAnnotations = { enabledShow++ })
            }
        }
        compose.onNodeWithText("有 2 个失败段评任务；检查模型或网络后可恢复").assertExists()
        compose.onNodeWithText("恢复失败段评").performClick()
        verify(exactly = 1) { vm.retryAnnotations() }
        compose.onNodeWithText("开启阅读批注显示").performClick()
        assertEquals(1, enabledShow)
    }
}
