package com.mozhi.reader.feature.reader

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mozhi.reader.ai.companion.ProactiveAnnotationCommitStore
import com.mozhi.reader.core.database.MoReadDatabase
import com.mozhi.reader.core.database.entity.*
import com.mozhi.reader.core.datastore.*
import com.mozhi.reader.core.library.AnnotationRepository
import com.mozhi.reader.core.library.IllustrationRepository
import com.mozhi.reader.core.library.ResolvedTextAnchor
import com.mozhi.reader.core.retrieval.AnnotationVisibility
import com.mozhi.reader.feature.reader.engine.*
import com.mozhi.reader.ui.theme.AppearanceSettings
import com.mozhi.reader.ui.theme.MoReadTheme
import java.io.File
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Actual proactive SQLite commits -> repository flows -> marks -> native reader ink. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderLiveAnnotationUiTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var database: MoReadDatabase
    private lateinit var job: ProactiveAnnotationJobEntity
    private lateinit var reader: ReaderContentController
    private lateinit var paging: ReaderPaneHolder
    private lateinit var scrolling: ScrollPaneHolder
    private lateinit var root: View
    private var hook: ((Int) -> Unit)? = null
    private val revision = mutableIntStateOf(0)
    private val chapter = mutableIntStateOf(0)
    private val tracking = mutableStateOf(false)
    private var observedBook: BookEntity? = null
    private var stored: List<AnnotationEntity> = emptyList()
    private var marks: List<ReaderAnnotationMark> = emptyList()
    private var body = List(45) { "夜色渐深，河岸的灯火映在水面上。她停下脚步，听见远处传来一阵钟声，才发觉信里提到的渡口就在眼前。" }.joinToString("\n")

    @Before fun openDatabase() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        database = Room.inMemoryDatabaseBuilder(app, MoReadDatabase::class.java).allowMainThreadQueries().build()
        database.bookDao().insertBook(BookEntity(id = 1, title = "河岸", author = "", coverPath = null,
            epubPath = "", sourceType = BookSourceType.TXT, importedAt = 0, totalChapters = 2))
        val row = ProactiveAnnotationJobEntity(bookId = 1, chapterIndex = 0, personaId = 9,
            sourceRevision = "source", createdAt = 1, updatedAt = 1)
        job = row.copy(id = database.proactiveAnnotationJobDao().insert(row))
    }

    @After fun closeDatabase() {
        if (::paging.isInitialized) compose.runOnIdle { paging.release(); scrolling.release() }
        database.close()
    }

    private fun mount(mode: PageMode) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val observations = observeReaderAnnotations(AnnotationRepository(database.annotationDao()),
            IllustrationRepository(app, database.illustrationDao()), 1)
        compose.setContent {
            val view = LocalView.current
            val scope = rememberCoroutineScope()
            val controller = remember {
                ReaderContentController(scope, { ReaderChapterContent(body) }, object : ReaderContentController.Listener {
                    override fun onContentChanged(relativePosition: Int) { hook?.invoke(relativePosition); revision.intValue++ }
                    override fun onPositionChanged(chapterIndex: Int, charOffset: Int, pageIndex: Int,
                        pageCount: Int, bookProgress: Float) { chapter.intValue = chapterIndex }
                    override fun onContentError(chapterIndex: Int, error: Throwable) { throw AssertionError(error) }
                }).also {
                    it.setChapters(List(2) { index -> ChapterMeta(index, "河岸", body.length) })
                    it.openPosition(0, 0)
                }
            }
            val pageHolder = remember(controller) { ReaderPaneHolder(controller) }
            val scrollHolder = remember(controller) { ScrollPaneHolder(controller) }
            DisposableEffect(controller) { onDispose { pageHolder.release(); scrollHolder.release() } }
            val observation by observations.collectAsState(ReaderAnnotationObservation(emptyList(), emptyList(), emptySet()))
            val book = remember { database.bookDao().observeBook(1) }.collectAsState(null).value
            val visible = AnnotationVisibility.forDisplay(observation.annotations)
            val resolved = rememberReaderAnnotationMarks(visible, observation.repliedIds, chapter.intValue,
                revision.intValue, ChineseConversionMode.OFF, controller, remember(controller) {
                    { row -> controller.chapterSource(row.chapterIndex)?.let { ResolvedTextAnchor(row.startCharOffset, row.endCharOffset) } }
                })
            SideEffect {
                reader = controller; paging = pageHolder; scrolling = scrollHolder; root = view.rootView
                stored = observation.annotations; marks = resolved; observedBook = book
            }
            val settings = ReaderSettings(pageMode = mode, showFooter = false)
            val palette = readerPalette(settings.theme, false, Color(0xff526d58))
            val drawn: (ReaderVisibleReadSnapshot) -> Unit = { snapshot ->
                scope.launch {
                    val current = if (mode == PageMode.SCROLL) scrollHolder.isCurrentVisibleRead(snapshot)
                        else controller.isCurrentVisibleRead(snapshot)
                    if (tracking.value && current) database.bookDao().markVisibleReadEnd(1, snapshot.chapterIndex, snapshot.displayEnd)
                }
            }
            if (mode == PageMode.SCROLL) {
                ReaderScrollPane(controller, scrollHolder, settings, palette, true, { hook = it }, {}, {},
                    onBoundary = {}, onNotice = {}, annotations = resolved, onAiAction = { _, _, _ -> },
                    onAnnotationAction = { _, _, _ -> }, onAnnotationClick = {}, onTtsAction = {},
                    onImageAction = { _, _, _ -> }, onEditText = null,
                    readTrackingEnabled = tracking.value, onVisiblePagesDrawn = drawn,
                    modifier = Modifier.size(360.dp, 640.dp))
            } else {
                ReaderPane(controller, pageHolder, settings, palette, true, { hook = it },
                    onCenterTap = {}, onAddBookmark = {}, onBoundary = {}, onNotice = {},
                    annotations = resolved, onAiAction = { _, _, _ -> }, onAnnotationAction = { _, _, _ -> },
                    onAnnotationClick = {}, onTtsAction = {}, onImageAction = { _, _, _ -> }, onEditText = null,
                    readTrackingEnabled = tracking.value, onVisiblePagesDrawn = drawn,
                    modifier = Modifier.size(360.dp, 640.dp))
            }
        }
        compose.waitUntil(15_000) { ::reader.isInitialized && reader.isReady && observedBook != null &&
            reader.laidChapter(1) != null &&
            (if (mode == PageMode.SCROLL) scrolling.captureVisibleRead() != null else paging.curBitmap != null) }
        compose.waitForIdle()
        draw().recycle()
    }

    private fun commit(row: AnnotationEntity): Long = runBlocking {
        val updated = job.copy(doneParagraphEnds = "[${row.sourceScopeCharOffset}]", updatedAt = 2)
        val result = ProactiveAnnotationCommitStore(database).commit(row, body, updated, null, 999, 0) { true }!!
        job = result.job
        result.annotationId
    }

    private fun insertLegacyDuplicate(row: AnnotationEntity): Long = runBlocking {
        database.annotationDao().insert(row.copy(proactiveJobId = job.id))
    }

    private fun draw(): Bitmap {
        compose.waitForIdle()
        lateinit var bitmap: Bitmap
        compose.runOnIdle {
            bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(bitmap))
        }
        // Native drawing posts its read snapshot to Android's main queue before the Compose callback.
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        compose.waitForIdle()
        return bitmap
    }

    private fun verifyStationaryArrival(mode: PageMode) {
        mount(mode)
        val page = (reader.curPage() as RenderPage.Laid).page
        val line = page.lines.first { !it.isTitle && it.charLength > 10 }
        val row = AnnotationEntity(bookId = 1, personaId = 9, chapterIndex = 0,
            startCharOffset = line.chapterPosition + 1, endCharOffset = line.chapterPosition + 7,
            selectedText = body.substring(line.chapterPosition + 1, line.chapterPosition + 7), note = "刚生成的段评",
            style = "UNDERLINE", colorTag = "green", sourceScopeChapterIndex = 0,
            sourceScopeCharOffset = line.chapterPosition + line.charLength, createdAt = 1)
        val generation = reader.layoutGeneration
        val offset = reader.charOffset
        val anchor = scrolling.anchorY
        val before = draw()
        try {
            val visibleId = commit(row)
            val futureId = insertLegacyDuplicate(row.copy(sourceScopeCharOffset = body.length, note = "后文段评"))
            compose.waitUntil(10_000) { stored.size == 2 && marks.any { it.id == visibleId } && marks.any { it.id == futureId } }
            assertEquals(0, observedBook!!.maxReachedCharOffset)
            compose.runOnIdle { tracking.value = true }
            draw().recycle()
            compose.waitUntil(10_000) { marks.any { it.id == visibleId } }
            compose.waitForIdle()
            assertTrue(marks.any { it.id == futureId })
            val repeatedId = insertLegacyDuplicate(row.copy(note = "第二条已提交段评"))
            compose.waitUntil(10_000) { marks.any { it.id == repeatedId } }
            compose.waitForIdle()
            compose.runOnIdle {
                val origin = if (mode == PageMode.SCROLL) scrolling.visiblePages(0).first().origin
                    else paging.visiblePages().first().second
                val column = line.columns.filter { it.sourceLength > 0 }[2]
                val point = origin + Offset((column.start + column.end) / 2, (line.lineTop + line.lineBottom) / 2)
                val ids = if (mode == PageMode.SCROLL) scrolling.annotationIdsAt(point) else paging.annotationIdsAt(point)
                assertEquals(setOf(visibleId, futureId, repeatedId), ids.toSet())
                assertEquals(offset, reader.charOffset)
                assertEquals(generation, reader.layoutGeneration)
                assertEquals(anchor, scrolling.anchorY, 0f)
                assertSame(page, (reader.curPage() as RenderPage.Laid).page)
            }
            val after = draw()
            try {
                assertFalse("Room commits must repaint stationary ${mode.name} content", before.sameAs(after))
                val file = File("build/reports/ui-qa/annotations-live/${mode.name.lowercase()}.png")
                file.parentFile.mkdirs()
                file.outputStream().use { after.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } finally { after.recycle() }
        } finally { before.recycle() }
    }

    @Test fun paginatedCommitsAppearWithoutLeavingOrTurningTheCurrentPage() = verifyStationaryArrival(PageMode.PAGINATED)
    @Test fun scrollingCommitsAppearOnResumeAndWhileStationaryWithoutMovingTheAnchor() = verifyStationaryArrival(PageMode.SCROLL)

    @Test fun changedScrollViewportInvalidatesAnUndeliveredDrawSnapshot() {
        mount(PageMode.SCROLL)
        compose.runOnIdle {
            val snapshot = scrolling.captureVisibleRead()!!
            assertTrue(scrolling.isCurrentVisibleRead(snapshot))
            scrolling.applyScroll(150f)
            assertFalse(scrolling.isCurrentVisibleRead(snapshot))
        }
        assertEquals(0, observedBook!!.maxReachedCharOffset)
    }

    @Test fun partiallyVisibleNextChapterUsesItsActualViewportPrefix() {
        body = "夜色渐深，河岸的灯火映在水面上。她停下脚步，听见远处传来一阵钟声，才发觉信里提到的渡口就在眼前。".repeat(3)
        mount(PageMode.SCROLL)
        compose.waitUntil(15_000) { reader.chapterSource(1) != null }
        compose.runOnIdle { scrolling.applyScroll(scrolling.viewportHeight * 0.25f) }
        compose.waitForIdle()
        lateinit var snapshot: ReaderVisibleReadSnapshot
        compose.runOnIdle {
            snapshot = scrolling.captureVisibleRead()!!
            assertEquals(0, reader.chapterIndex)
            assertEquals(1, snapshot.chapterIndex)
            assertTrue(snapshot.displayEnd > 0)
            assertTrue(snapshot.displayEnd < body.length)
            tracking.value = true
        }
        draw().recycle()
        compose.waitUntil(10_000) { observedBook?.maxReachedChapterIndex == 1 }
        assertEquals(snapshot.displayEnd, observedBook!!.maxReachedCharOffset)
        assertEquals(0, reader.chapterIndex)
    }

    @Test @Config(qualifiers = "zh-rCN-w411dp-h891dp-mdpi")
    fun annotationMenuGeneratesAndUpdatesReadingPreferencesInPlace() {
        val readyToAppend = mutableStateOf(false)
        var display by mutableStateOf(AnnotationDisplay.SMART)
        var preparation by mutableStateOf(AnnotationPreparation.CUSTOM)
        var appendCount by mutableIntStateOf(5)
        var inlineNoteFontScale by mutableStateOf(0.74f)
        var openTrigger by mutableStateOf(AnnotationOpenTrigger.DOUBLE_TAP)
        var generationMode by mutableStateOf(AnnotationGenerationMode.CHAPTER_BATCH)
        val requests = mutableListOf<Pair<Boolean, Boolean>>()
        var settingsOpened = 0
        compose.setContent {
            MoReadTheme(AppearanceSettings()) {
                val palette = readerPalette(ReaderTheme.PAPER, systemDark = false, accent = Color(0xFF815400))
                var panelOpen by remember { mutableStateOf(false) }
                Box(Modifier.fillMaxSize()) {
                    ReaderChrome(
                        visible = true, bookTitle = "河岸", chapterTitle = "第一章", chapterProgress = .5f,
                        palette = palette, onBack = {}, onOpenDetails = {}, isCurrentPositionBookmarked = false,
                        onToggleBookmark = {}, onPrevChapter = {}, onNextChapter = {}, onSeekChapter = {},
                        onContents = {}, onBookmarks = {}, onSettings = {}, onTts = {}, onCompanion = {},
                        onSearch = {}, onReidentifyChapters = null, onTextReplacementRules = {},
                        onAnnotations = { panelOpen = true }
                    )
                }
                if (panelOpen) ReaderAnnotationActions(
                    currentReady = true,
                    canAppend = readyToAppend.value,
                    hasNextChapter = true,
                    appendCount = appendCount,
                    onGenerate = { includeNext, append ->
                        requests += includeNext to append
                        panelOpen = false
                    },
                    onSetCount = { appendCount = it },
                    onDismiss = { panelOpen = false },
                    display = display,
                    preparation = preparation,
                    customAheadChapters = 3,
                    onSetDisplay = { display = it },
                    onSetPreparation = { preparation = it },
                    onOpenSettings = {
                        panelOpen = false
                        settingsOpened++
                    },
                    palette = palette,
                    inlineNoteFontScale = inlineNoteFontScale,
                    onSetInlineNoteFontScale = { inlineNoteFontScale = it },
                    openTrigger = openTrigger,
                    onSetOpenTrigger = { openTrigger = it },
                    generationMode = generationMode,
                    onSetGenerationMode = { generationMode = it }
                )
            }
        }

        fun openPanel() {
            compose.onNodeWithContentDescription("更多操作").performClick()
            compose.onAllNodesWithText("批注").assertCountEquals(1)
            compose.onNodeWithText("批注").assertIsDisplayed().performClick()
        }

        val current = compose.onNodeWithTag("reader-annotation-generate-current")
        val next = compose.onNodeWithTag("reader-annotation-generate-next")
        val countMenu = compose.onNodeWithContentDescription("修改追加条数")
        openPanel()
        countMenu.assertDoesNotExist()
        current.assertTextEquals("本章").performClick()
        compose.runOnIdle { readyToAppend.value = true }
        openPanel()
        current.assertTextEquals("再补 5 条")
        countMenu.assertIsDisplayed().performClick()
        compose.onNodeWithText("8").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(false to false), requests) }
        current.assertTextEquals("再补 8 条").performClick()

        openPanel()
        current.assertTextEquals("再补 8 条")
        next.assertTextEquals("本章＋下章").performClick()
        openPanel()
        compose.onNodeWithText("完整夹批").assertDoesNotExist()
        compose.onNodeWithText("自定义（提前 3 章）").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("reader-annotation-global").performScrollTo().performClick()
        compose.onNodeWithText("完整夹批").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("自定义（提前 3 章）").performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("本章＋下章") and isSelectable())
            .performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("自定义（提前 3 章）").assertDoesNotExist()
        compose.onNodeWithText("琥珀").performScrollTo().performClick()
        compose.onNodeWithText("正文的 74%").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("增大夹批字号").performScrollTo().performClick()
        compose.onNodeWithText("正文的 79%").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("减小夹批字号").performScrollTo().performClick()
        compose.onNodeWithText("正文的 74%").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("减小夹批字号").performScrollTo().performClick()
        compose.onNodeWithText("仅留标记").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("夹批字号").assertDoesNotExist()
        compose.onNodeWithText("完整夹批").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("双击").performScrollTo().assertIsSelected()
        compose.onNodeWithText("单击").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("整章一次").performScrollTo().assertIsSelected()
        compose.onNodeWithText("缓存逐段").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("经典逐段").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("本书共读设置").performScrollTo().performClick()
        current.assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(false to false, false to true, true to false), requests)
            assertEquals(8, appendCount)
            assertEquals(AnnotationDisplay.EXPANDED, display)
            assertEquals(AnnotationOpenTrigger.SINGLE_TAP, openTrigger)
            assertEquals(AnnotationGenerationMode.PER_PARAGRAPH, generationMode)
            assertEquals(0.69f, inlineNoteFontScale, 0.001f)
            assertEquals(AnnotationPreparation.CURRENT_AND_NEXT, preparation)
            assertEquals(1, settingsOpened)
        }
    }

    @Test @Config(qualifiers = "en-w320dp-h640dp-mdpi")
    fun wideningUnreadScopeWaitsForConsentAndBackgroundDiscardsIt() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val owner = object : androidx.lifecycle.LifecycleOwner {
            val events = androidx.lifecycle.LifecycleRegistry(this)
            override val lifecycle: androidx.lifecycle.Lifecycle get() = events
        }
        var calls = 0
        compose.runOnIdle { owner.events.currentState = androidx.lifecycle.Lifecycle.State.RESUMED }
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.5f),
                androidx.lifecycle.compose.LocalLifecycleOwner provides owner) {
                ReaderAnnotationActions(
                    currentReady = true, canAppend = false, hasNextChapter = true, appendCount = 5,
                    onGenerate = { _, _ -> }, onSetCount = {}, onDismiss = {},
                    display = AnnotationDisplay.SMART, preparation = AnnotationPreparation.FOLLOW_READING,
                    customAheadChapters = 0, onSetDisplay = {}, onSetPreparation = { calls++ }, onOpenSettings = {}
                )
            }
        }
        val next = compose.onNode(hasText(context.getString(com.mozhi.reader.R.string.annotation_upgrade_prepare_next)) and isSelectable())
        val notice = compose.onNodeWithText(context.getString(com.mozhi.reader.R.string.annotation_unread_consent, 2))
        next.performScrollTo().performClick()
        notice.assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(0, calls)
            owner.events.currentState = androidx.lifecycle.Lifecycle.State.STARTED
        }
        notice.assertDoesNotExist()
        compose.runOnIdle { owner.events.currentState = androidx.lifecycle.Lifecycle.State.RESUMED }
        next.performScrollTo().performClick()
        compose.onNodeWithText(context.getString(android.R.string.ok)).performClick()
        compose.runOnIdle { assertEquals(1, calls) }
    }

    @Test @Config(qualifiers = "en-w320dp-h640dp-mdpi")
    fun annotationGenerationButtonsFitNarrowReaderAtLargeTextSize() {
        val hasNextChapter = mutableStateOf(true)
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1.5f)) {
                ReaderAnnotationActions(
                    currentReady = true, canAppend = true, hasNextChapter = hasNextChapter.value, appendCount = 20,
                    onGenerate = { _, _ -> }, onSetCount = {}, onDismiss = {},
                    display = AnnotationDisplay.SMART, preparation = AnnotationPreparation.FOLLOW_READING,
                    customAheadChapters = 0, onSetDisplay = {}, onSetPreparation = {}, onOpenSettings = {}
                )
            }
        }
        val current = compose.onNodeWithTag("reader-annotation-generate-current")
        val next = compose.onNodeWithTag("reader-annotation-generate-next")
        current.assertTextEquals("Add 20 more")
        next.assertTextEquals("This and next chapter")
        val buttons = listOf(current, compose.onNodeWithContentDescription("Change how many notes to add"), next)
        val bounds = buttons.map { button ->
            val node = button.assertIsDisplayed().fetchSemanticsNode()
            val clipped = node.boundsInRoot
            assertEquals(node.size.width.toFloat(), clipped.width, 1f)
            assertEquals(node.size.height.toFloat(), clipped.height, 1f)
            assertTrue(clipped.left >= 0f && clipped.right <= 320f)
            clipped
        }
        assertTrue(bounds[0].right <= bounds[1].left)
        assertTrue(maxOf(bounds[0].bottom, bounds[1].bottom) <= bounds[2].top)
        val labels = mapOf(
            "reader-annotation-generate-current" to "Add 20 more",
            "reader-annotation-generate-next" to "This and next chapter"
        )
        for ((tag, label) in labels) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNode(hasText(label) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            assertFalse(
                "$tag '$label': size=${layout.size}, mp=${layout.multiParagraph.width}x${layout.multiParagraph.height}, " +
                    "lines=${layout.lineCount}, ow=${layout.didOverflowWidth}, oh=${layout.didOverflowHeight}, bounds=$bounds",
                layout.hasVisualOverflow
            )
        }
        compose.runOnIdle { hasNextChapter.value = false }
        next.assertDoesNotExist()
    }

    @Test @Config(qualifiers = "zh-rCN-w411dp-h891dp-mdpi")
    fun notePeekCardDismissesOnDirectionalAndHorizontalSwipe() {
        val sample = listOf(
            AnnotationEntity(
                id = 42, bookId = 1, chapterIndex = 0, personaId = 7,
                startCharOffset = 0, endCharOffset = 10, selectedText = "夜色渐深",
                note = "这句话很安静。", createdAt = 1
            )
        )
        val personas = listOf(PersonaEntity(id = 7, name = "知墨", personality = "", isRoleplay = false, createdAt = 0))
        val dockedBottom = mutableStateOf(false)
        var dismissed = 0
        compose.setContent {
            MoReadTheme(AppearanceSettings()) {
                val palette = readerPalette(ReaderTheme.PAPER, systemDark = false, accent = Color(0xFF815400))
                Box(Modifier.fillMaxSize()) {
                    ReaderNotePeek(
                        notes = sample,
                        personas = personas,
                        palette = palette,
                        modifier = Modifier,
                        display = AnnotationDisplay.COLLAPSED,
                        explicit = true,
                        dockedBottom = dockedBottom.value,
                        onDiscuss = {},
                        onDismiss = { dismissed++ }
                    )
                }
            }
        }
        compose.onNodeWithText("这句话很安静。").performTouchInput {
            down(center)
            moveBy(Offset(140f, 0f))
            up()
        }
        compose.runOnIdle {
            assertEquals(1, dismissed)
            dockedBottom.value = true
        }
        compose.onNodeWithText("这句话很安静。").performTouchInput {
            down(center)
            moveBy(Offset(0f, 120f))
            up()
        }
        compose.runOnIdle { assertTrue(dismissed >= 1) }
    }
}
