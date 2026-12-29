package com.mozhi.reader.feature.reader

/** The explicit composer action remains a normal, readable chat message across retry and resume. */
internal object PlotSummaryRequest {
    const val MESSAGE = "请生成并保存截至我当前阅读进度的剧情梗概。"
    val tools = setOf("get_reading_progress", "read_story_memory", "read_book_section", "save_plot_summary")

    fun matches(text: String): Boolean {
        val value = text.trim()
        return value == MESSAGE || (value.startsWith(MESSAGE) &&
            (value.contains("最后调用 save_plot_summary") || value.contains("最后务必调用 save_plot_summary")))
    }

    const val INSTRUCTIONS = "本轮是用户明确要求整理并保存已读剧情。先查询进度，用 read_story_memory 的 overview 回顾已整理范围；若返回节选或压缩不足以覆盖剧情，按连续小范围继续 overview 后综合，不把已有章纲等同于本次已展示。缺章、摘要不够或证据冲突时，按准确章号用 detail 展开详细大纲，或用 read_book_section 从缺失范围读取已读正文（若提示未完，按 start_char 继续）。不把候选片段当作覆盖整个范围；如果前情完全不可用，再从第1章读取已读正文。不能确认完整时明确遗漏，不假称已通读。若需重试，请复用已核验资料，不另建重复梗概。最后调用 save_plot_summary 保存或更新同一份梗概。"
}
