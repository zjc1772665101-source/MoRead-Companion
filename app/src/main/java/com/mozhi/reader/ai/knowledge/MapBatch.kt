package com.mozhi.reader.ai.knowledge

import com.mozhi.reader.ai.client.AiClientException
import com.mozhi.reader.ai.client.AiJson
import com.mozhi.reader.ai.client.ChatDelta
import com.mozhi.reader.ai.client.ChatMessage
import com.mozhi.reader.ai.client.ChatRole
import com.mozhi.reader.ai.client.ResolvedChatClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*

/** The character budget is a packing hint, not a guessed provider context window. */
@kotlinx.serialization.Serializable
internal data class MapBatchPolicy(
    val chapters: Int = 128,
    val chars: Int = 32_000,
    val outputTokens: Int? = null,
    val thinking: Boolean = false,
    val parallel: Int = 2,
    val maxParallel: Int = 8
) {
    val capacity = outputTokens?.let { minOf(chapters, (it / (if (thinking) 1400 else 1000)).coerceAtLeast(1)) } ?: chapters

    fun fits(count: Int, used: Int, length: Int, cap: Int): Boolean =
        count < minOf(capacity, cap) && length in 4..ChapterKnowledgeCodec.PART_CHARS && length <= chars - used

    /** Same greedy boundaries for the cost preview and actual, freshly verified sources. */
    fun end(start: Int, size: Int, cap: Int = capacity, length: (Int) -> Int): Int {
        var room = chars
        var i = start
        while (i < size && i - start < minOf(capacity, cap)) {
            val n = length(i)
            if (n !in 4..ChapterKnowledgeCodec.PART_CHARS || n > room) break
            room -= n
            i++
        }
        return maxOf(start + 1, i)
    }
}

internal enum class MapPreset(val value: String) {
    FINE("fine"), BALANCED("balanced"), FAST("fast"), CUSTOM("custom");

    fun policy(custom: MapBatchPolicy, limit: Int): MapBatchPolicy = when (this) {
        FINE -> MapBatchPolicy(chapters = 1, parallel = 1)
        BALANCED -> MapBatchPolicy(chapters = 128, chars = 32_000, parallel = 2)
        FAST -> MapBatchPolicy(chapters = 128, chars = 64_000, parallel = 4)
        CUSTOM -> custom.copy(parallel = minOf(2, limit), maxParallel = limit)
    }

    companion object {
        fun from(value: String) = entries.firstOrNull { it.value == value } ?: BALANCED
    }
}

/** JSONL, adjacent objects, or an array. Only complete chapter objects are delivered.
 * Strings may contain braces and escapes. A broken tail is discarded rather than repaired. */
internal class MapObjectStream(private val count: Int) {
    private var depth = 0
    private var quoted = false
    private var escaped = false
    private val row = StringBuilder()
    private var remaining = maxOf(64_000L, count * 16_000L)
    private val wrapper = Regex("""\{\s*"chapters"\s*:\s*\[""")

    suspend fun feed(chunk: String, accept: suspend (JsonObject) -> Unit) {
        for (c in chunk) {
            if (--remaining < 0) throw Oversized()
            if (depth == 0 && c != '{') continue
            if (row.length < 64_000) row.append(c)
            if (quoted) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
                continue
            }
            when (c) {
                '"' -> quoted = true
                '{' -> depth++
                '[' -> if (depth == 1 && row.length < 128 && wrapper.matches(row)) {
                    depth = 0
                    row.clear()
                }
                '}' -> if (--depth == 0) {
                    val obj = try { AiJson.parseToJsonElement(row.toString()) as? JsonObject }
                        catch (_: IllegalArgumentException) { null }
                    row.clear()
                    if (obj != null) accept(obj)
                }
            }
        }
    }
    class Oversized : Exception()
}

internal fun AiClientException.Http.batchTooLarge(): Boolean =
    code == 413 || code in listOf(400, 422, 200) && Regex(
        "context.{0,24}(length|window|limit|exceed)|too many tokens|input.{0,15}too long|max_output_tokens|上下文.{0,8}(过长|超|限制)",
        RegexOption.IGNORE_CASE
    ).containsMatchIn(message.orEmpty())

/** One independent response stream. Neither provider tools nor the detached agent buffer it. */
internal suspend fun streamMapBatch(
    model: ResolvedChatClient,
    plans: List<KnowledgeGenerationPlan>,
    limiter: KnowledgeRequestLimiter,
    instructions: String,
    validate: suspend () -> Unit,
    save: suspend (KnowledgeGenerationPlan, ChapterKnowledge) -> Unit
): List<KnowledgeGenerationPlan> {
    val pending = plans.associateByTo(linkedMapOf()) { it.source.chapterIndex + 1 }
    val last = plans.last().source
    val messages = listOf(ChatMessage(ChatRole.SYSTEM, instructions), ChatMessage(ChatRole.USER,
        plans.joinToString("\n") { plan ->
            val s = plan.source
            buildJsonObject {
                put("chapter", s.chapterIndex + 1)
                put("title", s.chapterTitle)
                put("partial", s.partial)
                put("source", s.text)
            }.toString()
        }))
    KnowledgeJsonRequest.withRetry(validate) {
        val scanner = MapObjectStream(plans.size)
        var textStarted = false
        try {
            limiter.request {
                validate()
                KnowledgeJsonRequest.collectWatched(model.client.chatStream(messages, emptyList(),
                    KnowledgeJsonRequest.options(model, map = true))) { delta ->
                    if (delta is ChatDelta.Text) {
                        textStarted = true
                        scanner.feed(delta.text) { obj ->
                            val id = (obj["chapter"] as? JsonPrimitive)?.intOrNull ?: return@feed
                            val plan = pending[id] ?: return@feed
                            val content = try {
                                ChapterKnowledgeCodec.parseBatch(obj, plan.parts.single())
                            } catch (_: IllegalArgumentException) { return@feed }
                            save(plan, content.copy(batchEnd = last.chapterIndex, batchOffset = last.text.length))
                            pending.remove(id)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Never replay the original prompt after a commit, including a stream timeout.
            val overflow = e is MapObjectStream.Oversized || e is AiClientException.Http &&
                (e.batchTooLarge() || e.code == 200 && textStarted)
            val cooldown = KnowledgeJsonRequest.retryDelay(e, 0)
            if (!overflow && (pending.size == plans.size || cooldown == null)) throw e
            if (cooldown != null) {
                kotlinx.coroutines.currentCoroutineContext()[MapRun]?.retry(backoff = true)
                if (pending.isNotEmpty()) delay(cooldown)
            }
        }
    }
    return pending.values.toList()
}
