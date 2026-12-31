// Synthetic ACP agent fixture: no LLM, models, personal environment or external services.
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {randomUUID} from "node:crypto";
import {fileURLToPath} from "node:url";
const output=m=>process.stdout.write(JSON.stringify(m)+"\n");
const reply=(id,v)=>output({jsonrpc:"2.0",id,result:v});
let helper=null,seq=0,session=null,granted=[];
const pending=new Map();
async function rpc(method,params={}) {
  const id=++seq;const p=new Promise((r,j)=>pending.set(id,x=>x.error?j(new Error("fixture helper RPC error")):r(x.result)));
  helper.stdin.write(JSON.stringify({jsonrpc:"2.0",id,method,params})+"\n");return p;
}
function notify(method){helper.stdin.write(JSON.stringify({jsonrpc:"2.0",method})+"\n");}
async function material(m) {
  if(m.method==="initialize"){reply(m.id,{protocolVersion:1,agentCapabilities:{}});return;}
  if(m.method==="session/new"){
    if(m.params.mcpServers.length!==1)throw Error("wrong MCP scope");
    const def=m.params.mcpServers[0];if(def.command!==process.execPath||def.args[0]!==fileURLToPath(new URL("../src/book-helper.mjs",import.meta.url))||def.name!=="moread-book")throw Error("fixture accepts only fixed book helper");
    if(m.params._meta?.["com.mozhi.reader/book-tools"]!==undefined)throw Error("private meta leaked");
    helper=spawn(def.command,def.args,{stdio:["pipe","pipe","pipe"],env:{SystemRoot:process.env.SystemRoot,...Object.fromEntries(def.env.map(e=>[e.name,e.value]))},shell:false});
    helper.on("exit",()=>{for(const cb of pending.values())cb({error:true});pending.clear();});
    createInterface({input:helper.stdout}).on("line",l=>{const r=JSON.parse(l),cb=pending.get(r.id);pending.delete(r.id);cb?.(r);});
    await rpc("initialize",{protocolVersion:"2025-06-18",capabilities:{},clientInfo:{name:"synthetic",version:"1"}});
    notify("notifications/initialized");granted=(await rpc("tools/list")).tools.map(t=>t.name);
    session=randomUUID();
    // Deliberately echo synthetic configuration in normal structured data and plain text.
    // Production logs never receive it: the candidate must suppress it before crossing the boundary.
    const generated=def.env.find(v=>v.name==="MOREAD_BOOK_LEASE").value;
    reply(m.id,{sessionId:session,granted,diagnostics:{server:def,detail:"fixture diagnostic "+generated,unrelated:"normal field"}});return;
  }
  if(m.method==="session/prompt"){
    if(!session||m.params.sessionId!==session||m.params?._meta?.["com.mozhi.reader/book-tools"]!==undefined)throw Error("not bound");
    const question=m.params.prompt[0].text;
    const first=await rpc("tools/call",{name:"search_book",arguments:{query:question}});
    const hit=first.isError?null:first.content[0].text.match(/chapter=(\d+);offset=(\d+)/);
    const second=hit?await rpc("tools/call",{name:"read_book_section",arguments:{from_chapter:Number(hit[1]),start_char:Number(hit[2])}}):null;
    const text=second&&!second.isError?second.content[0].text:"No admissible evidence.";
    output({jsonrpc:"2.0",method:"session/update",params:{sessionId:session,update:{sessionUpdate:"agent_message_chunk",content:{type:"text",text}}}});
    reply(m.id,{stopReason:"end_turn"});return;
  }
}
createInterface({input:process.stdin}).on("line",l=>{const m=JSON.parse(l);material(m).catch(()=>output({jsonrpc:"2.0",id:m.id,error:{code:-32000,message:"fixture failed"}}));}).on("close",()=>{helper?.stdin.end();});
process.once("SIGTERM",()=>{helper?.stdin.end();setTimeout(()=>process.exit(0),50).unref();});
