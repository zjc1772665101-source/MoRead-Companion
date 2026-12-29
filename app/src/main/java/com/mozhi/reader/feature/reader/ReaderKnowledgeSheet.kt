package com.mozhi.reader.feature.reader

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.compose.ui.res.stringResource
import com.mozhi.reader.R
import com.mozhi.reader.ai.knowledge.ExternalCharacterNote
import com.mozhi.reader.ai.knowledge.BookCharacterGuide
import androidx.compose.foundation.background
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mozhi.reader.ai.knowledge.*
import com.mozhi.reader.core.database.entity.BookCharacterGuideEntity
import com.mozhi.reader.core.database.entity.BookTocEntryEntity
import com.mozhi.reader.core.database.entity.ChapterEntity
import com.mozhi.reader.core.database.entity.ChapterKnowledgeEntity
import com.mozhi.reader.core.retrieval.ReadingScope
import com.mozhi.reader.ui.components.blockSheetDrag

internal data class ReaderKnowledgeActions(
    val preview: (Int) -> Unit = {}, val cancel: (Int) -> Unit = {}, val delete: (Int) -> Unit = {},
    val locate: (ChapterKnowledgeEntity, KnowledgeFact) -> Unit = { _, _ -> },
    val previewCharacters: (Boolean, Boolean) -> Unit = { _, _ -> }, val cancelCharacters: () -> Unit = {}, val deleteCharacters: () -> Unit = {},
    val locateCharacter: (BookCharacterGuideEntity, CharacterEvidence) -> Unit = { _, _ -> },
    val saveCharacterCard: (ExtractedCharacterCard) -> Unit = {},
    val saveCharacter: (String?, String, String) -> Unit = { _, _, _ -> },
    val openLook: (String) -> Unit = {},
    val locateAnchor: (BookCharacterGuideEntity, SourceAnchor) -> Unit = { _, _ -> },
    val loadRecap: suspend () -> KnowledgeSnapshot = { KnowledgeSnapshot() },
    val saveOutline: suspend (Int, String) -> Unit = { _, _ -> },
    val openBookCompanion: () -> Unit = {},
    val previewIsolated: (Int) -> Unit = {},
    val showMap: Boolean = false,
    val organizeToc: (() -> Unit)? = null
)

/** 目录弹层「人物」页签的序号，供进度球直接打开。 */
internal const val KNOWLEDGE_CHARACTERS_TAB = 2

@Composable
internal fun ReaderKnowledgeContentsSheet(
    bookId: Long, contentRevision: Int, chapters: List<ChapterEntity>, tocEntries: List<BookTocEntryEntity>,
    currentChapterIndex: Int, palette: ReaderPalette, onChapterClick: (Int, String) -> Unit,
    onLocate: (Int, Int) -> Unit, onDismiss: () -> Unit, initialTab: Int = 0,
    bookmarks: List<com.mozhi.reader.core.database.entity.BookmarkEntity> = emptyList(),
    onBookmarkClick: (com.mozhi.reader.core.database.entity.BookmarkEntity) -> Unit = {},
    onDeleteBookmark: (Long) -> Unit = {},
    onOpenBookCompanion: () -> Unit = {},
    viewModel: ReaderKnowledgeViewModel = hiltViewModel(),
    onOrganizeToc: (() -> Unit)? = null
) {
    val observed by viewModel.state.collectAsStateWithLifecycle()
    val previews: com.mozhi.reader.feature.illustration.CharacterLookPreviewViewModel = hiltViewModel()
    val thumbnails by previews.thumbnails.collectAsStateWithLifecycle()
    LaunchedEffect(bookId) { previews.bind(bookId) }
    val state = observed.takeIf { it.bookId == bookId } ?: KnowledgeUiState(bookId)
    val locate by rememberUpdatedState(onLocate)
    var imageCharacter by remember(bookId) { mutableStateOf<String?>(null) }
    imageCharacter?.let { key ->
        com.mozhi.reader.feature.illustration.ImageStudio(bookId,
            com.mozhi.reader.feature.illustration.StudioEntry(page = com.mozhi.reader.feature.illustration.StudioPage.LOOK, characterKey = key),
            onDismiss = { imageCharacter = null }, onEvidence = { evidence ->
                if (evidence.chapterIndex != null && evidence.start != null) {
                    imageCharacter = null; onLocate(evidence.chapterIndex, evidence.start)
                }
            })
    }
    LaunchedEffect(bookId, contentRevision) { viewModel.bind(bookId) }
    LaunchedEffect(viewModel,bookId,contentRevision) {
        viewModel.locateEvents.collect { event ->
            if (event.bookId == bookId && viewModel.acceptsLocation(event)) locate(event.chapter,event.offset)
        }
    }
    ReaderKnowledgePages(state.copy(lookThumbnails = thumbnails), chapters, tocEntries, currentChapterIndex, palette, onChapterClick, onDismiss,
        ReaderKnowledgeActions(viewModel::preview, viewModel::cancel, viewModel::delete, viewModel::locate,
            viewModel::previewCharacters, viewModel::cancelCharacters, viewModel::deleteCharacters, viewModel::locateCharacter,
            viewModel::saveCharacterCard, viewModel::saveCharacter, openLook = { imageCharacter = it },
            locateAnchor = viewModel::locateAnchor, openBookCompanion = onOpenBookCompanion,
            loadRecap = viewModel::visibleRecap, saveOutline = viewModel::saveOutline,
            previewIsolated = viewModel::previewIsolated, showMap = true, organizeToc = onOrganizeToc), initialTab = initialTab,
        bookmarks = bookmarks, onBookmarkClick = onBookmarkClick, onDeleteBookmark = onDeleteBookmark)
    // 人物整理会跑好几分钟：开始时顺手要通知权限，切到后台也能在通知栏看到进度（拒绝也不影响整理）。
    val notificationPermission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }
    val context = androidx.compose.ui.platform.LocalContext.current
    val startCharacters = {
        if (android.os.Build.VERSION.SDK_INT >= 33 && androidx.core.content.ContextCompat.checkSelfPermission(context,
                android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        viewModel.generateCharacters()
    }
    state.pending?.let { plan -> AlertDialog(
        onDismissRequest = viewModel::dismissPreview,
        title = { Text(stringResource(if (plan.isolatedBase != null) R.string.map_isolated_action else R.string.recap_generate_title)) },
        text = { Text(stringResource(if (plan.isolatedBase != null) R.string.map_isolated_cost else R.string.recap_generate_body,
            plan.source.chapterTitle, stringResource(if (plan.source.partial) R.string.recap_generate_scope_read else R.string.recap_generate_scope_full),
            plan.source.text.length, plan.modelLabel, plan.requestCount, plan.maximumRequests)) },
        confirmButton = { TextButton(onClick = viewModel::generate) { Text(stringResource(R.string.recap_generate_action)) } },
        dismissButton = { TextButton(onClick = viewModel::dismissPreview) { Text(stringResource(android.R.string.cancel)) } }
    ) }
    state.pendingCharacters?.takeIf { it.quick }?.let { plan -> AlertDialog(
        onDismissRequest = viewModel::dismissPreview,
        title = { Text(stringResource(if (plan.progressBounded) R.string.characters_quick_title_bounded else R.string.characters_quick_title_full)) },
        text = { Text(buildString {
            append(plan.bookTitle).append('\n')
            append(stringResource(if (plan.progressBounded) R.string.characters_scope_bounded else R.string.characters_scope_full, plan.chapterCount))
            append('\n')
            append(stringResource(R.string.characters_quick_models, plan.modelLabel)).append("\n\n")
            append(stringResource(R.string.characters_quick_body, plan.maximumRequests))
            plan.webModelLabel?.let { webModel ->
                append("\n\n")
                append(stringResource(if (plan.progressBounded) R.string.characters_quick_web_bounded else R.string.characters_quick_web_full, webModel))
            }
        }) },
        confirmButton = { TextButton(onClick = startCharacters) { Text(stringResource(R.string.characters_quick_start)) } },
        dismissButton = { TextButton(onClick = viewModel::dismissPreview) { Text(stringResource(R.string.characters_cancel)) } }
    ) }
    state.pendingCharacters?.takeUnless { it.quick }?.let { plan -> AlertDialog(
        onDismissRequest = viewModel::dismissPreview,
        title = { Text(when {
            plan.resuming -> if (plan.progressBounded) "继续提取读过的人物？" else "继续提取全书人物？"
            plan.progressBounded -> "提取读过的人物？"
            else -> "提取全书人物？"
        }) },
        text = { Text(buildString {
            append(plan.bookTitle).append('\n')
            append(if (plan.progressBounded) "读到此处 · 前 ${plan.chapterCount} 章" else "整本书 · ${plan.chapterCount} 章")
            append(" · ${plan.sourceCharacters} 字\n模型：${plan.modelLabel}\n\n")
            append(if (plan.progressBounded) {
                "只发送已经读过的正文，最后一章截到当前进度，资料不会剧透后续情节。"
            } else {
                "将逐章发送正文给模型，包含尚未阅读的内容，资料可能涉及后续情节。"
            })
            append(stringResource(R.string.characters_full_cost, plan.maximumRequests))
            if (plan.resuming) append("\n已保存 ${plan.completedParts} 段进度，核对通过后会直接复用。")
            append("\n\n可以随时停止，完成后整份保存。")
        }) },
        confirmButton = { TextButton(onClick = startCharacters) {
            Text(when {
                plan.resuming -> "继续提取"
                plan.progressBounded -> "提取到此处"
                else -> "提取全书"
            })
        } },
        dismissButton = { TextButton(onClick = viewModel::dismissPreview) { Text("取消") } }
    ) }
}

/** The same page body is exercised inside the real NavigationSheet by gesture regression tests. */
@Composable
internal fun ReaderKnowledgePages(
    state: KnowledgeUiState, chapters: List<ChapterEntity>, tocEntries: List<BookTocEntryEntity>,
    currentChapterIndex: Int, palette: ReaderPalette, onChapterClick: (Int, String) -> Unit,
    onDismiss: () -> Unit, actions: ReaderKnowledgeActions = ReaderKnowledgeActions(), initialTab: Int = 0,
    bookmarks: List<com.mozhi.reader.core.database.entity.BookmarkEntity> = emptyList(),
    onBookmarkClick: (com.mozhi.reader.core.database.entity.BookmarkEntity) -> Unit = {},
    onDeleteBookmark: (Long) -> Unit = {}
) {
    var tab by rememberSaveable(state.bookId) { mutableIntStateOf(initialTab) }
    val pages = rememberSaveableStateHolder()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.error) { state.error?.let { snackbar.showSnackbar(it) } }
    val book = state.snapshot.book
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            ReaderKnowledgeTabs(
                selectedTab = tab,
                palette = palette,
                onDismiss = onDismiss,
                bookTitle = book?.title.orEmpty(),
                position = if (chapters.isEmpty()) "" else stringResource(R.string.toc_position, currentChapterIndex + 1, chapters.size),
                coverPath = book?.coverPath,
                onOpenBookCompanion = actions.openBookCompanion
            ) { tab = it }
            Box(Modifier.weight(1f)) {
                pages.SaveableStateProvider("${state.bookId}:$tab") {
                    when (tab) {
                        0 -> ContentsSheet(chapters, tocEntries, currentChapterIndex, palette, onChapterClick, onContinue = onDismiss)
                        1 -> ChapterKnowledgePanel(state, chapters, currentChapterIndex, palette, actions) { index ->
                            chapters.firstOrNull { it.chapterIndex == index }?.let { onChapterClick(index,it.href) }
                        }
                        KNOWLEDGE_BOOKMARKS_TAB -> BookmarksSheet(bookmarks, palette, onBookmarkClick, onDeleteBookmark, showHeader = false)
                        else -> BookCharactersPanel(state, chapters, palette, actions)
                    }
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(16.dp))
    }
}

/** 目录弹层「书签」页签的序号。 */
internal const val KNOWLEDGE_BOOKMARKS_TAB = 3

/**
 * 弹层头部：书封小样 + 朱砂眉标 + 宋体书名 + 位置；下面一条四段的分段控件
 * （下沉的轨道上浮起一块纸色滑块，不再用强调色填满）。
 */
@Composable
internal fun ReaderKnowledgeTabs(
    selectedTab: Int, palette: ReaderPalette, onDismiss: () -> Unit = {},
    bookTitle: String = "", position: String = "", coverPath: String? = null,
    onOpenBookCompanion: (() -> Unit)? = null,
    onSelect: (Int) -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().height(92.dp).padding(start = 22.dp, end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            TocCoverThumb(bookTitle, coverPath, palette)
            Column(Modifier.weight(1f).padding(start = 14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(stringResource(R.string.toc_eyebrow), style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 2.sp),
                    color = palette.seal, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Text(bookTitle.ifBlank { stringResource(R.string.toc_eyebrow) },
                    style = MaterialTheme.typography.titleLarge.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Serif),
                    color = palette.onBackground, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (position.isNotBlank()) {
                    Text(position, style = MaterialTheme.typography.labelSmall, color = palette.muted, maxLines = 1)
                }
            }
            if (onOpenBookCompanion != null) {
                Spacer(Modifier.width(6.dp))
                Surface(
                    onClick = onOpenBookCompanion,
                    shape = CircleShape,
                    color = palette.accentContainer,
                    modifier = Modifier.heightIn(min = 44.dp).testTag("toc-book-companion")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            Icons.Outlined.AutoAwesome,
                            contentDescription = stringResource(R.string.book_companion_toc_chip_desc),
                            tint = palette.accent,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            stringResource(R.string.book_companion_toc_chip),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.accent,
                            maxLines = 1
                        )
                    }
                }
            }
            Spacer(Modifier.width(6.dp))
            Surface(shape = CircleShape, color = palette.onBackground.copy(alpha = if (palette.isDark) 0.10f else 0.05f)) {
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Outlined.Close, stringResource(R.string.toc_close), tint = palette.muted, modifier = Modifier.size(20.dp))
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(46.dp)
            .clip(RoundedCornerShape(16.dp)).background(palette.onBackground.copy(alpha = if (palette.isDark) 0.08f else 0.055f)).padding(4.dp)
            .selectableGroup().testTag("knowledge-tabs"), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            // 页签序号与页面一致：0 目录、1 大纲、2 人物、3 书签。
            listOf(R.string.toc_tab_contents, R.string.toc_tab_outline, R.string.toc_tab_characters, R.string.toc_tab_bookmarks)
                .forEachIndexed { index, labelRes ->
                    val selected = index == selectedTab
                    val background by animateColorAsState(if (selected) palette.background else Color.Transparent, label = "navigation-tab")
                    Box(Modifier.weight(1f).fillMaxHeight()
                        .then(if (selected) Modifier.shadow(1.dp, RoundedCornerShape(12.dp)) else Modifier)
                        .clip(RoundedCornerShape(12.dp)).background(background)
                        .selectable(selected, role = Role.Tab, onClick = { onSelect(index) }),
                        contentAlignment = Alignment.Center) {
                        Text(stringResource(labelRes), style = MaterialTheme.typography.titleSmall,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) palette.accent else palette.muted)
                    }
                }
        }
        Spacer(Modifier.height(14.dp))
    }
}

@Composable
private fun TocCoverThumb(title: String, coverPath: String?, palette: ReaderPalette) {
    val shape = RoundedCornerShape(topStart = 3.dp, bottomStart = 3.dp, topEnd = 7.dp, bottomEnd = 7.dp)
    Box(
        Modifier.size(width = 46.dp, height = 64.dp).shadow(4.dp, shape).clip(shape)
            .background(if (palette.isDark) Color(0xFF3A4652) else Color(0xFF243A44)),
        contentAlignment = Alignment.Center
    ) {
        val file = remember(coverPath) {
            coverPath?.takeIf(String::isNotBlank)?.let(::File)?.takeIf(File::exists)
        }
        if (file != null) {
            coil3.compose.AsyncImage(model = file, contentDescription = null,
                contentScale = androidx.compose.ui.layout.ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Text(title.take(4).toList().joinToString("\n"), color = Color(0xFFF3EFE6),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Serif,
                    fontWeight = FontWeight.SemiBold, lineHeight = 12.sp, fontSize = 10.sp))
        }
    }
}

private typealias File = java.io.File

@Composable
private fun KnowledgeHeading(title: String, subtitle: String, palette: ReaderPalette, onInfo: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(78.dp).padding(start = 20.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = palette.onBackground)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = palette.muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 5.dp))
        }
        IconButton(onClick = onInfo) { Icon(Icons.Outlined.Info, "书籍资料说明", tint = palette.muted, modifier = Modifier.size(20.dp)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChapterKnowledgePanel(
    state: KnowledgeUiState, chapters: List<ChapterEntity>, currentChapterIndex: Int,
    palette: ReaderPalette, actions: ReaderKnowledgeActions, onLocateChapter: ((Int) -> Unit)? = null
) {
    val snapshot = state.snapshot
    val live by com.mozhi.reader.core.retrieval.LiveReadingCursor.changes.collectAsStateWithLifecycle()
    val scope = remember(snapshot.book, live) { snapshot.book?.let(com.mozhi.reader.core.retrieval.LiveReadingCursor::scope) }
    val eligible = remember(chapters, scope) { chapters.filter { chapter ->
        chapter.charCount > 0 && scope != null && scope.allowsChapter(chapter.chapterIndex) &&
            (chapter.chapterIndex < scope.maxChapterIndex || scope.maxCharOffset > 0)
    } }
    val current = eligible.firstOrNull { it.chapterIndex == currentChapterIndex } ?: eligible.lastOrNull()
    val savedByChapter = remember(snapshot.chapters, scope) {
        snapshot.chapters.mapNotNull { row -> scope?.let(row::within) }.associateBy { it.entry.chapterIndex }
    }
    val mentions = remember(savedByChapter) {
        savedByChapter.values.flatMap { row -> row.content.mentions.map { ReadableStoryMention(row.entry, it) } }
            .distinctBy { it.key }
            .sortedWith(compareBy({ it.entry.chapterIndex }, { it.mention.evidence.start }, { it.mention.term }))
    }
    var mentionsOpen by remember(state.bookId) { mutableStateOf(false) }
    // The snapshot exposes only saved source boundaries, including recaps not yet
    // visible at the reader's high-water mark. This also covers cross-chapter batches.
    val aheadOfCursor = remember(snapshot.chapters,snapshot.recapBoundaries,scope) { snapshot.lockedRecaps(scope) }
    var editing by remember(state.bookId) { mutableStateOf<Int?>(null) }
    var overwrite by remember(state.bookId) { mutableStateOf<Int?>(null) }
    var deleting by remember(state.bookId) { mutableStateOf<Int?>(null) }
    // A harmless viewport advance must not dismiss an editing dialog. A rewind that
    // actually hides the prior content must close it; repository guards are authoritative.
    LaunchedEffect(eligible,aheadOfCursor,mentions.isEmpty()) {
        fun valid(index: Int?) = index == null || eligible.any { it.chapterIndex == index } && index !in aheadOfCursor
        if (!valid(editing)) editing = null
        if (!valid(overwrite)) overwrite = null
        if (!valid(deleting)) deleting = null
        if (mentions.isEmpty()) mentionsOpen = false
    }
    fun preview(index: Int) {
        if (savedByChapter[index]?.content?.userEdited == true) overwrite = index else actions.preview(index)
    }
    var expandedChapters by rememberSaveable(state.bookId) { mutableStateOf(listOf(currentChapterIndex)) }
    var information by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    Column(Modifier.fillMaxSize()) {
        KnowledgeHeading("章节大纲", stringResource(R.string.recap_subtitle, savedByChapter.size), palette) { information = true }
        snapshot.book?.let {
            RecapExportButton(
                book = it,
                chapters = chapters,
                label = R.string.recap_export,
                load = actions.loadRecap,
                color = palette.accent,
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp)
            )
        }
        if (!actions.showMap) TextButton(
            onClick = actions.openBookCompanion,
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.book_companion_outline_hint),
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Icon(Icons.Outlined.ChevronRight, null, tint = palette.accent, modifier = Modifier.size(16.dp))
            }
        }
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(onClick = { current?.let { preview(it.chapterIndex) } },
                enabled = current != null && !state.loading && state.tasks[current.chapterIndex]?.active != true && current.chapterIndex !in aheadOfCursor && state.previewingChapter == null,
                colors = ButtonDefaults.filledTonalButtonColors(containerColor = palette.accentContainer, contentColor = palette.accent)) {
                Icon(Icons.Outlined.AutoAwesome, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (current?.chapterIndex == currentChapterIndex) "生成当前章" else "生成已读章")
            }
            TextButton(onClick = {
                expandedChapters = if (expandedChapters.isEmpty()) eligible.map { it.chapterIndex } else emptyList()
            }) { Text(if (expandedChapters.isEmpty()) "全部展开" else "全部收起", color = palette.accent) }
            if (mentions.isNotEmpty()) AssistChip(onClick = { mentionsOpen = true }, label = {
                Text(stringResource(R.string.map_mentions_count, mentions.size))
            })
        }
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth()
            .blockSheetDrag(listState).testTag("outline-list"),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (actions.showMap && snapshot.book != null) item(key = "book-map") {
                BookMapControls(snapshot.book,chapters,palette,loadRecap = actions.loadRecap,
                    onOrganizeToc = actions.organizeToc, showExport = false, onLocateChapter = onLocateChapter,
                    onOpenMapSettings = actions.openBookCompanion)
            }
            if (eligible.isEmpty()) item(key = "empty") {
                KnowledgeEmpty("留住每一章的脉络", if (state.loading) "正在读取章节…" else "读过正文后，手动生成章节梗概，随时展开回顾。", palette)
            }
            items(eligible, key = { "outline-${it.chapterIndex}" }, contentType = { "outline" }) { chapter ->
                val saved = savedByChapter[chapter.chapterIndex]
                val locked = chapter.chapterIndex in aheadOfCursor
                val expanded = chapter.chapterIndex in expandedChapters
                val task = state.tasks[chapter.chapterIndex]
                val busy = task?.active == true
                Column(Modifier.testTag("outline-${chapter.chapterIndex}")) {
                    Surface(onClick = {
                        expandedChapters = if (expanded) expandedChapters - chapter.chapterIndex else expandedChapters + chapter.chapterIndex
                    }, shape = RoundedCornerShape(16.dp), color = palette.glass, modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.heightIn(min = 60.dp).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (expanded) Icons.Outlined.ExpandMore else Icons.Outlined.ChevronRight,
                                if (expanded) "收起章节大纲" else "展开章节大纲", tint = palette.muted, modifier = Modifier.size(20.dp))
                            Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                                Text(chapter.title, color = palette.onBackground, style = MaterialTheme.typography.titleSmall,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (!expanded && saved != null) {
                                    val brief = remember(saved) { IndexedStoryChapter.shortOutline(saved) }
                                    Text(if (brief.length > 80) StoryMap.clip(brief,80) + "…" else brief,
                                        Modifier.padding(top = 4.dp), color = palette.muted,
                                        style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            Text(when { busy -> "生成中"; locked && saved?.isolatedRecap != true -> stringResource(R.string.recap_locked_label)
                                task?.error != null -> "待重试"; saved != null -> "已保存"; else -> "待生成" },
                                color = if (busy || saved != null && !locked) palette.accent else palette.muted, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    if (expanded) Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Row(
                            modifier = Modifier.padding(bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(if (locked && saved?.excerptsOnly == true) stringResource(R.string.recap_batch_locked)
                                else if (saved?.isolatedRecap == true) stringResource(R.string.map_isolated_ready)
                                else if (locked) stringResource(R.string.recap_locked_on_reread)
                                else if (saved == null) "还没有这一章的大纲。" else if (saved.entry.sourceEnd == chapter.charCount)
                                "完整章节" else "已读部分 · 前 ${saved.entry.sourceEnd} 字",
                                color = palette.muted, style = MaterialTheme.typography.labelSmall)
                            if (saved?.content?.userEdited == true) {
                                Text(stringResource(R.string.recap_edited), color = palette.accent, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        if (saved != null) {
                            if (saved.excerptsOnly && !locked) Text(stringResource(R.string.map_excerpts),
                                style = MaterialTheme.typography.bodySmall, color = palette.muted)
                            val detailed = saved.content.readableOutline
                            val brief = remember(saved) { IndexedStoryChapter.shortOutline(saved) }
                            if (!saved.excerptsOnly && brief.isNotBlank() && brief != detailed) {
                                Text(stringResource(if (saved.content.brief.isBlank()) R.string.recap_excerpt_label else R.string.recap_brief_label), color = palette.muted,
                                    style = MaterialTheme.typography.labelSmall)
                                Text(brief, color = palette.onBackground, style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(top = 4.dp, bottom = 14.dp))
                                Text(stringResource(R.string.recap_detail_label), color = palette.muted,
                                    style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(bottom = 4.dp))
                            }
                            Text(detailed, style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 29.sp),
                                color = palette.onBackground)
                            var evidence by rememberSaveable(chapter.chapterIndex) { mutableStateOf(false) }
                            if (saved.content.summary.isNotEmpty()) TextButton(onClick = { evidence = !evidence }, contentPadding = PaddingValues(horizontal = 0.dp)) {
                                Text(if (evidence) "收起原文依据" else "原文依据 · ${saved.content.summary.size} 处", color = palette.muted)
                            }
                            if (evidence) Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                saved.content.summary.forEach { fact ->
                                    Text(fact.text, color = palette.onBackground, style = MaterialTheme.typography.bodyMedium)
                                    Text("“${fact.quote}”", color = palette.muted, style = MaterialTheme.typography.bodySmall.copy(lineHeight = 22.sp))
                                    TextButton(onClick = { actions.locate(saved.entry, fact) }, contentPadding = PaddingValues(0.dp)) {
                                        Text("核对原文", color = palette.accent)
                                    }
                                }
                            }
                            if (saved.content.mentions.isNotEmpty()) StoryMentionList(saved, savedByChapter.values, actions.locate)
                        }
                        if (saved?.excerptsOnly == true && saved.entry.sourceEnd == chapter.charCount &&
                            scope?.allowsPosition(chapter.chapterIndex,chapter.charCount) == true) TextButton(
                            onClick = { actions.previewIsolated(chapter.chapterIndex) },
                            enabled = !busy && state.previewingChapter == null
                        ) { Text(stringResource(R.string.map_isolated_action)) }
                        Row(Modifier.height(52.dp), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { editing = chapter.chapterIndex }, enabled = !busy && !locked) {
                                Text(stringResource(if (saved == null) R.string.recap_write else R.string.recap_edit), color = if (busy || locked) palette.muted else palette.accent)
                            }
                            if (busy) TextButton(onClick = { actions.cancel(chapter.chapterIndex) }) { Text("停止本章", color = palette.accent) }
                            else TextButton(onClick = { preview(chapter.chapterIndex) }, enabled = state.previewingChapter != chapter.chapterIndex && !locked) {
                                Text(if (state.previewingChapter == chapter.chapterIndex) "准备中…" else if (saved == null) "生成概括" else "重新生成", color = if (locked) palette.muted else palette.accent)
                            }
                            if (saved != null && !locked) TextButton(onClick = { deleting = chapter.chapterIndex }, enabled = !busy) { Text("删除", color = palette.muted) }
                            Text(task?.error ?: task?.progress.orEmpty(), modifier = Modifier.weight(1f).padding(start = 8.dp),
                                maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall,
                                color = if (task?.error != null) MaterialTheme.colorScheme.error else palette.muted)
                        }
                    }
                }
            }
            if (snapshot.staleChapters > 0) item(key = "stale") {
                Text("另有 ${snapshot.staleChapters} 章暂不显示：未读的大纲会在读到后解锁，正文有改动的可重新整理。", color = palette.muted, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    editing?.let { index ->
        var draft by remember(index) { mutableStateOf(savedByChapter[index]?.content?.readableOutline.orEmpty()) }
        val editor = rememberCoroutineScope()
        var saving by remember(index) { mutableStateOf(false) }
        var failureText by remember(index) { mutableStateOf<Int?>(null) }
        AlertDialog(onDismissRequest = { if (!saving) editing = null }, title = { Text(stringResource(R.string.recap_edit)) },
            text = { OutlinedTextField(draft, { draft = it; failureText = null }, minLines = 3, maxLines = 8,
                enabled = !saving, isError = failureText != null,
                supportingText = { Text(failureText?.let { stringResource(it) } ?: "${draft.trim().length} / 4000") }) },
            confirmButton = { TextButton(onClick = {
                saving = true
                editor.launch {
                    try { actions.saveOutline(index, draft); editing = null }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: OutlineAheadOfCursor) { failureText = R.string.recap_ahead_of_cursor }
                    catch (_: Exception) { failureText = R.string.recap_save_failed }
                    finally { saving = false }
                }
            }, enabled = !saving && draft.trim().length in 1..4000) { Text(stringResource(R.string.recap_save)) } },
            dismissButton = { TextButton(enabled = !saving, onClick = { editing = null }) { Text(stringResource(R.string.action_cancel)) } })
    }
    overwrite?.let { index ->
        AlertDialog(onDismissRequest = { overwrite = null }, text = { Text(stringResource(R.string.recap_overwrite)) },
            confirmButton = { TextButton(onClick = { overwrite = null; actions.preview(index) }) {
                Text(stringResource(R.string.book_companion_confirm)) } },
            dismissButton = { TextButton(onClick = { overwrite = null }) { Text(stringResource(R.string.action_cancel)) } })
    }
    if (information) KnowledgeInfoDialog("章节大纲", stringResource(R.string.recap_help), { information = false })
    if (mentionsOpen && mentions.isNotEmpty()) {
        ReadableStoryMentionsDialog(mentions, savedByChapter.values, palette, onDismiss = { mentionsOpen = false }) { entry, fact ->
            mentionsOpen = false
            actions.locate(entry, fact)
        }
    }
    deleting?.let { index -> ConfirmKnowledgeDelete("删除本章大纲？", "保存的大纲及其原文依据将被删除。", { deleting = null }) {
        deleting = null; actions.delete(index)
    } }
}

private data class ReadableStoryMention(val entry: ChapterKnowledgeEntity, val mention: StoryMention) {
    val key = "${entry.chapterIndex}/${mention.evidence.start}/${mention.evidence.end}/${mention.kind.name}/${mention.term}"
}

@Composable
private fun StoryMentionKind.label(): String = stringResource(when (this) {
    StoryMentionKind.MENTION -> R.string.map_mention
    StoryMentionKind.IDENTITY -> R.string.map_identity
    StoryMentionKind.FORESHADOW -> R.string.map_foreshadow
    StoryMentionKind.CALLBACK -> R.string.map_callback
})

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReadableStoryMentionsDialog(
    mentions: List<ReadableStoryMention>,
    known: Collection<VisibleChapterKnowledge>,
    palette: ReaderPalette,
    onDismiss: () -> Unit,
    locate: (ChapterKnowledgeEntity, KnowledgeFact) -> Unit
) {
    var filter by remember { mutableStateOf<StoryMentionKind?>(null) }
    val shown = remember(mentions, filter) { if (filter == null) mentions else mentions.filter { it.mention.kind == filter } }
    val filters = listOf(null, StoryMentionKind.FORESHADOW, StoryMentionKind.IDENTITY, StoryMentionKind.CALLBACK, StoryMentionKind.MENTION)
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(
                Modifier.matchParentSize().clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = stringResource(android.R.string.cancel),
                    onClick = onDismiss
                )
            )
            Box(Modifier.safeDrawingPadding().imePadding().padding(20.dp), contentAlignment = Alignment.Center) {
                Surface(Modifier.widthIn(max = 520.dp).fillMaxWidth().pointerInput(Unit) { detectTapGestures { } },
                shape = AlertDialogDefaults.shape, color = palette.glassStrong, contentColor = palette.onBackground) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.map_mentions_overview), style = MaterialTheme.typography.headlineSmall)
                    LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().testTag("story-mentions-list"),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        item("filters") {
                            FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                filters.forEach { kind ->
                                    FilterChip(selected = filter == kind, onClick = { filter = kind }, label = {
                                        Text(kind?.label() ?: stringResource(R.string.map_mentions_all))
                                    })
                                }
                            }
                        }
                        if (shown.isEmpty()) item("empty") {
                            Text(stringResource(R.string.map_mentions_empty), color = palette.muted, style = MaterialTheme.typography.bodySmall)
                        }
                        items(shown, key = { "mention/${it.key}" }) { (entry, mention) ->
                            val firstChapter = remember(known, mention.term) {
                                earliestStoryMentions(known, setOf(mention.term))[mention.term]?.first?.chapterIndex
                            }
                            Surface(shape = MaterialTheme.shapes.medium, color = palette.glass, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(stringResource(R.string.map_mention_heading, mention.term, mention.kind.label()),
                                        style = MaterialTheme.typography.titleSmall)
                                    if (firstChapter != null) Text(stringResource(R.string.map_earliest_verified, firstChapter + 1),
                                        style = MaterialTheme.typography.labelMedium, color = palette.muted)
                                    Text(mention.evidence.quote, style = MaterialTheme.typography.bodyMedium)
                                    TextButton(onClick = { locate(entry, mention.evidence) }, contentPadding = PaddingValues(0.dp)) {
                                        Text(stringResource(R.string.map_locate_evidence), color = palette.accent)
                                    }
                                }
                            }
                        }
                    }
                    TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) { Text(stringResource(android.R.string.ok)) }
                }
                }
            }
        }
    }
}

@Composable
private fun StoryMentionList(saved: VisibleChapterKnowledge, known: Collection<VisibleChapterKnowledge>,
    locate: (ChapterKnowledgeEntity, KnowledgeFact) -> Unit) {
    var open by rememberSaveable(saved.entry.chapterIndex) { mutableStateOf(false) }
    TextButton(onClick = { open = !open }, contentPadding = PaddingValues(0.dp)) {
        Text(stringResource(if (open) R.string.map_hide_mentions else R.string.map_show_mentions))
    }
    if (!open) return
    val names = remember(known,saved) { saved.content.mentions.map { it.term }.toSet() }
    val first = remember(known,names) { earliestStoryMentions(known,names) }
    saved.content.mentions.sortedBy { it.evidence.start }.forEach { mention ->
        Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
            val kind = mention.kind.label()
            Text(stringResource(R.string.map_mention_heading,mention.term,kind), style = MaterialTheme.typography.titleSmall)
            Text(mention.evidence.quote, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { locate(saved.entry,mention.evidence) }) { Text(stringResource(R.string.map_locate_evidence)) }
            first[mention.term]?.let { (entry, fact) ->
                TextButton(onClick = { locate(entry,fact) }) {
                    Text(stringResource(R.string.map_earliest_verified,entry.chapterIndex + 1))
                }
            }
        }
    }
}

@Composable
internal fun BookCharactersPanel(state: KnowledgeUiState, chapters: List<ChapterEntity>, palette: ReaderPalette, actions: ReaderKnowledgeActions) {
    val saved = state.characters.saved
    val people = saved?.guide?.characters.orEmpty()
    var card by remember(state.bookId) { mutableStateOf<ExtractedCharacterCard?>(null) }
    var editing by remember(state.bookId) { mutableStateOf<BookCharacter?>(null) }
    var editorVisible by rememberSaveable(state.bookId) { mutableStateOf(false) }
    var query by rememberSaveable(state.bookId) { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var options by rememberSaveable { mutableStateOf(false) }
    var information by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val task = state.characterTask
    val busy = task?.active == true
    val listState = rememberLazyListState()
    val filtered = remember(people, query) { people.filter { person ->
        (listOf(person.name, person.identity) + person.aliases).any { it.contains(query.trim(), ignoreCase = true) }
    } }
    val titles = remember(chapters) { chapters.associate { it.chapterIndex to it.title } }
    var progressBounded by rememberSaveable(state.bookId, saved?.guide?.progressBounded) { mutableStateOf(saved?.guide?.progressBounded ?: true) }
    var quickMode by rememberSaveable(state.bookId) { mutableStateOf(saved?.guide?.mode != BookCharacterGuide.MODE_FULL) }
    var openedIdentity by rememberSaveable(state.bookId) { mutableStateOf<String?>(null) }
    var graphMode by rememberSaveable(state.bookId) { mutableStateOf(false) }
    // 档案页是弹层里的二级页：系统返回先回到人物列表，再交给弹层关闭。
    androidx.activity.compose.BackHandler(enabled = openedIdentity != null) { openedIdentity = null }
    val locateSource: (CharacterSource) -> Unit = { source ->
        saved?.let { visible ->
            when (source) {
                is CharacterSource.Anchor -> actions.locateAnchor(visible.entry, source.anchor)
                is CharacterSource.Evidence -> actions.locateCharacter(visible.entry, source.evidence)
            }
        }
    }
    val idleText = when {
        state.characters.pendingProfiles > 0 -> stringResource(R.string.characters_pending_resume, state.characters.pendingProfiles)
        state.characters.checkpointParts > 0 -> "已有提取进度，点击「提取」继续"
        state.characters.outdated -> "正文已变化，可重新提取；手动资料保留"
        saved?.guide?.scannedChapters == 0 -> "手动整理"
        saved != null -> if (saved.guide.progressBounded) "已扫描到第 ${saved.guide.scannedChapters} 章" else "已扫描全书 ${saved.guide.scannedChapters} 章"
        else -> "可从正文提取，也可手动添加"
    }
    androidx.compose.animation.AnimatedContent(targetState = openedIdentity, label = "character-dossier",
        transitionSpec = {
            val forward = targetState != null
            (androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(220)) +
                androidx.compose.animation.slideInHorizontally(androidx.compose.animation.core.tween(260)) { if (forward) it / 6 else -it / 6}) togetherWith
                androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(160))
        }) { identity ->
        val person = identity?.let { id -> people.firstOrNull { it.identity == id } }
        if (person != null) {
            CharacterDossierPage(person, people, titles, state.lookThumbnails, saved?.guide?.externalNotes.orEmpty(),
                saved?.guide?.progressBounded == true, palette, rememberLazyListState(),
                onBack = { openedIdentity = null }, onOpenPerson = { openedIdentity = it }, onLocate = locateSource,
                onAvatar = { actions.openLook(person.identity) }, onEdit = { editing = person; editorVisible = true },
                onCard = { card = ExtractedCharacterCard.from(person) })
        } else Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 20.dp).testTag("character-tools"),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("${people.size} 位人物", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = palette.onBackground)
                    if (query.isNotBlank()) Text("${filtered.size} 位匹配 · $query", style = MaterialTheme.typography.labelSmall,
                        color = palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Surface(shape = CircleShape, color = palette.glass) {
                    IconButton(onClick = { searching = true }) { Icon(Icons.Outlined.Search, "查找书中人物", tint = palette.muted, modifier = Modifier.size(20.dp)) }
                }
                Surface(shape = CircleShape, color = if (graphMode) palette.accentContainer else palette.glass) {
                    IconButton(onClick = { graphMode = !graphMode }, enabled = people.size > 1) {
                        Icon(if (graphMode) Icons.Outlined.ViewAgenda else Icons.Outlined.Hub,
                            stringResource(if (graphMode) R.string.characters_toggle_list_cd else R.string.characters_toggle_graph_cd),
                            tint = if (graphMode) palette.accent else palette.muted, modifier = Modifier.size(20.dp))
                    }
                }
                Surface(shape = CircleShape, color = palette.glass) {
                    IconButton(onClick = { editing = null; editorVisible = true }, enabled = !state.loading) {
                        Icon(Icons.Outlined.Add, "新增人物", tint = palette.accent, modifier = Modifier.size(20.dp))
                    }
                }
                FilledTonalButton(onClick = { options = true }, shape = CircleShape, contentPadding = PaddingValues(horizontal = 14.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(containerColor = palette.accentContainer, contentColor = palette.accent)) {
                    Text(if (busy) "提取中" else "提取")
                }
            }
            // Fixed status line: progress changes never move the list or its scroll anchor.
            CharacterTaskStrip(task, idleText, palette)
            if (graphMode && people.size > 1) {
                BookRelationGraph(filtered.ifEmpty { people }, state.lookThumbnails, palette, onOpenPerson = { openedIdentity = it },
                    modifier = Modifier.weight(1f).fillMaxWidth())
            } else LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth().blockSheetDrag(listState).testTag("characters-list"),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (filtered.isEmpty()) item(key = "empty") {
                    KnowledgeEmpty(if (query.isNotBlank()) "没有找到这个人物" else "还没有人物",
                        if (query.isNotBlank()) "试试其他姓名，或清除搜索。" else "点击「提取」汇集书中人物，或用 + 手动添加。", palette)
                }
                saved?.guide?.externalNotes?.takeIf { it.isNotEmpty() && query.isBlank() }?.let { notes ->
                    item(key = "external-notes", contentType = "external") { ExternalNotesCard(notes, saved.guide.progressBounded, palette) }
                }
                characterGroups(filtered).forEach { group ->
                    group.role?.let { role -> item(key = "group-$role", contentType = "group") {
                        Text("${characterGroupTitle(role)} · ${group.people.size}", style = MaterialTheme.typography.labelLarge, color = palette.muted,
                            modifier = Modifier.padding(top = 4.dp))
                    } }
                    items(group.people, key = { it.identity }, contentType = { "character" }) { person ->
                        CharacterRosterCard(person, state.lookThumbnails[person.identity], palette, onOpen = { openedIdentity = person.identity },
                            onAvatar = { actions.openLook(person.identity) }) {
                            var menu by remember { mutableStateOf(false) }
                            Box {
                                IconButton(onClick = { menu = true }) {
                                    Icon(Icons.Outlined.MoreHoriz, stringResource(R.string.characters_person_actions, person.name), tint = palette.muted)
                                }
                                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                    DropdownMenuItem(text = { Text(stringResource(R.string.dossier_menu_edit)) }, onClick = { menu = false; editing = person; editorVisible = true })
                                    DropdownMenuItem(text = { Text(stringResource(R.string.dossier_menu_card)) }, onClick = { menu = false; card = ExtractedCharacterCard.from(person) })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (searching) {
        var draft by rememberSaveable { mutableStateOf(query) }
        androidx.compose.ui.window.Dialog(onDismissRequest = { searching = false },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
            // A bounded window also keeps IME and text-field remeasurement away from the sheet.
            Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(24.dp), contentAlignment = Alignment.Center) {
                Surface(Modifier.widthIn(max = 400.dp).fillMaxWidth(), shape = RoundedCornerShape(24.dp)) {
                    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("查找书中人物", style = MaterialTheme.typography.titleLarge)
                        OutlinedTextField(draft, { draft = it.take(80) }, label = { Text("姓名或称呼") }, singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("character-search"))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { query = ""; searching = false }) { Text("清除搜索") }
                            TextButton(onClick = { searching = false }) { Text("取消") }
                            TextButton(onClick = { query = draft.trim(); searching = false }) { Text("查找") }
                        }
                    }
                }
            }
        }
    }
    if (options) AlertDialog(onDismissRequest = { options = false }, title = { Text("人物提取") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth().selectableGroup().testTag("character-scope"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(true to "读到此处", false to "全书").forEach { (bounded, label) ->
                    FilterChip(selected = progressBounded == bounded, onClick = { progressBounded = bounded }, enabled = !busy, label = { Text(label) })
                }
            }
            Text(if (progressBounded) "只扫描读过的正文。" else "包含未读章节，资料可能涉及后续情节。", style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth().selectableGroup().testTag("character-mode"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(true to stringResource(R.string.characters_mode_quick), false to stringResource(R.string.characters_mode_full)).forEach { (quick, label) ->
                    FilterChip(selected = quickMode == quick, onClick = { quickMode = quick }, enabled = !busy && state.characters.checkpointParts == 0, label = { Text(label) })
                }
            }
            Text(stringResource(if (quickMode) R.string.characters_mode_quick_hint else R.string.characters_mode_full_hint), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { options = false; information = true }) { Icon(Icons.Outlined.Info, "书籍资料说明"); Spacer(Modifier.width(6.dp)); Text("提取说明") }
            if (saved != null || state.characters.checkpointParts > 0) TextButton(onClick = { options = false; deleting = true }, enabled = !busy) { Text("删除人物资料") }
        }
    }, confirmButton = {
        TextButton(onClick = { options = false; if (busy) actions.cancelCharacters() else actions.previewCharacters(progressBounded, quickMode && state.characters.checkpointParts == 0) },
            enabled = !state.loading && !state.preparingCharacters) {
            Text(when {
                busy -> "停止提取"
                state.preparingCharacters -> "准备中…"
                state.characters.checkpointParts > 0 -> "继续提取"
                saved != null -> if (progressBounded) "更新到当前进度" else "更新全书人物"
                else -> if (progressBounded) "提取读过的人物" else "提取全书人物"
            })
        }
    }, dismissButton = { TextButton(onClick = { options = false }) { Text("关闭") } })
    if (editorVisible) BookCharacterEditorDialog(editing, people, onDismiss = { editorVisible = false }, onSave = { key, name, description ->
        actions.saveCharacter(key, name, description); editorVisible = false
    })
    card?.let { draft -> ExtractedCharacterCardDialog(draft, onDismiss = { card = null }, onSave = { actions.saveCharacterCard(it); card = null }) }
    if (information) KnowledgeInfoDialog("书中人物", "由 AI 逐章扫描正文，提取人物、身份与关系。\n\n「读到此处」只发送已经读过的内容，最后一章截到当前进度；「全书」包括还没读到的章节，可能涉及后续情节。\n\nAI 资料保留原文依据，可随时核对；手动新增或编辑的资料会标注为「手动整理」，后续提取不会覆盖。\n\n已核对的段落保留缓存，更新只为新内容计费。停止后可继续，更新期间仍能查看已有资料。", { information = false })
    if (deleting) ConfirmKnowledgeDelete("删除人物资料？", "删除这本书的人物资料（包括手动整理）及未完成的提取进度。", { deleting = false }) {
        deleting = false; actions.deleteCharacters()
    }
}


@Composable
private fun KnowledgeEmpty(title: String, description: String, palette: ReaderPalette) {
    Column(Modifier.fillMaxWidth().padding(vertical = 30.dp, horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Outlined.AutoStories, null, tint = palette.muted, modifier = Modifier.size(32.dp))
        Text(title, color = palette.onBackground, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
        Text(description, color = palette.muted, style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 23.sp),
            modifier = Modifier.padding(top = 10.dp))
    }
}

@Composable
private fun KnowledgeInfoDialog(title: String, description: String, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(description) },
        confirmButton = { TextButton(onClick = onDismiss) { Text("知道了") } })
}

@Composable
private fun ConfirmKnowledgeDelete(title: String, description: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(description) },
        confirmButton = { TextButton(onClick = onConfirm) { Text("删除") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

/** 联网查到的书外资料：和原文依据分开放，「读到此处」时默认收起并提示可能含剧透。 */
@Composable
private fun ExternalNotesCard(notes: List<ExternalCharacterNote>, progressBounded: Boolean, palette: ReaderPalette) {
    var expanded by rememberSaveable { mutableStateOf(!progressBounded) }
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    Surface(shape = RoundedCornerShape(18.dp), color = palette.glass, modifier = Modifier.fillMaxWidth().testTag("external-notes")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded }) {
                Icon(Icons.Outlined.Info, null, tint = palette.muted, modifier = Modifier.size(18.dp))
                Column(Modifier.weight(1f).padding(start = 8.dp)) {
                    Text(stringResource(R.string.characters_external_title, notes.size), style = MaterialTheme.typography.titleSmall, color = palette.onBackground)
                    Text(stringResource(if (progressBounded) R.string.characters_external_spoiler else R.string.characters_external_hint),
                        style = MaterialTheme.typography.labelSmall, color = palette.muted)
                }
                Text(stringResource(if (expanded) R.string.characters_external_collapse else R.string.characters_external_expand),
                    style = MaterialTheme.typography.labelMedium, color = palette.accent)
            }
            if (expanded) notes.forEach { note ->
                Column(Modifier.fillMaxWidth().clickable(enabled = note.url.isNotBlank()) { runCatching { uriHandler.openUri(note.url) } }) {
                    if (note.character.isNotBlank()) Text(note.character, style = MaterialTheme.typography.labelMedium, color = palette.accent)
                    Text(note.text, style = MaterialTheme.typography.bodyMedium, color = palette.onBackground)
                    if (note.url.isNotBlank()) Text(note.title.ifBlank { note.url }, style = MaterialTheme.typography.labelSmall, color = palette.muted,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
