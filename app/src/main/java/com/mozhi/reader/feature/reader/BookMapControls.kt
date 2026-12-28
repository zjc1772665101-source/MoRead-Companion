package com.mozhi.reader.feature.reader

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mozhi.reader.ai.knowledge.BookMapWorker
import com.mozhi.reader.ai.knowledge.BookMapConsent
import kotlinx.coroutines.CancellationException
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.ChapterEntity

@Composable
internal fun BookMapControls(book: BookEntity?, chapters: List<ChapterEntity>, palette: ReaderPalette) {
    if (book == null || chapters.isEmpty()) return
    val context = LocalContext.current.applicationContext
    // The sheet can be previewed without a WorkManager (e.g. visual tests).
    val manager = remember(context) { runCatching { WorkManager.getInstance(context) }.getOrNull() }
    val flow = remember(manager, book.id) { manager?.getWorkInfosForUniqueWorkFlow(BookMapWorker.name(book.id)) }
    val work = flow?.collectAsStateWithLifecycle(emptyList())?.value.orEmpty()
    val active = work.firstOrNull { !it.state.isFinished }
    val recent = active ?: work.lastOrNull()
    val data = recent?.let { if (it.state.isFinished) it.outputData else it.progress }
    val count = data?.getInt("n", 0) ?: 0
    val total = data?.getInt("total", 0) ?: 0
    val status = when (recent?.state) {
        WorkInfo.State.RUNNING -> "正在整理 · $count / ${total.takeIf { it > 0 } ?: "…"} 章"
        WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> "已排队，连接网络后继续"
        WorkInfo.State.SUCCEEDED -> "已整理 $count 章"
        WorkInfo.State.FAILED -> "未完成 · 可继续"
        WorkInfo.State.CANCELLED -> "已暂停 · 完成部分仍保留"
        else -> "陪读前情与原文索引"
    }
    BookMapPanel(book,chapters,palette,status,active!=null,manager!=null,
        if(recent?.state==WorkInfo.State.FAILED) data?.getString("reason").orEmpty() else "",
        pause={ manager?.cancelUniqueWork(BookMapWorker.name(book.id)); Unit },
        prepare={ BookMapWorker.preview(context,book.id) },
        start={whole,last,end,revision -> BookMapWorker.start(context,book.id,whole,last,end,revision)})
}

@Composable
internal fun BookMapPanel(book:BookEntity,chapters:List<ChapterEntity>,palette:ReaderPalette,status:String,
    active:Boolean, available:Boolean, failure:String, pause:()->Unit,
    prepare:suspend ()->BookMapConsent, start:(Boolean,Int,Int,String)->Unit) {
    var open by rememberSaveable(book.id) { mutableStateOf(false) }
    var whole by rememberSaveable(book.id) { mutableStateOf(false) }
    var consent by remember(book.id) { mutableStateOf<BookMapConsent?>(null) }
    var sourceError by remember(book.id) { mutableStateOf("") }
    LaunchedEffect(open,book.id) {
        consent=null; sourceError=""
        if (open) try {
            consent=prepare()
        } catch (cancelled:CancellationException) { throw cancelled }
          catch (_:Exception) { sourceError="正文无法核对，请重新打开或导入本书。" }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal=20.dp), verticalAlignment=Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("故事地图", style=MaterialTheme.typography.titleSmall, color=palette.onBackground)
            Text(status, style=MaterialTheme.typography.labelSmall, color=palette.muted)
        }
        if (!active) TextButton(onClick={ whole=false; consent=null; sourceError=""; open = true }, enabled=available) { Text("预处理",color=palette.accent) }
        else TextButton(onClick=pause) { Text("暂停",color=palette.accent) }
    }
    if (open) {
        val confirmed = consent
        val chosen = confirmed?.book
        val last = if (whole) confirmed?.chapters?.maxOfOrNull { it.chapterIndex } ?: -1 else chosen?.maxReachedChapterIndex ?: -1
        val end = if (whole) Int.MAX_VALUE else chosen?.maxReachedCharOffset ?: 0
        val target = confirmed?.chapters.orEmpty().filter { it.chapterIndex <= last &&
            (whole || it.chapterIndex != last || it.charCount == 0 || end > 0) }
        val chars = target.sumOf { if (!whole && it.chapterIndex == last) minOf(end,it.charCount).toLong() else it.charCount.toLong() }
        AlertDialog(onDismissRequest={ open=false }, title={Text("提前整理故事地图")}, text={
            Column {
                Text("逐章提炼人物变化、事件和线索，聊天时再回到有依据的原句。",style=MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                listOf(false to "只整理已读", true to "预处理整本").forEach { (option,label) ->
                    Row(Modifier.fillMaxWidth().selectable(selected=whole==option,role=Role.RadioButton,onClick={whole=option}).padding(vertical=6.dp),
                        verticalAlignment=Alignment.CenterVertically) {
                        RadioButton(selected=whole==option,onClick=null); Spacer(Modifier.width(8.dp)); Text(label)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(if (confirmed != null) "${target.size} 个目录项 · 最多约 ${chars} 字原文。使用已配置的轻量模型，按服务商计费，长章会拆分，每满 8 个连续完整章节还会合成区间前情。已缓存的章节不重复提交。" else sourceError.ifBlank { "正在核对正文与处理范围…" },style=MaterialTheme.typography.bodySmall)
                if (whole) Text("包含未读正文，会发送给上述模型。预处理不会改变阅读进度，未读摘要与批注不得提前出现。",style=MaterialTheme.typography.bodySmall)
                if (failure.isNotEmpty()) Text(failure,color=MaterialTheme.colorScheme.error)
            }
        },confirmButton={ TextButton(onClick={confirmed?.let { start(whole,last,end,it.revision); open=false }},
            enabled=confirmed!=null && target.isNotEmpty() && available){Text("开始 / 继续")} }, dismissButton={TextButton(onClick={open=false}){Text("取消")}})
    }
}
