package com.mozhi.reader.feature.reader

import android.app.Application
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import com.mozhi.reader.ai.knowledge.*
import com.mozhi.reader.core.database.entity.ChapterEntity
import com.mozhi.reader.core.retrieval.ReadingScope
import com.mozhi.reader.ui.theme.MoReadTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w411dp-h891dp-mdpi")
class BookMapReviewControlsTest {
    @get:Rule val compose = createComposeRule()

    private val chapters = (0 until 16).map {
        ChapterEntity(id = it + 1L, bookId = 1, chapterIndex = it, title = "第 ${it + 1} 章", href = "", charCount = 200)
    }

    @Test fun bandsDialogShowsIntroCollapsesReadyBandsAndReportsProgressOrErrors() {
        val busy = mutableStateOf(false)
        val progress = mutableStateOf<String?>(null)
        val error = mutableStateOf<String?>(null)
        val expanded = mutableStateOf(emptySet<Pair<Int, Int>>())
        var requested: MapBandRequest? = null
        val band = StoryBand(8, 15, "sig", "这段阶段总结记录了两人离开灯塔后的所有关键变化。")
        compose.setContent {
            MoReadTheme {
                BookMapBandsDialog(
                    chapters = chapters,
                    bound = ReadingScope.upto(15, 200),
                    visibleBands = listOf(band to 200),
                    expandedBands = expanded.value,
                    busy = busy.value,
                    progressText = progress.value,
                    notice = null,
                    errorText = error.value,
                    available = true,
                    onToggleExpand = { range ->
                        expanded.value = if (range in expanded.value) expanded.value - range else expanded.value + range
                    },
                    onRequestBuild = { requested = it },
                    onDismiss = {}
                )
            }
        }
        compose.onNodeWithText("按每 8 / 64 / 512 章合并", substring = true).assertIsDisplayed()
        compose.onNodeWithText("第 1～8 章 · 8 章").assertIsDisplayed()
        compose.onNodeWithText("生成总结").performClick()
        assertEquals(MapBandRequest(0, 7, 200, false), requested)

        compose.onNodeWithText("重新生成").assertDoesNotExist()
        compose.onNodeWithText("展开").performClick()
        compose.onNodeWithText("重新生成").performClick()
        assertEquals(MapBandRequest(8, 15, 200, true), requested)

        compose.runOnIdle {
            busy.value = true
            progress.value = "正在总结第 1～8 章（1 / 1）…"
            error.value = "该范围内有 1 章尚未完整整理（如第 3 章），请先在「补齐前情」中补齐后再生成。"
        }
        compose.onNodeWithText("正在总结第 1～8 章（1 / 1）…").assertIsDisplayed()
        compose.onNodeWithText("尚未完整整理", substring = true).assertIsDisplayed()
    }

    @Test fun reportDialogRendersMarkdownAndAllowsRepairingModelSuggestedAndManualChapters() {
        val pickedExtra = mutableStateOf(emptySet<Int>())
        var repairOpened = 0
        val report = BookMapReport(
            revision = "rev",
            issues = emptyList(),
            reviewed = MapReviewAnswer(
                text = "**第 16 章**末句疑似未完，建议重生成。",
                through = 15,
                end = 200,
                suggestions = listOf(MapReviewSuggestion(15, "末句疑似未完"))
            )
        )
        compose.setContent {
            MoReadTheme {
                BookMapReportDialog(
                    chapters = chapters,
                    bound = ReadingScope.upto(15, 200),
                    report = report,
                    visible = emptyList(),
                    selection = emptySet(),
                    pickedExtra = pickedExtra.value,
                    answers = emptyList(),
                    question = "",
                    busy = false,
                    busyLabel = null,
                    available = true,
                    failure = false,
                    onQuestionChange = {},
                    onToggleIssue = { _, _ -> },
                    onToggleExtraChapter = { chapter, checked ->
                        pickedExtra.value = if (checked) pickedExtra.value + chapter else pickedExtra.value - chapter
                    },
                    onLocateChapter = null,
                    onOpenDeepCheck = {},
                    onSendQuestion = {},
                    onOpenRepair = { repairOpened++ },
                    onDismiss = {}
                )
            }
        }
        compose.onNodeWithText("本地检查未发现结构异常。").assertIsDisplayed()
        compose.onNodeWithText("**", substring = true).assertDoesNotExist()
        compose.onNodeWithText("第 16 章末句疑似未完", substring = true).assertIsDisplayed()
        compose.onNodeWithText("修复所选", substring = true).assertDoesNotExist()

        compose.onNodeWithText("第 16 章 · 末句疑似未完").performScrollTo().performClick()
        compose.onNodeWithText("修复所选（1 章）").assertIsDisplayed()

        compose.onNodeWithText("手动选择已读章节重生成").performScrollTo().performClick()
        compose.onNodeWithText("第 15 章").performScrollTo().performClick()
        assertEquals(setOf(14, 15), pickedExtra.value)
        compose.onNodeWithText("修复所选（2 章）").performClick()
        assertEquals(1, repairOpened)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun bothDialogsStayReachableOnNarrowScreenWithLargeFontScale() {
        val band = StoryBand(0, 7, "sig", "一段在窄屏大字号下也能正常折叠展示的阶段总结内容。")
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 1.5f)) {
                MoReadTheme {
                    BookMapBandsDialog(
                        chapters = chapters,
                        bound = ReadingScope.upto(15, 200),
                        visibleBands = listOf(band to 200),
                        expandedBands = emptySet(),
                        busy = false,
                        progressText = null,
                        notice = null,
                        errorText = null,
                        available = true,
                        onToggleExpand = {},
                        onRequestBuild = {},
                        onDismiss = {}
                    )
                }
            }
        }
        compose.onNodeWithText("分层总结").assertIsDisplayed()
        compose.onNodeWithText("生成总结").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("确定").assertIsDisplayed()
    }
}
