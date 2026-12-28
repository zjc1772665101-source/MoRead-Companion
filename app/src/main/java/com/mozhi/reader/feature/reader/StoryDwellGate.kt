package com.mozhi.reader.feature.reader

import com.mozhi.reader.core.database.entity.AnnotationEntity
import com.mozhi.reader.core.retrieval.AnnotationVisibility
import com.mozhi.reader.core.retrieval.ReadingScope

/** A background job, nearby off-screen annotation, or old hand-written note is not a dwell event. */
internal object StoryDwellGate {
    fun noticeAnchorVisible(note: AnnotationEntity?, chapter: Int, start: Int, end: Int): Boolean =
        note != null && chapter >= 0 && end > start && start >= 0 &&
            note.chapterIndex == chapter && note.startCharOffset >= start &&
            note.endCharOffset > note.startCharOffset && note.endCharOffset <= end &&
            AnnotationVisibility.isVisible(note, ReadingScope.upto(chapter, end))

    fun choose(rows: List<AnnotationEntity>, allowed: Set<Long>, chapter: Int, start: Int, end: Int, alreadyShown:Set<Long> = emptySet()): AnnotationEntity? {
        if (end <= start || start < 0 || chapter < 0) return null
        val scope = ReadingScope.upto(chapter, end)
        return rows.asSequence().filter { n -> n.id !in alreadyShown && n.proactiveJobId != null && n.personaId in allowed &&
            n.chapterIndex == chapter && n.note.isNotBlank() && n.startCharOffset >= start &&
            n.endCharOffset in (n.startCharOffset+1)..end && n.sourceScopeChapterIndex != null &&
            n.sourceScopeCharOffset != null && AnnotationVisibility.isVisible(n, scope) }
            .minByOrNull { it.startCharOffset }
    }
}
