package com.mozhi.reader.core.library

import com.mozhi.reader.core.database.entity.*
import org.junit.Assert.*
import org.junit.Test

class ChapterRelocationTest {
    private val before = listOf(EditableChapterDraft(0, "一", "", "甲乙甲乙"))
    private val after = listOf(EditableChapterDraft(0, "一", "", "甲乙"), EditableChapterDraft(1, "二", "", "甲乙"))
    private val move = ChapterRelocation(before, listOf(0), after, listOf(0, 2))
    private val note = AnnotationEntity(id = 6, bookId = 7, chapterIndex = 0, startCharOffset = 2,
        endCharOffset = 4, selectedText = "甲乙", sourceScopeChapterIndex = 0, sourceScopeCharOffset = 4, createdAt = 0)

    @Test fun repeatedQuotesFollowAbsoluteOffsetsAndPreserveIdentity() {
        val moved = requireNotNull(move.annotation(note))
        assertEquals(6L, moved.id)
        assertEquals(1, moved.chapterIndex)
        assertEquals(0, moved.startCharOffset)
        assertEquals(1, moved.sourceScopeChapterIndex)
        assertEquals(2, moved.sourceScopeCharOffset)
        assertEquals("甲乙", ReaderTextAnchorCodec.decode(moved.textAnchorJson)?.quote)
        val reply = AnnotationReplyEntity(annotationId = 6, contentMarkdown = "嗯", createdAt = 1,
            mediaJson = AnnotationMedia(audioPath = "voice", replyScopeChapter = 0, replyScopeOffset = 4).encode())
        val movedReply = AnnotationMedia.decode(requireNotNull(move.reply(reply)).mediaJson)
        assertEquals("voice", movedReply.audioPath)
        assertEquals(1, movedReply.replyScopeChapter)
        assertEquals(2, movedReply.replyScopeOffset)
    }

    @Test fun crossBoundaryAndStaleRecordsCannotBeApplied() {
        assertNull(move.annotation(note.copy(startCharOffset = 1, selectedText = "乙甲乙")))
        assertNull(move.annotation(note.copy(selectedText = "错位")))
        assertNull(move.annotation(note.copy(sourceScopeCharOffset = null)))
        assertNull(move.bookmark(BookmarkEntity(bookId = 7, chapterIndex = 0, charOffset = 2,
            locatorJson = "legacy", label = "旧", createdAt = 1)))
    }
}
