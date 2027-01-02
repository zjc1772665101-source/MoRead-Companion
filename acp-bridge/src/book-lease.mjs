import http from "node:http";
import { randomBytes, randomUUID, timingSafeEqual } from "node:crypto";
import { fileURLToPath } from "node:url";
import { plain, own, normalizeScope, normalizeCapabilities, validCall, boundedDefaults, offered, normalizeResult, failed, utf8Bytes } from "./book-contract.mjs";
export const REQUEST = "_mozhi/book-tools/call";
export const CANCEL = "_mozhi/book-tools/cancel";
const opaque = s => typeof s === "string" && s.length > 0 && s.length <= 160;
const BUDGETS = Object.freeze({
  book: Object.freeze({ maxActive: 2, maxCalls: 8, maxBytes: 24576, maxSingleBytes: 8192, timeoutMs: 8500, lifetimeMs: 120000, maxBodyBytes: 4096 }),
  library: Object.freeze({ maxActive: 4, maxCalls: 16, maxBytes: 65536, maxSingleBytes: 12288, timeoutMs: 17000, lifetimeMs: 180000, maxBodyBytes: 32768 })
});

/**
 * A new lease is created per authorized reader or library turn, never per device or free chat.
 * send() goes only to its creator's already-authenticated ACP websocket; it must not log payloads.
 * Genuine agent session/new response -> bind(); corresponding authenticated app prompt -> begin().
 * Always use a fresh remote session when employing this one-turn lease (no rearming).
 */
export class BookLease {
  #send; #names; #scope; #budget; #state = "new"; #session; #turn; #waiting = new Map(); #issued = 0; #bytes = 0; #timeout;
  #ttl; #lifetime; #reason = "expired"; #retired = new Set();
  onRetire(fn) { if (this.#state === "closed") fn(); else this.#retired.add(fn); }
  constructor({ names, scope = "book", send, timeoutMs, lifetimeMs }) {
    this.#scope = normalizeScope(scope);
    this.#budget = BUDGETS[this.#scope];
    this.#names = normalizeCapabilities(names, this.#scope);
    if (typeof send !== "function") throw new TypeError("send");
    this.#send = send;
    this.#timeout = timeoutMs ?? this.#budget.timeoutMs;
    this.#lifetime = lifetimeMs ?? this.#budget.lifetimeMs;
    this.#ttl = setTimeout(() => this.revoke("expired"), this.#lifetime); this.#ttl.unref?.();
  }
  get scope() { return this.#scope; }
  get maxBodyBytes() { return this.#budget.maxBodyBytes; }
  get maxSingleBytes() { return this.#budget.maxSingleBytes; }
  bind(session) {
    if (this.#state !== "new" || !opaque(session)) throw new Error("invalid session binding");
    this.#session = session; this.#state = "bound";
  }
  begin(session, turn) {
    if (this.#state !== "bound" || session !== this.#session || !opaque(turn)) throw new Error("invalid turn binding");
    this.#turn = turn; this.#state = "active";
  }
  get catalog() { return this.#state === "closed" ? [] : offered(this.#names, this.#scope); }
  get activeCount() { return this.#waiting.size; }
  async call(name, args, signal) {
    if (this.#state !== "active") return failed(this.#state === "closed" ? this.#reason : "unavailable");
    if (!this.#names.includes(name) || !validCall(name, args, this.#scope)) return failed("invalid");
    if (signal?.aborted) return failed("cancelled");
    if (this.#waiting.size >= this.#budget.maxActive) return failed("busy");
    if (this.#issued >= this.#budget.maxCalls || this.#bytes >= this.#budget.maxBytes) return failed("limit");
    this.#issued++;
    const id = "mozhi-book:" + randomUUID();
    return new Promise(resolve => {
      let done = false;
      const finish = (result, notify = false) => {
        if (done) return; done = true; this.#waiting.delete(id); clearTimeout(timer); signal?.removeEventListener("abort", abort);
        if (notify) try { this.#send({ jsonrpc: "2.0", method: CANCEL, params: { requestId: id, sessionId: this.#session, turnId: this.#turn } }); } catch {}
        resolve(result);
      };
      const abort = () => finish(failed("cancelled"), true);
      const timer = setTimeout(() => finish(failed("timeout"), true), this.#timeout);
      this.#waiting.set(id, finish); signal?.addEventListener("abort", abort, { once: true });
      try {
        this.#send({ jsonrpc: "2.0", id, method: REQUEST, params: { sessionId: this.#session, turnId: this.#turn, name, arguments: boundedDefaults(name, args, this.#scope) } });
      } catch { finish(failed("unavailable")); }
    });
  }
  // Invoke only on frames received from this lease's authenticated app socket, never from agent stdout.
  consumePhoneReply(msg) {
    if (!plain(msg) || msg.jsonrpc !== "2.0" || own(msg, "method") || typeof msg.id !== "string" || !msg.id.startsWith("mozhi-book:")) return false;
    const finish = this.#waiting.get(msg.id);
    if (!finish) return true; // reserved even after cancellation; never forward into the agent
    if (this.#state !== "active" || own(msg, "error") || !plain(msg.result) || msg.result.sessionId !== this.#session || msg.result.turnId !== this.#turn) {
      finish(failed("unavailable")); return true;
    }
    const out = normalizeResult(msg.result.value, Math.min(this.#budget.maxSingleBytes, this.#budget.maxBytes - this.#bytes));
    if (out.ok) this.#bytes += utf8Bytes(out.text);
    finish(out); return true;
  }
  revoke(code = "expired") {
    if (this.#state === "closed") return; this.#state = "closed"; clearTimeout(this.#ttl);
    this.#reason = ["expired", "scope_changed", "cancelled", "unavailable"].includes(code) ? code : "expired";
    for (const finish of [...this.#waiting.values()]) finish(failed(this.#reason), true);
    for (const fn of this.#retired) try { fn(); } catch {} this.#retired.clear();
  }
}

/** Fixed stdio helper for a trusted bridge. One ephemeral IPv4-loopback port/capability per lease. */
export async function openBookPort(lease) {
  const cap = randomBytes(32).toString("base64url"), expected = Buffer.from("Bearer " + cap);
  const requestTimeout = lease.scope === "library" ? 22000 : 12000;
  const socketTimeout = lease.scope === "library" ? 24000 : 14000;
  const maxBodyBytes = lease.maxBodyBytes;
  const server = http.createServer({ maxHeaderSize: 4096, requestTimeout, headersTimeout: 3000, keepAliveTimeout: 500 }, (req, res) => {
    res.setHeader("Cache-Control", "no-store"); res.setHeader("Content-Type", "application/json");
    const fail = (status, code) => { res.writeHead(status, { Connection: "close" }); res.end(JSON.stringify(failed(code))); };
    const got = Buffer.from(typeof req.headers.authorization === "string" ? req.headers.authorization : "");
    if (req.socket.remoteAddress !== "127.0.0.1" || req.headers.host !== "127.0.0.1:" + server.address()?.port ||
      req.method !== "POST" || req.url !== "/call" || req.headers.origin !== undefined || req.headers["content-type"] !== "application/json" ||
      got.length !== expected.length || !timingSafeEqual(got, expected)) { fail(403, "unavailable"); return; }
    const ctl = new AbortController(); res.once("close", () => { if (!res.writableEnded) ctl.abort(); });
    let n = 0, chunks = []; req.on("error", () => ctl.abort());
    req.on("data", b => { if (chunks === null) return; n += b.length; if (n > maxBodyBytes) { chunks = null; fail(413, "invalid"); } else chunks.push(b); });
    req.on("end", async () => {
      if (chunks === null || ctl.signal.aborted) return;
      let body; try { body = JSON.parse(Buffer.concat(chunks).toString("utf8")); } catch { fail(400, "invalid"); return; }
      let value;
      if (plain(body) && body.op === "list" && Object.keys(body).length === 1) value = { tools: lease.catalog };
      else if (plain(body) && body.op === "call" && Object.keys(body).length === 3) value = await lease.call(body.name, body.arguments, ctl.signal);
      else { fail(400, "invalid"); return; }
      if (!ctl.signal.aborted && !res.destroyed) res.end(JSON.stringify(value));
    });
  });
  server.maxConnections = 8; server.maxRequestsPerSocket = 32; server.setTimeout(socketTimeout, s => s.destroy());
  await new Promise((resolve, reject) => { server.once("error", reject); server.listen(0, "127.0.0.1", () => { server.off("error", reject); resolve(); }); });
  const port = server.address().port;
  const env = [
    { name: "MOREAD_BOOK_PORT", value: String(port) },
    { name: "MOREAD_BOOK_LEASE", value: cap }
  ];
  if (lease.scope === "library") env.push({ name: "MOREAD_BOOK_SCOPE", value: "library" });
  const descriptor = {
    name: "moread-book",
    command: process.execPath,
    args: [fileURLToPath(new URL("./book-helper.mjs", import.meta.url))],
    env
  };
  let closing;
  const close = () => { if (!closing) closing = new Promise(resolve => { server.close(resolve); server.closeAllConnections(); }); lease.revoke(); return closing; };
  lease.onRetire(() => { void close(); });
  return { descriptor, close };
}
