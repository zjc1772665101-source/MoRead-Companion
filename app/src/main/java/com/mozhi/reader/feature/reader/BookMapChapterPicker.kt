package com.mozhi.reader.feature.reader

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.mozhi.reader.R
import com.mozhi.reader.core.database.entity.BookTocEntryEntity
import com.mozhi.reader.core.database.entity.ChapterEntity
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal fun mapSelectionRange(base: Set<Int>, shown: List<Int>, start: Int, end: Int, select: Boolean): Set<Int> {
    val a = shown.indexOf(start)
    val b = shown.indexOf(end)
    if (a == -1 || b == -1) return base
    val range = shown.subList(minOf(a,b),maxOf(a,b) + 1).toSet()
    return if (select) base + range else base - range
}

internal fun mapMissingRanges(indices: List<Int>): List<IntRange> {
    val ranges = mutableListOf<IntRange>()
    for (index in indices.distinct().sorted()) {
        val tail = ranges.lastOrNull()
        if (tail != null && tail.last + 1 == index) ranges[ranges.lastIndex] = tail.first..index
        else ranges += index..index
    }
    return ranges
}

private data class PickerRow(val key: String, val chapter: ChapterEntity? = null, val group: IntRange? = null)

/** Map TOC parent headings to the actual spine indices. Multiple TOC links to one spine row are deduplicated. */
internal fun mapVolumes(toc: List<BookTocEntryEntity>): Map<String, Set<Int>> {
    val byOrder = toc.associateBy { it.orderIndex }
    val volumes = linkedMapOf<String, MutableSet<Int>>()
    for (entry in toc) {
        val chapter = entry.chapterIndex ?: continue
        var parent = entry.parentOrderIndex
        val seen = mutableSetOf<Int>()
        while (parent != null && seen.add(parent)) {
            val heading = byOrder[parent] ?: break
            if (heading.title.isNotBlank()) volumes.getOrPut(heading.title) { linkedSetOf() }.add(chapter)
            parent = heading.parentOrderIndex
        }
    }
    return volumes
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BookMapChapterPicker(chapters: List<ChapterEntity>, toc: List<BookTocEntryEntity>,
    selected: Set<Int>, ignored: Set<Int>, select: (Set<Int>) -> Unit, setIgnored: (Set<Int>) -> Unit) {
    var query by remember { mutableStateOf("") }
    var manageIgnored by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(emptySet<Int>()) }
    var undo by remember { mutableStateOf<Set<Int>?>(null) }
    var rangeMode by remember { mutableStateOf(false) }
    var rangeStart by remember { mutableStateOf<Int?>(null) }
    var volumeMenu by remember { mutableStateOf(false) }
    val volumes = remember(toc) { mapVolumes(toc) }
    val byIndex = remember(chapters) { chapters.associateBy { it.chapterIndex } }
    val shown = remember(chapters, query, manageIgnored, ignored) { chapters.asSequence().filter {
        (it.chapterIndex in ignored) == manageIgnored && (query.isBlank() || it.title.contains(query.trim(), ignoreCase = true) ||
            query.trim().toIntOrNull() == it.chapterIndex + 1)
    }.map { it.chapterIndex }.distinct().sorted().toList() }
    val shownSet = remember(shown) { shown.toSet() }
    val rows = remember(shown, expanded, byIndex, query) { buildList {
        mapMissingRanges(shown).forEach { range ->
            if (range.first != range.last && query.isBlank()) add(PickerRow("range/${range.first}", group = range))
            if (range.first == range.last || range.first in expanded || query.isNotBlank()) {
                range.forEach { chapter -> add(PickerRow("chapter/$chapter", chapter = byIndex.getValue(chapter))) }
            }
        }
    } }
    val picking = !manageIgnored
    val list = rememberLazyListState()
    val selectedCount = selected.count { it in byIndex && it !in ignored }
    val matchedVolumes = remember(volumes, shownSet) {
        volumes.mapValues { (_, indices) -> indices.intersect(shownSet) }.filterValues { it.isNotEmpty() }
    }
    fun apply(selection: Set<Int>) { undo = selected; select(selection) }
    fun choose(chapter: Int) {
        if (manageIgnored) setIgnored(ignored - chapter)
        else if (rangeMode && rangeStart == null) rangeStart = chapter
        else if (rangeMode) {
            val first = rangeStart ?: chapter
            apply(mapSelectionRange(selected, shown, first, chapter, first !in selected))
            rangeStart = null
            rangeMode = false
        } else apply(if (chapter in selected) selected - chapter else selected + chapter)
    }
    LaunchedEffect(query, manageIgnored) { rangeStart = null; list.scrollToItem(0) }
    OutlinedTextField(query, onValueChange = { query = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
        label = { Text(stringResource(R.string.map_search_chapters)) })
    if (picking) {
        Text(
            stringResource(R.string.map_selected_count, selectedCount),
            modifier = Modifier.padding(top = 8.dp),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (picking) {
            val all = shown.isNotEmpty() && shown.all { it in selected }
            AssistChip(onClick = { apply(if (all) selected - shownSet else selected + shownSet) },
                enabled = shown.isNotEmpty(), label = {
                    Text(stringResource(if (all) R.string.map_clear_selection else R.string.map_select_all_missing))
                })
            FilterChip(selected = rangeMode, onClick = {
                rangeMode = !rangeMode
                rangeStart = null
                if (rangeMode) expanded = expanded + mapMissingRanges(shown).map { it.first }
            }, enabled = shown.isNotEmpty(), label = {
                Text(stringResource(if (rangeMode) R.string.map_select_endpoint else R.string.map_select_range))
            })
            if (matchedVolumes.isNotEmpty()) Box {
                AssistChip(onClick = { volumeMenu = true }, label = { Text(stringResource(R.string.map_select_volume)) })
                DropdownMenu(volumeMenu, onDismissRequest = { volumeMenu = false }) {
                    matchedVolumes.forEach { (title, matched) ->
                        DropdownMenuItem(text = { Text(title) }, onClick = {
                            apply(if (matched.all { it in selected }) selected - matched else selected + matched)
                            volumeMenu = false
                        })
                    }
                }
            }
        } else {
            AssistChip(onClick = { setIgnored(ignored - shownSet) }, enabled = shown.isNotEmpty(),
                label = { Text(stringResource(R.string.map_restore_filtered)) })
        }
    }
    val marked = selected.intersect(shownSet)
    if ((picking && (undo != null || marked.isNotEmpty())) || ignored.isNotEmpty() || manageIgnored) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (picking && undo != null) AssistChip(onClick = { undo?.let(select); undo = null },
                label = { Text(stringResource(R.string.map_undo_selection)) })
            if (picking && marked.isNotEmpty()) AssistChip(onClick = {
                setIgnored(ignored + marked); select(selected - marked); undo = null
            }, label = { Text(stringResource(R.string.map_ignore_selection)) })
            if (ignored.isNotEmpty() || manageIgnored) AssistChip(onClick = {
                manageIgnored = !manageIgnored; rangeMode = false; rangeStart = null
            }, label = { Text(stringResource(if (manageIgnored) R.string.map_back_to_missing else R.string.map_ignored)) })
        }
    }
    if (rangeMode) Text(stringResource(if (rangeStart == null) R.string.map_choose_start else R.string.map_choose_end),
        style = MaterialTheme.typography.bodySmall)

    val currentSelection by rememberUpdatedState(selected)
    val changeSelection by rememberUpdatedState(select)
    val drag = if (picking && !rangeMode) Modifier.mapCheckboxDrag(list, rows, shown,
        selection = { currentSelection }, onSelection = { changeSelection(it) }, onUndo = { undo = it }) else Modifier
    val listHeight = (LocalConfiguration.current.screenHeightDp * .30f).coerceIn(105f,280f).dp
    LazyColumn(Modifier.fillMaxWidth().height(listHeight).then(drag), state = list) {
        items(rows, key = { it.key }) { row ->
            val chapter = row.chapter
            val group = row.group
            if (chapter != null) {
                val index = chapter.chapterIndex
                if (picking) MapPickerCheckboxRow(index in selected, { choose(index) }) {
                    Text(stringResource(R.string.map_picker_chapter, index + 1, chapter.title), style = MaterialTheme.typography.bodySmall)
                } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.map_picker_chapter, index + 1, chapter.title), Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { choose(index) }) { Text(stringResource(R.string.map_restore_one)) }
                }
            } else if (group != null) {
                val expandedHere = group.first in expanded
                val label = stringResource(R.string.map_picker_range, group.first + 1, group.last + 1, group.count())
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (picking) MapPickerCheckboxRow(group.all { it in selected }, onClick = {
                        if (rangeMode) {
                            expanded = expanded + group.first
                            choose(group.first)
                        } else apply(if (group.all { it in selected }) selected - group.toSet() else selected + group.toSet())
                    }, modifier = Modifier.weight(1f)) { Text(label, style = MaterialTheme.typography.bodySmall) }
                    else Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { expanded = if (expandedHere) expanded - group.first else expanded + group.first }) {
                        Text(stringResource(if (expandedHere) R.string.map_collapse_range else R.string.map_expand_range))
                    }
                }
            }
        }
    }
}

@Composable
private fun MapPickerCheckboxRow(checked: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, label: @Composable () -> Unit) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox, onValueChange = { onClick() }),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(48.dp), contentAlignment = Alignment.Center) { Checkbox(checked, onCheckedChange = null) }
        label()
    }
}

private fun Modifier.mapCheckboxDrag(list: LazyListState, rows: List<PickerRow>, shown: List<Int>,
    selection: () -> Set<Int>, onSelection: (Set<Int>) -> Unit, onUndo: (Set<Int>) -> Unit): Modifier =
    pointerInput(list, rows, shown) {
        val edge = 34.dp.toPx()
        fun at(y: Float): Int? {
            val item = list.layoutInfo.visibleItemsInfo.firstOrNull { y >= it.offset && y < it.offset + it.size }
            return item?.index?.let { rows.getOrNull(it)?.chapter?.chapterIndex }
        }
        coroutineScope {
            val scrollScope = this
            var dragY = 0f
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (down.position.x >= 48.dp.toPx()) return@awaitEachGesture
                val start = at(down.position.y) ?: return@awaitEachGesture
                val baseline = selection()
                val add = start !in baseline
                var last: Int? = null
                var scrolling: Job? = null
                fun update(end: Int) {
                    if (end != last) {
                        onSelection(mapSelectionRange(baseline, shown, start, end, add))
                        last = end
                    }
                }
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed || change.isConsumed) break
                        dragY = change.position.y
                        if (scrolling == null && kotlin.math.abs(dragY - down.position.y) >= viewConfiguration.touchSlop) {
                            onUndo(baseline)
                            scrolling = scrollScope.launch {
                                while (true) {
                                    withFrameNanos { }
                                    val height = list.layoutInfo.viewportSize.height
                                    if (height <= 0) continue
                                    val distance = when {
                                        dragY < edge -> -edge / 5
                                        dragY > height - edge -> edge / 5
                                        else -> 0f
                                    }
                                    if (distance != 0f) {
                                        list.scrollBy(distance)
                                        at(dragY.coerceIn(0f,(height - 1).toFloat()))?.let(::update)
                                    }
                                }
                            }
                        }
                        if (scrolling != null) {
                            change.consume()
                            at(dragY)?.let(::update)
                        }
                    }
                } finally { scrolling?.cancel() }
            }
        }
    }
