import { BookWire } from './book-wire.mjs';
import { spawn } from 'node:child_process';
import path from 'node:path';

const isObject = x => x !== null && typeof x === 'object' && !Array.isArray(x);
const samePath = (a, b) => {
  const windows = path.win32.isAbsolute(b) && !path.posix.isAbsolute(b);
  const p = windows ? path.win32 : path.posix;
  if (!p.isAbsolute(a)) return false;
  const normalize = value => { const n = p.normalize(value); const root = p.parse(n).root; return n.length > root.length ? n.replace(windows ? /[\\/]+$/ : /\/+$/, '') : n; };
  const left = normalize(a), right = normalize(b);
  return windows ? left.toLowerCase() === right.toLowerCase() : left === right;
};

export function childEnvironment(inherited, configured) {
  return Object.fromEntries(Object.entries({ ...inherited, ...configured }).filter(([key]) => key.toUpperCase() !== 'ACP_BRIDGE_TOKEN'));
}
export class AcpProcessBridge {
  constructor(ws, agent, config, logger = console) {
    this.bookWire = new BookWire(msg => this.sendText(JSON.stringify(msg))); this.ws = ws; this.agent = agent; this.config = config; this.logger = logger; this.stdout = Buffer.alloc(0); this.stderr = ''; this.stopping = false;
    this.child = spawn(agent.command, agent.args, { cwd: agent.cwd, env: childEnvironment(process.env, agent.env), shell: false, stdio: ['pipe', 'pipe', 'pipe'] });
    this.exited = new Promise(resolve => this.child.once('close', resolve));
    this.child.on('error', () => { ws.close(1011, 'Agent unavailable'); this.stop(); });
    this.child.stdin.on('error', () => { ws.close(1011, 'Agent unavailable'); this.stop(); });
    this.child.stdout.on('data', data => this.onStdout(data));
    this.child.stderr.setEncoding('utf8'); this.child.stderr.on('data', data => this.onStderr(data));
    this.child.stderr.on('end', () => { if (this.stderr && !this.discardStderrLine) this.logLine(this.stderr); this.stderr = ''; });
    this.child.once('close', () => {
      clearTimeout(this.killTimer); this.childClosed = true;
      if (!this.socketBlocked) ws.close(1011, 'Agent exited');
    });
    ws.on('message', (message, binary) => { if (binary) { ws.close(1003, 'Text required'); return; } this.onMessage(message); });
    ws.on('closing', () => this.stop()); ws.on('close', () => this.stop()); ws.on('error', () => this.stop());
  }
  sendText(text) {
    if (this.ws.sendText(text) || this.ws.closing || this.stopping) return;
    this.socketBlocked = true;
    this.ws.pause();
    this.child.stdout.pause();
    this.onSocketDrain = () => {
      this.onSocketDrain = undefined;
      if (this.stopping) return;
      this.socketBlocked = false;
      this.onStdout(Buffer.alloc(0));
      if (!this.socketBlocked && !this.stopping) {
        if (this.childClosed) { this.ws.close(1011, 'Agent exited'); return; }
        this.child.stdout.resume();
        if (!this.stdinBlocked) this.ws.resume();
      }
    };
    this.ws.onDrain(this.onSocketDrain);
  }
  replyError(id, code, message) { this.sendText(JSON.stringify({ jsonrpc: '2.0', id: id ?? null, error: { code, message } })); }
  onMessage(text) {
    let msg; try { msg = JSON.parse(text); } catch { this.replyError(null, -32700, 'Parse error'); return; }
    if (!isObject(msg) || msg.jsonrpc !== '2.0') { this.replyError(isObject(msg) ? msg.id : null, -32600, 'Invalid Request'); return; }
    if (this.bookWire.interceptPhone(msg)) return;
    if (['session/new', 'session/load', 'session/resume'].includes(msg.method)) {
      if (msg.params === undefined) msg.params = {};
      if (!isObject(msg.params)) { this.replyError(msg.id, -32602, 'Invalid params'); return; }
      const p = msg.params;
      if (p.cwd === undefined || p.cwd === null || p.cwd === '') p.cwd = this.agent.cwd;
      else if (typeof p.cwd !== 'string' || !samePath(p.cwd, this.agent.cwd)) { this.replyError(msg.id, -32602, 'Invalid params: cwd not allowed'); return; }
      if (p.mcpServers === undefined || p.mcpServers === null) p.mcpServers = this.agent.mcpServers ?? [];
      else if (!Array.isArray(p.mcpServers) || p.mcpServers.length) { this.replyError(msg.id, -32602, 'Invalid params: mcpServers not allowed'); return; }
    }
    this.bookWire.enrollSession(msg); if (this.child.stdin.writable) {
      const line = Buffer.from(JSON.stringify(msg) + '\n');
      if (this.child.stdin.writableLength + line.length > this.config.maxQueuedBytes) { this.ws.close(1013, 'Agent input overloaded'); return; }
      if (!this.child.stdin.write(line)) {
        this.stdinBlocked = true; this.ws.pause();
        this.onStdinDrain = () => { this.onStdinDrain = undefined; this.stdinBlocked = false; if (!this.stopping && !this.socketBlocked) this.ws.resume(); };
        this.child.stdin.once('drain', this.onStdinDrain);
      }
    }
  }
  onStdout(data) {
    this.stdout = Buffer.concat([this.stdout, data]);
    while (!this.socketBlocked && !this.stopping) {
      const i = this.stdout.indexOf(10);
      if (i < 0) { if (this.stdout.length > this.config.maxFrameBytes) { this.ws.close(1009, 'Agent message too large'); this.stop(); } return; }
      if (i > this.config.maxFrameBytes) { this.ws.close(1009, 'Agent message too large'); this.stop(); return; }
      let line = this.stdout.subarray(0, i); this.stdout = this.stdout.subarray(i + 1); if (line.at(-1) === 13) line = line.subarray(0, -1);
      if (line.length && line.toString('utf8').trim()) {
        const text = line.toString('utf8');
        let frame; try { frame = JSON.parse(text); } catch {}
        if (!this.bookWire.privateScope && !frame) this.sendText(text);
        else if (frame && typeof frame === 'object' && this.bookWire.allowAgent(frame)) this.sendText(this.bookWire.privateScope ? JSON.stringify(this.bookWire.publicFrame(frame)) : text);
      }
    }
  }
  logLine(line) { if (this.bookWire.privateScope) return;
    let safe = line.replace(/Bearer\s+\S+/gi, 'Bearer [REDACTED]');
    for (const token of this.config.authTokens) safe = safe.split(token).join('[REDACTED]');
    this.logger.warn(`[agent ${this.agent.id}] ${safe.slice(0, 512)}`);
  }
  onStderr(data) {
    if(this.bookWire.privateScope){this.stderr='';return;} const parts = data.split('\n');
    for (let i = 0; i < parts.length; i++) {
      if (!this.discardStderrLine) {
        this.stderr += parts[i];
        if (this.stderr.length > 8192) { this.stderr = ''; this.discardStderrLine = true; this.logger.warn(`[agent ${this.agent.id}] [oversized stderr line omitted]`); }
      }
      if (i < parts.length - 1) { if (!this.discardStderrLine) this.logLine(this.stderr); this.stderr = ''; this.discardStderrLine = false; }
    }
  }
  stop() {
    if (this.stopping) return this.exited; this.stopping = true; this.bookWire.close();
    if (this.onSocketDrain) this.ws.socket.removeListener('drain', this.onSocketDrain);
    if (this.onStdinDrain) this.child.stdin.removeListener('drain', this.onStdinDrain);
    this.child.stdin.end();
    if (this.child.exitCode === null && this.child.signalCode === null) {
      try { this.child.kill('SIGTERM'); } catch {}
      this.killTimer = setTimeout(() => { try { this.child.kill('SIGKILL'); } catch {} }, 1500); this.killTimer.unref();
    }
    return this.exited;
  }
}
