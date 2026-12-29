package com.mozhi.reader.ai.knowledge

import androidx.work.Data
import androidx.work.workDataOf
import com.mozhi.reader.ai.client.ChatUsageAccumulator
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** One worker only. No prompts, URLs, headers or book text in WorkManager progress. */
internal class MapRun(saved: Data = Data.EMPTY, private val limit: Int = 8, initial: Int = 2) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<MapRun> {
        fun restore(prefs: android.content.SharedPreferences, key: String) = Data.Builder().apply {
            for (field in listOf("calls","retries","reused","parallel","batchCap"))
                putInt(field, prefs.getInt("$key.$field", when (field) {
                    "parallel" -> 2
                    "batchCap" -> Int.MAX_VALUE
                    else -> 0
                }))
            for (field in listOf("input","output","thought")) putLong(field, prefs.getLong("$key.$field", -1L))
            for (field in listOf("missing","edit")) putBoolean(field, prefs.getBoolean("$key.$field", false))
        }.build()
    }
    private var calls = saved.getInt("calls", 0)
    var routes: List<String> = emptyList()
    fun verifyRoute(task: com.mozhi.reader.ai.client.AiTask, key: String) {
        val index = if (task == com.mozhi.reader.ai.client.AiTask.MAP) 0 else 1
        if (routes.getOrNull(index) != key) throw MapRouteChanged()
    }
    private var retries = saved.getInt("retries", 0)
    private var missing = saved.getBoolean("missing", false)
    private var input = saved.getLong("input", -1)
    private var output = saved.getLong("output", -1)
    private var reasoning = saved.getLong("thought", -1)
    var reused = saved.getInt("reused", 0)
    @Volatile var partialEdit = saved.getBoolean("edit", false)
    @Volatile var parallelism = saved.getInt("parallel", initial).coerceIn(1, limit)
        private set
    private var successes = 0
    @Volatile var batchCap = saved.getInt("batchCap", Int.MAX_VALUE)
        private set
    private var batchSuccesses = 0

    @Synchronized fun shrink(size: Int) {
        batchCap = minOf(batchCap, maxOf(1, size / 2))
        batchSuccesses = 0
        parallelism = maxOf(1, parallelism - 1)
        successes = 0
    }

    @Synchronized fun completeBatch() {
        if (batchCap != Int.MAX_VALUE && ++batchSuccesses >= 8) {
            batchCap = if (batchCap >= 4096) Int.MAX_VALUE else batchCap * 2
            batchSuccesses = 0
        }
    }
    private fun sum(old: Long, value: Long?) = if (value == null) old else old.coerceAtLeast(0) + value

    @Synchronized fun record(usage: ChatUsageAccumulator, success: Boolean) {
        calls++
        input = sum(input, usage.inputTokens)
        output = sum(output, usage.outputTokens)
        reasoning = sum(reasoning, usage.reasoningTokens)
        if (usage.inputTokens == null || usage.outputTokens == null) missing = true
        if (success && ++successes >= 6) {
            parallelism = (parallelism + 1).coerceAtMost(limit)
            successes = 0
        }
    }
    @Synchronized fun retry(backoff: Boolean) {
        retries++
        if (backoff) {
            parallelism = 1
            successes = 0
        }
    }
    @Synchronized fun data(n: Int, total: Int, elapsed: Long, reason: String = "") = workDataOf(
        "n" to n, "total" to total, "elapsed" to elapsed, "reason" to reason,
        "calls" to calls, "retries" to retries, "missing" to missing, "parallel" to parallelism,
        "input" to input, "output" to output, "thought" to reasoning, "reused" to reused, "edit" to partialEdit,
        "batchCap" to batchCap
    )
}

internal class MapRouteChanged : IllegalStateException()
