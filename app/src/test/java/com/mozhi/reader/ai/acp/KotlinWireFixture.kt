package com.mozhi.reader.ai.acp
import com.mozhi.reader.ai.acp.transport.*
import com.mozhi.reader.ai.agent.AgentTool
import com.mozhi.reader.ai.agent.ToolResult
import com.mozhi.reader.ai.client.ToolSpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import java.util.UUID

/** Uses the actual client and turn code on the JVM. UI, WS transport I/O and book storage are synthetic. */
fun main(args:Array<String>)=runBlocking {
    val rewind=args.contains("rewind")
    val rx=flow { val r=System.`in`.bufferedReader();while(true){val line=r.readLine()?:break;emit(line)} }.flowOn(Dispatchers.IO)
    val transport=object:AcpTransport{
        override val incomingFrames=rx
        override val events:Flow<AcpTransportEvent> = emptyFlow()
        override val isOpen=true
        override val supportsBookLookupV1=true
        override suspend fun connect(){}
        override suspend fun send(text:String){ synchronized(System.out){System.out.println(text);System.out.flush()} }
        override suspend fun close(code:Int,reason:String){}
    }
    val lifetime=CoroutineScope(SupervisorJob()+Dispatchers.Default)
    val client=AcpClient(transport,lifetime,4500)
    try{
        client.connect();client.initialize()
        val names=setOf("search_book","read_book_section");check(client.prepareBookTools(names))
        val sid=client.newBookToolSession().getValue("sessionId").jsonPrimitive.content
        val tid=UUID.randomUUID().toString()
        val allowed=java.util.concurrent.atomic.AtomicBoolean(true);val hits=java.util.concurrent.CopyOnWriteArrayList<String>()
        fun tool(n:String,read:suspend(JsonObject)->ToolResult)=object:AgentTool{
            override val spec=ToolSpec(n,"",JsonObject(emptyMap()));override val displayName=n
            override suspend fun execute(arguments:JsonObject)=read(arguments)
        }
        val book=listOf("An ordinary morning.","Clue: copper apple at tea. SECRET_END")
        val readThrough=26
        val tools=mapOf("search_book" to tool("search_book"){p->
            hits+="search";val q=p.getValue("query").jsonPrimitive.content
            val offset=book[1].take(readThrough).indexOf(q);check(offset>=0)
            ToolResult.Success("candidate chapter=2;offset="+offset,partial=true)
        },"read_book_section" to tool("read_book_section"){p->
            hits+="read";check(p.getValue("from_chapter").jsonPrimitive.int==2)
            val source=book[1].take(readThrough).drop(p.getValue("start_char").jsonPrimitive.int)
            if(rewind)allowed.set(false)
            ToolResult.Success(source)
        })
        val t=AcpBookToolTurn(lifetime,sid,tid,tools){check(allowed.get())}
        val text=StringBuilder()
        client.notificationHandler={notice->
            val u=(notice.params as? JsonObject)?.get("update") as? JsonObject
            if(u?.get("sessionUpdate")?.jsonPrimitive?.content=="agent_message_chunk")
                text.append(u.getValue("content").jsonObject.getValue("text").jsonPrimitive.content)
        }
        client.attachBookTurn(t);val ret=client.promptWithBookTools(sid,"copper apple",tid);client.awaitNotifications()
        check(ret["stopReason"]?.jsonPrimitive?.content=="end_turn")
        check(text.toString()==if(rewind)"No admissible evidence." else "copper apple at tea.")
        check(hits==listOf("search","read"))
        System.err.println("KOTLIN_WIRE_PASS "+if(rewind)"rewind" else "read")
    }finally{client.close();lifetime.cancel()}
}
