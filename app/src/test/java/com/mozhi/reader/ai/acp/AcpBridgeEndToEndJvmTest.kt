package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.acp.protocol.*
import com.mozhi.reader.core.acp.*
import com.mozhi.reader.core.di.NetworkModule
import io.mockk.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class AcpBridgeEndToEndJvmTest {
    @Test fun realBridgeAndOkHttp() = runBlocking {
        val node = runCatching {
            val process = ProcessBuilder("node", "-p", "process.execPath").redirectErrorStream(true).start()
            val path = process.inputStream.bufferedReader().readText().trim()
            check(process.waitFor() == 0); path
        }.getOrNull()
        assumeTrue("Node is required for the real bridge test", node != null)
        val root = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .firstOrNull { Files.isRegularFile(it.resolve("acp-bridge/src/server.mjs")) }
        requireNotNull(root) { "Cannot find acp-bridge/src/server.mjs" }
        val dir = Files.createTempDirectory("acp-bridge-jvm-")
        val agent = dir.resolve("agent.mjs")
        Files.writeString(agent, MOCK_AGENT)
        val server = Json.parseToJsonElement("""{"name":"fixture","command":"mock"}""").jsonObject
        fun agentConfig(auth: Boolean) = buildJsonObject {
            put("name", if (auth) "Auth" else "Fixture"); put("command", node!!)
            put("cwd", dir.toString()); put("args", buildJsonArray { add(agent.toString()) })
            put("env", buildJsonObject { put("AUTH_FAIL", if (auth) "1" else "0") })
            put("mcpServers", buildJsonArray { add(server) })
        }
        val config = buildJsonObject {
            put("host", "127.0.0.1"); put("port", 0)
            put("authTokens", buildJsonArray { add("fixture-token") })
            put("agents", buildJsonObject { put("fixture", agentConfig(false)); put("auth", agentConfig(true)) })
        }
        val configPath = dir.resolve("config.json"); Files.writeString(configPath, config.toString())
        val builder = ProcessBuilder(node!!, root.resolve("acp-bridge/src/server.mjs").toString(), "--config", configPath.toString()).redirectErrorStream(true)
        listOf("ACP_BRIDGE_HOST", "ACP_BRIDGE_PORT", "ACP_BRIDGE_TOKEN").forEach { builder.environment().remove(it) }
        val process = builder.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var manager: AcpSessionManager? = null
        val http = NetworkModule.provideAcpOkHttpClient()
        try {
            withTimeout(30_000) {
                val line = withContext(Dispatchers.IO) { process.inputStream.bufferedReader().readLine() }
                val port = Regex("ACP Bridge listening on .*:(\\d+)").find(line ?: "")?.groupValues?.get(1)
                    ?: error("Bridge did not start: $line")
                val endpoint = "http://127.0.0.1:$port"
                val discovery = AcpBridgeDiscoveryClient(http)
                assertEquals(setOf("fixture", "auth"), discovery.discoverAgents(endpoint, "fixture-token", true).getOrThrow().map { it.id }.toSet())
                val connection = AcpConnectionConfig("c", "Bridge", endpoint, AcpEndpointMode.BRIDGE, allowCleartext = true)
                val profiles = listOf(AcpAgentProfile("p", "c", "Profile", "fixture"), AcpAgentProfile("auth", "c", "Auth", "auth"))
                val saved = AcpPersistedState(connections = listOf(connection), profiles = profiles)
                val repo = mockk<AcpRepository>()
                coEvery { repo.load() } returns saved
                coEvery { repo.snapshotRoute(any()) } answers { AcpRepository.RouteSnapshot(profiles.first { it.id == firstArg<String>() }, connection, "fixture-token") }
                every { repo.state } returns MutableStateFlow(saved)
                coEvery { repo.getToken("c") } returns "fixture-token"
                coEvery { repo.setLastActiveProfileId(any()) } just Runs
                coEvery { repo.recordRecentSession(any()) } just Runs
                coEvery { repo.privateTaskIds(any()) } returns emptySet()
                coEvery { repo.setProfileConfigOverride(any(), any()) } just Runs
                val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
                val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
                coEvery { presets.current() } returns emptyList()
                coEvery { masks.activeMask() } returns null
                val session = AcpSessionManager(scope, http, repo, discovery, presets, masks); manager = session
                session.selectProfile("p")
                assertEquals(AcpConnectionStatus.CONNECTED, session.state.value.connectionStatus)
                assertNull(session.state.value.agentInfo)
                assertTrue(session.state.value.capabilities.supportsListSessions && session.state.value.capabilities.loadSession && session.state.value.capabilities.supportsEmbeddedContext)
                assertEquals("s1", session.state.value.sessionId)
                val flag = session.state.value.configOptions.single { it.id == "flag" }
                assertEquals(AcpConfigValueType.BOOLEAN, flag.valueType)
                session.updateConfigOption(flag, "true")
                assertEquals("true", session.state.value.configOptions.single { it.id == "flag" }.currentValue)
                session.updateConfigOption(session.state.value.configOptions.single { it.id == "model" }, "b")
                assertEquals("b", session.state.value.configOptions.single { it.id == "model" }.currentValue)
                session.refreshRemoteSessions(); assertEquals("old", session.state.value.remoteSessions.single().sessionId)
                session.openSession("old"); assertEquals("history", session.state.value.messages.single().text)
                val turn = session.sendPrompt("hello")
                val permission = session.state.first { it.pendingPermissions.isNotEmpty() }.pendingPermissions.single()
                session.respondPermission(permission, AcpPermissionOutcome.Selected("allow")); turn.join()
                val response = session.state.value.messages.last()
                assertEquals("thinking", response.thought); assertEquals("answer", response.text)
                assertEquals(AcpToolCallStatus.COMPLETED, response.toolCalls.single().status)
                assertEquals("end_turn", response.stopReason)
                assertEquals("false", session.state.value.configOptions.single { it.id == "flag" }.currentValue)
                val cancelled = session.sendPrompt("cancel")
                session.state.first { it.liveTurn?.thought == "waiting" }
                session.cancelActiveTurn(); cancelled.join()
                assertEquals("cancelled", session.state.value.messages.last().stopReason)
                session.selectProfile("auth")
                assertEquals(AcpConnectionStatus.FAILED, session.state.value.connectionStatus)
                assertEquals(AcpErrorKind.AUTHENTICATION_REQUIRED, session.state.value.errorKind)
                println("ACP bridge E2E: discovery, initialization, injection, config types, history, permission, streaming, cancellation and authentication passed")
            }
        } finally {
            withContext(NonCancellable) { runCatching { manager?.disconnect() } }
            scope.cancel(); http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll()
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS) }
        }
    }

    companion object {
        private val MOCK_AGENT = """
            import readline from 'node:readline';
            const send = msg => process.stdout.write(JSON.stringify(msg) + '\n');
            const reply = (id, result) => send({jsonrpc:'2.0',id,result});
            const error = (id, message) => send({jsonrpc:'2.0',id,error:{code:-32000,message}});
            const options = () => [{id:'model',name:'Model',currentValue:'a',options:[{value:'a',name:'A'},{value:'b',name:'B'}]}, {id:'flag',name:'Flag',type:'boolean',currentValue:false}];
            let session = 's1', pending;
            const update = (kind, extra={}) => send({jsonrpc:'2.0',method:'session/update',params:{sessionId:session,update:{sessionUpdate:kind,...extra}}});
            for await (const line of readline.createInterface({input:process.stdin})) {
              const m = JSON.parse(line), p = m.params || {};
              if (m.id === 900 && m.result) {
                if (m.result.outcome?.outcome !== 'selected' || m.result.outcome.optionId !== 'allow') process.exit(2);
                update('tool_call_update',{toolCallId:'t',status:'completed'});
                update('agent_message_chunk',{content:{type:'text',text:'answer'}});
                update('config_option_update',{configOptions:options()}); reply(pending,{stopReason:'end_turn'}); continue;
              }
              if (m.method === 'initialize') reply(m.id,{protocolVersion:1,agentInfo:null,agentCapabilities:{load_session:true,session_capabilities:{list:{},resume:{}},prompt_capabilities:{image:true,embedded_context:true}}});
              else if (m.method === 'session/new' || m.method === 'session/load') {
                if (process.env.AUTH_FAIL === '1') { error(m.id,'Authentication required'); continue; }
                if (p.cwd !== process.cwd() || p.mcpServers?.[0]?.name !== 'fixture') { error(m.id,'Bad bridge injection'); continue; }
                session = m.method === 'session/load' ? p.sessionId : 's1';
                if (m.method === 'session/load') update('agent_message_chunk',{content:{type:'text',text:'history'}});
                reply(m.id,{sessionId:session,configOptions:options()});
              } else if (m.method === 'session/list') reply(m.id,{sessions:[{sessionId:'old'}]});
              else if (m.method === 'session/set_config_option') {
                if ((p.configId === 'flag' && typeof p.value !== 'boolean') || (p.configId === 'model' && typeof p.value !== 'string')) { error(m.id,'Wrong value type'); continue; }
                reply(m.id, p.configId === 'model' ? {configOptions: options().map(o => o.id === 'model' ? {...o, currentValue: p.value} : o)} : {});
              } else if (m.method === 'session/prompt') {
                pending = m.id;
                if (p.prompt?.[0]?.text === 'cancel') { update('agent_thought_chunk',{content:{type:'text',text:'waiting'}}); continue; }
                update('agent_thought_chunk',{content:{type:'text',text:'thinking'}});
                update('tool_call',{toolCallId:'t',title:'Read',status:'in_progress'});
                send({jsonrpc:'2.0',id:900,method:'session/request_permission',params:{sessionId:session,toolCall:{toolCallId:'t'},options:[{optionId:'allow',name:'Allow'}]}});
              } else if (m.method === 'session/cancel') reply(pending,{stopReason:'cancelled'});
            }
        """.trimIndent()
    }
}
