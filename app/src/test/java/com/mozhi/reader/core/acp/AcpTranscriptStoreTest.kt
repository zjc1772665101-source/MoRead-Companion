package com.mozhi.reader.core.acp

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AcpTranscriptStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun savesLoadsPrunesDraftsAndCascadesDeletion() = runTest {
        val store = AcpTranscriptStore.forDir(temp.newFolder("acp"))
        store.saveTranscript(
            connectionId = "c1",
            profileId = "p1",
            remoteSessionId = "s1",
            title = "First",
            messages = listOf(
                AcpCachedMessage("m1", "user", "hello"),
                AcpCachedMessage("m2", "assistant", "world", thought = "thinking")
            ),
            updatedAt = 100L
        )
        val loaded = store.loadTranscript("c1", "p1", "s1")!!
        assertEquals("First", loaded.title)
        assertEquals(2, loaded.messages.size)
        assertEquals("thinking", loaded.messages[1].thought)
        assertEquals(setOf("s1"), store.cachedSessionIds("c1", "p1"))

        store.saveDraft("p1:0:0::s1", "draft-text", connectionId = "c1", profileId = "p1")
        assertEquals("draft-text", store.loadAllDrafts()["p1:0:0::s1"])

        // Add more than MAX_SESSIONS to ensure pruning drops oldest.
        for (i in 0..55) {
            store.saveTranscript("c2", "p2", "old-$i", "t$i", listOf(AcpCachedMessage("id", "user", "body")), updatedAt = i.toLong())
        }
        assertTrue(store.cachedSessionIds("c2", "p2").size <= AcpTranscriptStore.MAX_SESSIONS)

        // Cascade delete profile p1 removes transcript & draft while leaving c2 intact.
        store.deleteByProfile("p1")
        assertNull(store.loadTranscript("c1", "p1", "s1"))
        assertTrue(store.loadAllDrafts().isEmpty())
        assertTrue(store.cachedSessionIds("c2", "p2").isNotEmpty())

        store.deleteByConnection("c2")
        assertTrue(store.cachedSessionIds("c2", "p2").isEmpty())
    }

    @Test fun boundsMessageCountAndByteSizePerSession() = runTest {
        val store = AcpTranscriptStore.forDir(temp.newFolder("acp-bounds"))
        val many = (1..250).map { AcpCachedMessage("m$it", "user", "line-$it") }
        store.saveTranscript("c", "p", "s-many", "Many", many)
        val loadedMany = store.loadTranscript("c", "p", "s-many")!!
        assertEquals(AcpTranscriptStore.MAX_MESSAGES_PER_SESSION, loadedMany.messages.size)
        assertEquals("line-250", loadedMany.messages.last().text)

        val giant = (1..20).map { AcpCachedMessage("g$it", "assistant", "x".repeat(40_000)) }
        store.saveTranscript("c", "p", "s-giant", "Giant", giant)
        val loadedGiant = store.loadTranscript("c", "p", "s-giant")!!
        assertTrue(loadedGiant.messages.sumOf { it.text.length } < AcpTranscriptStore.MAX_TRANSCRIPT_BYTES)
    }

    @Test fun stripsRawToolPayloadsAndRedactsSecretsBeforeDiskWrite() = runTest {
        val dir = temp.newFolder("acp-secrets")
        val store = AcpTranscriptStore.forDir(dir)
        val fakeBearer = "Bearer super_secret_token_value_12345"
        val fakeSk = "sk-testsecretvalue9876543210"
        val fakeApiKey = "my_secret_api_key_value"
        store.saveTranscript(
            connectionId = "c1",
            profileId = "p1",
            remoteSessionId = "s-sec",
            title = "Chat with $fakeBearer",
            messages = listOf(
                AcpCachedMessage(
                    id = "m1",
                    role = "assistant",
                    text = "Normal sentence about reading and token concept. $fakeSk",
                    thought = """{"api_key":"$fakeApiKey"}""",
                    toolCalls = listOf(
                        AcpCachedToolCall(
                            toolCallId = "tc1",
                            title = "Fetch $fakeBearer",
                            name = "http_get",
                            rawStatus = "ok",
                            rawInputSummary = """{"authorization":"$fakeBearer"}""",
                            contentSummary = "RAW_TOOL_OUTPUT_SECRET"
                        )
                    ),
                    planEntries = listOf(
                        AcpCachedPlanEntry("Call https://user:pass123@example.test/api?token=urltok123", "pending")
                    )
                )
            )
        )
        val rawFiles = dir.resolve("transcripts").listFiles()!!.map { it.readText(Charsets.UTF_8) }.joinToString("\n")
        assertFalse(rawFiles.contains("super_secret_token_value_12345"))
        assertFalse(rawFiles.contains(fakeSk))
        assertFalse(rawFiles.contains(fakeApiKey))
        assertFalse(rawFiles.contains("RAW_TOOL_OUTPUT_SECRET"))
        assertFalse(rawFiles.contains("pass123"))
        assertFalse(rawFiles.contains("urltok123"))

        val loaded = store.loadTranscript("c1", "p1", "s-sec")!!
        val msg = loaded.messages.single()
        assertTrue(msg.text.contains("Normal sentence about reading and token concept."))
        assertTrue(msg.text.contains("[REDACTED]"))
        assertNull(msg.toolCalls.single().rawInputSummary)
        assertNull(msg.toolCalls.single().contentSummary)
        assertFalse(loaded.title.contains("super_secret_token_value_12345"))
        assertFalse(msg.thought.contains(fakeApiKey))
        assertFalse(msg.planEntries.single().content.contains("urltok123"))
    }

    @Test fun normalizesLegacyProtocolEnumFieldsAndStripsRawFieldsOnRead() = runTest {
        val dir = temp.newFolder("acp-legacy-norm")
        val store = AcpTranscriptStore.forDir(dir)
        store.saveTranscript("c1", "p1", "s-old", "clean", listOf(AcpCachedMessage("m1", "assistant", "seed")))
        val target = dir.resolve("transcripts").listFiles()!!.single()
        target.writeText(
            """
            {
              "connectionId": "c1",
              "profileId": "p1",
              "remoteSessionId": "s-old",
              "title": "Title token=legacy_secret_tok",
              "updatedAt": 123,
              "messages": [
                {
                  "id": "m1",
                  "role": "arbitrary_role_secret",
                  "text": "hello",
                  "thought": "",
                  "stopReason": "custom_reason_sk-1234567890abcdef",
                  "toolCalls": [
                    {
                      "toolCallId": "tc1",
                      "title": "t",
                      "kind": "arbitrary_kind_token",
                      "status": "BOGUS_STATUS",
                      "rawStatus": "Bearer raw_status_secret",
                      "rawInputSummary": "RAW_IN",
                      "contentSummary": "RAW_OUT"
                    }
                  ],
                  "planEntries": [
                    {
                      "content": "step",
                      "status": "evil_status",
                      "priority": "urgent_secret"
                    }
                  ]
                }
              ]
            }
            """.trimIndent(),
            Charsets.UTF_8
        )
        val loaded = store.loadTranscript("c1", "p1", "s-old")!!
        assertFalse(loaded.title.contains("legacy_secret_tok"))
        val msg = loaded.messages.single()
        assertEquals("assistant", msg.role)
        assertEquals("other", msg.stopReason)
        val tc = msg.toolCalls.single()
        assertEquals("other", tc.kind)
        assertEquals("UNKNOWN", tc.status)
        assertNull(tc.rawStatus)
        assertNull(tc.rawInputSummary)
        assertNull(tc.contentSummary)
        val plan = msg.planEntries.single()
        assertEquals("pending", plan.status)
        assertNull(plan.priority)
    }
}
