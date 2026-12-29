package com.mozhi.reader.feature.reader

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.mozhi.reader.ai.knowledge.*
import com.mozhi.reader.core.database.entity.*
import com.mozhi.reader.core.datastore.ReaderSettings
import com.mozhi.reader.core.datastore.ReaderTheme
import com.mozhi.reader.ui.components.NavigationSheet
import com.mozhi.reader.ui.theme.MoReadTheme
import com.mozhi.reader.ui.theme.*
import com.mozhi.reader.core.datastore.CustomReaderTheme
import androidx.compose.ui.graphics.toArgb
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderKnowledgeVisualTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var root: View
    private val book = BookEntity(id = 1, title = "雨夜里的灯塔", author = "示例作者", coverPath = null, epubPath = "", sourceType = BookSourceType.EPUB,
        importedAt = 1, totalChapters = 40, lastReadChapterIndex = 39, lastReadCharOffset = 80, maxReachedChapterIndex = 39, maxReachedCharOffset = 80)
    private val chapters = (0 until 40).map { index ->
        val title = listOf("第一章 灯亮之前", "第二章 雨中来客", "第三章 一封迟到的信", "第四章 海风又起").getOrNull(index) ?: "第 ${index + 1} 章 海岸旅途"
        ChapterEntity(id = index + 1L, bookId = 1, chapterIndex = index, title = title, href = "", charCount = 240)
    }
    private val bookmarks = chapters.map { chapter ->
        BookmarkEntity(id = chapter.id, bookId = 1, locatorJson = "{}", chapterIndex = chapter.chapterIndex,
            label = chapter.title, excerpt = "海风拂过灯塔，小满沿着海岸寻找寄信人的下落。", createdAt = 1)
    }
    private val fact = KnowledgeFact("小满送来了信，两人约好天亮出发。", "小满把信放在桌上，两人约定天亮后出发。", 20, 20 + "小满把信放在桌上，两人约定天亮后出发。".length)
    private val people = listOf(
        KnowledgeCharacter("林舟", listOf(KnowledgeFact("独自守着灯塔，在雨夜等来了小满。", "林舟在灯塔等候。", 0, 8), fact)),
        KnowledgeCharacter("小满", listOf(KnowledgeFact("送信的来客，约好和林舟一同出发。", "小满带来一封信。", 10, 18))))
    private val content = ChapterKnowledge(listOf(fact), outline = "雨夜里，林舟仍独自守着灯塔，小满带着一封迟来的信登门。信的到来打断了他的等待，也让两人有了下一步的打算。\n\n小满把信放在桌上，两人约定等天亮后出发，沿着海岸寻找寄信人的下落。这个雨夜的相遇，由此成为一段旅途的起点。")
    private val row = ChapterKnowledgeEntity(1, 1, "a".repeat(64), 240, "b".repeat(64), "model-key", "示例模型", 2, "{}", 1)
    private val personEntry = BookCharacterGuideEntity(1, "generation", "a".repeat(64), "model-key", "示例模型", 1, "{}", 1)
    private val guide = BookCharactersCodec.fromChapters(listOf(1 to people), 40, 9600)
    private val state = KnowledgeUiState(bookId = 1, snapshot = KnowledgeSnapshot(book, listOf(VisibleChapterKnowledge(row, content))), loading = false,
        characters = BookCharactersSnapshot(VisibleBookCharacters(personEntry, guide)))

    private fun show(tab: Int = 1, dark: Boolean = false, input: () -> KnowledgeUiState = { state },
        actions: ReaderKnowledgeActions = ReaderKnowledgeActions(), onDismiss: () -> Unit = {},
        appearance: com.mozhi.reader.ui.theme.AppearanceSettings = com.mozhi.reader.ui.theme.AppearanceSettings(),
        appearanceState: () -> AppearanceSettings = { appearance }, paper: ReaderSettings? = null) {
        compose.setContent {
            MoReadTheme(appearanceState()) {
                com.mozhi.reader.ui.theme.ReaderAppearanceScope {
                val palette = readerControlsPalette(readerPalette(paper ?: if (dark) ReaderSettings(theme = ReaderTheme.DARK) else ReaderSettings(), dark))
                Box(Modifier.fillMaxSize().background(palette.background)) {
                    NavigationSheet(onDismiss, palette.glassStrong, palette.onBackground, palette.scrim,
                        expandedEdge = com.mozhi.reader.ui.components.NavigationSheetEdge.START) {
                        val view = LocalView.current
                        SideEffect { root = view.rootView }
                        ReaderKnowledgePages(input(), chapters, emptyList(), 1, palette, { _, _ -> }, onDismiss, actions, tab,
                            bookmarks = bookmarks)
                    }
                }
                }
            }
        }
    }

    @Test fun reidentificationExplainsConversionAndRestoresBothChoicesWhenDisabled() {
        val conversion = mutableStateOf(true)
        var opened = false
        val model = io.mockk.mockk<ReaderViewModel>(relaxed = true)
        compose.setContent {
            MoReadTheme {
                ReidentifyChaptersSheet(readerControlsPalette(readerPalette(ReaderSettings(), false)),
                    model, txt = true, conversionActive = conversion.value, onSaving = {}, onOpenLayout = { opened = true }, onDone = {})
            }
        }
        compose.onNodeWithText("请先到「排版」关闭转换", substring = true).assertExists()
        compose.onNodeWithText("打开排版设置").performClick()
        compose.runOnIdle { assertTrue(opened) }
        compose.onNodeWithText("本地识别").assertDoesNotExist()
        compose.onNodeWithText("AI 识别章节").assertDoesNotExist()
        compose.runOnIdle { conversion.value = false }
        compose.onNodeWithText("请先到「排版」关闭转换", substring = true).assertDoesNotExist()
        compose.onNodeWithText("本地识别").assertIsEnabled()
        compose.onNodeWithText("AI 识别章节").assertIsEnabled()
    }

    @Test fun aFailedLocalCheckCanRetryWithoutLosingScopeOrStartingAModelCall() {
        var checks = 0
        var starts = 0
        compose.setContent {
            MoReadTheme { BookMapPanel(book, chapters, null, "", false, true, "", pause = {},
                prepare = {
                    if (++checks == 1) error("synthetic unavailable source")
                    BookMapConsent(book, chapters, "revision", routes = listOf("逐章" to "synthetic-map"))
                },
                start = { _,_,_ -> starts++ }) }
        }
        compose.onNodeWithText("补齐前情").performClick()
        compose.onNodeWithText("预处理整本").performClick()
        compose.onNodeWithText("重新检查").performClick()
        compose.onNodeWithText("预处理整本").assertIsSelected()
        compose.onNodeWithText("全选缺章").assertExists()
        compose.runOnIdle { assertEquals(2,checks); assertEquals(0,starts) }
    }

    @Test fun mapReadScopeUsesLivePositionRatherThanFurthestChapter() {
        val source = book.copy(lastReadChapterIndex=1,lastReadCharOffset=25)
        var started:Triple<Boolean,Int,Int>?=null
        compose.setContent {
            MoReadTheme { BookMapPanel(source,chapters,null,"",false,true,"",pause={},
                prepare={BookMapConsent(source,chapters,"revision")},
                start={selection,_,_->started=Triple(selection.whole,selection.last,selection.end)}) }
        }
        compose.onNodeWithText("前情整理").assertExists()
        compose.onNodeWithText("补齐前情").performClick()
        compose.onNodeWithText("本次读取范围：截至第 2 章前 25 字（当前阅读位置）。").assertExists()
        compose.onNodeWithText("补齐 0 章").assertIsNotEnabled()
        compose.onNodeWithText("已选 0 章").assertExists()
        compose.onNodeWithText("全选缺章").performClick()
        compose.onNodeWithText("已选 2 章").assertExists()
        compose.onNodeWithText("补齐 2 章").performClick()
        assertEquals(Triple(false,1,25),started)
    }

    @Test fun mapCardShowsCoverageProgressAndOpensPreparationSettings() {
        var opened = 0
        compose.setContent {
            MoReadTheme {
                BookMapControls(book, chapters, coverage = BookStoryCoverage(total = 40, complete = 12, availableAtCursor = 8),
                    mapSettingsSummary = "随读 · 均衡", onOpenMapSettings = { opened++ })
            }
        }
        compose.onNodeWithText("已完整整理 12 / 40 章").assertIsDisplayed()
        compose.onNodeWithTag("book-map-progress").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(0.3f, 0f..1f))
        )
        compose.onNodeWithText("整理设置 · 随读 · 均衡").performClick()
        compose.runOnIdle { assertEquals(1, opened) }
        compose.onNodeWithText("当前已解锁 8 章前情").assertDoesNotExist()
        compose.onNodeWithText("查看用量").performClick()
        compose.onNodeWithText("当前已解锁 8 章前情").assertIsDisplayed()
    }

    @Test fun cluesOverviewDeduplicatesAndDropsLockedInterpretationsOnRewind() {
        val safeFact = KnowledgeFact("铜钥匙", "桌底藏了一把铜钥匙。", 20, 30)
        val safe = StoryMention("铜钥匙", StoryMentionKind.FORESHADOW, safeFact)
        val reveal = KnowledgeFact("守塔人的身份", "守塔人原来是失踪的船长。", 30, 42)
        val locked = StoryMention("守塔人", StoryMentionKind.IDENTITY, reveal)
        val futureFact = KnowledgeFact("海图", "海图背面写着返航暗号。", 40, 51)
        val future = StoryMention("海图", StoryMentionKind.CALLBACK, futureFact)
        val source = mutableStateOf(book.copy(lastReadChapterIndex = 5, lastReadCharOffset = 100))
        val rows = listOf(
            VisibleChapterKnowledge(row, content.copy(mentions = listOf(safe, safe))),
            VisibleChapterKnowledge(row.copy(chapterIndex = 2),
                content.copy(batchEnd = 5, batchOffset = 100, mentions = listOf(locked))),
            VisibleChapterKnowledge(row.copy(chapterIndex = 9), content.copy(mentions = listOf(future)))
        )
        var located: Pair<Int, KnowledgeFact>? = null
        show(input = { state.copy(snapshot = KnowledgeSnapshot(source.value, rows)) },
            actions = ReaderKnowledgeActions(locate = { entry, evidence -> located = entry.chapterIndex to evidence }))

        compose.onNodeWithText("线索 · 2").performClick()
        compose.onNodeWithText("线索与出处").assertIsDisplayed()
        compose.onAllNodesWithText(safeFact.quote).assertCountEquals(1)
        compose.onNodeWithText(futureFact.quote).assertDoesNotExist()
        compose.runOnIdle { source.value = source.value.copy(lastReadChapterIndex = 2, lastReadCharOffset = 240) }
        compose.onNodeWithText(reveal.quote).assertDoesNotExist()
        compose.onNodeWithText("身份确认").performClick()
        compose.onNodeWithText("当前已读范围内没有这类线索。").assertIsDisplayed()
        compose.onNodeWithText("待解线索").performClick()
        compose.onNodeWithText("已核验范围内最早出现 · 第 2 章").assertExists()
        compose.onNodeWithTag("story-mentions-list").performScrollToNode(hasText("定位原文"))
        compose.onNodeWithText("定位原文").performClick()
        compose.runOnIdle { assertEquals(1 to safeFact, located) }
        compose.onNodeWithText("线索与出处").assertDoesNotExist()
        compose.onNodeWithText("线索 · 1").assertExists()
    }

    @Test fun storyMapPanelDefaultsToReadOnlyThenConfirmsWholeBookOrPausesWithoutTouchingProgress() {
        var started:Triple<Boolean,Int,Int>?=null
        var chosenRevision:String?=null
        var currentRevision="first-shown"
        var pauses=0
        val active=mutableStateOf(false)
        val source=book.copy(maxReachedChapterIndex=1,maxReachedCharOffset=25)
        compose.setContent {
            MoReadTheme { BookMapPanel(source,chapters,readerControlsPalette(readerPalette(ReaderSettings(),false)),
                if(active.value) "正在整理 · 2 / 40 章" else "陪读前情与原文索引",active.value,true,"",
                pause={pauses++; active.value=false},prepare={BookMapConsent(source,chapters,currentRevision)},
                start={selection,_,_->started=Triple(selection.whole,selection.last,selection.end);chosenRevision=selection.revision;active.value=true}) }
        }
        compose.onNodeWithText("补齐前情").performClick()
        compose.onNodeWithText("只整理已读").assertIsSelected()
        compose.onNodeWithText("取消").performClick()
        assertNull(started)
        compose.onNodeWithText("补齐前情").performClick()
        compose.onNodeWithText("预处理整本").performClick()
        compose.onNodeWithText("全选缺章").performClick()
        compose.onNodeWithText("包含未读正文",substring=true).assertExists()
        compose.onNodeWithText("模型请求",substring=true).assertExists()
        compose.runOnIdle { currentRevision="changed-while-dialog-open" }
        compose.onNodeWithText("补齐 40 章").performClick()
        assertEquals(Triple(true,39,Int.MAX_VALUE),started)
        assertEquals("first-shown",chosenRevision)
        compose.onNodeWithText("正在整理 · 2 / 40 章").assertExists()
        compose.onNodeWithText("暂停").performClick()
        assertEquals(1,pauses)
        compose.onNodeWithText("补齐前情").performClick()
        compose.onNodeWithText("全选缺章").performClick()
        compose.onNodeWithText("补齐 2 章").performClick()
        assertEquals(Triple(false,1,25),started)
        assertEquals("changed-while-dialog-open",chosenRevision)
    }

    @Test fun storyMapEstimateExcludesVerifiedCachedChaptersAndTocChipOpensUnifiedCompanion() {
        val estimate = estimateBookMapWork(chapters.take(4), whole = true, last = 3, end = Int.MAX_VALUE, cachedCompleteChapters = setOf(0, 1))
        assertEquals(4, estimate.totalItems)
        assertEquals(2, estimate.cachedItems)
        assertEquals(2, estimate.pendingItems)
        assertEquals(480L, estimate.pendingChars)

        var opened = 0
        show(tab = 0, actions = ReaderKnowledgeActions(openBookCompanion = { opened++ }))
        compose.onNodeWithTag("toc-book-companion").performClick()
        assertEquals(1, opened)
    }
    @Test fun rewindingExplainsTheLockWithoutShowingTheLaterRecap() {
        val rewound = book.copy(lastReadChapterIndex = 1, lastReadCharOffset = 30)
        show(input = { state.copy(snapshot = state.snapshot.copy(book = rewound)) })
        compose.onNodeWithText("已有更靠后的大纲，读到原位置就会解锁。").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(content.outline).assertDoesNotExist()
        compose.onNodeWithText("手写前情").assertIsNotEnabled()
        compose.onNodeWithText("生成当前章").assertIsNotEnabled()
    }

    @Test fun firstReadShowsHiddenPreparedRecapLockWithoutItsContent() {
        val firstRead = book.copy(lastReadChapterIndex=1,lastReadCharOffset=30,
            maxReachedChapterIndex=1,maxReachedCharOffset=30)
        show(input={ state.copy(snapshot=KnowledgeSnapshot(firstRead,
            recapBoundaries=mapOf(1 to RecapBoundary(240)))) })
        compose.onNodeWithText("已有更靠后的大纲，读到原位置就会解锁。").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(content.outline).assertDoesNotExist()
        compose.onNodeWithText("手写前情").assertIsNotEnabled()
        compose.onNodeWithText("生成当前章").assertIsNotEnabled()
    }

    @Test fun collapsedChapterShowsShortPreviewButExpandedPageKeepsFullOutline() {
        val brief = "雨夜来信，天亮后出发。"
        val snapshot = KnowledgeSnapshot(book,listOf(VisibleChapterKnowledge(row,content.copy(brief = brief))))
        show(input = { state.copy(snapshot = snapshot) })
        compose.onNodeWithText("简要回顾").assertExists()
        compose.onNodeWithText(brief).assertExists()
        compose.onNodeWithText("详细大纲").assertExists()
        compose.onNodeWithText(content.outline).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText(chapters[1].title) and hasContentDescription("收起章节大纲")).performScrollTo().performClick()
        compose.onNodeWithText(brief).assertExists()
        compose.onNodeWithText(content.outline).assertDoesNotExist()
        compose.onNode(hasText(chapters[1].title) and hasContentDescription("展开章节大纲")).performClick()
        compose.onNodeWithText(content.outline).assertExists()
    }

    @Test fun savedOutlineUsesConnectedProseAndEvidenceOpensOnlyOnDemand() {
        var generated = 0
        var located = 0
        val edited = VisibleChapterKnowledge(row, content.copy(userEdited = true))
        show(input = { state.copy(snapshot = KnowledgeSnapshot(book, listOf(edited))) },
            actions = ReaderKnowledgeActions(preview = { generated++ }, locate = { _, _ -> located++ }))
        compose.onNodeWithText(content.outline).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(fact.text).assertDoesNotExist()
        capture("chapter-outline.png")
        compose.onNodeWithText("原文依据 · 1 处").performScrollTo().performClick()
        compose.onNodeWithText(fact.text).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("核对原文").performScrollTo().performClick()
        assertEquals(1, located)
        compose.onNode(hasText(chapters[1].title) and hasContentDescription("收起章节大纲")).performScrollTo().performClick()
        compose.onNodeWithText(content.outline).assertDoesNotExist()
        capture("chapter-outline-folded.png")
        compose.onNode(hasText(chapters[1].title) and hasContentDescription("展开章节大纲")).performClick()
        compose.onNodeWithText(content.outline).assertExists()
        assertEquals(0, generated)
        compose.onNodeWithText("已手改").assertExists()
        compose.onNodeWithText("重新生成").performScrollTo().performClick()
        assertEquals(0, generated)
        compose.onNodeWithText("确认").performClick()
        assertEquals(1, generated)
    }

    @Test fun directoryChangesToRoseDespiteSavedOrangeReaderTheme() {
        val appearance = mutableStateOf(AppearanceSettings(themeMode = ThemeMode.LIGHT, accent = AccentPreset.AMBER))
        val custom = CustomReaderTheme(1, "旧橙色纸色", 0xFFFAF3E6.toInt(), 0xFF32302A.toInt(), AccentPreset.AMBER.light.toArgb())
        show(tab = 0, appearanceState = { appearance.value }, paper = ReaderSettings(customThemes = listOf(custom), activeCustomThemeId = 1))
        val before = top("navigation-viewport")
        compose.onNodeWithTag("contents-list").performScrollToIndex(20)
        val anchor = scroll("contents-list")
        compose.runOnIdle { appearance.value = AppearanceSettings(themeMode = ThemeMode.LIGHT, colorScheme = ColorSchemePreset.ROSE_DUST) }
        assertEquals(before, top("navigation-viewport"), 1f)
        assertEquals(anchor, scroll("contents-list"), .001f)
        capture("navigation-contents-rose.png", MoReadSchemes.side(ColorSchemePreset.ROSE_DUST, false).colors.primary.toArgb())
    }

    @Test fun wholeBookCharactersUseCompactCardsAndOpenAProfilePageInDarkTheme() {
        show(tab = 2, dark = true)
        compose.onNodeWithText("林舟", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("小满", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(fact.text).assertDoesNotExist()
        compose.onNodeWithText("更新全书人物").assertDoesNotExist()
        capture("chapter-characters-dark.png")
        compose.onNodeWithTag("person-林舟").performClick()
        compose.onNodeWithTag("dossier-list").assertIsDisplayed()
        compose.onNodeWithText(fact.text).performScrollTo().assertIsDisplayed()
        capture("chapter-character-legacy-dossier-dark.png")
        compose.onNodeWithContentDescription("返回人物列表").performClick()
        compose.onNodeWithTag("characters-list").assertIsDisplayed()
        compose.onNodeWithText("提取", substring = false).performClick()
        compose.onNodeWithText("更新全书人物").assertIsDisplayed()
        compose.onNodeWithContentDescription("书籍资料说明").performClick()
        compose.onNodeWithText("包括还没读到的章节", substring = true).assertIsDisplayed()
    }

    /** 新档案：头像、主次、一句话、小传、性格、经历时间线、关系（双向合并）与台词，各条都能跳回原文。 */
    @Test fun profilesShowStructuredDossiersRelationsAndAGraph() {
        val anchor = { start: Int -> SourceAnchor(1, start, start + 6) }
        val lin = BookCharacter("林舟", emptyList(), role = CharacterRole.PROTAGONIST, mentions = 320, dossier = CharacterDossier(
            tagline = "雨夜里独守灯塔的少年", bio = "林舟自幼随祖父守着海边的灯塔。祖父去世后，他独自留下，每晚按时点灯，等一封迟迟未到的信。小满带来那封信后，他决定离开灯塔，沿海岸寻找寄信人。",
            gender = "男", age = "十七岁", identity = "灯塔守望人", appearance = "瘦高，常穿一件旧呢外套",
            arc = "从固守一隅到主动出发",
            personality = listOf(DossierTrait("执着", "风雨夜也按时点灯", anchor(0)), DossierTrait("嘴硬心软", "嘴上赶小满走，却给她留了热汤", anchor(20))),
            experiences = listOf(DossierEvent("独自守着灯塔，在雨夜等来了小满。", 0, anchor(0)), DossierEvent("和小满约好天亮出发。", 1, anchor(20)),
                DossierEvent("在海岸小镇找到寄信人的旧居。", 3, anchor(40))),
            relationships = listOf(DossierRelation("小满", "同伴", "一起踏上寻信之旅", anchor(20)), DossierRelation("林伯", "祖父", "把守灯的规矩传给了他", anchor(0))),
            quotes = listOf(DossierQuote("灯不能灭。", anchor(0)))))
        val man = BookCharacter("小满", emptyList(), role = CharacterRole.MAJOR, mentions = 120, dossier = CharacterDossier(
            tagline = "送来迟到之信的姑娘", identity = "信使", personality = listOf(DossierTrait("爽朗")),
            relationships = listOf(DossierRelation("林舟", "旅伴"))))
        val bo = BookCharacter("林伯", emptyList(), role = CharacterRole.SUPPORTING, mentions = 12, dossier = CharacterDossier(tagline = "已故的老守灯人"))
        val profiles = guide.copy(characters = listOf(lin, man, bo), mode = BookCharacterGuide.MODE_QUICK)
        val located = mutableListOf<SourceAnchor>()
        show(tab = 2, input = { state.copy(characters = BookCharactersSnapshot(VisibleBookCharacters(personEntry, profiles))) },
            actions = ReaderKnowledgeActions(locateAnchor = { _, anchor -> located += anchor }))
        compose.onNodeWithText("主角 · 1").assertIsDisplayed()
        compose.onNodeWithText("雨夜里独守灯塔的少年").assertIsDisplayed()
        capture("characters-roster.png")
        compose.onNodeWithTag("person-林舟").performClick()
        compose.onNodeWithText("人物小传").assertIsDisplayed()
        capture("character-dossier.png")
        compose.onNodeWithText("执着").performScrollTo().performClick()
        assertEquals(anchor(0), located.last())
        compose.onNodeWithTag("dossier-list").performScrollToKey("timeline")
        compose.onNodeWithText("在海岸小镇找到寄信人的旧居。").performScrollTo().performClick()
        assertEquals(anchor(40), located.last())
        // 小满的档案说林舟是「旅伴」，在林舟的档案里合并成同一条关系。
        compose.onNodeWithTag("dossier-list").performScrollToKey("relations")
        compose.onNodeWithText("对方眼中：旅伴", substring = true).performScrollTo().assertIsDisplayed()
        capture("character-dossier-relations.png")
        compose.onNodeWithTag("dossier-list").performScrollToKey("quotes")
        compose.onNodeWithText("灯不能灭。").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("dossier-list").performScrollToKey("relations")
        compose.onNodeWithTag("relation-林舟-小满").performScrollTo().performClick()
        compose.onNodeWithTag("dossier-小满").assertIsDisplayed()
        compose.onNodeWithContentDescription("返回人物列表").performClick()
        compose.onNodeWithContentDescription("查看人物关系图").performClick()
        compose.onNodeWithTag("characters-graph").assertIsDisplayed()
        capture("characters-graph.png")
    }

    @Test fun charactersOwnMostOfViewportAndManualEditingSearchKeepTheListAnchor() {
        val many = guide.copy(characters = (0 until 40).map { BookCharacter("人物$it", guide.characters.first().evidence) })
        val live = mutableStateOf(state.copy(characters = BookCharactersSnapshot(VisibleBookCharacters(personEntry, many))))
        var created: BookCharacter? = null
        val actions = ReaderKnowledgeActions(saveCharacter = { identity, name, description ->
            val next = BookCharactersCodec.edit(live.value.characters.saved!!.guide, identity, name, description)
            created = next.characters.first { it.name == name }
            live.value = live.value.copy(characters = BookCharactersSnapshot(VisibleBookCharacters(personEntry, next)))
        })
        show(tab = 2, input = { live.value }, actions = actions)
        val viewport = compose.onNodeWithTag("navigation-viewport").fetchSemanticsNode().boundsInRoot
        val list = compose.onNodeWithTag("characters-list").fetchSemanticsNode().boundsInRoot
        assertTrue("人物内容应占据弹层大部分高度", list.height > viewport.height * .60f)
        compose.onNodeWithTag("characters-list").performScrollToIndex(12)
        val anchor = scroll("characters-list")
        compose.onNodeWithContentDescription("人物12的人物操作").performClick()
        compose.onNodeWithText("编辑人物").performClick()
        compose.onNodeWithTag("character-description").performTextReplacement("守望灯塔的人，手动修订")
        compose.onNodeWithText("保存人物").performClick()
        assertEquals("守望灯塔的人，手动修订", created?.manualDescription)
        assertEquals(anchor, scroll("characters-list"), .001f)
        compose.onNodeWithContentDescription("新增人物").performClick()
        compose.onNodeWithTag("character-name").performTextInput("渡船人")
        compose.onNodeWithTag("character-description").performTextInput("在码头接应")
        compose.onNodeWithText("保存人物").performClick()
        assertEquals("渡船人", created?.name)
        assertEquals(anchor, scroll("characters-list"), .001f)
        compose.onNodeWithContentDescription("查找书中人物").performClick()
        compose.onNodeWithTag("character-search").performTextInput("渡船人")
        compose.onNodeWithText("查找", substring = false).performClick()
        compose.onNodeWithText("渡船人", substring = false).assertIsDisplayed()
        compose.onNodeWithText("在码头接应").assertIsDisplayed()
        assertEquals(viewport.bottom, compose.onNodeWithTag("navigation-viewport").fetchSemanticsNode().boundsInRoot.bottom, .5f)
        capture("characters-manual-search.png")
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi") fun emptyStateHasClearManualEntryOnSmallScreens() {
        var generated = 0
        val snapshot = KnowledgeSnapshot(book, readingScope = com.mozhi.reader.core.retrieval.LiveReadingCursor.scope(book))
        show(input = { state.copy(snapshot = snapshot) },
            actions = ReaderKnowledgeActions(preview = { generated++ }, loadRecap = { snapshot }))
        compose.onNodeWithText("生成当前章").assertIsDisplayed().performClick()
        assertEquals(1, generated)
        compose.onNode(hasText(chapters[0].title) and hasContentDescription("展开章节大纲")).assertIsDisplayed()
        capture("chapter-outline-small.png")
        compose.onNodeWithText("Markdown 预览 / 导出").performClick()
        compose.onNodeWithText("当前阅读位置还没有可用前情。", substring = true).assertIsDisplayed()
        compose.onNodeWithText("复制 Markdown").assertIsDisplayed()
        compose.onNodeWithText("保存为文件").assertIsDisplayed()
        compose.onNodeWithText("分享").assertIsDisplayed()
    }

    @Test fun anotherChapterCanBeGeneratedWhileTheCurrentChapterIsRunning() {
        var selected = -1
        var cancelled = -1
        show(input = { state.copy(tasks = mapOf(1 to KnowledgeTaskState(active = true, progress = "生成中 1 / 2"))) },
            actions = ReaderKnowledgeActions(preview = { selected = it }, cancel = { cancelled = it }))
        compose.onNode(hasText(chapters[0].title) and hasContentDescription("展开章节大纲")).performClick()
        compose.onNodeWithText("生成概括").performScrollTo().assertIsEnabled().performClick()
        assertEquals(0, selected)
        compose.onNodeWithText("停止本章").performScrollTo().performClick()
        assertEquals(1, cancelled)
    }

    @Test fun navigationSurfaceReachesTheWindowBottomOnEveryTab() {
        show(tab = 0)
        listOf("目录", "大纲", "人物", "书签").forEach { tab ->
            selectTab(tab)
            // Read the placed child: the modal's outer modifier precedes Material's anchor offset.
            val bounds = compose.onNodeWithTag("navigation-viewport").fetchSemanticsNode().boundsInRoot
            assertEquals("$tab 的弹层底部必须贴住窗口底部，不得留下按比例缩小的空带", root.height.toFloat(), bounds.bottom, 1f)
            if (tab == "目录") capture("navigation-contents-bottom.png")
            if (tab == "书签") capture("navigation-bookmarks-bottom.png")
        }
        capture("navigation-sheet-bottom.png")
    }

    @Test fun realSheetStaysStillDuringRepeatedBoundarySwipesOnAllFourPages() {
        var dismissed = 0
        val many = state.copy(characters = BookCharactersSnapshot(VisibleBookCharacters(personEntry,
            guide.copy(characters = (0 until 40).map { BookCharacter("人物$it", guide.characters.first().evidence) }))))
        show(input = { many }, onDismiss = { dismissed++ })
        val sheetTop = top("navigation-viewport")
        val tabsTop = top("knowledge-tabs")
        listOf("大纲" to "outline-list", "人物" to "characters-list", "目录" to "contents-list",
            "书签" to "bookmarks-list").forEach { (tab, list) ->
            selectTab(tab)
            val target = compose.onNodeWithTag(list)
            target.performScrollToIndex(0)
            assertBoundaryDuringDrag(target, 42f, sheetTop, tabsTop)
            repeat(3) { target.performTouchInput { swipeDown(durationMillis = 160) } }
            assertEquals(sheetTop, top("navigation-viewport"), 0.5f)
            assertEquals(tabsTop, top("knowledge-tabs"), 0.5f)
            target.performScrollToIndex(39)
            assertBoundaryDuringDrag(target, -42f, sheetTop, tabsTop)
            repeat(3) { target.performTouchInput { swipeUp(durationMillis = 120) } }
            assertEquals(sheetTop, top("navigation-viewport"), 0.5f)
            assertEquals(tabsTop, top("knowledge-tabs"), 0.5f)
            target.performTouchInput { swipeDown(durationMillis = 240) }
            target.performTouchInput { swipeUp(durationMillis = 240) }
            assertEquals(sheetTop, top("navigation-viewport"), 0.5f)
        }
        assertEquals(0, dismissed)
        compose.onNodeWithContentDescription("关闭目录与资料").performClick()
        assertEquals(1, dismissed)
    }

    @Test fun tabScrollAnchorsSurviveSwitchingAndBackgroundProgressUpdates() {
        val live = mutableStateOf(state.copy(characters = BookCharactersSnapshot(VisibleBookCharacters(personEntry,
            guide.copy(characters = (0 until 40).map { BookCharacter("人物$it", guide.characters.first().evidence) })))))
        show(input = { live.value })
        compose.onNodeWithTag("outline-list").performScrollToIndex(12)
        val outlinePosition = scroll("outline-list")
        val header = top("knowledge-tabs")
        compose.runOnIdle {
            live.value = live.value.copy(tasks = mapOf(0 to KnowledgeTaskState(active = true, progress = "生成中 2 / 3")),
                characterTask = KnowledgeTaskState(active = true, progress = "已扫描 9 / 40 章"))
        }
        assertEquals(outlinePosition, scroll("outline-list"), 0.001f)
        selectTab("人物")
        compose.onNodeWithTag("characters-list").performScrollToIndex(10)
        val peoplePosition = scroll("characters-list")
        compose.runOnIdle { live.value = live.value.copy(characterTask = KnowledgeTaskState(active = true, progress = "已扫描 10 / 40 章")) }
        assertEquals(peoplePosition, scroll("characters-list"), 0.001f)
        selectTab("目录")
        compose.onNodeWithTag("contents-list").performScrollToIndex(20)
        val contentsPosition = scroll("contents-list")
        selectTab("书签")
        compose.onNodeWithTag("bookmarks-list").performScrollToIndex(10)
        val bookmarksPosition = scroll("bookmarks-list")
        compose.runOnIdle { live.value = live.value.copy(characterTask = KnowledgeTaskState(active = true, progress = "已扫描 11 / 40 章")) }
        assertEquals(bookmarksPosition, scroll("bookmarks-list"), 0.001f)
        selectTab("大纲")
        assertEquals(outlinePosition, scroll("outline-list"), 0.001f)
        selectTab("人物")
        assertEquals(peoplePosition, scroll("characters-list"), 0.001f)
        selectTab("目录")
        assertEquals(contentsPosition, scroll("contents-list"), 0.001f)
        selectTab("书签")
        assertEquals(bookmarksPosition, scroll("bookmarks-list"), 0.001f)
        assertEquals(header, top("knowledge-tabs"), 0.5f)
        capture("navigation-sheet-scroll.png")
    }

    @Test fun expressiveFlatApplicationKeepsReaderSheetEdgesAndAnchorsStable() {
        val live = mutableStateOf(state.copy(characters = BookCharactersSnapshot(VisibleBookCharacters(personEntry,
            guide.copy(characters = (0 until 40).map { BookCharacter("人物$it", guide.characters.first().evidence) })))))
        show(input = { live.value }, appearance = com.mozhi.reader.ui.theme.AppearanceSettings(
            colorScheme = com.mozhi.reader.ui.theme.ColorSchemePreset.HAZE_BLUE,
            surfaceStyle = com.mozhi.reader.ui.theme.SurfaceStyle.FLAT,
            shapeStyle = com.mozhi.reader.ui.theme.ShapeStyle.EXPRESSIVE))
        val sheetTop = top("navigation-viewport")
        val tabsTop = top("knowledge-tabs")
        listOf("大纲" to "outline-list", "人物" to "characters-list", "目录" to "contents-list",
            "书签" to "bookmarks-list").forEach { (tab, list) ->
            selectTab(tab)
            val target = compose.onNodeWithTag(list)
            target.performScrollToIndex(0)
            repeat(2) { target.performTouchInput { swipeDown(durationMillis = 120) } }
            target.performScrollToIndex(39)
            repeat(2) { target.performTouchInput { swipeUp(durationMillis = 120) } }
            target.performScrollToIndex(12)
            val anchor = scroll(list)
            compose.runOnIdle {
                live.value = live.value.copy(tasks = mapOf(0 to KnowledgeTaskState(active = true, progress = "生成中 2 / 3")))
            }
            assertEquals(anchor, scroll(list), 0.001f)
            assertEquals(sheetTop, top("navigation-viewport"), 0.5f)
            assertEquals(tabsTop, top("knowledge-tabs"), 0.5f)
            assertEquals(root.height.toFloat(), compose.onNodeWithTag("navigation-viewport").fetchSemanticsNode().boundsInRoot.bottom, 1f)
        }
        capture("navigation-sheet-with-app-theme.png")
    }

    @Test fun richProfilesKeepRealSheetAnchorsStableAndAliasSearchLocatesEvidence() {
        val evidence = CharacterEvidence(1, fact)
        val rich = guide.copy(characters = (0 until 40).map { index -> BookCharacter("人物$index", listOf(evidence),
            attributes = listOf(BookCharacterAttribute(CharacterAttributeKind.ALIAS, "别名$index", evidence),
                BookCharacterAttribute(CharacterAttributeKind.AGE, "十八岁", evidence),
                BookCharacterAttribute(CharacterAttributeKind.GENDER, "男", evidence)),
            relationships = listOf(BookCharacterRelationship("同伴$index", "朋友", evidence))) })
        val live = mutableStateOf(state.copy(characters = BookCharactersSnapshot(VisibleBookCharacters(personEntry, rich))))
        var located = 0
        show(tab = 2, input = { live.value }, actions = ReaderKnowledgeActions(locateCharacter = { _, _ -> located++ }))
        val sheet = top("navigation-viewport")
        val tabs = top("knowledge-tabs")
        val list = compose.onNodeWithTag("characters-list")
        list.performScrollToIndex(0)
        compose.onNodeWithTag("person-人物0").performClick()
        compose.onNodeWithTag("relation-人物0-同伴0").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, located)
        capture("characters-rich-relations.png")
        compose.onNodeWithContentDescription("返回人物列表").performClick()
        repeat(2) { list.performTouchInput { swipeDown(durationMillis = 120) } }
        list.performScrollToIndex(39)
        repeat(2) { list.performTouchInput { swipeUp(durationMillis = 100) } }
        list.performScrollToIndex(12)
        val anchor = scroll("characters-list")
        compose.runOnIdle { live.value = live.value.copy(characterTask = KnowledgeTaskState(active = true, progress = "扫描 20 / 40")) }
        assertEquals(anchor, scroll("characters-list"), .001f)
        selectTab("目录"); selectTab("人物")
        assertEquals(anchor, scroll("characters-list"), .001f)
        assertEquals(sheet, top("navigation-viewport"), .5f)
        assertEquals(tabs, top("knowledge-tabs"), .5f)
        assertEquals(root.height.toFloat(), compose.onNodeWithTag("navigation-viewport").fetchSemanticsNode().boundsInRoot.bottom, 1f)
        compose.onNodeWithContentDescription("查找书中人物").performClick()
        compose.onNodeWithTag("character-search").performTextInput("别名37")
        compose.onNodeWithText("查找", substring = false).performClick()
        compose.onNodeWithTag("person-人物37").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "zh-rCN-w1400dp-h960dp-mdpi")
    fun tabletSideNavigationRetainsTabsAndAnchorsDuringRefresh() {
        tabScrollAnchorsSurviveSwitchingAndBackgroundProgressUpdates()
        val pane = compose.onNodeWithTag("navigation-viewport").fetchSemanticsNode().boundsInRoot
        assertEquals(0f, pane.left, .5f)
        assertEquals(440f, pane.width, .5f)
        assertEquals(root.height.toFloat(), pane.bottom, 1f)
    }

    @Test @Config(qualifiers = "zh-rCN-w900dp-h1200dp-mdpi")
    fun portraitSideNavigationDoesNotMoveAtEitherScrollBoundary() {
        expressiveFlatApplicationKeepsReaderSheetEdgesAndAnchorsStable()
    }

    private fun selectTab(label: String) { compose.onNode(hasText(label) and hasClickAction()).performClick() }
    private fun assertBoundaryDuringDrag(target: SemanticsNodeInteraction, delta: Float, sheetTop: Float, tabsTop: Float) {
        target.performTouchInput { down(center) }
        repeat(4) {
            target.performTouchInput { moveBy(Offset(0f, delta), delayMillis = 32) }
            assertEquals("拖动过程中弹层不能位移", sheetTop, top("navigation-viewport"), .5f)
            assertEquals("拖动过程中页签不能位移", tabsTop, top("knowledge-tabs"), .5f)
            assertEquals(root.height.toFloat(), compose.onNodeWithTag("navigation-viewport").fetchSemanticsNode().boundsInRoot.bottom, 1f)
        }
        target.performTouchInput { up() }
    }
    private fun top(tag: String): Float = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.top
    private fun scroll(tag: String): Float = compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()

    private fun capture(name: String, expectedAccent: Int? = null) {
        compose.waitForIdle()
        compose.runOnIdle {
            val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(image))
            val file = File("build/reports/ui-qa/$name").apply { parentFile.mkdirs() }
            file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (expectedAccent != null) {
                val pixels = IntArray(image.width * image.height)
                image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
                assertTrue("目录选中页签必须跟随应用主题色", pixels.count { it == expectedAccent } > 30)
            }
            image.recycle()
        }
    }
}
