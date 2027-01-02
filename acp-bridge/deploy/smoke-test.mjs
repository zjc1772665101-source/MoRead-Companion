import http from 'node:http';
import https from 'node:https';
import { createHash, randomBytes } from 'node:crypto';
import { pathToFileURL } from 'node:url';

function frame(opcode, data = Buffer.alloc(0)) {
  const payload = Buffer.from(data), n = payload.length, extra = n < 126 ? 0 : n <= 65535 ? 2 : 8;
  const header = Buffer.alloc(6 + extra); header[0] = 0x80 | opcode; header[1] = 0x80 | (extra === 0 ? n : extra === 2 ? 126 : 127);
  if (extra === 2) header.writeUInt16BE(n, 2); if (extra === 8) header.writeBigUInt64BE(BigInt(n), 2);
  const mask = randomBytes(4); mask.copy(header, 2 + extra); const body = Buffer.from(payload);
  for (let i = 0; i < n; i++) body[i] ^= mask[i % 4];
  return Buffer.concat([header, body]);
}

function openSocket(base, token, agent, signal) {
  return new Promise((resolve, reject) => {
    const url = new URL('/v1/acp', base); url.searchParams.set('agent', agent);
    const key = randomBytes(16).toString('base64');
    const request = (url.protocol === 'https:' ? https : http).request(url, { signal, headers: { Connection: 'Upgrade', Upgrade: 'websocket', 'Sec-WebSocket-Version': '13', 'Sec-WebSocket-Key': key, Authorization: `Bearer ${token}` } });
    request.on('error', reject);
    request.on('response', res => { res.resume(); reject(new Error(`WebSocket 握手失败 (HTTP ${res.statusCode})`)); });
    request.on('upgrade', (res, socket, head) => {
      const expected = createHash('sha1').update(key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
      if (res.headers['sec-websocket-accept'] !== expected || String(res.headers.upgrade).toLowerCase() !== 'websocket') { socket.destroy(); reject(new Error('WebSocket 握手校验失败')); return; }
      const bookLookupV1 = String(res.headers['x-moread-book-lookup'] ?? '') === '1';
      const libraryLookupV1 = String(res.headers['x-moread-library-lookup'] ?? '') === '1';
      const resumeV1 = String(res.headers['x-moread-resume'] ?? '') === '1';
      let buffer = Buffer.alloc(0), fragments = [], fragmentBytes = 0, fragmented = false, closed = false; const pending = new Map();
      const fail = err => { if (closed) return; closed = true; for (const p of pending.values()) p.reject(err); pending.clear(); socket.destroy(); };
      socket.on('error', () => fail(new Error('WebSocket 连接错误'))); socket.on('close', () => fail(new Error('WebSocket 已关闭')));
      const onAbort = () => fail(new Error('冒烟测试超时')); signal.addEventListener('abort', onAbort, { once: true }); socket.once('close', () => signal.removeEventListener('abort', onAbort));
      const consume = data => {
        buffer = Buffer.concat([buffer, data]);
        while (buffer.length >= 2) {
          const first = buffer[0], opcode = first & 15, fin = !!(first & 128); let len = buffer[1] & 127, pos = 2;
          if ((first & 0x70) || (buffer[1] & 128)) return fail(new Error('无效 WebSocket 帧'));
          if (len === 126) { if (buffer.length < 4) return; len = buffer.readUInt16BE(2); pos = 4; }
          else if (len === 127) { if (buffer.length < 10) return; const wide = buffer.readBigUInt64BE(2); if (wide > 8n * 1024n * 1024n) return fail(new Error('WebSocket 消息过大')); len = Number(wide); pos = 10; }
          if (len > 8 * 1024 * 1024 || fragmentBytes + len > 8 * 1024 * 1024) return fail(new Error('WebSocket 消息过大'));
          if (buffer.length < pos + len) return;
          const payload = buffer.subarray(pos, pos + len); buffer = buffer.subarray(pos + len);
          if (opcode >= 8 && (!fin || len > 125)) return fail(new Error('无效 WebSocket 控制帧'));
          if (opcode === 9) { socket.write(frame(10, payload)); continue; }
          if (opcode === 10) continue;
          if (opcode === 8) { socket.write(frame(8, payload)); return fail(new Error('WebSocket 已关闭')); }
          if ((opcode !== 1 && opcode !== 0) || (opcode === 0 && !fragmented) || (opcode === 1 && fragmented)) return fail(new Error('无效 WebSocket 消息'));
          fragments.push(payload); fragmentBytes += len; fragmented = !fin;
          if (!fin) continue;
          let message; try { message = JSON.parse(Buffer.concat(fragments).toString('utf8')); } catch { return fail(new Error('无效 JSON-RPC 响应')); }
          fragments = []; fragmentBytes = 0;
          const entry = pending.get(message.id); if (entry && message.jsonrpc === '2.0' && !message.method) { pending.delete(message.id); entry.resolve(message); }
        }
      };
      socket.on('data', consume); if (head.length) consume(head);
      resolve({ bookLookupV1, libraryLookupV1, resumeV1, call(id, method, params) { return new Promise((resCall, rejCall) => { if (closed) return rejCall(new Error('WebSocket 已关闭')); pending.set(id, { resolve: resCall, reject: rejCall }); socket.write(frame(1, JSON.stringify({ jsonrpc: '2.0', id, method, params }))); }); }, close() { if (!closed) { socket.end(frame(8, Buffer.from([3, 232]))); } } });
    }); request.end();
  });
}

export async function runSmokeTest({ url, token, agent, timeoutMs = 10000 }) {
  const base = new URL(url); if (!['http:', 'https:', 'ws:', 'wss:'].includes(base.protocol) || base.username || base.password || base.search || base.hash || (base.pathname !== '/' && base.pathname !== '')) throw new Error('URL 必须是无凭据、路径或查询参数的服务地址');
  if (base.protocol === 'ws:') base.protocol = 'http:'; if (base.protocol === 'wss:') base.protocol = 'https:';
  if (base.protocol === 'http:' && !['127.0.0.1', 'localhost', '[::1]'].includes(base.hostname)) throw new Error('非本地地址必须使用 HTTPS');
  if (typeof token !== 'string' || !token || /\s/.test(token)) throw new Error('需要有效的 Bearer Token');
  if (!Number.isInteger(timeoutMs) || timeoutMs < 1 || timeoutMs > 2147483647) throw new Error('无效超时');
  const controller = new AbortController(), timer = setTimeout(() => controller.abort(), timeoutMs); let ws;
  try {
    const get = (route, headers = {}) => fetch(new URL(route, base), { headers, redirect: 'error', signal: controller.signal });
    const health = await get('/healthz'); if (health.status !== 200) throw new Error(`healthz 返回 HTTP ${health.status}`); await health.body?.cancel();
    const anonymous = await get('/v1/agents'); if (anonymous.status !== 401) throw new Error(`未认证请求返回 HTTP ${anonymous.status}`); await anonymous.body?.cancel();
    const response = await get('/v1/agents', { Authorization: `Bearer ${token}` }); if (response.status !== 200) throw new Error(`Agent 列表返回 HTTP ${response.status}`);
    const list = await response.json(); if (!Array.isArray(list.agents) || !list.agents.length) throw new Error('Agent 列表为空或无效');
    const forbidden = ['command', 'args', 'cwd', 'env', 'mcpServers'];
    for (const item of list.agents) if (!item || typeof item.id !== 'string' || forbidden.some(k => Object.hasOwn(item, k))) throw new Error('Agent 列表包含无效或敏感字段');
    const selected = agent ?? list.agents[0].id; if (!list.agents.some(a => a.id === selected)) throw new Error('指定的 Agent 不在列表中');
    ws = await openSocket(base, token, selected, controller.signal);
    const init = await ws.call(1, 'initialize', { protocolVersion: 1, clientCapabilities: {}, clientInfo: { name: 'acp-bridge-smoke', version: '1.0.0' } });
    if (init.error || !init.result || typeof init.result !== 'object' || init.result.protocolVersion !== 1) throw new Error('initialize 失败或协议版本无效');
    const session = await ws.call(2, 'session/new', {});
    if (session.error) {
      if (session.error.code === -32000 || /Authentication required/i.test(String(session.error.message))) return { status: 'auth_required', agent: selected, health: 'ok', authorization: 'ok', initialize: 'ok', bookLookupV1: ws.bookLookupV1, libraryLookupV1: ws.libraryLookupV1, resumeV1: ws.resumeV1, login: '请以服务用户运行 agy acp --app-data-dir <prefix>/agy-data --login' };
      throw new Error(`session/new 失败 (code ${Number.isInteger(session.error.code) ? session.error.code : 'unknown'})`);
    }
    if (!session.result || typeof session.result !== 'object' || typeof session.result.sessionId !== 'string' || !session.result.sessionId) throw new Error('session/new 响应无效');
    const capabilities = init.result.agentCapabilities ?? init.result.agent_capabilities ?? {};
    const listCapability = capabilities.sessionCapabilities?.list ?? capabilities.session_capabilities?.list;
    let sessionList = 'not_advertised';
    if (listCapability !== undefined && listCapability !== false && listCapability !== null) { const result = await ws.call(3, 'session/list', {}); if (result.error || !result.result) throw new Error('session/list 失败'); sessionList = 'ok'; }
    return { status: 'ok', agent: selected, health: 'ok', authorization: 'ok', initialize: 'ok', bookLookupV1: ws.bookLookupV1, libraryLookupV1: ws.libraryLookupV1, resumeV1: ws.resumeV1, session: 'ok', sessionList };
  } finally { ws?.close(); clearTimeout(timer); }
}

async function main() {
  const args = process.argv.slice(2), options = { token: process.env.ACP_BRIDGE_TOKEN }; let requireSession = false;
  for (let i = 0; i < args.length; i++) { const key = args[i]; if (key === '--require-session') { requireSession = true; continue; } if (!['--url', '--token', '--agent', '--timeout'].includes(key) || !args[i + 1]) throw new Error('用法: --url <地址> [--token <令牌>] [--agent <名称>] [--timeout <毫秒>] [--require-session]'); const value = args[++i]; options[{ '--url': 'url', '--token': 'token', '--agent': 'agent', '--timeout': 'timeoutMs' }[key]] = key === '--timeout' ? Number(value) : value; }
  const result = await runSmokeTest(options);
  const clean = value => {
    if (typeof value === 'string') return value.split(options.token).join('[REDACTED]');
    if (value === null || typeof value !== 'object') return value;
    return Object.fromEntries(Object.entries(value).map(([key, item]) => [key.split(options.token).join('[REDACTED]'), clean(item)]));
  };
  console.log(JSON.stringify(clean(result), null, 2)); if (requireSession && result.status === 'auth_required') process.exitCode = 1;
}
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) main().catch(() => { console.error('冒烟测试失败：请检查地址、令牌、TLS、服务日志和超时设置。'); process.exitCode = 1; });
