package com.mozhi.reader.ai.prompt

/**
 * Shared prompt guidance for opt-in web search and webpage reading across reading entry points.
 * Keeps anti-spoiler rules and citation format consistent without inflating feature-layer Han counts.
 */
object WebSearchPrompts {
    private const val NO_SPOILER_RULE =
        "联网工具只用于查证与本书正文无关的书外知识、科学事实、历史背景、专业概念与近期资料；严禁搜索或剧透本书未读的后续剧情。"
    private const val CITATION_RULE = "回答中用到某条网页结果时，在该句末写〔来源 完整网址〕标注，不要另列网址。"

    fun libraryApiTail(webSearchEnabled: Boolean): String = if (webSearchEnabled) {
        "已开放联网工具 web_search / web_scrape，可按需查证外部论文、百科、科学事实与近期资料；$NO_SPOILER_RULE$CITATION_RULE" +
            "此入口没有长期记忆、生图、语音或写笔记工具；不要声称执行了这些操作。回复和说明保持简洁，不重复介绍工具规则。"
    } else {
        "此入口没有联网、长期记忆、生图、语音或写笔记工具；不要声称执行了这些操作。回复和说明保持简洁，不重复介绍工具规则。"
    }

    fun discussionGuidance(webSearchEnabled: Boolean, externalAcp: Boolean): String = when {
        webSearchEnabled -> "\n- 若涉及书外科学事实、历史典故、最新研究或需要查证外部资料，可调用 web_search / web_scrape；$NO_SPOILER_RULE$CITATION_RULE"
        externalAcp -> "\n- 若涉及书外事实或外部资料，可按需使用当前智能体自带的联网能力；$NO_SPOILER_RULE"
        else -> ""
    }

    fun selectionGuidance(webSearchEnabled: Boolean): String = if (webSearchEnabled) {
        "若需要核查书外概念、术语、典故或科学事实，可调用 web_search / web_scrape；$NO_SPOILER_RULE$CITATION_RULE"
    } else ""

    fun reviewGuidance(webSearchEnabled: Boolean): String = if (webSearchEnabled) {
        "\n若需核对书外事实、历史背景或引用外部资料，可调用 web_search / web_scrape，并将书外资料与书中原文、用户想法明确区分；$NO_SPOILER_RULE$CITATION_RULE"
    } else ""

    fun proactiveAnnotationGuidance(webSearchEnabled: Boolean): String = if (webSearchEnabled) {
        "需要核实书外科学事实、历史背景或专业概念时，可先调用 web_search / web_scrape 查证再写批注；$NO_SPOILER_RULE 核实后把结论自然融入 note（仍只输出规定的纯 JSON，不输出工具说明或额外文本）。"
    } else ""
}
