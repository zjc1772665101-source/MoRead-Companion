package com.mozhi.reader.core.library

/** Rule-based TXT splitting stores the heading separately from the body. */
internal fun reconstructTxtSource(chapters: List<EditableChapterDraft>): String = indexedTxtSource(chapters).text

internal data class IndexedTxtSource(val text: String, val starts: List<Int>)

internal fun indexedTxtSource(chapters: List<EditableChapterDraft>): IndexedTxtSource {
    val starts = mutableListOf<Int>()
    val text = buildString {
        chapters.sortedBy { it.index }.forEachIndexed { index, chapter ->
            if (index > 0) append("\n\n")
            val title = chapter.title.trim()
            if (title.isNotEmpty() && chapter.body.lineSequence().firstOrNull()?.trim() != title) {
                append(title).append('\n')
            }
            starts += length
            append(chapter.body)
        }
    }
    return IndexedTxtSource(text, starts)
}
