import test from "node:test";
import assert from "node:assert/strict";
import {EventEmitter,once} from "node:events";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {BookLease,REQUEST,CANCEL} from "../src/book-lease.mjs";
import {BookWire,PROBE} from "../src/book-wire.mjs";
import {META,NAMES,LIBRARY_NAMES,validCall,boundedDefaults} from "../src/book-contract.mjs";
import {acceptWebSocket} from "../src/ws-server.mjs";
import {AcpProcessBridge} from "../src/acp-process.mjs";

const session="sample-s",turn="sample-turn-000001";const frame=(id,method,params)=>({jsonrpc:"2.0",id,method,params});
function harness(options={}){
  const frames=[];const l=new BookLease({names:NAMES,send:v=>frames.push(v),...options});
  return {l,frames,arm(){l.bind(session);l.begin(session,turn);},respond(f,text="Synthetic passage",more={}){
    return l.consumePhoneReply({jsonrpc:"2.0",id:f.id,result:{sessionId:session,turnId:turn,value:{ok:true,text,partial:false},...more}});
  }};
}
test("fixed contract: no library-wide selectors; source names and limits match Android",()=>{
  assert.equal(validCall("read_book_section",{from_chapter:1,max_chars:1000}),true);
  for(const x of [{from_chapter:0},{from_chapter:1,max_chars:40},{from_chapter:1,bookId:12},{from_chapter:1,to_chapter:40}])
    assert.equal(validCall("read_book_section",x),false);
  assert.equal(validCall("search_book",{query:"",top_k:1}),false);
  assert.equal(validCall("read_story_memory",{mode:"detail"}),false);
  assert.equal(validCall("read_story_memory",{mode:"index",query:"lemon"}),true);
});
test("a book search is unavailable before the initiating turn and cannot rearm",async()=>{
  const {l,frames,arm,respond}=harness();try{
    assert.equal((await l.call("search_book",{query:"x"})).ok,false);arm();
    const q=l.call("search_book",{query:"x"});assert.equal(frames[0].params.arguments.top_k,3);respond(frames[0]);
    assert.equal((await q).ok,true);l.revoke();assert.throws(()=>l.begin(session,turn));assert.deepEqual(l.catalog,[]);
  }finally{l.revoke();}
});
test("personal tool selection narrows actual dispatch, not merely the advertised menu",async()=>{
  const {l,frames,arm}=harness({names:["read_book_section"]});try{arm();
    assert.deepEqual(l.catalog.map(x=>x.name),["read_book_section"]);
    assert.equal((await l.call("search_book",{query:"please"})).code,"invalid");assert.equal(frames.length,0);
  }finally{l.revoke();}
});
test("pending reads cannot cross book/session/turn/wire, including after a valid old result arrives late",async()=>{
  const a=harness(),b=harness();try{a.arm();b.arm();const p=a.l.call("read_book_section",{from_chapter:1});const f=a.frames[0];
    assert.equal(b.respond(f,"Book B"),true);assert.equal(a.l.activeCount,1);
    a.respond(f,"wrong turn",{turnId:"other"});assert.equal((await p).ok,false);
    const q=a.l.call("search_book",{query:"last"});const old=a.frames.at(-1);a.l.revoke("scope_changed");
    a.respond(old,"now unread");assert.deepEqual(await q,{ok:false,code:"scope_changed"});assert.equal(a.frames.at(-1).method,CANCEL);
  }finally{a.l.revoke();b.l.revoke();}
});
test("timeout, caller cancellation, and budget are bounded and reject late replies",async()=>{
  const {l,frames,arm,respond}=harness({timeoutMs:35});try{arm();
    const ctl=new AbortController();const a=l.call("search_book",{query:"a"},ctl.signal),b=l.call("search_book",{query:"b"});
    assert.equal((await l.call("search_book",{query:"c"})).code,"busy");const initial=frames[0];ctl.abort();
    assert.equal((await a).code,"cancelled");respond(initial,"late");assert.equal((await b).code,"timeout");
    for(let i=0;i<6;i++){const q=l.call("search_book",{query:"x"});respond(frames.at(-1));assert.equal((await q).ok,true);}
    assert.equal((await l.call("search_book",{query:"over"})).code,"limit");assert.equal(l.activeCount,0);
  }finally{l.revoke();}
});
test("UTF-8 byte budget, unknown fields and raw errors do not pass through",async()=>{
  const {l,frames,arm,respond}=harness();try{arm();
    const bad=l.call("search_book",{query:"x"});respond(frames.at(-1),"汉".repeat(3000));assert.equal((await bad).code,"limit");
    const err=l.call("search_book",{query:"x"});const sent=frames.at(-1);l.consumePhoneReply({jsonrpc:"2.0",id:sent.id,error:{message:"PRIVATE SAMPLE"}});assert.deepEqual(await err,{ok:false,code:"unavailable"});
    for(let i=0;i<3;i++){const q=l.call("search_book",{query:"x"});respond(frames.at(-1),"0".repeat(8192));assert.equal((await q).ok,true);}
    assert.equal((await l.call("search_book",{query:"x"})).code,"limit");
  }finally{l.revoke();}
});
test("an older, non-opted-in connection cannot use the extension and an ordinary session is unchanged",()=>{
  const a=[],b=new BookWire(m=>a.push(m));const ordinary=frame(1,"session/new",{mcpServers:[],cwd:"/ordinary"});
  assert.equal(b.interceptPhone(ordinary),false);b.enrollSession(ordinary);assert.deepEqual(ordinary.params,{mcpServers:[],cwd:"/ordinary"});
  assert.equal(b.interceptPhone(frame(2,"session/new",{_meta:{[META]:1}})),true);assert.ok(a.at(-1).error);
  assert.equal(b.allowAgent(frame(1,REQUEST,{sessionId:session})),false);b.close();
});

class FakeWebSocket extends EventEmitter{
  constructor(){super();this.socket=new EventEmitter();}
  sendText(s){this.emit("out",JSON.parse(s));return true;}
  send(m){this.emit("message",JSON.stringify(m),false);}
  close(){this.closing=true;this.emit("close");}
  pause(){} resume(){} onDrain(fn){this.socket.once("drain",fn);}
}
const tick=()=>{let go;const p=new Promise(r=>go=r);return {go,p};};
class SyntheticReader{
  constructor(){
    this.books={A:["House at noon. ","Today: copper apple on the table. FUTURE_SENTINEL"],B:["OTHER_BOOK copper apple."]};
    this.owner="A";this.active="A";this.end=33;this.initialEnd=33;this.rev=1;this.seen=[];this.calls=[];
    this.started=tick();this.block=false;this.release=tick();
  }
  valid(){return this.active===this.owner&&this.end>=this.initialEnd&&this.rev===1;}
  async dispatch(p){
    this.calls.push(p.name);
    if(!this.valid())return {ok:false,code:"scope_changed"};
    const rows=[this.books.A[0],this.books.A[1].slice(0,this.initialEnd)];
    let value;
    if(p.name==="search_book"){
      const idx=rows.findIndex(s=>s.includes(p.arguments.query));
      value={ok:true,partial:true,text:idx===-1?"No matches":("candidate chapter="+(idx+1)+";offset="+rows[idx].indexOf(p.arguments.query))};
    }else if(p.name==="read_book_section"){
      const row=rows[p.arguments.from_chapter-1];
      if(row===undefined)return {ok:false,code:"out_of_scope"};
      value={ok:true,partial:false,text:row.slice(p.arguments.start_char||0).trim()};
      this.started.go();if(this.block)await this.release.p;
    }else return {ok:false,code:"invalid"};
    if(!this.valid())return {ok:false,code:"scope_changed"};
    this.seen.push(value.text);return value;
  }
}
async function flow(run){
  const ws=new FakeWebSocket(),reader=new SyntheticReader(),out=[],pend=new Map();
  const cwd=path.dirname(fileURLToPath(import.meta.url));const b=new AcpProcessBridge(ws,{id:"test-fixture",cwd,command:process.execPath,args:[path.join(cwd,"fixture-agent.mjs")],env:{},mcpServers:[]},{maxQueuedBytes:65536,maxFrameBytes:65536,authTokens:[]},{warn(){}});
  ws.on("out",m=>{
    if(m.method===REQUEST){void reader.dispatch(m.params).then(value=>ws.send({jsonrpc:"2.0",id:m.id,result:{sessionId:m.params.sessionId,turnId:m.params.turnId,value}}));return;}
    out.push(m);if(!m.method)pend.get(m.id)?.(m);
  });
  function ask(id,method,params){return new Promise((resolve,reject)=>{const t=setTimeout(()=>{pend.delete(id);reject(Error("fixture timeout "+method));},4200);
    pend.set(id,m=>{clearTimeout(t);pend.delete(id);resolve(m);});ws.send(frame(id,method,params));});}
  try {
    assert.equal((await ask(1,"initialize",{})).result.protocolVersion,1);
    assert.deepEqual((await ask(2,PROBE,{version:1,names:["search_book","read_book_section"]})).result.names,["search_book","read_book_section"]);
    // The existing Bridge still rejects arbitrary client supplied MCPs even after authorization.
    assert.ok((await ask(3,"session/new",{mcpServers:[{name:"not-enrolled"}],_meta:{[META]:1}})).error);
    const a=await ask(4,"session/new",{_meta:{[META]:1}});assert.deepEqual(a.result?.granted,["search_book","read_book_section"]);
    assert.equal(a.result.diagnostics.unrelated,"normal field");assert.equal(a.result.diagnostics.server,"<private book connector>");assert.equal(a.result.diagnostics.detail,"<private book connector>");
    assert.doesNotMatch(JSON.stringify(a.result),/MOREAD_BOOK_LEASE|MOREAD_BOOK_PORT|book-helper\.mjs/);
    const sid=a.result.sessionId;
    const prompt=(q="copper apple")=>ask(5,"session/prompt",{sessionId:sid,prompt:[{type:"text",text:q}],_meta:{[META]:{turnId:turn}}});
    await run({reader,sid,prompt,out,ws,ask});
  }finally{reader.release.go();await b.stop();}
}
test("stable ACP stdio + real helper: search a synthetic clue, then read its actual chapter and offset",async()=>{
  await flow(async({reader,prompt,out,sid,ask})=>{
    const p=await prompt();assert.equal(p.result.stopReason,"end_turn");
    assert.deepEqual(reader.calls,["search_book","read_book_section"]);
    const chunks=out.filter(m=>m.method==="session/update").map(m=>m.params.update.content.text);
    assert.deepEqual(chunks,["copper apple on the table."]);assert.doesNotMatch(JSON.stringify(chunks),/FUTURE_SENTINEL|OTHER_BOOK/);
    assert.ok((await ask(7,"session/prompt",{sessionId:sid,prompt:[],_meta:{[META]:{turnId:"second-turn-00099"}}})).error);
  });
});
for(const [name,change] of [["rewind",r=>r.end=3],["switch books",r=>r.active="B"],["replace source",r=>r.rev++]]){
  test("reader "+name+" during a tool call discards the previously computed passage",async()=>{
    await flow(async({reader,prompt,out})=>{
      reader.block=true;const p=prompt();await reader.started.p;change(reader);reader.release.go();
      assert.equal((await p).result.stopReason,"end_turn");
      assert.deepEqual(out.filter(m=>m.method==="session/update").map(m=>m.params.update.content.text),["No admissible evidence."]);
      assert.equal(reader.seen.length,1);
    });
  });
}
test("trusted HTTP 101 exposes exact version, not an agent-declared capability",()=>{
 const sock=new EventEmitter();let reply="";sock.write=s=>{reply+=s;return true;};
 const req={method:"GET",headers:{upgrade:"websocket",connection:"Upgrade","sec-websocket-version":"13","sec-websocket-key":Buffer.alloc(16,1).toString("base64")}};
 assert.ok(acceptWebSocket(req,sock,Buffer.alloc(0),{}));
 assert.match(reply,/^X-MoRead-Book-Lookup: 1\r?$/m);
 assert.match(reply,/^X-MoRead-Library-Lookup: 1\r?$/m);
 assert.match(reply,/^X-MoRead-Resume: 1\r?$/m);
});

test("library MCP contract validates all 11 tools and keeps book mode strict",()=>{
  assert.equal(LIBRARY_NAMES.length, 11);
  assert.equal(validCall("find_books", { query: "dune", offset: 0 }, "library"), true);
  assert.equal(validCall("find_books", { query: "dune", extra: true }, "library"), false);
  assert.equal(validCall("find_books", { query: "dune" }, "book"), false);
  assert.equal(validCall("read_book_section", { book_id: 1, from_chapter: 1, to_chapter: 5, max_chars: 6000 }, "library"), true);
  assert.equal(validCall("read_book_section", { book_id: 1, from_chapter: 1, to_chapter: 7 }, "library"), false);
  assert.equal(validCall("read_book_section", { book_id: 1, from_chapter: 1 }, "book"), false);
  assert.equal(boundedDefaults("read_book_section", { book_id: 1, from_chapter: 1 }, "library").max_chars, 4000);
  assert.equal(validCall("count_mentions", { book_id: 2, terms: [{ name: "Alice", aliases: ["A"] }], bucket: 5 }, "library"), true);
  assert.equal(validCall("count_mentions", { book_id: 2, terms: [] }, "library"), false);
  assert.equal(validCall("grep_book", { book_id: 2, pattern: "lamp", mode: "literal", max_samples: 10 }, "library"), true);
  assert.equal(validCall("list_notes", { book_id: 2, kind: "plot_summary", max_chars: 4000 }, "library"), true);
  assert.equal(validCall("list_annotations", { book_id: 2, author: "user", query: "line" }, "library"), true);
  assert.equal(validCall("list_chapters", { book_id: 2, level: "chapter" }, "library"), true);
  assert.equal(validCall("create_chart", { type: "bar", labels: ["c1"], series: [{ values: [3] }] }, "library"), true);
  assert.equal(validCall("create_chart", { type: "bar", labels: ["c1"], series: [{ values: [Infinity] }] }, "library"), false);
  assert.equal(validCall("propose_library_organization", { changes: [{ book_id: 1, add_tags: ["scifi"] }] }, "library"), true);
  assert.equal(validCall("propose_library_organization", { changes: [{ book_id: 1 }] }, "library"), false);
  assert.equal(validCall("propose_library_organization", { changes: [{ book_id: 1, add_tags: ["a"] }, { book_id: 1, group_name: "G" }] }, "library"), false);
});

test("library lease enforces bounded concurrency 4, 16 calls, and 64 KiB byte budget", async () => {
  const frames = [];
  const l = new BookLease({ names: LIBRARY_NAMES, scope: "library", send: v => frames.push(v) });
  try {
    l.bind(session);
    l.begin(session, turn);
    assert.equal(l.catalog.length, 11);
    const active = [0, 1, 2, 3].map(i => l.call("find_books", { query: "q" + i }));
    assert.equal((await l.call("find_books", { query: "fifth" })).code, "busy");
    for (const f of frames) {
      l.consumePhoneReply({ jsonrpc: "2.0", id: f.id, result: { sessionId: session, turnId: turn, value: { ok: true, text: "a", partial: false } } });
    }
    assert.equal((await Promise.all(active)).every(r => r.ok), true);
    for (let i = 0; i < 12; i++) {
      const p = l.call("find_books", { query: "n" + i });
      const last = frames.at(-1);
      l.consumePhoneReply({ jsonrpc: "2.0", id: last.id, result: { sessionId: session, turnId: turn, value: { ok: true, text: "b", partial: false } } });
      assert.equal((await p).ok, true);
    }
    assert.equal((await l.call("find_books", { query: "over-calls" })).code, "limit");
  } finally { l.revoke(); }

  const frames2 = [];
  const l2 = new BookLease({ names: LIBRARY_NAMES, scope: "library", send: v => frames2.push(v) });
  try {
    l2.bind(session);
    l2.begin(session, turn);
    for (let i = 0; i < 5; i++) {
      const p = l2.call("read_book_section", { book_id: 1, from_chapter: 1 });
      const last = frames2.at(-1);
      l2.consumePhoneReply({ jsonrpc: "2.0", id: last.id, result: { sessionId: session, turnId: turn, value: { ok: true, text: "x".repeat(12288), partial: false } } });
      assert.equal((await p).ok, true);
    }
    const lastP = l2.call("read_book_section", { book_id: 1, from_chapter: 1 });
    l2.consumePhoneReply({ jsonrpc: "2.0", id: frames2.at(-1).id, result: { sessionId: session, turnId: turn, value: { ok: true, text: "y".repeat(4096), partial: false } } });
    assert.equal((await lastP).ok, true);
    const overP = l2.call("read_book_section", { book_id: 1, from_chapter: 1 });
    l2.consumePhoneReply({ jsonrpc: "2.0", id: frames2.at(-1).id, result: { sessionId: session, turnId: turn, value: { ok: true, text: "z", partial: false } } });
    assert.equal((await overP).code, "limit");
  } finally { l2.revoke(); }
});

test("library BookWire negotiates scope=library, redacts MOREAD_BOOK_SCOPE and revokes resume", async () => {
  let revoked = 0;
  const out = [];
  const wire = new BookWire(m => out.push(m), () => { revoked++; });
  assert.equal(wire.interceptPhone(frame(1, PROBE, { version: 1, scope: "library", names: ["find_books", "create_chart"] })), true);
  assert.equal(revoked, 1);
  const deadline = Date.now() + 2000;
  while (out.length === 0 && Date.now() < deadline) await new Promise(r => setTimeout(r, 10));
  assert.deepEqual(out[0].result, { version: 1, scope: "library", names: ["find_books", "create_chart"] });
  const redacted = wire.publicFrame({ env: { name: "MOREAD_BOOK_SCOPE", value: "library" }, note: "MOREAD_BOOK_SCOPE=library", keep: "ok" });
  assert.equal(redacted.env, "<private book connector>");
  assert.equal(redacted.note, "<private book connector>");
  assert.equal(redacted.keep, "ok");
  wire.close();
});
