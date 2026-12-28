package com.mozhi.reader.ai.agent

import com.mozhi.reader.core.database.entity.AnnotationEntity
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.BookSourceType
import com.mozhi.reader.core.database.entity.BookTocEntryEntity
import com.mozhi.reader.core.database.entity.ChapterEntity
import com.mozhi.reader.core.database.entity.NoteEntity
import com.mozhi.reader.core.database.entity.ReadingDailyEntity
import com.mozhi.reader.core.library.NoteRepository
import com.mozhi.reader.core.retrieval.ReadingScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderToolsetReadbackTest {
    @Test
    fun `progress overview hides next chapter with spoiler protection`() {
        val book = book(total = 3, current = 1, offset = 50, lastReadAt = 1_000)
        val text = formatProgressOverview(
            ProgressOverview(
                book = book,
                currentChapter = chapter(1, "当前章", 100),
                previousChapter = chapter(0, "上一章", 100),
                nextChapter = chapter(2, "剧透标题", 100),
                totalCharacters = 300,
                charactersBeforeCurrent = 100,
                tags = listOf("幻想"),
                readingDays = listOf(ReadingDailyEntity(1, 1, 3_600_000, 1_000)),
                noteCount = 2,
                plotSummaries = emptyList(),
                annotationCount = 3,
                currentChapterAnnotationCount = 1,
                bookmarkCount = 1
            ),
            readingScope = ReadingScope.uptoProgress(book),
            nowMillis = 1_000
        )

        assertTrue(text.contains("上一章"))
        assertTrue(text.contains("本章已读 50%"))
        assertTrue(text.contains("全书约 50%"))
        assertFalse(text.contains("剧透标题"))
        assertFalse(text.contains("NaN"))
    }

    @Test
    fun `chapter outline renders volumes and hides unread titles`() {
        val book = book(total = 4, current = 1, offset = 10, lastReadAt = 1)
        val chapters = (0..3).map { chapter(it, "章节${it + 1}", 1200) }
        val toc = listOf(
            toc(0, "第一卷", 0, null, null, true),
            toc(1, "章节1", 1, 0, 0, false),
            toc(2, "章节2", 1, 0, 1, false),
            toc(3, "第二卷剧透", 0, null, null, true),
            toc(4, "章节3剧透", 1, 3, 2, false),
            toc(5, "章节4剧透", 1, 3, 3, false)
        )

        val text = formatChapterOutline(book, chapters, toc, readingScope = ReadingScope.uptoProgress(book)).content

        assertTrue(text.contains("【第一卷】#1-#2"))
        assertTrue(text.contains("后面还有 2 章尚未读到"))
        assertFalse(text.contains("第二卷剧透"))
        assertFalse(text.contains("章节3剧透"))
    }

    @Test
    fun `chapter outline enforces character cap`() {
        val chapters = (0 until 300).map { chapter(it, "很长的章节标题-${"x".repeat(30)}-$it", 2000) }
        val text = formatChapterOutline(
            book(total = 300, current = 299, offset = 1, lastReadAt = 1),
            chapters,
            emptyList(),
            fromChapter = 1,
            toChapter = 300,
            readingScope = ReadingScope.WholeBook
        ).content
        assertTrue(text.length <= 6_000)
        assertTrue(text.contains("目录内容未完"))
        val next = Regex("from_chapter=(\\d+)").find(text)?.groupValues?.get(1)?.toInt()
        assertTrue(next != null && next in 2..300)
    }

    @Test
    fun `annotation list filters authors and omits zero replies`() = runBlocking {
        val user = annotation(1, null, "用户划线", "用户想法")
        val ai = annotation(2, 9, "AI 划线", "")
        val text = formatAnnotationList("书", 1, 1, sequenceOf(user, ai), "user") { mapOf(2L to 3) }
        assertTrue(text.contains("用户划线"))
        assertFalse(text.contains("AI 划线"))
        assertFalse(text.contains("讨论 0 条"))
    }

    @Test
    fun `large annotation lists count every match but fetch discussion counts only for the possible preview`() = runBlocking {
        val rows = (1L..10_000L).asSequence().map { id ->
            annotation(id, if (id % 2 == 0L) null else 3L, "x", if (id % 5 == 0L) "CAFÉ" else "")
        }
        var requests = 0
        val text = formatAnnotationList("书", 1, 3, rows, author = "user", query = "café") { ids ->
            requests++
            assertEquals((10L..500L step 10).toList(), ids)
            mapOf(10L to 2)
        }
        assertEquals(1, requests)
        assertEquals("《书》第 1-3 章 的划线批注（1000 条）：", text.lineSequence().first())
        assertTrue(text.contains("#10 第 1 章 · 用户 · 讨论 2 条"))
        assertTrue(text.endsWith("批注列表已截断，请缩小章节范围或增加关键词后重试。"))
    }

    @Test
    fun `annotation line cutoff preserves a partial last row and original continuation`() = runBlocking {
        suspend fun render(count: Int) = formatAnnotationList("书", 1, 1,
            (1L..count.toLong()).asSequence().map { annotation(it, null, "x", "") }) { emptyMap() }
        assertTrue(render(49).endsWith("#49 第 1 章 · 用户\n  引文：x"))
        assertTrue(render(50).endsWith("#50 第 1 章 · 用户\n批注列表已截断，请缩小章节范围或增加关键词后重试。"))
        val empty = formatAnnotationList("书", 1, 1, sequenceOf(annotation(1, null, "a", "")), query = "b") {
            error("No matches must not query reply counts")
        }
        assertEquals("《书》第 1 章 还没有符合条件的划线批注。", empty)
    }

    @Test
    fun `a many-volume outline does not traverse a copy of every remaining chapter for each volume`() {
        val volumes = 80
        val width = 12
        val chapters = (0 until volumes * width).map { chapter(it, "章节$it", 12) }
        val entries = buildList {
            repeat(volumes) { v ->
                val parent = size
                add(toc(size, "卷$v", 0, null, null, true))
                repeat(width) { n -> add(toc(size, "章$n", 1, parent, v * width + n, false)) }
            }
        }
        var reads = 0
        val counted = object : AbstractList<BookTocEntryEntity>() {
            override val size: Int get() = entries.size
            override fun get(index: Int) = entries[index].also { reads++ }
        }

        val result = formatChapterOutline(book(chapters.size, 0, 0, 0), chapters, counted,
            1, chapters.size, level = "volume", readingScope = ReadingScope.WholeBook).content
        assertTrue(result.contains("【卷0】#1-#12"))
        assertTrue(result.contains("【卷79】#949-#960"))
        assertTrue("Unexpected repeated traversal: $reads reads for ${entries.size} entries", reads < 4 * entries.size)
    }

    @Test
    fun `volume spans include the parent and nested descendants but not adjacent trees`() {
        val chapters = (0..8).map { chapter(it, "章$it", 20) }
        val entries = listOf(
            toc(0, "甲", 0, null, 6, true), toc(1, "", 1, 0, null, true),
            toc(2, "较早", 2, 1, 1, false), toc(3, "较晚", 2, 1, 5, false),
            toc(4, "没有章节的分卷", 0, null, null, true), toc(5, "外章", 0, null, 8, false)
        )
        val text = formatChapterOutline(book(9, 0, 0, 0), chapters, entries,
            1, 9, level = "volume", readingScope = ReadingScope.WholeBook).content
        assertTrue(text.endsWith("【甲】#2-#7\n【未命名分卷】#2-#6"))
        assertFalse(text.contains("没有章节的分卷"))
    }

    @Test
    fun `reply count cancellation is not turned into a successful partial list`() = runBlocking {
        val cancelled = java.util.concurrent.CancellationException("test")
        val failure = runCatching {
            formatAnnotationList("书", 1, 1, sequenceOf(annotation(1, null, "x", ""))) { throw cancelled }
        }.exceptionOrNull()
        assertTrue(failure === cancelled)
    }

    @Test
    fun `note index marks handwritten note read only`() {
        val text = formatNoteIndex(listOf(note(id = 7, personaId = null)), nowMillis = 1000)
        assertTrue(text.contains("用户手写（只读，不可改写）"))
    }

    @Test
    fun `note write target updates own latest and rejects user note`() {
        val own = note(id = 8, personaId = 3)
        val user = note(id = 7, personaId = null)
        assertTrue(resolveNoteWriteTarget(null, own, 1, 3, NoteRepository.KIND_NOTE, false) is NoteWriteTarget.Update)
        assertTrue(resolveNoteWriteTarget(user, null, 1, 3, NoteRepository.KIND_NOTE, false) is NoteWriteTarget.Reject)
        assertTrue(resolveNoteWriteTarget(null, own, 1, 3, NoteRepository.KIND_NOTE, true) is NoteWriteTarget.Create)
    }

    private fun book(total: Int, current: Int, offset: Int, lastReadAt: Long) = BookEntity(
        id = 1,
        title = "测试书",
        author = "作者",
        coverPath = null,
        epubPath = "book.epub",
        sourceType = BookSourceType.EPUB,
        importedAt = 1,
        totalChapters = total,
        lastReadChapterIndex = current,
        lastReadCharOffset = offset,
        lastReadAt = lastReadAt
    )

    private fun chapter(index: Int, title: String, chars: Int) = ChapterEntity(
        id = index.toLong() + 1,
        bookId = 1,
        chapterIndex = index,
        title = title,
        href = "",
        charCount = chars
    )

    private fun toc(order: Int, title: String, depth: Int, parent: Int?, chapter: Int?, children: Boolean) =
        BookTocEntryEntity(
            id = order.toLong() + 1,
            bookId = 1,
            orderIndex = order,
            title = title,
            href = "",
            depth = depth,
            parentOrderIndex = parent,
            chapterIndex = chapter,
            hasChildren = children
        )

    private fun annotation(id: Long, personaId: Long?, quote: String, note: String) = AnnotationEntity(
        id = id,
        bookId = 1,
        personaId = personaId,
        chapterIndex = 0,
        startCharOffset = 0,
        endCharOffset = quote.length,
        selectedText = quote,
        note = note,
        createdAt = id
    )

    private fun note(id: Long, personaId: Long?) = NoteEntity(
        id = id,
        bookId = 1,
        personaId = personaId,
        title = "标题",
        contentMarkdown = "# 摘要\n正文",
        kind = NoteRepository.KIND_NOTE,
        createdAt = 1,
        updatedAt = 1
    )
}
