package com.mozhi.reader.feature.reader

import com.mozhi.reader.ai.acp.AcpMessageItem
import com.mozhi.reader.ai.acp.AcpToolCallState
import com.mozhi.reader.ai.acp.FREE_CHAT_USER_END
import com.mozhi.reader.ai.acp.FREE_CHAT_USER_START
import com.mozhi.reader.ai.acp.FREE_CHAT_WRAP_END
import com.mozhi.reader.ai.acp.FREE_CHAT_WRAP_START
import com.mozhi.reader.ai.acp.shouldPrefetchAcpBookEvidence
import com.mozhi.reader.ai.companion.CompanionFootnotes
import com.mozhi.reader.core.database.entity.MessageEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTurnNavigatorAndCopyTest {

    @Test
    fun extractsCompanionTurnAnchorsAndComputesActiveTurn() {
        val m1 = MessageEntity(id = 1, conversationId = 1, role = "user", content = "First question", createdAt = 1000L)
        val m2 = MessageEntity(id = 2, conversationId = 1, role = "assistant", content = "First line\nSecond line", createdAt = 2000L)
        val m3 = MessageEntity(id = 3, conversationId = 1, role = "user", content = "Second question", createdAt = 3000L)
        val timeline = listOf(
            CompanionTimelineItem.Bubble(m1),
            CompanionTimelineItem.Bubble(m2),
            CompanionTimelineItem.Bubble(m3)
        )
        val entries = buildCompanionChatEntries(
            timeline = timeline,
            liveSteps = emptyList(),
            liveReasoning = null,
            streamingText = "Streaming reply...",
            isStreaming = true,
            toolStatus = null,
            thinkingLabel = "thinking",
            error = null,
            greeting = null,
            embeddingProgress = null,
            sceneQuote = "Chapter 1",
            multiBubble = true
        )
        val anchors = extractCompanionTurnAnchors(entries)
        assertEquals(2, anchors.size)
        assertEquals(1, anchors[0].turnNumber)
        assertEquals("First question", anchors[0].questionPreview)
        assertEquals("First line", anchors[0].answerPreview)
        assertFalse(anchors[0].isLive)
        assertEquals(2, anchors[1].turnNumber)
        assertEquals("Second question", anchors[1].questionPreview)
        assertEquals("Streaming reply...", anchors[1].answerPreview)
        assertTrue(anchors[1].isLive)

        assertEquals(1, activeTurnNumber(anchors, 0))
        assertEquals(1, activeTurnNumber(anchors, anchors[0].targetIndex))
        assertEquals(2, activeTurnNumber(anchors, anchors[1].targetIndex + 1))
        assertNull(activeTurnNumber(emptyList(), 0))
    }

    @Test
    fun extractsAcpTurnAnchorsAndExportsMarkdownWithoutInjectionSentinels() {
        val wrapped = "$FREE_CHAT_WRAP_START\nSYSTEM_MASK_SECRET\n$FREE_CHAT_USER_START\nActual question\n$FREE_CHAT_USER_END\n$FREE_CHAT_WRAP_END"
        val messages = listOf(
            AcpMessageItem(id = "u1", role = "user", text = wrapped, createdAt = 1000L),
            AcpMessageItem(
                id = "a1",
                role = "assistant",
                text = "Full assistant answer",
                thought = "Hidden reasoning",
                toolCalls = listOf(AcpToolCallState(toolCallId = "t1", title = "Read file", name = "read")),
                createdAt = 2000L
            )
        )
        val anchors = extractAcpTurnAnchors(messages, liveTurnId = null)
        assertEquals(1, anchors.size)
        assertEquals("Actual question", anchors[0].questionPreview)
        assertEquals("Full assistant answer", anchors[0].answerPreview)

        val labels = TranscriptLabels(
            userName = "Me",
            assistantName = "Agent",
            subtitle = "Free chat with Agent",
            exportedLine = "Exported now",
            reasoning = "Reasoning",
            tools = { "Tools: ${it.joinToString(", ")}" },
            voice = "Voice",
            widget = "Widget",
            image = "Image",
            attachment = { "Attachment: $it" }
        )
        val cleanMd = buildAcpConversationMarkdown("Title", messages, labels, includeProcess = false) { "12:00" }
        assertTrue(cleanMd.contains("# Title"))
        assertTrue(cleanMd.contains("Actual question"))
        assertTrue(cleanMd.contains("Full assistant answer"))
        assertFalse(cleanMd.contains("SYSTEM_MASK_SECRET"))
        assertFalse(cleanMd.contains(FREE_CHAT_WRAP_START))
        assertFalse(cleanMd.contains("Hidden reasoning"))
        assertFalse(cleanMd.contains("Read file"))

        val fullMd = buildAcpConversationMarkdown("Title", messages, labels, includeProcess = true) { "12:00" }
        assertTrue(fullMd.contains("Hidden reasoning"))
        assertTrue(fullMd.contains("Read file"))
        assertFalse(fullMd.contains("SYSTEM_MASK_SECRET"))

        val secretMessages = listOf(
            AcpMessageItem(id = "u2", role = "user", text = "Here is sk-usersecret9876543210", createdAt = 3000L),
            AcpMessageItem(
                id = "a2",
                role = "assistant",
                text = "Reply with Bearer assistant_tok_123456 and normal words",
                thought = """{"api_key":"thought_key_secret"}""",
                toolCalls = listOf(AcpToolCallState(toolCallId = "t2", title = "GET https://u:pw99@host?token=qtok99", name = "fetch")),
                createdAt = 4000L
            )
        )
        val redactedMd = buildAcpConversationMarkdown(
            "Export Bearer title_secret_987",
            secretMessages,
            labels,
            includeProcess = true
        ) { "12:01" }
        assertFalse(redactedMd.contains("title_secret_987"))
        assertFalse(redactedMd.contains("sk-usersecret9876543210"))
        assertFalse(redactedMd.contains("assistant_tok_123456"))
        assertFalse(redactedMd.contains("thought_key_secret"))
        assertFalse(redactedMd.contains("pw99"))
        assertFalse(redactedMd.contains("qtok99"))
        assertTrue(redactedMd.contains("normal words"))
    }

    @Test
    fun wholeCompanionMessageCopyTextStripsBlockAndVoiceMarkers() {
        val raw = "[整段]\n第一段分析\n第二行内容\n[/整段]\n[语音] 轻声一句"
        val copied = wholeCompanionMessageCopyText(raw, CompanionFootnotes.Dialect.READER)
        assertFalse(copied.contains("[整段]"))
        assertFalse(copied.contains("[/整段]"))
        assertFalse(copied.contains("[语音]"))
        assertTrue(copied.contains("第一段分析"))
        assertTrue(copied.contains("第二行内容"))
        assertTrue(copied.contains("轻声一句"))
    }

    @Test
    fun prefetchRouterSkipsMetaChatAndShortReactionsButKeepsBookQuestions() {
        assertFalse(shouldPrefetchAcpBookEvidence("喵"))
        assertFalse(shouldPrefetchAcpBookEvidence("？？？"))
        assertFalse(shouldPrefetchAcpBookEvidence("写成便于一键复制的格式"))
        assertFalse(shouldPrefetchAcpBookEvidence("修一下这个 bug"))
        assertFalse(shouldPrefetchAcpBookEvidence("谢谢"))
        assertTrue(shouldPrefetchAcpBookEvidence("第 12 章为什么会出现蓝绳？"))
        assertTrue(shouldPrefetchAcpBookEvidence("张小敬在西市遇到了谁"))
        assertTrue(shouldPrefetchAcpBookEvidence("把第10章的剧情用markdown格式总结一下"))
    }

    @Test
    fun acpExportFileNameAndSubtitleSanitizeSensitiveTokens() {
        val rawTitle = "Debug token=example_secret_val"
        val rawAgent = "Agent Bearer agent_tok_987"
        val safeTitle = com.mozhi.reader.ai.acp.sanitizeAcpSensitiveText(rawTitle).trim()
        val safeAgent = com.mozhi.reader.ai.acp.sanitizeAcpSensitiveText(rawAgent).trim()
        val fileName = conversationExportFileName(safeTitle, "chat", "20270102-1200")
        assertFalse(fileName.contains("example_secret_val"))
        assertFalse(safeAgent.contains("agent_tok_987"))
        val labels = TranscriptLabels(
            userName = "Me",
            assistantName = safeAgent,
            subtitle = "Free chat with $safeAgent",
            exportedLine = "Now",
            reasoning = "R",
            tools = { "" },
            voice = "V",
            widget = "W",
            image = "I",
            attachment = { it }
        )
        val md = buildAcpConversationMarkdown(
            safeTitle,
            listOf(AcpMessageItem(id = "1", role = "assistant", text = "safe reply")),
            labels,
            includeProcess = false
        ) { "12:00" }
        assertFalse(md.contains("example_secret_val"))
        assertFalse(md.contains("agent_tok_987"))
        assertTrue(md.contains("safe reply"))
    }
}
