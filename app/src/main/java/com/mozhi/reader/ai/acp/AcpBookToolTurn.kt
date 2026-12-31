package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.agent.AgentTool
import com.mozhi.reader.ai.agent.ToolResult
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal val eligibleBookTools = setOf("read_story_memory","search_book","read_book_section")

/**
 * One object belongs to one captured reader turn. No request can choose the book/persona/router.
 * checkOwnerAndProgress must validate the active book/conversation/persona, disclosure grant,
 * route revision, source revision, and ReadingTurnGuard. Call close() on revoke/stop/detach.
 * The supplied send function sends only on the initiating client's authenticated transport.
 * Evidence is untrusted book data. No tool errors, exceptions, or library/credential paths go to model.
 */
internal class AcpBookToolTurn(
    parent: CoroutineScope, private val sessionId: String, private val turnId: String,
    grantedTools: Map<String, AgentTool>, private val checkOwnerAndProgress: suspend () -> Unit
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val tools = grantedTools.filter { (k,v) -> k in eligibleBookTools && v.spec.name == k }
    private val running = mutableMapOf<String, Job>()
    private val seen = mutableSetOf<String>()
    private val lock = Any()
    private var closed = false
    private var sent = 0
    private fun belongs(p: JsonObject) = p.str("sessionId") == sessionId && p.str("turnId") == turnId
    private fun envelope(value: JsonObject) = buildJsonObject { put("sessionId",sessionId); put("turnId",turnId); put("value",value) }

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
        if (p.keys != setOf("sessionId","turnId","name","arguments") || name == null || tool == null || args == null || !validArgs(name,args)) {
            send(id,envelope(failure("invalid"))); return
        }
        var job: Job? = null
        val refused = synchronized(lock) {
            when {
                closed || !scope.isActive -> "expired"
                rid in seen -> "invalid"
                running.size >= 2 -> "busy"
                seen.size >= 8 || sent >= 24_576 -> "limit"
                else -> {
                    seen += rid
                    job = scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
                        try {
                            val hit = withTimeoutOrNull(7_800L) {
                                checkOwnerAndProgress()
                                val v = tool.execute(withDefaults(name,args))
                                checkOwnerAndProgress()
                                v
                            }
                            val value = when(hit) {
                                null -> failure("timeout")
                                is ToolResult.Failure -> failure(when(hit.code) {
                                    "OUT_OF_SCOPE" -> "out_of_scope"
                                    "SOURCE_CHANGED" -> "scope_changed"
                                    "SOURCE_MISSING" -> "no_evidence"
                                    "INVALID_ARGUMENT" -> "invalid"
                                    else -> "unavailable"
                                })
                                is ToolResult.Success -> reserve(hit)
                            }
                            checkOwnerAndProgress()
                            currentCoroutineContext().ensureActive()
                            if(synchronized(lock) { !closed && running[rid] === job }) send(id,envelope(value))
                        } catch(e: CancellationException) { throw e }
                          catch(_: Exception) {
                            if(synchronized(lock) { !closed && running[rid] === job }) send(id,envelope(failure("scope_changed")))
                          } finally { synchronized(lock) { running.remove(rid) } }
                    }
                    running[rid] = requireNotNull(job)
                    null
                }
            }
        }
        if (refused != null) send(id,envelope(failure(refused))) else job?.start()
    }
    fun cancel(p: JsonObject) {
        if(!belongs(p)) return
        val id=p.str("requestId") ?: return
        synchronized(lock) { running.remove(id) }?.cancel()
    }
    fun close() { synchronized(lock) { closed = true; running.clear() }; scope.cancel() }
    private fun reserve(hit: ToolResult.Success): JsonObject = synchronized(lock) {
        val cap = minOf(8_192, 24_576-sent)
        if(closed || cap<=0) return@synchronized failure("limit")
        val (text, bytes) = clipUtf8(hit.content, cap)
        if(text.isEmpty()) return@synchronized failure(if(hit.content.isEmpty()) "no_evidence" else "limit")
        sent+=bytes
        buildJsonObject { put("ok",true); put("text",text); put("partial",hit.partial || text.length < hit.content.length) }
    }
}
private val idPattern = Regex("mozhi-book:[a-fA-F0-9-]{36}")
private fun JsonObject.str(k:String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.num(k:String) = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
private fun failure(code:String) = buildJsonObject { put("ok",false); put("code",code) }
private fun validArgs(name:String,a:JsonObject):Boolean {
    val keys=when(name) {
        "read_story_memory" -> setOf("mode","query","from_chapter","to_chapter")
        "search_book" -> setOf("query","top_k","from_chapter","to_chapter")
        "read_book_section" -> setOf("from_chapter","start_char","max_chars")
        else -> return false
    }
    if(!keys.containsAll(a.keys))return false
    fun number(k:String, r:IntRange) = k !in a || a.num(k)?.let { it in r } == true
    fun query()=a.str("query")?.let { it.isNotBlank() && it.length<=160 }==true
    if(!number("from_chapter",1..2_000_000)||!number("to_chapter",1..2_000_000)||
        !number("start_char",0..10_000_000)||!number("max_chars",1000..1600)||!number("top_k",1..4))return false
    if("query" in a && !query())return false
    if((a.num("from_chapter")?:1)>(a.num("to_chapter")?:Int.MAX_VALUE))return false
    return when(name) {
        "search_book" -> query()
        "read_book_section" -> a.num("from_chapter")!=null
        else -> when(a.str("mode")){"overview"->true;"index"->query();"detail"->a.num("from_chapter")!=null;else->false}
    }
}
private fun withDefaults(n:String,a:JsonObject)=buildJsonObject {
    if(n=="read_book_section")put("max_chars",1000)
    if(n=="search_book")put("top_k",3)
    a.forEach { (k,v)->put(k,v) }
}
/** No full-output byte array or split surrogate on the byte boundary. */
internal fun clipUtf8(s:String,max:Int):Pair<String,Int> {
    var i=0;var bytes=0
    while(i<s.length){
        val cp=s.codePointAt(i)
        // Isolated surrogate: stop before malformed source, rather than mis-account wire bytes.
        if(cp in 0xD800..0xDFFF)break
        val add=when{cp<0x80->1;cp<0x800->2;cp<0x10000->3;else->4}
        if(bytes+add>max)break
        bytes+=add;i+=Character.charCount(cp)
    }
    return s.substring(0,i) to bytes
}
