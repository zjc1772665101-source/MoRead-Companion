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
  constructor(ws, agent, config, logger = console, resumeOptions = null) {
    this.resumeHooks = resumeOptions ?? {};
    this.resumable = Boolean(resumeOptions?.enabled && config.detachGraceMs > 0);
    this.maxReplayEvents = config.maxReplayEvents ?? 512;
    this.maxReplayBytes = config.maxReplayBytes ?? 1_048_576;
    this.seq = 0;
    this.replayQueue = [];
    this.replayBytes = 0;
    this.evictedThroughSeq = 0;
    this.replayOverflow = false;
    this.detached = false;
    this.detachedAtSeq = 0;
    this.detachTimer = undefined;
    this.pendingReplay = [];
    this.bookWire = new BookWire(
      msg => this.sendPrivateText(JSON.stringify(msg)),
      () => this.revokeResumable()
    );
    this.ws = null;
    this.agent = agent;
    this.config = config;
    this.logger = logger;
    this.stdout = Buffer.alloc(0);
    this.stderr = '';
    this.stopping = false;
    this.childClosed = false;
    this.socketBlocked = false;
    this.stdinBlocked = false;
    this.child = spawn(agent.command, agent.args, { cwd: agent.cwd, env: childEnvironment(process.env, agent.env), shell: false, stdio: ['pipe', 'pipe', 'pipe'] });
    this.exited = new Promise(resolve => this.child.once('close', resolve));
    this.child.on('error', () => { this.ws?.close(1011, 'Agent unavailable'); this.stop(); });
    this.child.stdin.on('error', () => { this.ws?.close(1011, 'Agent unavailable'); this.stop(); });
    this.child.stdout.on('data', data => this.onStdout(data));
    this.child.stderr.setEncoding('utf8'); this.child.stderr.on('data', data => this.onStderr(data));
    this.child.stderr.on('end', () => { if (this.stderr && !this.discardStderrLine) this.logLine(this.stderr); this.stderr = ''; });
    this.child.once('close', () => {
      clearTimeout(this.killTimer);
      clearTimeout(this.detachTimer);
      this.detachTimer = undefined;
      this.childClosed = true;
      this.revokeResumable();
      if (!this.socketBlocked && this.ws) this.ws.close(1011, 'Agent exited');
    });
    this.bindSocket(ws);
  }
  revokeResumable() {
    if (!this.resumable && !this.replayQueue.length) return;
    this.resumable = false;
    this.clearReplay();
    clearTimeout(this.detachTimer);
    this.detachTimer = undefined;
    this.resumeHooks.onRevokeResume?.();
  }
  clearReplay() {
    this.replayQueue = [];
    this.replayBytes = 0;
    this.pendingReplay = [];
  }
  bindSocket(ws) {
    this.ws = ws;
    const onMessage = (message, binary) => {
      if (this.ws !== ws) return;
      if (binary) { ws.close(1003, 'Text required'); return; }
      this.onMessage(message);
    };
    const onClosing = () => this.handleSocketGone(ws);
    const onClose = () => this.handleSocketGone(ws);
    const onError = () => this.handleSocketGone(ws);
    this.wsListeners = { ws, onMessage, onClosing, onClose, onError };
    ws.on('message', onMessage);
    ws.on('closing', onClosing);
    ws.on('close', onClose);
    ws.on('error', onError);
  }
  unbindSocket() {
    const info = this.wsListeners;
    if (!info) return;
    this.wsListeners = undefined;
    if (this.onSocketDrain) {
      info.ws.socket?.removeListener('drain', this.onSocketDrain);
      this.onSocketDrain = undefined;
    }
    info.ws.removeListener('message', info.onMessage);
    info.ws.removeListener('closing', info.onClosing);
    info.ws.removeListener('close', info.onClose);
    info.ws.removeListener('error', info.onError);
  }
  handleSocketGone(ws) {
    if (this.ws !== ws || this.stopping) return;
    const manualClientClose = ws.clientCloseCode === 1000;
    const fatalServerClose = ws.serverCloseCode !== undefined && ws.serverCloseCode !== 1001;
    const canDetach = this.resumable && !this.bookWire.privateScope && !this.childClosed &&
      this.config.detachGraceMs > 0 && !manualClientClose && !fatalServerClose;
    if (!canDetach) {
      this.stop();
      return;
    }
    this.detachSocket();
  }
  detachSocket() {
    if (this.detached || this.stopping) return;
    this.unbindSocket();
    this.ws = null;
    this.detached = true;
    this.detachedAtSeq = this.seq;
    this.socketBlocked = false;
    this.pendingReplay = [];
    // Keep draining child stdout into the bounded replay buffer to avoid pipe deadlock.
    this.child.stdout.resume();
    clearTimeout(this.detachTimer);
    this.detachTimer = setTimeout(() => this.stop(), this.config.detachGraceMs);
    this.detachTimer.unref?.();
    this.resumeHooks.onDetach?.();
  }
  canReattach(lastSeq) {
    if (this.stopping || this.childClosed) return { ok: false, reason: 'expired' };
    if (this.replayOverflow) return { ok: false, reason: 'overflow' };
    if (!this.resumable || this.bookWire.privateScope) return { ok: false, reason: 'expired' };
    if (!Number.isSafeInteger(lastSeq) || lastSeq < 0 || lastSeq > this.seq) return { ok: false, reason: 'expired' };
    if (lastSeq < this.evictedThroughSeq) return { ok: false, reason: 'overflow' };
    return { ok: true, replayFrom: lastSeq + 1 };
  }
  attachSocket(newWs, lastSeq) {
    const check = this.canReattach(lastSeq);
    if (!check.ok) return check;
    clearTimeout(this.detachTimer);
    this.detachTimer = undefined;
    const oldWs = this.ws;
    this.unbindSocket();
    this.ws = null;
    if (oldWs && oldWs !== newWs) {
      oldWs.destroy();
    }
    const missed = this.replayQueue.filter(entry => entry.seq > lastSeq).map(entry => entry.text);
    this.detached = false;
    this.detachedAtSeq = 0;
    this.socketBlocked = false;
    this.pendingReplay = missed;
    this.bindSocket(newWs);
    this.flushPendingReplay();
    if (!this.socketBlocked && !this.stopping) {
      this.onStdout(Buffer.alloc(0));
      if (!this.socketBlocked && !this.stopping) {
        if (this.childClosed) newWs.close(1011, 'Agent exited');
        else {
          this.child.stdout.resume();
          if (!this.stdinBlocked) newWs.resume();
        }
      }
    }
    this.resumeHooks.onAttach?.();
    return check;
  }
  flushPendingReplay() {
    while (this.pendingReplay.length && !this.socketBlocked && !this.stopping && this.ws) {
      const next = this.pendingReplay.shift();
      this.sendText(next);
    }
  }
  sendPrivateText(text) {
    if (!this.ws || this.ws.closing || this.stopping) return;
    this.sendText(text);
  }
  emitFrame(text) {
    if (this.stopping) return;
    if (!this.resumable || this.bookWire.privateScope) {
      this.sendPrivateText(text);
      return;
    }
    const seq = ++this.seq;
    const bytes = Buffer.byteLength(text, 'utf8');
    if (this.detached) {
      if (bytes > this.maxReplayBytes) {
        this.replayOverflow = true;
        this.stop();
        return;
      }
      while (this.replayQueue.length > 0 &&
        (this.replayQueue.length >= this.maxReplayEvents || this.replayBytes + bytes > this.maxReplayBytes)) {
        // Never silently drop events produced while detached; only evict pre-detach history.
        if (this.replayQueue[0].seq > this.detachedAtSeq) {
          this.replayOverflow = true;
          this.stop();
          return;
        }
        const dropped = this.replayQueue.shift();
        this.replayBytes -= dropped.bytes;
        this.evictedThroughSeq = dropped.seq;
      }
      this.replayQueue.push({ seq, text, bytes });
      this.replayBytes += bytes;
      return;
    }
    if (bytes > this.maxReplayBytes) {
      this.clearReplay();
      this.evictedThroughSeq = seq;
    } else {
      this.replayQueue.push({ seq, text, bytes });
      this.replayBytes += bytes;
      while (this.replayQueue.length > this.maxReplayEvents || this.replayBytes > this.maxReplayBytes) {
        const dropped = this.replayQueue.shift();
        this.replayBytes -= dropped.bytes;
        this.evictedThroughSeq = dropped.seq;
      }
    }
    if (this.pendingReplay.length || this.socketBlocked) {
      this.pendingReplay.push(text);
      return;
    }
    this.sendText(text);
  }
  sendText(text) {
    const ws = this.ws;
    if (!ws || ws.sendText(text) || ws.closing || this.stopping) return;
    this.socketBlocked = true;
    ws.pause();
    this.child.stdout.pause();
    this.onSocketDrain = () => {
      this.onSocketDrain = undefined;
      if (this.stopping || this.ws !== ws) return;
      this.socketBlocked = false;
      this.flushPendingReplay();
      if (!this.socketBlocked && !this.stopping) {
        this.onStdout(Buffer.alloc(0));
      }
      if (!this.socketBlocked && !this.stopping && this.ws === ws) {
        if (this.childClosed) { ws.close(1011, 'Agent exited'); return; }
        this.child.stdout.resume();
        if (!this.stdinBlocked) ws.resume();
      }
    };
    ws.onDrain(this.onSocketDrain);
  }
  replyError(id, code, message) { this.emitFrame(JSON.stringify({ jsonrpc: '2.0', id: id ?? null, error: { code, message } })); }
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
    this.bookWire.enrollSession(msg);
    if (this.child.stdin.writable) {
      const line = Buffer.from(JSON.stringify(msg) + '\n');
      if (this.child.stdin.writableLength + line.length > this.config.maxQueuedBytes) { this.ws?.close(1013, 'Agent input overloaded'); return; }
      if (!this.child.stdin.write(line)) {
        this.stdinBlocked = true; this.ws?.pause();
        this.onStdinDrain = () => { this.onStdinDrain = undefined; this.stdinBlocked = false; if (!this.stopping && !this.socketBlocked) this.ws?.resume(); };
        this.child.stdin.once('drain', this.onStdinDrain);
      }
    }
  }
  onStdout(data) {
    this.stdout = Buffer.concat([this.stdout, data]);
    while ((this.detached || !this.socketBlocked) && !this.stopping) {
      const i = this.stdout.indexOf(10);
      if (i < 0) { if (this.stdout.length > this.config.maxFrameBytes) { this.ws?.close(1009, 'Agent message too large'); this.stop(); } return; }
      if (i > this.config.maxFrameBytes) { this.ws?.close(1009, 'Agent message too large'); this.stop(); return; }
      let line = this.stdout.subarray(0, i); this.stdout = this.stdout.subarray(i + 1); if (line.at(-1) === 13) line = line.subarray(0, -1);
      if (line.length && line.toString('utf8').trim()) {
        const text = line.toString('utf8');
        let frame; try { frame = JSON.parse(text); } catch {}
        if (!this.bookWire.privateScope && !frame) this.emitFrame(text);
        else if (frame && typeof frame === 'object' && this.bookWire.allowAgent(frame)) {
          this.emitFrame(this.bookWire.privateScope ? JSON.stringify(this.bookWire.publicFrame(frame)) : text);
        }
      }
    }
  }
  logLine(line) {
    if (this.bookWire.privateScope) return;
    let safe = line.replace(/Bearer\s+\S+/gi, 'Bearer [REDACTED]');
    for (const token of this.config.authTokens) safe = safe.split(token).join('[REDACTED]');
    this.logger.warn(`[agent ${this.agent.id}] ${safe.slice(0, 512)}`);
  }
  onStderr(data) {
    if (this.bookWire.privateScope) { this.stderr = ''; return; }
    const parts = data.split('\n');
    for (let i = 0; i < parts.length; i++) {
      if (!this.discardStderrLine) {
        this.stderr += parts[i];
        if (this.stderr.length > 8192) { this.stderr = ''; this.discardStderrLine = true; this.logger.warn(`[agent ${this.agent.id}] [oversized stderr line omitted]`); }
      }
      if (i < parts.length - 1) { if (!this.discardStderrLine) this.logLine(this.stderr); this.stderr = ''; this.discardStderrLine = false; }
    }
  }
  stop() {
    if (this.stopping) return this.exited;
    this.stopping = true;
    clearTimeout(this.detachTimer);
    this.detachTimer = undefined;
    this.revokeResumable();
    this.bookWire.close();
    this.unbindSocket();
    this.ws = null;
    if (this.onStdinDrain) {
      this.child.stdin.removeListener('drain', this.onStdinDrain);
      this.onStdinDrain = undefined;
    }
    this.child.stdin.end();
    if (this.child.exitCode === null && this.child.signalCode === null) {
      try { this.child.kill('SIGTERM'); } catch {}
      this.killTimer = setTimeout(() => { try { this.child.kill('SIGKILL'); } catch {} }, 1500); this.killTimer.unref();
    }
    return this.exited;
  }
}
