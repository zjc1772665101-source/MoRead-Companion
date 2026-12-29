package com.mozhi.reader.ai.agent

import com.mozhi.reader.ai.client.ToolSpec
import com.mozhi.reader.ai.knowledge.StoryMap
import com.mozhi.reader.ai.knowledge.StoryOverviewMode
import com.mozhi.reader.ai.knowledge.StoryMemoryShelf
import com.mozhi.reader.core.library.LibraryRepository
import com.mozhi.reader.core.database.dao.StoryIndexRevision
import com.mozhi.reader.core.retrieval.ReadingScope
import com.mozhi.reader.core.retrieval.Bm25LexicalRecall
import com.mozhi.reader.core.retrieval.RetrievalCandidate
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

/** Read existing long memory using the same agent; never queue new inference. */
internal class ReadStoryMemoryTool(
    private val bookId: Long,
    private val library: LibraryRepository,
    private val shelf: StoryMemoryShelf,
    private val frozenScope: ReadingScope,
    private val currentScope: suspend () -> ReadingScope
) : AgentTool {
    companion object { const val DISPLAY_NAME = "回查故事前情" }
    override val displayName = DISPLAY_NAME
    override val spec = ToolSpec("read_story_memory",
        "查询已整理的前情，不生成新章纲、不代替原文。overview 返回短摘要、合卷、缺失章节；index 按人物、线索或事件查候选章；detail 展开指定章的详细大纲和原文证据。章号从1开始。索引无命中、缺章或证据冲突时用 search_book 扩大检索 / read_book_section 核对；精确定位或计数用 grep_book。概括已读剧情先 overview，再补齐缺章；不要重复通读已有完整大纲的正文。",
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("mode") {
                    put("type", "string")
                    putJsonArray("enum") { add("overview"); add("index"); add("detail") }
                }
                putJsonObject("query") { put("type", "string"); put("description", "index 的查询，或 detail 优先展开的线索，最多800字符") }
                putJsonObject("from_chapter") { put("type", "integer"); put("description", "起始章号，默认1；detail 必填") }
                putJsonObject("to_chapter") { put("type", "integer"); put("description", "末章号，overview/index默认可读末章，detail默认起始章") }
            }
            putJsonArray("required") { add("mode") }
        })

    override suspend fun execute(arguments: JsonObject): ToolResult {
        return try { read(arguments) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { ToolResult.Failure("STORY_UNAVAILABLE", "前情暂不可用或正文已变化，请改用正文工具核对。") }
    }

    private suspend fun read(args: JsonObject): ToolResult {
        val mode = (args["mode"] as? JsonPrimitive)?.contentOrNull ?: return invalid("缺少查询方式")
        val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L }
            ?: return ToolResult.Failure("SOURCE_MISSING", "本书正文已移除。")
        val allowed = frozenScope.intersect(currentScope())
        val last = allowed.clampLastChapter(book.totalChapters)
        val from = (args["from_chapter"] as? JsonPrimitive)?.intOrNull
        if (mode == "detail" && from == null) return invalid("detail 请指定章节")
        val firstNo = from ?: 1
        val endNo = (args["to_chapter"] as? JsonPrimitive)?.intOrNull ?: if (mode=="detail") firstNo else last+1
        if (firstNo < 1 || endNo < firstNo || endNo > last+1 || book.totalChapters <= 0)
            return invalid("章节范围无效或超出可读范围")
        val first = firstNo-1
        val end = endNo-1
        val scope = allowed.intersect(ReadingScope.upto(end,Int.MAX_VALUE))
        val revision = library.bookTextRevision(bookId)
        val through = if (mode == "detail") last else end
        val stamp = StoryIndexRevision.current(bookId,through)
        val content: String
        val partial: Boolean
        when (mode) {
            "overview" -> {
                val index = shelf.index(bookId,revision,end)
                val chapters = library.getChapters(bookId).filter { it.chapterIndex in first..end }
                val ends = index.coveredEnds(scope)
                val expected = chapters.associate { chapter -> chapter.chapterIndex to
                    (if (chapter.chapterIndex == scope.maxChapterIndex) minOf(chapter.charCount,scope.maxCharOffset) else chapter.charCount) }
                // Absent metadata, a partial recap, or a still-hidden batch horizon is a gap.
                val gaps = (first..end).filter { chapter ->
                    val need = expected[chapter]
                    need == null || need > 0 && (ends[chapter] ?: 0) < need
                }
                val timeline = StoryMap.overview(index.leaves(scope,first), end, 9600, first)
                val compact = timeline.mode != StoryOverviewMode.BRIEFS
                // Coverage of stored source and coverage of this output are independent.
                partial = gaps.isNotEmpty() || compact
                content = buildString {
                    append("前情来源范围：第 ${first+1}–${end+1} 章；以下是已校验来源的短摘要/合卷，不是原文。\n")
                    append(if (gaps.isNotEmpty()) "未完整整理、需读取原文补齐的章：" + storyRanges(gaps.take(256)) +
                        (if(gaps.size > 256) "（共${gaps.size}章，只列出前256个缺章；请分段 overview 获取完整缺章列表）" else "") + "。\n"
                           else "源记忆覆盖此范围的正文，已存章纲无需重新生成。\n")
                    append(when (timeline.mode) {
                        StoryOverviewMode.BRIEFS -> "本次给出全部可用章的短摘要。\n"
                        StoryOverviewMode.BANDS -> "本次为合卷压缩，不逐章展开；需全面细节时按连续小范围重复 overview 或 detail。\n"
                        StoryOverviewMode.COMPRESSED -> "本次每个可用章均有记录，但文字已进一步压缩；需要完整细节请按章 detail 或分段 overview。\n"
                        StoryOverviewMode.SELECTION -> "本次仅为部分代表性章的节选，未覆盖每章。请按连续小范围（例如8–16章）多次 overview，再综合；不要把节选当完整读过。\n"
                        StoryOverviewMode.NONE -> "本次没有可用的时间线，需检查缺章或查正文。\n"
                    })
                    append("摘要和线索不是全部细节；对具体问题可展开 detail 或核对原文。\n").append(timeline.text)
                }
            }
            "index" -> {
                val query = (args["query"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
                if (query.isEmpty() || query.length > 800) return invalid("index 请提供1–800字符的查询")
                val candidates = shelf.index(bookId,revision,end).route(scope,query,first,8)
                partial = true
                content = if (candidates.isEmpty()) "前情索引没有候选，不代表书中不存在。请改用 search_book 或 grep_book 扩大核对。"
                    else candidates.joinToString("\n\n", prefix = "候选章（非穷举，索引相关不等于事实成立）：\n") {
                        "第 ${it.chapter+1} 章：" + StoryMap.clip(it.outline,600)
                    } + "\n需要具体细节时展开 detail；没有确证不要猜测，应核对原文。"
            }
            "detail" -> {
                val pageEnd = minOf(end,first+1)
                val values = shelf.details(bookId,allowed,(first..pageEnd).toList(),revision).associateBy { it.entry.chapterIndex }
                val ends = (first..pageEnd).associateWith { chapter ->
                    library.getChapter(bookId,chapter)?.let {
                        if(chapter == allowed.maxChapterIndex) minOf(it.charCount,allowed.maxCharOffset) else it.charCount
                    }
                }
                val gaps = (first..pageEnd).filter { chapter ->
                    val needed = ends[chapter]
                    val value = values[chapter]
                    needed == null || needed > 0 && (value == null || value.excerptsOnly || value.entry.sourceEnd < needed)
                }
                partial = pageEnd < end || gaps.isNotEmpty()
                content = buildString {
                    for (chapter in first..pageEnd) {
                        append("【第 ${chapter+1} 章】\n")
                        val value = values[chapter]
                        if(value == null) { append("没有当前范围内可用大纲；请查原文。\n"); continue }
                        append(if(value.excerptsOnly) "批次后文尚未进入当前范围，只显示本章原文。\n"
                            else "章纲（覆盖前 ${value.entry.sourceEnd} 字符；不是逐字原文）：\n")
                        append(value.content.readableOutline).append('\n')
                        if(chapter in gaps) append("本章大纲并未覆盖当前可读正文的全部范围；缺失部分请按原文章内偏移继续核对。\n")
                        val facts = StoryMap.from(value).facts
                        val query = (args["query"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(800)
                        val preferred = if (query.isBlank()) emptyList() else Bm25LexicalRecall.rank(
                            facts.mapIndexed { i,f -> RetrievalCandidate(bookId,chapter,i,f.text+" "+f.quote) },query,8
                        ).map { facts[it.chunkIndex] }
                        val landmarks = if(facts.isEmpty()) emptyList() else listOf(facts.first(),facts[facts.size/2],facts.last())
                        val selected = (preferred+landmarks+facts).distinct().take(8)
                        selected.forEach { fact ->
                            append("原文依据 [${fact.start}, ${fact.end}): ").append(fact.quote).append('\n')
                        }
                        if(selected.size < facts.size) append("另有未展开的依据；可按具体线索 detail(query) 或核对原文。\n")
                    }
                    if(pageEnd < end) append("尚有后续章；继续 detail 的 from_chapter = ${pageEnd+2}。")
                }
            }
            else -> return invalid("不支持的查询方式")
        }
        if (!currentScope().contains(if (mode == "detail") allowed else scope) || !shelf.isSourceCurrent(bookId,revision,stamp,through))
            return ToolResult.Failure("STORY_CHANGED", "阅读位置或前情已改变，旧结果未返回，请重试。")
        return ToolResult.Success(content, partial = partial)
    }

    private fun invalid(reason: String) = ToolResult.Failure("INVALID_ARGUMENT",reason)
}

internal fun storyRanges(chapters: List<Int>): String {
    if(chapters.isEmpty()) return "无"
    val sorted = chapters.distinct().sorted()
    val ranges = mutableListOf<String>()
    var first = sorted[0]
    var last = first
    fun flush() { ranges += if(first == last) "${first+1}" else "${first+1}–${last+1}" }
    for(chapter in sorted.drop(1)) {
        if(chapter != last+1) { flush(); first = chapter }
        last = chapter
    }
    flush()
    return ranges.joinToString("、")
}
