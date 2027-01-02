import { createHash } from 'node:crypto';
import { EventEmitter } from 'node:events';

const decoder = new TextDecoder('utf-8', { fatal: true });
export function acceptWebSocket(req, socket, head, config, extraHeaders = {}) {
  const key = req.headers['sec-websocket-key'];
  if (req.method !== 'GET' || req.headers.upgrade?.toLowerCase() !== 'websocket' || !req.headers.connection?.toLowerCase().split(/\s*,\s*/).includes('upgrade') || req.headers['sec-websocket-version'] !== '13' || typeof key !== 'string' || !/^[A-Za-z0-9+/]{22}==$/.test(key) || Buffer.from(key, 'base64').length !== 16) return null;
  const accept = createHash('sha1').update(key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
  const headers = [
    'HTTP/1.1 101 Switching Protocols',
    'Upgrade: websocket',
    'Connection: Upgrade',
    `Sec-WebSocket-Accept: ${accept}`,
    'X-MoRead-Book-Lookup: 1',
    'X-MoRead-Library-Lookup: 1',
    'X-MoRead-Resume: 1'
  ];
  for (const [name, value] of Object.entries(extraHeaders)) {
    if (typeof value === 'string' && /^[A-Za-z0-9-]+$/.test(name) && !/[\r\n]/.test(value)) {
      headers.push(`${name}: ${value}`);
    }
  }
  socket.write(headers.join('\r\n') + '\r\n\r\n');
  return new WebSocketConnection(socket, head, config);
}

export class WebSocketConnection extends EventEmitter {
  constructor(socket, head, config) {
    super(); this.socket = socket; this.max = config.maxFrameBytes; this.maxFragments = config.maxFragments; this.fragmentTimeoutMs = config.fragmentTimeoutMs; this.maxQueuedBytes = config.maxQueuedBytes; this.buffer = Buffer.alloc(0); this.fragments = []; this.fragmentOpcode = 0; this.fragmentBytes = 0; this.closing = false; this.paused = false; this.clientCloseCode = undefined; this.serverCloseCode = undefined;
    socket.on('data', data => this.consume(data));
    socket.once('end', () => { if (!this.closing) this.destroy(); });
    socket.on('error', err => { this.destroy(); if (this.listenerCount('error')) this.emit('error', err); });
    socket.once('close', () => { clearTimeout(this.closeTimer); this.stopActivity(); this.emit('close'); });
    const { heartbeatIntervalMs, idleTimeoutMs } = config;
    if (heartbeatIntervalMs > 0) {
      this.lastClientFrameAt = performance.now();
      let lastPingAt = -Infinity;
      let missedHeartbeats = 0;
      this.heartbeatTimer = setInterval(() => {
        if (this.lastClientFrameAt >= lastPingAt) missedHeartbeats = 0;
        else if (++missedHeartbeats >= 2) return this.close(1001, 'Heartbeat timeout');
        lastPingAt = performance.now();
        this.ping();
      }, heartbeatIntervalMs);
      this.heartbeatTimer.unref?.();
    }
    if (idleTimeoutMs > 0) {
      this.idleTimer = setTimeout(() => this.close(1000, 'Idle timeout'), idleTimeoutMs);
      this.idleTimer.unref?.();
    }
    if (head.length) queueMicrotask(() => this.consume(head));
  }
  frame(opcode, payload) {
    if (this.socket.destroyed) return;
    const n = payload.length; let h;
    if (n < 126) { h = Buffer.alloc(2); h[1] = n; }
    else if (n <= 65535) { h = Buffer.alloc(4); h[1] = 126; h.writeUInt16BE(n, 2); }
    else { h = Buffer.alloc(10); h[1] = 127; h.writeBigUInt64BE(BigInt(n), 2); }
    h[0] = 0x80 | opcode;
    const frame = Buffer.concat([h, payload]);
    if (opcode !== 8 && this.socket.writableLength + frame.length > this.maxQueuedBytes) { this.close(1013, 'Write buffer overloaded'); return false; }
    const ready = this.socket.write(frame);
    if (opcode < 8) this.idleTimer?.refresh();
    return ready;
  }
  sendText(s) { return !this.closing && this.frame(1, Buffer.from(s)); }
  onDrain(callback) { this.socket.once('drain', callback); }
  pause() { this.paused = true; this.socket.pause(); }
  resume() { if (this.closing) return; this.paused = false; this.socket.resume(); this.consume(Buffer.alloc(0)); }
  clearFragments() { clearTimeout(this.fragmentTimer); this.fragmentTimer = undefined; this.fragments = []; this.fragmentBytes = 0; this.fragmentOpcode = 0; }
  recordClientFrame(opcode) {
    if (this.heartbeatTimer) this.lastClientFrameAt = performance.now();
    if (opcode < 8) this.idleTimer?.refresh();
  }
  stopActivity() {
    this.closing = true;
    this.clearFragments();
    clearInterval(this.heartbeatTimer);
    clearTimeout(this.idleTimer);
    this.heartbeatTimer = undefined;
    this.idleTimer = undefined;
  }
  ping(payload = Buffer.alloc(0)) { if (!this.closing && payload.length <= 125) this.frame(9, payload); }
  sendClose(payload) {
    this.stopActivity();
    this.emit('closing');
    if (this.socket.destroyed) return;
    this.frame(8, payload);
    this.closeTimer = setTimeout(() => this.destroy(), 1500);
    this.closeTimer.unref?.();
    this.socket.end();
  }
  close(code = 1000, reason = '') {
    if (this.closing) return;
    if (this.serverCloseCode === undefined) this.serverCloseCode = code;
    let bytes = Buffer.from(reason); if (bytes.length > 123) bytes = Buffer.alloc(0);
    const p = Buffer.alloc(2 + bytes.length); p.writeUInt16BE(code); bytes.copy(p, 2); this.sendClose(p);
  }
  destroy() { clearTimeout(this.closeTimer); this.stopActivity(); this.socket.destroy(); }
  consume(data) {
    if (this.closing) return;
    this.buffer = Buffer.concat([this.buffer, data]);
    while (!this.closing && !this.paused && this.buffer.length >= 2) {
      const b = this.buffer, fin = !!(b[0] & 128), opcode = b[0] & 15, masked = !!(b[1] & 128); let n = b[1] & 127, pos = 2;
      if ((b[0] & 0x70) || !masked || ![0,1,2,8,9,10].includes(opcode)) return this.close(1002, 'Protocol error');
      if (n === 126) { if (b.length < 4) return; n = b.readUInt16BE(2); pos = 4; if (n < 126) return this.close(1002, 'Protocol error'); }
      else if (n === 127) { if (b.length < 10) return; const big = b.readBigUInt64BE(2); if (big >> 63n) return this.close(1002, 'Protocol error'); if (big > BigInt(this.max) || big > BigInt(Number.MAX_SAFE_INTEGER)) return this.close(1009, 'Message too large'); n = Number(big); pos = 10; if (n <= 65535) return this.close(1002, 'Protocol error'); }
      if (opcode >= 8 && (!fin || n > 125)) return this.close(1002, 'Protocol error');
      if (n > this.max || (opcode === 0 && this.fragmentBytes + n > this.max)) return this.close(1009, 'Message too large');
      if ((opcode === 0 && !this.fragmentOpcode) || ((opcode === 1 || opcode === 2) && this.fragmentOpcode)) return this.close(1002, 'Protocol error');
      if (b.length < pos + 4 + n) return;
      const mask = b.subarray(pos, pos + 4); pos += 4; const payload = Buffer.allocUnsafe(n); for (let i = 0; i < n; i++) payload[i] = b[pos + i] ^ mask[i % 4]; this.buffer = b.subarray(pos + n);
      if (opcode === 8) {
        if (n === 1) return this.close(1002, 'Protocol error');
        if (n >= 2) { const c = payload.readUInt16BE(); if (c < 1000 || c >= 5000 || [1004,1005,1006,1015].includes(c) || (c >= 1016 && c < 3000)) return this.close(1002, 'Protocol error'); try { decoder.decode(payload.subarray(2)); } catch { return this.close(1007, 'Invalid UTF-8'); } this.clientCloseCode = c; }
        else this.clientCloseCode = 1005;
        return this.sendClose(payload);
      }
      if (opcode === 9 || opcode === 10) {
        this.recordClientFrame(opcode);
        if (opcode === 9) this.frame(10, payload);
        continue;
      }
      if (opcode !== 0) { this.fragmentOpcode = opcode; this.fragments = []; this.fragmentBytes = 0; if (!fin) { this.fragmentTimer = setTimeout(() => this.close(1008, 'Fragment timeout'), this.fragmentTimeoutMs); this.fragmentTimer.unref(); } }
      if (this.fragments.length >= this.maxFragments) return this.close(1009, 'Too many fragments');
      this.fragments.push(payload); this.fragmentBytes += n;
      if (!fin) { this.recordClientFrame(opcode); continue; }
      const type = this.fragmentOpcode;
      let message = Buffer.concat(this.fragments, this.fragmentBytes);
      this.clearFragments();
      if (type === 1) {
        try { message = decoder.decode(message); } catch { return this.close(1007, 'Invalid UTF-8'); }
      }
      this.recordClientFrame(opcode);
      this.emit('message', message, type === 2);
    }
  }
}
