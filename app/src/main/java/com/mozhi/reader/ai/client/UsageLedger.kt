package com.mozhi.reader.ai.client

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal data class UsageModel(val provider: Long, val name: String)
internal data class ModelPrice(val currency: String, val input: BigDecimal, val output: BigDecimal,
    val cached: BigDecimal? = null) {
    companion object { val reference = ModelPrice("CNY", BigDecimal.ONE, BigDecimal("4")) }
    init {
        require(currency in listOf("CNY", "USD"))
        require(listOfNotNull(input, output, cached).all { it.signum() >= 0 && it.scale() in 0..12 && it.precision() <= 18 })
    }
    fun estimate(usage: TokenCount): BigDecimal? {
        if (usage.calls == usage.missing) return null
        val hit = usage.pricedCached.coerceIn(0, usage.pricedInput)
        return (input * (usage.pricedInput - hit).toBigDecimal() +
            (cached ?: input) * hit.toBigDecimal() + output * usage.pricedOutput.toBigDecimal()).movePointLeft(6)
    }
}

internal data class TokenCount(
    val calls: Long, val missing: Long, val total: Long?, val input: Long?, val output: Long?,
    val reasoning: Long?, val cached: Long?, val pricedInput: Long, val pricedOutput: Long, val pricedCached: Long
)
internal data class UsageRow(val model: UsageModel, val task: AiTask, val count: TokenCount)

/** Daily buckets, separate from chat history. No book, prompt, response, key or endpoint stored. */
internal class UsageLedger private constructor(context: Context) :
    SQLiteOpenHelper(context, "ai-usage.db", null, 1) {
    companion object {
        @Volatile private var instance: UsageLedger? = null
        fun get(context: Context): UsageLedger = instance ?: synchronized(this) {
            instance ?: UsageLedger(context.applicationContext).also { instance = it }
        }
    }
    private val changes = MutableStateFlow(0L)
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE daily(day TEXT, provider INTEGER, model TEXT, task TEXT,
            calls INTEGER, missing INTEGER, total INTEGER, input INTEGER, output INTEGER, reasoning INTEGER,
            cached INTEGER, pricedIn INTEGER, pricedOut INTEGER, pricedCache INTEGER,
            PRIMARY KEY(day,provider,model,task))""")
        db.execSQL("""CREATE TABLE prices(provider INTEGER, model TEXT, currency TEXT, input TEXT,
            output TEXT, cached TEXT, PRIMARY KEY(provider,model))""")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unknown usage schema")

    fun record(model: UsageModel, task: AiTask, usage: ChatUsageAccumulator, date: LocalDate = LocalDate.now()) {
        val missing = usage.inputTokens == null || usage.outputTokens == null
        val key = arrayOf<Any>(date.toString(), model.provider, model.name, task.name)
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("INSERT OR IGNORE INTO daily VALUES(?,?,?,?,0,0,NULL,NULL,NULL,NULL,NULL,0,0,0)", key)
            val counts = listOf(usage.totalTokens?.toLong(), usage.inputTokens, usage.outputTokens,
                usage.reasoningTokens, usage.cachedTokens)
            val fields = listOf("total","input","output","reasoning","cached")
            val updates = fields.mapIndexedNotNull { index, field ->
                counts[index]?.let { "$field=COALESCE($field,0)+?" }
            }
            val assignments = listOf("calls=calls+1", "missing=missing+?", "pricedIn=pricedIn+?",
                "pricedOut=pricedOut+?", "pricedCache=pricedCache+?") + updates
            val priced = if (missing) listOf(1L,0L,0L,0L) else listOf(0L,usage.inputTokens!!,
                usage.outputTokens!!, (usage.cachedTokens ?: 0L).coerceAtMost(usage.inputTokens!!))
            db.execSQL("UPDATE daily SET " + assignments.joinToString() +
                " WHERE day=? AND provider=? AND model=? AND task=?", (priced + counts.filterNotNull() + key.toList()).toTypedArray())
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        changes.update { it + 1 }
    }

    suspend fun setPrice(model: UsageModel, price: ModelPrice?) = withContext(Dispatchers.IO) {
        if (price == null) writableDatabase.execSQL("DELETE FROM prices WHERE provider=? AND model=?",
            arrayOf<Any>(model.provider, model.name))
        else writableDatabase.execSQL("INSERT OR REPLACE INTO prices VALUES(?,?,?,?,?,?)",
            arrayOf<Any?>(model.provider, model.name, price.currency, price.input.toPlainString(),
                price.output.toPlainString(), price.cached?.toPlainString()))
        changes.update { it + 1 }
    }

    data class Report(val rows: List<UsageRow>, val prices: Map<UsageModel, ModelPrice>)
    fun observe(since: LocalDate) = changes.map {
        val prices = buildMap {
            readableDatabase.rawQuery("SELECT * FROM prices", null).use { c ->
                while (c.moveToNext()) put(UsageModel(c.getLong(0), c.getString(1)), ModelPrice(
                    c.getString(2), c.getString(3).toBigDecimal(), c.getString(4).toBigDecimal(), c.getString(5)?.toBigDecimal()))
            }
        }
        val rows = buildList {
            readableDatabase.rawQuery("""SELECT provider,model,task,SUM(calls),SUM(missing),SUM(total),
                SUM(input),SUM(output),SUM(reasoning),SUM(cached),SUM(pricedIn),SUM(pricedOut),SUM(pricedCache)
                FROM daily WHERE day>=? GROUP BY provider,model,task ORDER BY SUM(total) DESC""",
                arrayOf(since.toString())).use { c ->
                fun number(index: Int) = if (c.isNull(index)) null else c.getLong(index)
                while (c.moveToNext()) {
                    val task = AiTask.entries.find { it.name == c.getString(2) } ?: continue
                    add(UsageRow(UsageModel(c.getLong(0), c.getString(1)), task,
                        TokenCount(c.getLong(3),c.getLong(4),number(5),number(6),number(7),number(8),number(9),
                            c.getLong(10),c.getLong(11),c.getLong(12))))
                }
            }
        }
        Report(rows, prices)
    }.flowOn(Dispatchers.IO)
}

private class PlainUsage(val usage: ChatUsageAccumulator) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PlainUsage>
}
internal suspend fun reportPlainUsage(body: String, dialect: ApiDialect) {
    val sink = currentCoroutineContext()[PlainUsage] ?: return
    parseChatUsage(body, dialect)?.let(sink.usage::accept)
}

internal class MeteredClient(private val delegate: ChatApiClient, private val context: Context,
    private val model: UsageModel, private val task: AiTask) : ChatApiClient by delegate {
    private suspend fun save(usage: ChatUsageAccumulator) = withContext(NonCancellable + Dispatchers.IO) {
        // A full disk must never cause the caller to resubmit a paid request.
        try { UsageLedger.get(context).record(model, task, usage) }
        catch (_: Exception) { android.util.Log.w("AIUsage", "Usage record unavailable") }
    }

    override fun chatStream(messages: List<ChatMessage>, tools: List<ToolSpec>, options: ChatOptions) = flow {
        val usage = ChatUsageAccumulator()
        try {
            delegate.chatStream(messages, tools, options).collect {
                if (it is ChatDelta.Usage) usage.accept(it)
                emit(it)
            }
        } finally { save(usage) }
    }

    override suspend fun chat(messages: List<ChatMessage>, options: ChatOptions): String {
        val usage = ChatUsageAccumulator()
        return try { withContext(PlainUsage(usage)) { delegate.chat(messages, options) } }
        finally { save(usage) }
    }
}
