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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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

internal fun recapMarkdown(snapshot: KnowledgeSnapshot, chapters: List<ChapterEntity>, range: String,
    edited: String, partial: String, empty: String): List<String> {
    val byIndex = chapters.associateBy { it.chapterIndex }
    return buildList {
        add("# " + snapshot.book?.title.orEmpty())
        add(range)
        for ((entry, content) in snapshot.chapters.sortedBy { it.entry.chapterIndex }) {
            val chapter = byIndex[entry.chapterIndex] ?: continue
            add("## " + chapter.title)
            val tags = listOfNotNull(edited.takeIf { content.userEdited }, partial.takeIf { entry.sourceEnd < chapter.charCount })
            if (tags.isNotEmpty()) add(tags.joinToString(" · "))
            add(content.readableOutline)
        }
        if (size == 2) add(empty)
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
    var blocks by remember(book, live, chapters) { mutableStateOf<List<String>?>(null) }
    val filename = conversationExportFileName(book.title, "book", "recap")
    suspend fun read(): List<String> {
        val snapshot = load()
        check(snapshot.book?.id == book.id)
        val boundary = checkNotNull(snapshot.readingScope)
        val range = rangeFormat.format(boundary.maxChapterIndex + 1, boundary.maxCharOffset)
        return recapMarkdown(snapshot, chapters, range, edited, partial, empty)
    }
    suspend fun attempt(action: suspend () -> Unit) {
        try { action() } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { Toast.makeText(context, R.string.recap_failed, Toast.LENGTH_SHORT).show() }
    }
    LaunchedEffect(book, live, chapters) { attempt { blocks = read() } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        if (uri != null) scope.launch { attempt {
            val markdown = read().joinToString("\n\n")
            withContext(Dispatchers.IO) { checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use {
                it.write(markdown.toByteArray(Charsets.UTF_8))
            } }
            Toast.makeText(context, R.string.recap_saved, Toast.LENGTH_SHORT).show()
        } }
    }
    AlertDialog(onDismissRequest = { open = false }, title = { Text(stringResource(label)) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LazyColumn(Modifier.heightIn(max = 260.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(blocks.orEmpty()) { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(enabled = blocks != null, onClick = { scope.launch { attempt {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard.setPrimaryClip(ClipData.newPlainText(book.title, read().joinToString("\n\n")))
                    Toast.makeText(context, R.string.recap_copied, Toast.LENGTH_SHORT).show()
                } } }) { Text(stringResource(R.string.recap_copy)) }
                TextButton(enabled = blocks != null, onClick = { scope.launch { attempt { picker.launch(filename) } } }) {
                    Text(stringResource(R.string.companion_export_save))
                }
                TextButton(enabled = blocks != null, onClick = { scope.launch { attempt {
                    val markdown = read().joinToString("\n\n")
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
