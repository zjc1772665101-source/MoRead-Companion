import { BookLease, openBookPort } from "./book-lease.mjs";
import { META, plain, own, normalizeScope, normalizeCapabilities } from "./book-contract.mjs";
export const PROBE = "_mozhi/book-tools/prepare";
export const RESERVED = "_mozhi/book-tools/";
const idok = id => Number.isSafeInteger(id) || (typeof id === "string" && id.length > 0 && id.length <= 128 && !id.startsWith("mozhi-book:"));
const metaval = m => plain(m?.params?._meta) && own(m.params._meta, META) ? m.params._meta[META] : undefined;
function removePrivateMeta(m) { const v = m.params?._meta; if (!plain(v)) return; delete v[META]; if (!Object.keys(v).length) delete m.params._meta; }
/** One instance per bridge socket, created before the first ACP request. No global map.
 * Client opts in after initialize and BEFORE session/new; ordinary clients get passthrough.
 */
export class BookWire {
  #send; #onPrivateScope; #phase = "idle"; #lease; #port; #newId; #session; #promptId; #armed = false;
  constructor(send, onPrivateScope = () => {}) { this.#send = send; this.#onPrivateScope = onPrivateScope; }
  get privateScope() { return this.#phase !== "idle"; }
  #error(id, code = -32602) { if (idok(id)) this.#send({ jsonrpc: "2.0", id, error: { code, message: "Book tool request unavailable" } }); return true; }
  #retire() { this.#phase = "closed"; this.#lease?.revoke(); void this.#port?.close(); }
  close() { if (this.privateScope) this.#retire(); }
  interceptPhone(m) {
    if (this.#lease?.consumePhoneReply(m)) return true;
    if (typeof m.id === "string" && m.id.startsWith("mozhi-book:")) return true;
    if (m.method === PROBE) {
      if (this.#phase !== "idle" || !idok(m.id) || !plain(m.params) || m.params.version !== 1 ||
        Object.keys(m.params).some(k => !["version", "scope", "names"].includes(k))) return this.#error(m.id);
      let scope, names;
      try {
        scope = normalizeScope(m.params.scope ?? "book");
        names = normalizeCapabilities(m.params.names, scope);
      } catch { return this.#error(m.id); }
      this.#phase = "opening";
      this.#onPrivateScope();
      const l = this.#lease = new BookLease({ names, scope, send: this.#send });
      l.onRetire(() => { this.#phase = "closed"; });
      void openBookPort(l).then(port => {
        this.#port = port; if (this.#phase !== "opening") { void port.close(); return; }
        this.#phase = "prepared";
        const reply = scope === "library" ? { version: 1, scope: "library", names } : { version: 1, names };
        this.#send({ jsonrpc: "2.0", id: m.id, result: reply });
      }).catch(() => { this.#retire(); this.#error(m.id, -32603); });
      return true;
    }
    if (typeof m.method === "string" && m.method.startsWith(RESERVED)) return this.#error(m.id, -32601);
    const mark = metaval(m);
    if (!this.privateScope) return mark === undefined ? false : this.#error(m.id);
    if (["session/new", "session/load", "session/resume"].includes(m.method)) {
      if (m.method !== "session/new" || this.#phase !== "prepared" || mark !== 1 || !idok(m.id)) return this.#error(m.id);
      return false; // original cwd/MCP allowlist checks run before enrollSession()
    }
    if (m.method === "session/prompt") {
      if (this.#phase !== "bound" || this.#armed || !idok(m.id) || m.params?.sessionId !== this.#session || !plain(mark) ||
        Object.keys(mark).length !== 1 || typeof mark.turnId !== "string" || !/^[a-zA-Z0-9_-]{16,80}$/.test(mark.turnId)) return this.#error(m.id);
      this.#lease.begin(this.#session, mark.turnId); this.#phase = "active"; this.#armed = true; this.#promptId = m.id;
      removePrivateMeta(m); return false;
    }
    if (m.method === "session/cancel" && m.params?.sessionId === this.#session) this.#retire();
    if (mark !== undefined) return this.#error(m.id);
    return false;
  }
  // Hook strictly AFTER original guard rejects arbitrary mcpServers, regardless of opt-in.
  enrollSession(m) {
    if (m.method !== "session/new" || !this.privateScope) return;
    if (this.#phase !== "prepared") throw new Error("unprepared book tools");
    // Book/library-scoped profile: no unrelated global MCP (terminal, file manager, etc.) is injected.
    m.params.mcpServers = [this.#port.descriptor]; removePrivateMeta(m); this.#newId = m.id; this.#phase = "new";
  }
  /** A child's output is untrusted even if it echoes its own startup descriptor. Do not alter
   * ordinary book evidence, and do not store these runtime values anywhere outside this socket. */
  publicFrame(m) {
    const d = this.#port?.descriptor; if (!d) return m;
    const lease = d.env.find(v => v.name === "MOREAD_BOOK_LEASE")?.value, helper = d.args[0];
    const redact = s => typeof s === "string" && ((lease && s.includes(lease)) || s.includes(helper) || s.includes("MOREAD_BOOK_LEASE") || s.includes("MOREAD_BOOK_PORT") || s.includes("MOREAD_BOOK_SCOPE"));
    const omit = "<private book connector>";
    const visit = (v, n) => {
      if (n > 60) return omit;
      if (typeof v === "string") return redact(v) ? omit : v;
      if (!v || typeof v !== "object") return v;
      if (Array.isArray(v)) return v.map(x => visit(x, n + 1));
      if ((v.name === d.name && ("env" in v || "command" in v)) || v.name === "MOREAD_BOOK_LEASE" || v.name === "MOREAD_BOOK_PORT" || v.name === "MOREAD_BOOK_SCOPE") return omit;
      return Object.fromEntries(Object.entries(v).filter(([k]) => !redact(k)).map(([k, x]) => [k, visit(x, n + 1)]));
    }; return visit(m, 0);
  }
  // false: do not forward this stdout frame to Android.
  allowAgent(m) {
    if ((typeof m.method === "string" && m.method.startsWith(RESERVED)) || (typeof m.id === "string" && m.id.startsWith("mozhi-book:"))) return false;
    if (own(m, "method")) return true;
    if (this.#phase === "new" && m.id === this.#newId) {
      try { if (own(m, "error")) throw new Error(); this.#session = m.result?.sessionId; this.#lease.bind(this.#session); this.#phase = "bound"; }
      catch { this.#retire(); }
    } else if (this.#phase === "active" && m.id === this.#promptId) this.#retire();
    // Never forward a private marker/command/lease config back for display.
    return true;
  }
}
