package com.mozhi.reader.feature.reader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mozhi.reader.R
import com.mozhi.reader.ai.knowledge.KnowledgeSnapshot
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.ChapterEntity
import com.mozhi.reader.core.retrieval.LiveReadingCursor
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class BlockKind { Book, Scope, Chapter, Note, Body }
private data class RecapBlock(val kind: BlockKind, val text: String) {
    fun markdown(): String = when (kind) {
        BlockKind.Book -> "# " + text
        BlockKind.Chapter -> "## " + text
        else -> text
    }
}

private fun recapBlocks(snapshot: KnowledgeSnapshot, chapters: List<ChapterEntity>, range: String,
    edited: String, partial: String, empty: String): List<RecapBlock> {
    val byIndex = chapters.associateBy { it.chapterIndex }
    return buildList {
        add(RecapBlock(BlockKind.Book, snapshot.book?.title.orEmpty()))
        add(RecapBlock(BlockKind.Scope, range))
        for ((entry, content) in snapshot.chapters.sortedBy { it.entry.chapterIndex }) {
            val chapter = byIndex[entry.chapterIndex] ?: continue
            add(RecapBlock(BlockKind.Chapter, chapter.title))
            val tags = listOfNotNull(edited.takeIf { content.userEdited }, partial.takeIf { entry.sourceEnd < chapter.charCount })
            if (tags.isNotEmpty()) add(RecapBlock(BlockKind.Note, tags.joinToString(" · ")))
            add(RecapBlock(BlockKind.Body, content.readableOutline))
        }
        if (size == 2) add(RecapBlock(BlockKind.Note, empty))
    }
}

internal fun recapMarkdown(snapshot: KnowledgeSnapshot, chapters: List<ChapterEntity>, range: String,
    edited: String, partial: String, empty: String): List<String> =
    recapBlocks(snapshot, chapters, range, edited, partial, empty).map(RecapBlock::markdown)

@Composable
private fun RecapParagraph(block: RecapBlock) {
    val t = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    when (block.kind) {
        BlockKind.Book -> Text(block.text, Modifier.semantics { heading() }, style = t.titleLarge, color = colors.onSurface)
        BlockKind.Chapter -> Text(block.text, Modifier.padding(top = 6.dp).semantics { heading() },
            style = t.titleMedium, color = colors.onSurface)
        BlockKind.Body -> Text(block.text, style = t.bodyMedium, color = colors.onSurface)
        BlockKind.Scope, BlockKind.Note -> Text(block.text, style = t.bodySmall, color = colors.onSurfaceVariant)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecapExportButton(
    book: BookEntity,
    chapters: List<ChapterEntity>,
    @StringRes label: Int,
    load: suspend () -> KnowledgeSnapshot,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    contentPadding: PaddingValues = ButtonDefaults.TextButtonContentPadding
) {
    var open by rememberSaveable(book.id) { mutableStateOf(false) }
    TextButton(onClick = { open = true }, modifier = modifier, contentPadding = contentPadding) {
        Text(stringResource(label), color = color)
    }
    if (!open) return
    val context = LocalContext.current
    val live by LiveReadingCursor.changes.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val rangeFormat = stringResource(R.string.recap_range)
    val edited = stringResource(R.string.recap_edited)
    val partial = stringResource(R.string.recap_partial)
    val empty = stringResource(R.string.recap_empty)
    var attemptNo by remember(book.id) { mutableIntStateOf(0) }
    // Invalidate synchronously on rewind; never show a stale preview while a stricter scope loads.
    var blocks by remember(book, live, chapters, attemptNo) { mutableStateOf<List<RecapBlock>?>(null) }
    var loadFailed by remember(book, live, chapters, attemptNo) { mutableStateOf(false) }
    val filename = conversationExportFileName(book.title, "book", "recap")
    suspend fun read(): List<RecapBlock> {
        val snapshot = load()
        check(snapshot.book?.id == book.id)
        val boundary = checkNotNull(snapshot.readingScope)
        val range = rangeFormat.format(boundary.maxChapterIndex + 1, boundary.maxCharOffset)
        return recapBlocks(snapshot, chapters, range, edited, partial, empty)
    }
    suspend fun attempt(action: suspend () -> Unit) {
        try { action() } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { Toast.makeText(context, R.string.recap_failed, Toast.LENGTH_SHORT).show() }
    }
    suspend fun freshMarkdown(): String = read().joinToString("\n\n") { it.markdown() }
    LaunchedEffect(book, live, chapters, attemptNo) {
        try { blocks = read() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { loadFailed = true }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        if (uri != null) scope.launch { attempt {
            val markdown = freshMarkdown()
            withContext(Dispatchers.IO) { checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use {
                it.write(markdown.toByteArray(Charsets.UTF_8))
            } }
            Toast.makeText(context, R.string.recap_saved, Toast.LENGTH_SHORT).show()
        } }
    }
    AlertDialog(onDismissRequest = { open = false }, title = { Text(stringResource(label)) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val ready = blocks
            when {
                ready != null -> LazyColumn(
                    Modifier.weight(1f, fill = false).heightIn(max = 320.dp).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(ready) { RecapParagraph(it) }
                }
                loadFailed -> {
                    Text(stringResource(R.string.recap_preview_error), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = { attemptNo++ }) { Text(stringResource(R.string.recap_preview_retry)) }
                }
                else -> Text(stringResource(R.string.recap_preview_loading),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (ready != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { scope.launch { attempt {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard.setPrimaryClip(ClipData.newPlainText(book.title, freshMarkdown()))
                    Toast.makeText(context, R.string.recap_copied, Toast.LENGTH_SHORT).show()
                } } }) { Text(stringResource(R.string.recap_copy)) }
                TextButton(onClick = { scope.launch { attempt { picker.launch(filename) } } }) {
                    Text(stringResource(R.string.companion_export_save))
                }
                TextButton(onClick = { scope.launch { attempt {
                    val markdown = freshMarkdown()
                    val uri = withContext(Dispatchers.IO) {
                        val dir = File(context.cacheDir, "export").apply { mkdirs() }
                        val file = File.createTempFile("recap-", ".md", dir)
                        file.writeText(markdown)
                        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file, filename)
                    }
                    val intent = Intent(Intent.ACTION_SEND).setType("text/markdown")
                        .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    context.startActivity(Intent.createChooser(intent, book.title))
                } } }) { Text(stringResource(R.string.companion_export_share)) }
            }
        } },
        confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.recap_close)) } })
}
