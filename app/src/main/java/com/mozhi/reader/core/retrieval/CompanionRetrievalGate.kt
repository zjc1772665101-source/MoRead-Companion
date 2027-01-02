package com.mozhi.reader.core.retrieval

/**
 * Pure runtime helpers improving companion retrieval relevance and spoiler hygiene
 * without altering imported chapter text or Room v35 schema.
 */
object CompanionRetrievalGate {
    private val BOOK_INTENT_HINT = Regex(
        "章|情节|剧情|原文|引文|原话|角色|人物|主角|伏笔|设定|章节|小说|这本书|书里|故事|前情|记忆|批注|总结|梗概|为什么|怎么|哪|谁|何时|多少次|提到|说过|发生|结局|开头|chapter|plot|quote|character|story|book|why|where|who|when",
        RegexOption.IGNORE_CASE
    )
    private val META_CHAT_ONLY = Regex(
        "复制|一键复制|排版|格式|markdown|bug|报错|异常|崩溃|软件|修改代码|改代码|修一下|测试|编译|打包|安装|继续|好的|收到|谢谢|晚安|早安|你好|嗨|哈喽|喵+|哈哈+|嘻嘻+|嗯+|哦+|ok|thanks|thank you|hi|hello|continue",
        RegexOption.IGNORE_CASE
    )
    private val AUTHOR_NOTE_QUERY = Regex(
        "作者有话说|作者的话|作者说|作者君|作者菌|作者碎碎念|番外小剧场|小剧场|附言|author'?s?\\s+note",
        RegexOption.IGNORE_CASE
    )
    private val INNER_CHAPTER_PATTERN = Regex("第[0-9一二三四五六七八九十百千两]+章")
    private val AUTHOR_NOTE_LINE_PATTERN = Regex(
        "(?im)^[\\t 　]*(?:【\\s*)?(?:作者有话说|作者的话|作者说|作者君|作者菌|作者碎碎念|番外小剧场|小剧场)(?:\\s*[:：】]|\\s*$)"
    )

    fun shouldSearchBookContext(query: String?): Boolean {
        val cleaned = query?.trim().orEmpty()
        val meaningful = cleaned.count { it.isLetterOrDigit() }
        if (meaningful < 2) return false
        if (BOOK_INTENT_HINT.containsMatchIn(cleaned)) return true
        if (cleaned.length <= 48 && META_CHAT_ONLY.containsMatchIn(cleaned)) return false
        return true
    }

    fun sanitizeChapterTitleForPrompt(title: String?): String? {
        val trimmed = title?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val embedded = if (trimmed.length > 4) INNER_CHAPTER_PATTERN.find(trimmed, startIndex = 4) else null
        val hasDialoguePollution = trimmed.contains("：*") ||
            trimmed.contains("：“") ||
            trimmed.contains("：「") ||
            trimmed.contains('\n') ||
            (trimmed.contains("……") && (trimmed.contains('：') || trimmed.contains(':')))
        if (embedded != null) {
            val prefix = trimmed.substring(0, embedded.range.first)
            val prefixPolluted = trimmed.length > 36 ||
                prefix.contains("：*") ||
                prefix.contains("：“") ||
                prefix.contains("：「") ||
                prefix.contains("……") ||
                prefix.contains('\n') ||
                prefix.contains('*')
            if (prefixPolluted) {
                val tail = trimmed.substring(embedded.range.first).trim()
                return tail.takeIf { it.length in 1..40 && !it.contains('\n') }
            }
        }
        if (hasDialoguePollution && (trimmed.length > 24 || trimmed.contains('\n'))) return null
        if (trimmed.length <= 36 && !trimmed.contains('\n')) return trimmed
        return trimmed
    }

    /**
     * Locates the UTF-16 offset where an end-of-chapter author note begins, scanning only
     * the second half of sufficiently long chapters to avoid matching in-story dialogue.
     */
    fun authorNoteStartOffset(chapterBody: String): Int? {
        if (chapterBody.length < 200) return null
        val halfStart = chapterBody.length / 2
        val match = AUTHOR_NOTE_LINE_PATTERN.findAll(chapterBody)
            .firstOrNull { it.range.first >= halfStart }
            ?: return null
        var offset = match.range.first
        while (offset < chapterBody.length && chapterBody[offset].isWhitespace()) {
            offset++
        }
        return offset
    }

    fun queryTargetsAuthorNote(query: String?): Boolean {
        val cleaned = query?.trim().orEmpty()
        return cleaned.isNotEmpty() && AUTHOR_NOTE_QUERY.containsMatchIn(cleaned)
    }
}
