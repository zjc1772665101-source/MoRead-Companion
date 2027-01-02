package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.agent.AgentEvent
import com.mozhi.reader.ai.agent.AgentTool
import com.mozhi.reader.ai.agent.ToolResult
import com.mozhi.reader.ai.client.ToolCall
import com.mozhi.reader.ai.companion.LibraryOrganizationPlans
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.util.UUID

internal enum class AcpBookToolScope { BOOK, LIBRARY }

internal val eligibleBookTools = setOf("read_story_memory", "search_book", "read_book_section")
internal val eligibleLibraryTools = setOf(
    "find_books", "list_chapters", "read_story_memory", "search_book",
    "grep_book", "count_mentions", "read_book_section", "list_notes",
    "list_annotations", "create_chart", "propose_library_organization"
)

private data class BookTurnBudget(
    val maxActive: Int,
    val maxCalls: Int,
    val maxBytes: Int,
    val maxSingleBytes: Int,
    val timeoutMs: Long
)

private val BOOK_BUDGET = BookTurnBudget(maxActive = 2, maxCalls = 8, maxBytes = 24_576, maxSingleBytes = 8_192, timeoutMs = 7_800L)
private val LIBRARY_BUDGET = BookTurnBudget(maxActive = 4, maxCalls = 16, maxBytes = 65_536, maxSingleBytes = 12_288, timeoutMs = 16_000L)

/**
 * One object belongs to one captured reader or library turn.
 * checkOwnerAndProgress must validate the active book/library scope, disclosure grant,
 * route revision, source revision, and ReadingTurnGuard. Call close() on revoke/stop/detach.
 */
internal class AcpBookToolTurn(
    parent: CoroutineScope,
    private val sessionId: String,
    private val turnId: String,
    grantedTools: Map<String, AgentTool>,
    private val scopeMode: AcpBookToolScope = AcpBookToolScope.BOOK,
    private val onToolEvent: (suspend (AgentEvent) -> Unit)? = null,
    private val organizationFocusFilter: Set<Long>? = null,
    private val checkOwnerAndProgress: suspend () -> Unit
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val allowedSet = if (scopeMode == AcpBookToolScope.LIBRARY) eligibleLibraryTools else eligibleBookTools
    private val budget = if (scopeMode == AcpBookToolScope.LIBRARY) LIBRARY_BUDGET else BOOK_BUDGET
    private val tools = grantedTools.filter { (k, v) -> k in allowedSet && v.spec.name == k }
    private val running = mutableMapOf<String, Job>()
    private val seen = mutableSetOf<String>()
    private val recordedReceipts = mutableListOf<AcpHostReceipt>()
    private var organizationCommitted = false
    private val lock = Any()
    private var closed = false
    private var sent = 0

    private fun belongs(p: JsonObject) = p.str("sessionId") == sessionId && p.str("turnId") == turnId
    private fun envelope(value: JsonObject) = buildJsonObject { put("sessionId", sessionId); put("turnId", turnId); put("value", value) }

    fun receiptsSnapshot(): List<AcpHostReceipt> = synchronized(lock) { recordedReceipts.toList() }

    /** Returns quickly for accepted calls; the separate permission collector never waits on a book query. */
    suspend fun receive(
        id: JsonPrimitive, p: JsonObject, send: suspend (JsonPrimitive, JsonObject) -> Unit
    ) {
        val rid = id.takeIf { it.isString }?.content
        if (rid == null || !idPattern.matches(rid) || !belongs(p)) {
            send(id, buildJsonObject { put("value", failure("unavailable")) }); return
        }
        val name = p.str("name")
        val args = p["arguments"] as? JsonObject
        val tool = name?.let { tools[it] }
        val valid = name != null && args != null &&
            if (scopeMode == AcpBookToolScope.LIBRARY) validLibraryArgs(name, args) else validArgs(name, args)
        if (p.keys != setOf("sessionId", "turnId", "name", "arguments") || name == null || tool == null || args == null || !valid) {
            send(id, envelope(failure("invalid"))); return
        }
        var job: Job? = null
        val refused = synchronized(lock) {
            when {
                closed || !scope.isActive -> "expired"
                rid in seen -> "invalid"
                scopeMode == AcpBookToolScope.LIBRARY && name == "propose_library_organization" && organizationCommitted -> "limit"
                running.size >= budget.maxActive -> "busy"
                seen.size >= budget.maxCalls || sent >= budget.maxBytes -> "limit"
                else -> {
                    seen += rid
                    job = scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
                        val callId = "mcp-${UUID.randomUUID()}"
                        var emittedStart = false
                        var finishedOk = false
                        var finishedCode = ""
                        try {
                            if (scopeMode == AcpBookToolScope.LIBRARY && name == "propose_library_organization" && organizationFocusFilter != null) {
                                val allowed = runCatching {
                                    LibraryOrganizationPlans.requests(args).all { it.bookId in organizationFocusFilter }
                                }.getOrDefault(false)
                                if (!allowed) {
                                    finishedCode = "out_of_scope"
                                    if (synchronized(lock) { !closed && running[rid] === job }) send(id, envelope(failure("out_of_scope")))
                                    return@launch
                                }
                            }
                            checkOwnerAndProgress()
                            onToolEvent?.invoke(AgentEvent.ToolRun(callId, name, tool.displayName, args.toString()))
                            emittedStart = true
                            val hit = withTimeoutOrNull(budget.timeoutMs) {
                                checkOwnerAndProgress()
                                val v = tool.execute(withDefaults(name, args, scopeMode))
                                checkOwnerAndProgress()
                                v
                            }
                            val value = when (hit) {
                                null -> { finishedCode = "timeout"; failure("timeout") }
                                is ToolResult.Failure -> {
                                    finishedCode = mapToolFailure(hit.code)
                                    failure(finishedCode)
                                }
                                is ToolResult.Success -> {
                                    val result = handleSuccess(name, callId, args, hit)
                                    finishedOk = result["ok"]?.jsonPrimitive?.booleanOrNull == true
                                    if (!finishedOk) finishedCode = result["code"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                    result
                                }
                            }
                            checkOwnerAndProgress()
                            currentCoroutineContext().ensureActive()
                            if (synchronized(lock) { !closed && running[rid] === job }) send(id, envelope(value))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            finishedCode = "scope_changed"
                            if (synchronized(lock) { !closed && running[rid] === job }) send(id, envelope(failure("scope_changed")))
                        } finally {
                            if (emittedStart) {
                                runCatching {
                                    onToolEvent?.invoke(AgentEvent.ToolFinished(callId, name, tool.displayName, finishedOk, finishedCode))
                                }
                            }
                            synchronized(lock) { running.remove(rid) }
                        }
                    }
                    running[rid] = requireNotNull(job)
                    null
                }
            }
        }
        if (refused != null) send(id, envelope(failure(refused))) else job?.start()
    }

    private fun handleSuccess(name: String, callId: String, args: JsonObject, hit: ToolResult.Success): JsonObject {
        if (scopeMode == AcpBookToolScope.LIBRARY && name == "create_chart") {
            val confirmation = "The app created the requested chart."
            synchronized(lock) {
                if (closed) return failure("expired")
                recordedReceipts += AcpHostReceipt(ToolCall(callId, name, args.toString()), hit.content, confirmation, true)
            }
            return buildJsonObject { put("ok", true); put("text", confirmation); put("partial", false) }
        }
        if (scopeMode == AcpBookToolScope.LIBRARY && name == "propose_library_organization") {
            val confirmation = "A local organization preview is waiting for reader confirmation."
            synchronized(lock) {
                if (closed) return failure("expired")
                if (organizationCommitted) return failure("limit")
                organizationCommitted = true
                recordedReceipts += AcpHostReceipt(ToolCall(callId, name, args.toString()), hit.content, confirmation, true)
            }
            return buildJsonObject { put("ok", true); put("text", confirmation); put("partial", false) }
        }
        return reserve(hit)
    }

    private fun mapToolFailure(code: String): String = when (code) {
        "OUT_OF_SCOPE" -> "out_of_scope"
        "SOURCE_CHANGED", "SCOPE_CHANGED", "CONTENT_CHANGED" -> "scope_changed"
        "SOURCE_MISSING", "NO_TEXT" -> "no_evidence"
        "INVALID_ARGUMENT", "INVALID_CHART" -> "invalid"
        else -> "unavailable"
    }

    fun cancel(p: JsonObject) {
        if (!belongs(p)) return
        val id = p.str("requestId") ?: return
        synchronized(lock) { running.remove(id) }?.cancel()
    }

    fun close() { synchronized(lock) { closed = true; running.clear() }; scope.cancel() }

    private fun reserve(hit: ToolResult.Success): JsonObject = synchronized(lock) {
        val cap = minOf(budget.maxSingleBytes, budget.maxBytes - sent)
        if (closed || cap <= 0) return@synchronized failure("limit")
        val (text, bytes) = clipUtf8(hit.content, cap)
        if (text.isEmpty()) return@synchronized failure(if (hit.content.isEmpty()) "no_evidence" else "limit")
        sent += bytes
        buildJsonObject { put("ok", true); put("text", text); put("partial", hit.partial || text.length < hit.content.length) }
    }
}

private val idPattern = Regex("mozhi-book:[a-fA-F0-9-]{36}")
private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.num(k: String) = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
private fun JsonObject.longNum(k: String) = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
private fun JsonObject.boolVal(k: String) = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
private fun failure(code: String) = buildJsonObject { put("ok", false); put("code", code) }
private fun JsonObject.checkInt(k: String, r: IntRange) = k !in this || num(k)?.let { it in r } == true
private fun JsonObject.checkLongPositive(k: String) = k !in this || longNum(k)?.let { it >= 1L } == true
private fun JsonObject.checkBool(k: String) = k !in this || boolVal(k) != null
private fun JsonObject.checkText(k: String, max: Int) = k !in this || str(k)?.let { it.isNotBlank() && it.length <= max } == true
private fun JsonObject.checkEnum(k: String, values: Set<String>) = k !in this || str(k)?.let { it in values } == true

private fun validArgs(name: String, a: JsonObject): Boolean {
    val keys = when (name) {
        "read_story_memory" -> setOf("mode", "query", "from_chapter", "to_chapter")
        "search_book" -> setOf("query", "top_k", "from_chapter", "to_chapter")
        "read_book_section" -> setOf("from_chapter", "start_char", "max_chars")
        else -> return false
    }
    if (!keys.containsAll(a.keys)) return false
    fun query() = a.str("query")?.let { it.isNotBlank() && it.length <= 160 } == true
    if (!a.checkInt("from_chapter", 1..2_000_000) || !a.checkInt("to_chapter", 1..2_000_000) ||
        !a.checkInt("start_char", 0..10_000_000) || !a.checkInt("max_chars", 1000..1600) || !a.checkInt("top_k", 1..4)) return false
    if ("query" in a && !query()) return false
    if ((a.num("from_chapter") ?: 1) > (a.num("to_chapter") ?: Int.MAX_VALUE)) return false
    return when (name) {
        "search_book" -> query()
        "read_book_section" -> a.num("from_chapter") != null
        else -> when (a.str("mode")) { "overview" -> true; "index" -> query(); "detail" -> a.num("from_chapter") != null; else -> false }
    }
}

private fun validLibraryArgs(name: String, a: JsonObject): Boolean {
    fun chapterOrderOk() = (a.num("from_chapter") ?: 1) <= (a.num("to_chapter") ?: Int.MAX_VALUE)
    fun hasBookId() = a.longNum("book_id")?.let { it >= 1L } == true
    return when (name) {
        "find_books" -> setOf("query", "tag", "group", "offset").containsAll(a.keys) &&
            a.checkText("query", 100) && a.checkText("tag", 100) && a.checkText("group", 100) && a.checkInt("offset", 0..100_000)
        "list_chapters" -> setOf("book_id", "from_chapter", "to_chapter", "level").containsAll(a.keys) &&
            hasBookId() && a.checkInt("from_chapter", 1..2_000_000) && a.checkInt("to_chapter", 1..2_000_000) &&
            a.checkEnum("level", setOf("volume", "chapter", "all")) && chapterOrderOk()
        "read_story_memory" -> setOf("book_id", "mode", "query", "from_chapter", "to_chapter").containsAll(a.keys) &&
            hasBookId() && a.checkText("query", 160) && a.checkInt("from_chapter", 1..2_000_000) &&
            a.checkInt("to_chapter", 1..2_000_000) && chapterOrderOk() &&
            when (a.str("mode")) {
                "overview" -> true
                "index" -> a.str("query")?.let { it.isNotBlank() && it.length <= 160 } == true
                "detail" -> a.num("from_chapter") != null
                else -> false
            }
        "search_book" -> setOf("book_id", "query", "top_k", "full_search", "from_chapter", "to_chapter", "sort").containsAll(a.keys) &&
            hasBookId() && (a.str("query")?.let { it.isNotBlank() && it.length <= 160 } == true) &&
            a.checkInt("top_k", 1..4) && a.checkBool("full_search") &&
            a.checkInt("from_chapter", 1..2_000_000) && a.checkInt("to_chapter", 1..2_000_000) &&
            a.checkEnum("sort", setOf("chapter", "relevance")) && chapterOrderOk()
        "grep_book" -> setOf("book_id", "pattern", "mode", "normalize", "context_chars", "max_samples", "from_chapter", "to_chapter", "cursor").containsAll(a.keys) &&
            hasBookId() && (a.str("pattern")?.let { it.isNotBlank() && it.length <= 200 } == true) &&
            a.checkEnum("mode", setOf("literal")) && a.checkBool("normalize") &&
            a.checkInt("context_chars", 0..300) && a.checkInt("max_samples", 1..50) &&
            a.checkInt("from_chapter", 1..2_000_000) && a.checkInt("to_chapter", 1..2_000_000) &&
            a.checkText("cursor", 160) && chapterOrderOk()
        "count_mentions" -> setOf("book_id", "terms", "from_chapter", "to_chapter", "bucket").containsAll(a.keys) &&
            hasBookId() && a.checkInt("from_chapter", 1..2_000_000) && a.checkInt("to_chapter", 1..2_000_000) &&
            a.checkInt("bucket", 1..500) && chapterOrderOk() &&
            (a["terms"] as? JsonArray)?.let { arr ->
                arr.size in 1..6 && arr.all { elem ->
                    val obj = elem as? JsonObject ?: return@all false
                    setOf("name", "aliases").containsAll(obj.keys) &&
                        obj.str("name")?.let { it.isNotBlank() && it.length <= 40 } == true &&
                        ("aliases" !in obj || (obj["aliases"] as? JsonArray)?.let { aliases ->
                            aliases.size <= 10 && aliases.all { it is JsonPrimitive && it.isString && it.content.isNotBlank() && it.content.length <= 40 }
                        } == true)
                }
            } == true
        "read_book_section" -> setOf("book_id", "from_chapter", "to_chapter", "start_char", "max_chars").containsAll(a.keys) &&
            hasBookId() && a.num("from_chapter")?.let { it in 1..2_000_000 } == true &&
            a.checkInt("to_chapter", 1..2_000_000) && a.checkInt("start_char", 0..10_000_000) &&
            a.checkInt("max_chars", 1000..6000) && chapterOrderOk() &&
            ((a.num("to_chapter") ?: a.num("from_chapter")!!) - a.num("from_chapter")!! <= 4)
        "list_notes" -> setOf("book_id", "kind", "note_id", "start_char", "max_chars").containsAll(a.keys) &&
            hasBookId() && a.checkEnum("kind", setOf("note", "plot_summary", "all")) &&
            a.checkLongPositive("note_id") && a.checkInt("start_char", 0..10_000_000) && a.checkInt("max_chars", 1000..6000)
        "list_annotations" -> setOf("book_id", "from_chapter", "to_chapter", "author", "query").containsAll(a.keys) &&
            hasBookId() && a.checkInt("from_chapter", 1..2_000_000) && a.checkInt("to_chapter", 1..2_000_000) &&
            a.checkEnum("author", setOf("user", "companion", "all")) && a.checkText("query", 160) && chapterOrderOk()
        "create_chart" -> validChartArgs(a)
        "propose_library_organization" -> validOrgArgs(a)
        else -> false
    }
}

private fun validChartArgs(a: JsonObject): Boolean {
    if (!setOf("type", "title", "unit", "labels", "series", "nodes", "edges", "events").containsAll(a.keys)) return false
    if (a.str("type") !in setOf("bar", "line", "pie", "radar", "relation", "timeline")) return false
    if (!a.checkText("title", 40) || !a.checkText("unit", 8)) return false
    if ("labels" in a && (a["labels"] as? JsonArray)?.let { arr ->
            arr.size <= 50 && arr.all { it is JsonPrimitive && it.isString && it.content.isNotBlank() && it.content.length <= 24 }
        } != true) return false
    if ("series" in a && (a["series"] as? JsonArray)?.let { arr ->
            arr.size <= 6 && arr.all { elem ->
                val obj = elem as? JsonObject ?: return@all false
                setOf("name", "values").containsAll(obj.keys) && obj.checkText("name", 24) &&
                    (obj["values"] as? JsonArray)?.let { vals ->
                        vals.size <= 50 && vals.all { v -> (v as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.isFinite() == true }
                    } == true
            }
        } != true) return false
    if ("nodes" in a && (a["nodes"] as? JsonArray)?.let { arr ->
            arr.size <= 30 && arr.all { elem ->
                val obj = elem as? JsonObject ?: return@all false
                setOf("id", "label", "group").containsAll(obj.keys) &&
                    obj.str("id")?.let { it.isNotBlank() && it.length <= 64 } == true &&
                    obj.checkText("label", 24) && obj.checkText("group", 24)
            }
        } != true) return false
    if ("edges" in a && (a["edges"] as? JsonArray)?.let { arr ->
            arr.size <= 60 && arr.all { elem ->
                val obj = elem as? JsonObject ?: return@all false
                setOf("from", "to", "label").containsAll(obj.keys) &&
                    obj.str("from")?.let { it.isNotBlank() && it.length <= 64 } == true &&
                    obj.str("to")?.let { it.isNotBlank() && it.length <= 64 } == true &&
                    obj.checkText("label", 24)
            }
        } != true) return false
    if ("events" in a && (a["events"] as? JsonArray)?.let { arr ->
            arr.size <= 24 && arr.all { elem ->
                val obj = elem as? JsonObject ?: return@all false
                setOf("time", "title", "detail").containsAll(obj.keys) &&
                    obj.checkText("time", 24) &&
                    obj.str("title")?.let { it.isNotBlank() && it.length <= 40 } == true &&
                    obj.checkText("detail", 120)
            }
        } != true) return false
    return true
}

private fun validOrgArgs(a: JsonObject): Boolean {
    if (a.keys != setOf("changes")) return false
    val changes = a["changes"] as? JsonArray ?: return false
    if (changes.size !in 1..20) return false
    val seen = mutableSetOf<Long>()
    return changes.all { elem ->
        val obj = elem as? JsonObject ?: return@all false
        if (!setOf("book_id", "add_tags", "remove_tags", "group_name").containsAll(obj.keys)) return@all false
        val id = obj.longNum("book_id")?.takeIf { it >= 1L } ?: return@all false
        if (!seen.add(id)) return@all false
        fun checkTags(key: String): Boolean = key !in obj || (obj[key] as? JsonArray)?.let { arr ->
            arr.size <= 8 && arr.all { it is JsonPrimitive && it.isString && it.content.isNotBlank() && it.content.length <= 24 }
        } == true
        if (!checkTags("add_tags") || !checkTags("remove_tags") || !obj.checkText("group_name", 30)) return@all false
        val hasAdd = (obj["add_tags"] as? JsonArray)?.isNotEmpty() == true
        val hasRemove = (obj["remove_tags"] as? JsonArray)?.isNotEmpty() == true
        val hasGroup = obj.str("group_name") != null
        hasAdd || hasRemove || hasGroup
    }
}

private fun withDefaults(n: String, a: JsonObject, scopeMode: AcpBookToolScope) = buildJsonObject {
    if (n == "read_book_section") put("max_chars", if (scopeMode == AcpBookToolScope.LIBRARY) 4000 else 1000)
    if (n == "search_book") put("top_k", 3)
    a.forEach { (k, v) -> put(k, v) }
}

/** No full-output byte array or split surrogate on the byte boundary. */
internal fun clipUtf8(s: String, max: Int): Pair<String, Int> {
    var i = 0; var bytes = 0
    while (i < s.length) {
        val cp = s.codePointAt(i)
        if (cp in 0xD800..0xDFFF) break
        val add = when { cp < 0x80 -> 1; cp < 0x800 -> 2; cp < 0x10000 -> 3; else -> 4 }
        if (bytes + add > max) break
        bytes += add; i += Character.charCount(cp)
    }
    return s.substring(0, i) to bytes
}
