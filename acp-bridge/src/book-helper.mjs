// Fixed stdio MCP -> loopback-only bridge. stdout contains only MCP frames.
import http from "node:http";
import { plain, own, validCall, failed, SCOPES } from "./book-contract.mjs";
const port = Number(process.env.MOREAD_BOOK_PORT), cap = process.env.MOREAD_BOOK_LEASE;
const scope = process.env.MOREAD_BOOK_SCOPE ?? "book";
if (!Number.isInteger(port) || port < 1 || port > 65535 || typeof cap !== "string" || !/^[A-Za-z0-9_-]{43}$/.test(cap) || !SCOPES.includes(scope)) process.exit(1);
const isLibrary = scope === "library";
const maxCalls = isLibrary ? 4 : 4;
const maxResponseBytes = isLibrary ? 32768 : 19000;
const maxLineBytes = isLibrary ? 49152 : 16384;
const requestTimeoutMs = isLibrary ? 18500 : 9500;
const calls = new Map(), versions = ["2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05"];
let state = "initial", tail = Buffer.alloc(0), closing = false, dropping = false;
function emit(v) { if (!closing) { const ok = process.stdout.write(JSON.stringify(v) + "\n"); if (!ok) { process.stdin.pause(); process.stdout.once("drain", () => { if (!closing) process.stdin.resume(); }); } } }
const result = (id, value) => emit({ jsonrpc: "2.0", id, result: value });
const error = (id, code, message) => emit({ jsonrpc: "2.0", id, error: { code, message } });
const validId = id => (typeof id === "string" && id.length > 0 && id.length <= 128) || Number.isSafeInteger(id);
function request(body, signal) {
  return new Promise(resolve => {
    const msg = JSON.stringify(body); let settled = false;
    const done = x => { if (!settled) { settled = true; resolve(x); } };
    const req = http.request({
      host: "127.0.0.1", port, path: "/call", method: "POST", agent: false, signal, timeout: requestTimeoutMs,
      headers: { Authorization: "Bearer " + cap, "Content-Type": "application/json", "Content-Length": Buffer.byteLength(msg) }
    }, res => {
      let n = 0, parts = []; res.on("data", b => { n += b.length; if (n > maxResponseBytes) { res.destroy(); done(failed("limit")); } else parts.push(b); });
      res.on("end", () => { try { done(JSON.parse(Buffer.concat(parts).toString("utf8"))); } catch { done(failed("unavailable")); } });
      res.on("error", () => done(failed("unavailable")));
    });
    req.on("timeout", () => { req.destroy(); done(failed("timeout")); }); req.on("error", () => done(failed(signal.aborted ? "cancelled" : "unavailable"))); req.end(msg);
  });
}
async function receive(line) {
  let m; try { m = JSON.parse(line); } catch { error(null, -32700, "Parse error"); return; }
  if (!plain(m) || m.jsonrpc !== "2.0" || typeof m.method !== "string") { error(validId(m?.id) ? m.id : null, -32600, "Invalid request"); return; }
  const p = m.params ?? {};
  if (!own(m, "id")) {
    if (m.method === "notifications/initialized" && state === "initializing") state = "ready";
    if (m.method === "notifications/cancelled" && validId(p?.requestId)) calls.get(p.requestId)?.abort();
    return;
  }
  if (!validId(m.id) || !plain(p)) { error(validId(m.id) ? m.id : null, -32600, "Invalid request"); return; }
  const id = m.id;
  if (calls.has(id)) { error(id, -32600, "Request ID already in use"); return; }
  if (m.method === "initialize") {
    if (state !== "initial" || typeof p.protocolVersion !== "string") { error(id, -32602, "Invalid initialization"); return; }
    state = "initializing";
    result(id, {
      protocolVersion: versions.includes(p.protocolVersion) ? p.protocolVersion : versions[0],
      capabilities: { tools: {} },
      serverInfo: { name: "moread-book", version: "1.0.0" },
      instructions: isLibrary
        ? "Read only within the current library companion turn and each book's read progress. Use find_books before reading a book. A search result or outline is not the text itself. If evidence is unavailable say so; do not invent a source."
        : "Read only within the current reader turn. A search result or outline is not the text itself. If evidence is unavailable say so; do not invent a source."
    });
    return;
  }
  if (m.method === "ping") { result(id, {}); return; }
  if (state !== "ready") { error(id, -32600, "Not initialized"); return; }
  if (m.method !== "tools/list" && m.method !== "tools/call") { error(id, -32601, "Method not found"); return; }
  if (m.method === "tools/call" && (!validCall(p.name, p.arguments, scope) || Object.keys(p).some(k => !["name", "arguments", "_meta"].includes(k)))) { error(id, -32602, "Invalid tool or tool arguments"); return; }
  if (m.method === "tools/list" && own(p, "cursor")) { error(id, -32602, "Invalid cursor"); return; }
  if (calls.size >= maxCalls) { error(id, -32000, "Busy"); return; }
  const ctl = new AbortController(); calls.set(id, ctl);
  try {
    const out = await request(m.method === "tools/list" ? { op: "list" } : { op: "call", name: p.name, arguments: p.arguments }, ctl.signal);
    if (ctl.signal.aborted) { error(id, -32800, "Request cancelled"); return; }
    if (m.method === "tools/list") { if (Array.isArray(out?.tools)) result(id, { tools: out.tools }); else error(id, -32000, "Book tools unavailable"); return; }
    if (out?.ok === true) result(id, { content: [{ type: "text", text: (out.partial ? "[Partial evidence; not exhaustive.]\n" : "") + out.text }], isError: false });
    else result(id, { content: [{ type: "text", text: ({ limit: "This turn reached its bounded lookup or text budget. Use the evidence already obtained; do not retry.", expired: "The reader turn ended or expired. No more book content is available.", scope_changed: "Reading position, book or authorization changed; discard this lookup.", out_of_scope: "This passage is outside the reader’s allowed progress.", timeout: "The local read timed out. Do not claim to have examined the passage.", busy: "Concurrent reads reached the turn limit. Wait for one to finish." }[out?.code] ?? "Book lookup unavailable; use the evidence already obtained.") }], isError: true });
  } finally { calls.delete(id); }
}
process.stdin.on("data", chunk => {
  for (let from = 0; from < chunk.length;) {
    const i = chunk.indexOf(10, from); const end = i === -1 ? chunk.length : i; const part = chunk.subarray(from, end);
    if (!dropping) {
      if (tail.length + part.length > maxLineBytes) { dropping = true; tail = Buffer.alloc(0); error(null, -32600, "Request too large"); }
      else if (part.length) tail = Buffer.concat([tail, part]);
    }
    if (i === -1) break;
    if (!dropping && tail.length) receive(tail.toString("utf8").trim()).catch(() => { error(null, -32603, "Internal error"); });
    dropping = false; tail = Buffer.alloc(0); from = i + 1;
  }
});
const stop = () => { closing = true; for (const c of calls.values()) c.abort(); };
process.stdin.once("end", stop); process.stdin.once("error", stop); process.stdout.on("error", () => { stop(); process.exitCode = 1; process.stdin.destroy(); });
