// Wires the genuine Kotlin ACP client (local synthetic store) to the real bridge process adapter and stdio MCP.
import test from "node:test";
import assert from "node:assert/strict";
import {spawn} from "node:child_process";
import {EventEmitter,once} from "node:events";
import {createInterface} from "node:readline";
import path from "node:path";import {fileURLToPath} from "node:url";
import {AcpProcessBridge} from "../src/acp-process.mjs";
const cwd=path.dirname(fileURLToPath(import.meta.url));
for(const mode of ["read","rewind"]) test("Kotlin AcpClient → bridge → ACP agent → stdio book helper → Kotlin tool: "+mode,async()=>{
  assert.ok(process.env.TEST_JAVA&&process.env.TEST_KOTLIN_CP);
  const p=spawn(process.env.TEST_JAVA,["-XX:ActiveProcessorCount=1","-Xmx128m","-cp",process.env.TEST_KOTLIN_CP,"com.mozhi.reader.ai.acp.KotlinWireFixtureKt",mode],{cwd,env:{SystemRoot:process.env.SystemRoot},stdio:["pipe","pipe","pipe"]});
  const ws=new EventEmitter();ws.socket=new EventEmitter();ws.pause=()=>{};ws.resume=()=>{};ws.onDrain=f=>ws.socket.once("drain",f);
  ws.close=()=>{ws.closing=true;ws.emit("close");};ws.sendText=s=>{if(!p.stdin.destroyed)p.stdin.write(s+"\n");return true;};
  const bridge=new AcpProcessBridge(ws,{id:"fixture",cwd,command:process.execPath,args:[path.join(cwd,"fixture-agent.mjs")],env:{},mcpServers:[]},{maxQueuedBytes:65536,maxFrameBytes:65536,authTokens:[]},{warn(){}});
  let diag="",timer;
  const timed=new Promise((_,reject)=>{timer=setTimeout(()=>{p.kill();reject(new Error("cross-language adapter deadline"));},8500);});
  p.stdin.on("error",()=>{});
  createInterface({input:p.stdout}).on("line",s=>ws.emit("message",s,false));
  p.stderr.on("data",b=>{diag+=b.toString();if(diag.includes("KOTLIN_WIRE_PASS "+mode))p.stdin.end();});
  try{const [code]=await Promise.race([once(p,"close"),timed]);assert.equal(code,0,diag.slice(0,1800));assert.match(diag,new RegExp("KOTLIN_WIRE_PASS "+mode));}
  finally{clearTimeout(timer);if(p.exitCode===null)p.kill();await bridge.stop();}
});
