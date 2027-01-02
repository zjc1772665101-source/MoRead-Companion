import { test, before, after } from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { execFile } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { EventEmitter } from 'node:events';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';
import path from 'node:path';
import { createBridgeServer, hasBridgeCapacity } from '../src/server.mjs';
import { loadConfig, validateConfig } from '../src/config.mjs';
import { WebSocketConnection } from '../src/ws-server.mjs';
import { AcpProcessBridge, childEnvironment } from '../src/acp-process.mjs';
import { runSmokeTest } from '../deploy/smoke-test.mjs';

const dir = path.dirname(fileURLToPath(import.meta.url));
const config = { port: 0, authTokens: ['secret-token'], maxConnections: 2, agents: [{ id: 'mock', name: 'Mock', description: 'mock agent', tags: ['test'], command: process.execPath, args: [path.join(dir, 'mock-acp-agent.mjs')], cwd: dir, env: { PRIVATE: 'hidden' }, mcpServers: [{ name: 'approved', command: 'safe', args: [] }] }] };
let server, base;
before(async () => { server = createBridgeServer(config); await new Promise(resolve => server.listen(0, '127.0.0.1', resolve)); base = `http://127.0.0.1:${server.address().port}`; });
after(async () => server.shutdown());

function frame(data, opcode = 1, fin = true, masked = true) {
  const p = Buffer.isBuffer(data) ? data : Buffer.from(data); const n = p.length; const extra = n < 126 ? 0 : n <= 65535 ? 2 : 8; const h = Buffer.alloc(2 + extra + (masked ? 4 : 0)); h[0] = (fin ? 128 : 0) | opcode; h[1] = (masked ? 128 : 0) | (extra === 0 ? n : extra === 2 ? 126 : 127); if (extra === 2) h.writeUInt16BE(n, 2); if (extra === 8) h.writeBigUInt64BE(BigInt(n), 2); const body = Buffer.from(p); if (masked) { const mask = randomBytes(4); mask.copy(h, 2 + extra); for (let i = 0; i < n; i++) body[i] ^= mask[i % 4]; } return Buffer.concat([h, body]);
}
function connect(query = '?agent=mock', authorization = 'Bearer secret-token', address = base, extraHeaders = {}) {
  return new Promise((resolve, reject) => {
    const headers = { Connection: 'Upgrade', Upgrade: 'websocket', 'Sec-WebSocket-Key': randomBytes(16).toString('base64'), 'Sec-WebSocket-Version': '13', ...extraHeaders }; if (authorization !== null) headers.Authorization = authorization;
    const req = http.request(address + '/v1/acp' + query, { headers });
    req.on('response', res => { res.resume(); resolve({ status: res.statusCode, headers: res.headers }); });
    req.on('error', reject);
    req.on('upgrade', (res, socket, head) => {
      let buffer = Buffer.alloc(0); const queue = [], pending = [];
      const consume = data => { buffer = Buffer.concat([buffer, data]); while (buffer.length >= 2) { let n = buffer[1] & 127, pos = 2; if (n === 126) { if (buffer.length < 4) return; n = buffer.readUInt16BE(2); pos = 4; } else if (n === 127) { if (buffer.length < 10) return; n = Number(buffer.readBigUInt64BE(2)); pos = 10; } if (buffer.length < pos + n) return; const item = { opcode: buffer[0] & 15, payload: buffer.subarray(pos, pos + n) }; buffer = buffer.subarray(pos + n); const next = pending.shift(); if (next) next.resolve(item); else queue.push(item); } };
      socket.on('data', consume); if (head.length) consume(head);
      socket.on('error', () => socket.destroy());
      const closed = new Promise(resolveClose => socket.once('close', () => {
        for (const { reject: rejectNext } of pending.splice(0)) rejectNext(new Error('WebSocket closed'));
        resolveClose();
      }));
      const client = { status: res.statusCode, headers: res.headers, socket, closed, send: x => socket.write(frame(JSON.stringify(x))),
        next() {
          if (queue.length) return Promise.resolve(queue.shift());
          if (socket.destroyed) return Promise.reject(new Error('WebSocket closed'));
          return new Promise((resolveNext, rejectNext) => pending.push({ resolve: resolveNext, reject: rejectNext }));
        },
        async json() {
          let reply = await this.next();
          while (reply.opcode === 9) {
            socket.write(frame(reply.payload, 10));
            reply = await this.next();
          }
          assert.equal(reply.opcode, 1);
          return JSON.parse(reply.payload.toString());
        },
        close() { socket.end(frame(Buffer.from([3, 232]), 8)); }
      };
      resolve(client);
    }); req.end();
  });
}

test('health and authentication, including query token rejection', async () => {
  assert.deepEqual(await (await fetch(base + '/healthz')).json(), { ok: true, bridgeVersion: 1 });
  for (const authorization of [null, 'Bearer wrong']) {
    const headers = authorization ? { Authorization: authorization } : {};
    for (const suffix of ['', '?token=secret-token']) assert.equal((await fetch(base + '/v1/agents' + suffix, { headers })).status, 401);
    for (const suffix of ['?agent=mock', '?agent=mock&token=secret-token']) assert.equal((await connect(suffix, authorization)).status, 401);
  }
});
test('agent list exposes public fields only and validates id', async () => {
  const res = await fetch(base + '/v1/agents', { headers: { Authorization: 'Bearer secret-token' } }); assert.deepEqual(await res.json(), { bridgeVersion: 1, agents: [{ id: 'mock', name: 'Mock', description: 'mock agent', tags: ['test'] }] });
  assert.equal((await connect('')).status, 400); assert.equal((await connect('?agent=../bad')).status, 400); assert.equal((await connect('?agent=unknown')).status, 404);
});
test('ACP conversations, policy, large frames, fragmentation and cleanup', async () => {
  const ws = await connect(); assert.equal(ws.status, 101);
  const call = async (id, method, params = {}) => { ws.send({ jsonrpc: '2.0', id, method, params }); return ws.json(); };
  let r = await call(1, 'initialize'); const pid = r.result.pid; assert.equal(r.result.method, 'initialize');
  r = await call(2, 'session/new'); assert.equal(r.result.params.cwd, dir); assert.deepEqual(r.result.params.mcpServers, config.agents[0].mcpServers);
  r = await call(3, 'session/new', { cwd: path.join(dir, '..') }); assert.equal(r.error.code, -32602);
  r = await call(4, 'session/new', { mcpServers: [{ command: 'bad' }] }); assert.equal(r.error.code, -32602);
  r = await call(40, 'session/load', { mcpServers: 'bad' }); assert.equal(r.error.code, -32602);
  r = await call(41, 'session/resume', { mcpServers: [] }); assert.deepEqual(r.result.params.mcpServers, []);
  ws.socket.write(frame('{')); assert.equal((await ws.json()).error.code, -32700);
  ws.socket.write(frame('[]')); assert.equal((await ws.json()).error.code, -32600);
  r = await call(5, 'session/list'); assert.equal(r.result.method, 'session/list');
  ws.send({ jsonrpc: '2.0', id: 6, method: 'session/load', params: { sessionId: 's1' } }); assert.equal((await ws.json()).params.update.content.text, 'history'); assert.equal((await ws.json()).result.params.cwd, dir);
  assert.equal((await call(7, 'session/resume')).result.params.cwd, dir);
  ws.send({ jsonrpc: '2.0', id: 8, method: 'session/prompt', params: {} });
  assert.equal((await ws.json()).params.update.sessionUpdate, 'agent_thought_chunk'); assert.equal((await ws.json()).params.update.sessionUpdate, 'tool_call'); assert.equal((await ws.json()).method, 'session/request_permission');
  ws.send({ jsonrpc: '2.0', id: 900, result: { outcome: { outcome: 'selected', optionId: 'allow' } } });
  for (const type of ['tool_call_update', 'agent_message_chunk', 'config_option_update']) assert.equal((await ws.json()).params.update.sessionUpdate, type);
  assert.equal((await ws.json()).result.stopReason, 'end_turn');
  ws.send({ jsonrpc: '2.0', method: 'session/cancel', params: {} }); assert.equal((await ws.json()).method, 'mock/cancelled');
  const large = '中文'.repeat(15000); const text = Buffer.from(JSON.stringify({ jsonrpc: '2.0', id: 9, method: 'echo', params: { large } })); const middle = Math.floor(text.length / 2); ws.socket.write(Buffer.concat([frame(text.subarray(0, middle), 1, false), frame(text.subarray(middle), 0, true)])); assert.equal((await ws.json()).result.params.large, large);
  ws.close(); await new Promise(resolve => ws.socket.once('close', resolve));
  const deadline = Date.now() + 4000; let alive = true; while (Date.now() < deadline) { try { process.kill(pid, 0); } catch { alive = false; break; } await new Promise(resolve => setTimeout(resolve, 50)); } assert.equal(alive, false, 'child must exit');
});
test('connection limit and invalid unmasked frame', async () => {
  const { instance, address } = await localServer();
  try {
    const a = await connect('?agent=mock', 'Bearer secret-token', address);
    const b = await connect('?agent=mock', 'Bearer secret-token', address);
    assert.equal((await connect('?agent=mock', 'Bearer secret-token', address)).status, 503);
    a.socket.write(frame('bad', 1, true, false));
    const close = await a.next();
    assert.equal(close.opcode, 8);
    assert.equal(close.payload.readUInt16BE(), 1002);
    a.socket.destroy();
    b.close();
    await Promise.all([a.closed, b.closed]);
  } finally { await instance.shutdown(); }
});
test('ping and invalid UTF-8', async () => {
  const ws = await connect(); ws.socket.write(frame('hello', 9)); const pong = await ws.next(); assert.equal(pong.opcode, 10); assert.equal(pong.payload.toString(), 'hello');
  ws.socket.write(frame(Buffer.from([0xc3, 0x28]))); const close = await ws.next(); assert.equal(close.opcode, 8); assert.equal(close.payload.readUInt16BE(), 1007); ws.socket.destroy();
});
test('a socket draining or a child still exiting each holds admission capacity', () => {
  const sockets = new Set(['connected']); const children = new Set(['worker']);
  assert.equal(hasBridgeCapacity(sockets, children, 1), false);
  sockets.clear(); assert.equal(hasBridgeCapacity(sockets, children, 1), false);
  sockets.add('draining'); children.clear(); assert.equal(hasBridgeCapacity(sockets, children, 1), false);
  sockets.clear(); assert.equal(hasBridgeCapacity(sockets, children, 1), true);
});
test('child environment keeps agent configuration but excludes bridge bearer', () => {
  assert.deepEqual(childEnvironment({ ACP_BRIDGE_TOKEN: 'synthetic', LANGUAGE: 'en' },
    { acp_bridge_token: 'placeholder', AGENT_MODE: 'test' }), { LANGUAGE:'en', AGENT_MODE:'test' });
});
test('example config loads', async () => { const c = await loadConfig(path.join(dir, '../config.example.json'), {}); assert.deepEqual([...c.agents.keys()], ['agy', 'codebuddy', 'custom']); });

test('boolean config option passes through and updates', async () => {
  const ws = await connect();
  try {
    ws.send({ jsonrpc: '2.0', id: 1, method: 'session/new', params: {} });
    const option = (await ws.json()).result.configOptions[0];
    assert.equal(option.type, 'boolean'); assert.equal(option.currentValue, false); assert.equal('options' in option, false);
    ws.send({ jsonrpc: '2.0', id: 2, method: 'session/set_config_option', params: { sessionId: 's1', configId: 'multitask', value: true } });
    assert.equal((await ws.json()).result.configOptions[0].currentValue, true);
  } finally { ws.close(); await new Promise(resolve => ws.socket.once('close', resolve)); }
});

test('zero-credit smoke test verifies a live bridge and handles missing login', async () => {
  const result = await runSmokeTest({ url: base, token: 'secret-token', agent: 'mock' });
  assert.equal(result.status, 'ok'); assert.equal(result.sessionList, 'ok');
  assert.equal(result.bookLookupV1, true);
  assert.equal(result.libraryLookupV1, true);
  assert.equal(result.resumeV1, true);
  const { instance, address } = await localServer({ agents: [{ ...config.agents[0], env: { MOCK_AUTH_REQUIRED: '1' } }] });
  try {
    const missing = await runSmokeTest({ url: address, token: 'secret-token' });
    assert.equal(missing.status, 'auth_required'); assert.equal(missing.agent, 'mock');
    assert.equal(missing.bookLookupV1, true);
    assert.equal(missing.libraryLookupV1, true);
    assert.equal(missing.resumeV1, true);
    assert.equal(JSON.stringify(missing).includes('secret-token'), false);
  } finally { await instance.shutdown(); }
});

test('smoke test CLI preserves the boolean book lookup capability', async () => {
  const { stdout } = await promisify(execFile)(process.execPath, [path.join(dir, '../deploy/smoke-test.mjs'), '--url', base, '--agent', 'mock', '--token', 'secret-token'], { timeout: 5000 });
  const result = JSON.parse(stdout);
  assert.equal(result.status, 'ok');
  assert.equal(result.bookLookupV1, true);
  assert.equal(result.libraryLookupV1, true);
  assert.equal(result.resumeV1, true);
});

test('smoke test handles a 64-bit WebSocket frame length', async () => {
  const { instance, address } = await localServer({ agents: [{ ...config.agents[0], env: { MOCK_LARGE_INITIALIZE: '1' } }] });
  try { assert.equal((await runSmokeTest({ url: address, token: 'secret-token' })).status, 'ok'); }
  finally { await instance.shutdown(); }
});

async function localServer(overrides = {}) {
  const instance = createBridgeServer({ ...config, ...overrides });
  await new Promise(resolve => instance.listen(0, '127.0.0.1', resolve));
  return { instance, address: `http://127.0.0.1:${instance.address().port}` };
}
async function assertChildExited(pid) {
  const deadline = Date.now() + 4000;
  while (Date.now() < deadline) {
    try { process.kill(pid, 0); } catch { return; }
    await new Promise(resolve => setTimeout(resolve, 50));
  }
  assert.fail('child must exit');
}

test('heartbeats accept Pong and other client frames, then close and reap the agent on client silence', async () => {
  const { instance, address } = await localServer({ heartbeatIntervalMs: 200, idleTimeoutMs: 0 });
  try {
    const ws = await connect('?agent=mock', 'Bearer secret-token', address);
    ws.socket.setTimeout(2500, () => ws.socket.destroy());
    assert.equal(ws.status, 101);
    ws.send({ jsonrpc: '2.0', id: 1, method: 'initialize' });
    const pid = (await ws.json()).result.pid;

    for (let i = 0; i < 3; i++) {
      const ping = await ws.next();
      assert.equal(ping.opcode, 9);
      ws.socket.write(frame(ping.payload, 10));
    }
    for (let i = 0; i < 3; i++) {
      assert.equal((await ws.next()).opcode, 9);
      ws.socket.write(frame('client ping', 9));
      const pong = await ws.next();
      assert.equal(pong.opcode, 10);
      assert.equal(pong.payload.toString(), 'client ping');
    }
    for (let i = 0; i < 2; i++) assert.equal((await ws.next()).opcode, 9);
    const close = await ws.next();
    assert.equal(close.opcode, 8);
    assert.equal(close.payload.readUInt16BE(), 1001);
    await ws.closed;
    await assertChildExited(pid);
  } finally { await instance.shutdown(); }
});

test('idle timeout tracks traffic in both directions and reaps the agent despite Ping/Pong', async () => {
  const { instance, address } = await localServer({ heartbeatIntervalMs: 0, idleTimeoutMs: 800 });
  let keepalive;
  try {
    const ws = await connect('?agent=mock', 'Bearer secret-token', address);
    ws.socket.setTimeout(2500, () => ws.socket.destroy());
    assert.equal(ws.status, 101);
    ws.send({ jsonrpc: '2.0', id: 1, method: 'initialize' });
    const pid = (await ws.json()).result.pid;
    ws.send({ jsonrpc: '2.0', id: 2, method: 'mock/delayedReply', params: { delayMs: 500 } });
    assert.equal((await ws.json()).id, 2);

    const checkPong = async () => {
      ws.socket.write(frame('idle check', 9));
      const pong = await ws.next();
      assert.equal(pong.opcode, 10);
      assert.equal(pong.payload.toString(), 'idle check');
    };
    // Each check is past the deadline from the preceding activity if the latest data frame was ignored.
    await delay(500);
    await checkPong();
    ws.socket.write(frame('{', 1, false));
    await delay(500);
    await checkPong();
    ws.socket.write(frame('', 0, false));
    await delay(500);
    await checkPong();

    keepalive = setInterval(() => {
      if (!ws.socket.destroyed) ws.socket.write(Buffer.concat([frame('', 10), frame('', 9)]));
    }, 100);
    keepalive.unref?.();
    let close = await ws.next();
    for (let i = 0; i < 8 && close.opcode === 10; i++) close = await ws.next();
    assert.equal(close.opcode, 8);
    assert.equal(close.payload.readUInt16BE(), 1000);
    assert.equal(close.payload.subarray(2).toString(), 'Idle timeout');
    await ws.closed;
    await assertChildExited(pid);
  } finally { clearInterval(keepalive); await instance.shutdown(); }
});

test('fragment count and timeout close unfinished messages', async () => {
  const { instance, address } = await localServer({ maxFragments: 3, fragmentTimeoutMs: 100 });
  try {
    const a = await connect('?agent=mock', 'Bearer secret-token', address);
    a.socket.write(Buffer.concat([frame('', 1, false), frame('', 0, false), frame('', 0, false), frame('', 0, false)]));
    let close = await a.next(); assert.equal(close.opcode, 8); assert.equal(close.payload.readUInt16BE(), 1009); a.socket.destroy();
    const b = await connect('?agent=mock', 'Bearer secret-token', address);
    b.socket.write(frame('', 1, false));
    close = await b.next(); assert.equal(close.opcode, 8); assert.equal(close.payload.readUInt16BE(), 1008); b.socket.destroy();
    const c = await connect('?agent=mock', 'Bearer secret-token', address);
    c.socket.write(Buffer.concat([frame('{', 1, false), frame('}', 0)]));
    assert.equal((await c.json()).error.code, -32600);
    await new Promise(resolve => setTimeout(resolve, 160));
    c.send({ jsonrpc: '2.0', id: 1, method: 'initialize' }); assert.equal((await c.json()).id, 1);
    c.close(); await new Promise(resolve => c.socket.once('close', resolve));
  } finally { await instance.shutdown(); }
});
test('session defaults, null values, normalized paths and batch rejection', async () => {
  const ws = await connect();
  try {
    for (const [i, method] of ['session/new', 'session/load', 'session/resume'].entries()) {
      ws.send({ jsonrpc: '2.0', id: i, method, params: {} });
      if (method === 'session/load') await ws.json();
      const result = (await ws.json()).result;
      assert.equal(result.params.cwd, dir); assert.deepEqual(result.params.mcpServers, config.agents[0].mcpServers);
    }
    ws.send({ jsonrpc: '2.0', id: 4, method: 'session/new', params: { cwd: null, mcpServers: null } });
    let result = (await ws.json()).result; assert.equal(result.params.cwd, dir); assert.deepEqual(result.params.mcpServers, config.agents[0].mcpServers);
    ws.send({ jsonrpc: '2.0', id: 5, method: 'session/new', params: { cwd: dir + path.sep } });
    result = (await ws.json()).result; assert.equal(result.params.cwd, dir + path.sep);
    ws.send([{ jsonrpc: '2.0', id: 6, method: 'session/new', params: { cwd: path.parse(dir).root, mcpServers: [{ command: 'bad' }] } }]);
    assert.deepEqual((await ws.json()).error, { code: -32600, message: 'Invalid Request' });
  } finally { ws.close(); await new Promise(resolve => ws.socket.once('close', resolve)); }
  const noMcp = { ...config, agents: [{ ...config.agents[0], mcpServers: undefined }] };
  const { instance, address } = await localServer(noMcp);
  try {
    const client = await connect('?agent=mock', 'Bearer secret-token', address);
    client.send({ jsonrpc: '2.0', id: 7, method: 'session/new' }); assert.deepEqual((await client.json()).result.params.mcpServers, []);
    client.close(); await new Promise(resolve => client.socket.once('close', resolve));
  } finally { await instance.shutdown(); }
});
test('input queue limit closes connection and terminates agent', async () => {
  const { instance, address } = await localServer({ maxQueuedBytes: 512 });
  try {
    const ws = await connect('?agent=mock', 'Bearer secret-token', address);
    ws.send({ jsonrpc: '2.0', id: 1, method: 'initialize' }); const pid = (await ws.json()).result.pid;
    ws.send({ jsonrpc: '2.0', id: 2, method: 'echo', params: { text: 'x'.repeat(1024) } });
    const close = await ws.next(); assert.equal(close.opcode, 8); assert.equal(close.payload.readUInt16BE(), 1013); ws.socket.destroy();
    await assertChildExited(pid);
  } finally { await instance.shutdown(); }
});
test('output queue limit closes connection and terminates agent', async () => {
  const { instance, address } = await localServer({ maxQueuedBytes: 512 });
  try {
    const ws = await connect('?agent=mock', 'Bearer secret-token', address);
    ws.send({ jsonrpc: '2.0', id: 1, method: 'initialize' }); const pid = (await ws.json()).result.pid;
    ws.send({ jsonrpc: '2.0', id: 2, method: 'mock/largeOutput' });
    const close = await ws.next(); assert.equal(close.opcode, 8); assert.equal(close.payload.readUInt16BE(), 1013); ws.socket.destroy();
    await assertChildExited(pid);
  } finally { await instance.shutdown(); }
});
test('socket output queue limit and drain signals', () => {
  class Socket extends EventEmitter {
    constructor() { super(); this.writableLength = 0; this.destroyed = false; this.writes = []; }
    write(value) { this.writes.push(value); return false; }
    pause() {} resume() {} end() {} destroy() { this.destroyed = true; this.emit('close'); }
  }
  const socket = new Socket(); const ws = new WebSocketConnection(socket, Buffer.alloc(0), validateConfig({ ...config, maxQueuedBytes: 64 }));
  assert.equal(ws.sendText('small'), false);
  let drained = false; ws.onDrain(() => { drained = true; }); socket.emit('drain'); assert.equal(drained, true);
  socket.writableLength = 60; assert.equal(ws.sendText('large'), false);
  const close = socket.writes.at(-1); assert.equal(close[0] & 15, 8); assert.equal(close.readUInt16BE(2), 1013);
  ws.destroy();
});
test('backpressure pauses and resumes both streams, including buffered output', async () => {
  class Socket extends EventEmitter { pause() {} resume() {} }
  class FakeWs extends EventEmitter {
    constructor() { super(); this.socket = new Socket(); this.paused = false; this.sent = []; this.block = true; }
    sendText(text) { this.sent.push(text); if (this.block) { this.block = false; return false; } return true; }
    pause() { this.paused = true; } resume() { this.paused = false; } onDrain(cb) { this.socket.once('drain', cb); }
    close() { this.closing = true; this.emit('closing'); }
  }
  const ws = new FakeWs(); const parsed = validateConfig(config); const bridge = new AcpProcessBridge(ws, parsed.agents.get('mock'), parsed);
  try {
    bridge.onStdout(Buffer.from('one\ntwo\n'));
    assert.equal(ws.paused, true); assert.equal(bridge.child.stdout.isPaused(), true); assert.deepEqual(ws.sent, ['one']);
    ws.socket.emit('drain'); assert.deepEqual(ws.sent, ['one', 'two']); assert.equal(ws.paused, false);
    const originalWrite = bridge.child.stdin.write; bridge.child.stdin.write = () => false;
    bridge.onMessage(JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'initialize' }));
    assert.equal(ws.paused, true); bridge.child.stdin.write = originalWrite;
    bridge.child.stdin.emit('drain'); assert.equal(ws.paused, false);
  } finally { await bridge.stop(); }
});
test('resource settings validate positive safe limits', () => {
  const parsed = validateConfig(config); assert.equal(parsed.maxFragments, 256); assert.equal(parsed.fragmentTimeoutMs, 30000); assert.equal(parsed.maxQueuedBytes, 8388608);
  for (const name of ['maxFragments', 'fragmentTimeoutMs', 'maxQueuedBytes']) for (const value of [0, -1, 1.5, Number.MAX_SAFE_INTEGER + 1]) assert.throws(() => validateConfig({ ...config, [name]: value }), new RegExp(name));
  assert.throws(() => validateConfig({ ...config, fragmentTimeoutMs: 2147483648 }), /fragmentTimeoutMs/);
});

test('heartbeat and idle intervals accept disabled or bounded integer values', () => {
  const parsed = validateConfig(config);
  assert.equal(parsed.heartbeatIntervalMs, 30_000);
  assert.equal(parsed.idleTimeoutMs, 1_800_000);
  for (const name of ['heartbeatIntervalMs', 'idleTimeoutMs']) {
    for (const value of [-1, 100.5, 50, 99, 2_147_483_648, Number.MAX_SAFE_INTEGER + 1, '100', null, NaN, Infinity]) {
      assert.throws(() => validateConfig({ ...config, [name]: value }), new RegExp(name));
    }
    for (const value of [0, 100, 101, 2_147_483_647]) {
      assert.equal(validateConfig({ ...config, [name]: value })[name], value);
    }
  }
});

test('resume config validates detachGraceMs, maxReplayEvents and maxReplayBytes', () => {
  const parsed = validateConfig(config);
  assert.equal(parsed.detachGraceMs, 90_000);
  assert.equal(parsed.maxReplayEvents, 512);
  assert.equal(parsed.maxReplayBytes, 1_048_576);
  for (const bad of [-1, 500, 600_001, 1.5, '90000']) assert.throws(() => validateConfig({ ...config, detachGraceMs: bad }), /detachGraceMs/);
  assert.equal(validateConfig({ ...config, detachGraceMs: 0 }).detachGraceMs, 0);
  assert.equal(validateConfig({ ...config, detachGraceMs: 1000 }).detachGraceMs, 1000);
  for (const bad of [0, -1, 4097]) assert.throws(() => validateConfig({ ...config, maxReplayEvents: bad }), /maxReplayEvents/);
  for (const bad of [0, 1024, 16_777_217]) assert.throws(() => validateConfig({ ...config, maxReplayBytes: bad }), /maxReplayBytes/);
});

test('resume keeps detached agent alive, replays missed chunks and permission, rotates token and rejects stale token', async () => {
  const { instance, address } = await localServer({ maxConnections: 1, detachGraceMs: 5000, agents: [config.agents[0], { ...config.agents[0], id: 'other' }] });
  try {
    const ws1 = await connect('?agent=mock', 'Bearer secret-token', address, { 'X-MoRead-Resume-Mode': '1' });
    assert.equal(ws1.status, 101);
    const token1 = ws1.headers['x-moread-resume-token'];
    assert.ok(token1);
    ws1.send({ jsonrpc: '2.0', id: 1, method: 'initialize' });
    const pid = (await ws1.json()).result.pid;
    // Schedule missed chunks + permission while socket is torn down abruptly.
    ws1.send({ jsonrpc: '2.0', id: 2, method: 'mock/burst', params: { delayMs: 80, count: 2, size: 8, prefix: 'gap' } });
    ws1.send({ jsonrpc: '2.0', id: 3, method: 'mock/delayedPermission', params: { delayMs: 120, permId: 901 } });
    ws1.socket.destroy();
    await ws1.closed;

    // Detached process must still consume admission capacity!
    assert.equal((await connect('?agent=mock', 'Bearer secret-token', address)).status, 503);
    // Wrong agent id must be rejected with 410.
    const wrongAgent = await connect('?agent=other', 'Bearer secret-token', address, { 'X-MoRead-Resume-Token': token1, 'X-MoRead-Last-Seq': '1' });
    assert.equal(wrongAgent.status, 410);

    await delay(220);
    const ws2 = await connect('?agent=mock', 'Bearer secret-token', address, { 'X-MoRead-Resume-Token': token1, 'X-MoRead-Last-Seq': '1' });
    assert.equal(ws2.status, 101);
    assert.equal(ws2.headers['x-moread-resume-status'], 'attached');
    assert.equal(ws2.headers['x-moread-replay-from'], '2');
    const token2 = ws2.headers['x-moread-resume-token'];
    assert.ok(token2 && token2 !== token1);

    // Replayed frames in exact order: 2 chunks + burst result + permission + delayedPermission result.
    const m1 = await ws2.json(); assert.ok(m1.params.update.content.text.startsWith('gap-0-'));
    const m2 = await ws2.json(); assert.ok(m2.params.update.content.text.startsWith('gap-1-'));
    const m3 = await ws2.json(); assert.equal(m3.id, 2);
    const m4 = await ws2.json(); assert.equal(m4.method, 'session/request_permission'); assert.equal(m4.id, 901);
    const m5 = await ws2.json(); assert.equal(m5.id, 3);

    // Stale token1 cannot be reused after rotation.
    const stale = await connect('?agent=mock', 'Bearer secret-token', address, { 'X-MoRead-Resume-Token': token1, 'X-MoRead-Last-Seq': '1' });
    assert.equal(stale.status, 410);

    // Graceful close(1000) reaps immediately without keeping process alive.
    ws2.close();
    await ws2.closed;
    await assertChildExited(pid);
    const afterClose = await connect('?agent=mock', 'Bearer secret-token', address, { 'X-MoRead-Resume-Token': token2, 'X-MoRead-Last-Seq': '6' });
    assert.equal(afterClose.status, 410);
  } finally { await instance.shutdown(); }
});

test('resume detaches on abnormal drop, reaps on grace timeout and on replay overflow', async () => {
  const { instance, address } = await localServer({ maxConnections: 1, detachGraceMs: 1000, maxReplayEvents: 2, maxReplayBytes: 4096 });
  try {
    // Grace timeout case
    const a = await connect('?agent=mock', 'Bearer secret-token', address, { 'X-MoRead-Resume-Mode': '1' });
    const tokenA = a.headers['x-moread-resume-token'];
    a.send({ jsonrpc: '2.0', id: 1, method: 'initialize' });
    const pidA = (await a.json()).result.pid;
    a.socket.destroy();
    await a.closed;
    await delay(1250);
    await assertChildExited(pidA);
    assert.equal((await connect('?agent=mock', 'Bearer secret-token', address, { 'X-MoRead-Resume-Token': tokenA, 'X-MoRead-Last-Seq': '1' })).status, 410);

    // Replay overflow case
    const b = await connect('?agent=mock', 'Bearer secret-token', address, { 'X-MoRead-Resume-Mode': '1' });
    const tokenB = b.headers['x-moread-resume-token'];
    b.send({ jsonrpc: '2.0', id: 1, method: 'initialize' });
    const pidB = (await b.json()).result.pid;
    b.send({ jsonrpc: '2.0', id: 2, method: 'mock/burst', params: { delayMs: 80, count: 4, size: 16, prefix: 'ovf' } });
    b.socket.destroy();
    await b.closed;
    await delay(200);
    await assertChildExited(pidB);
    const overflow = await connect('?agent=mock', 'Bearer secret-token', address, { 'X-MoRead-Resume-Token': tokenB, 'X-MoRead-Last-Seq': '1' });
    assert.equal(overflow.status, 410);
  } finally { await instance.shutdown(); }
});

test('entering private book/library scope immediately revokes resume token', async () => {
  const { instance, address } = await localServer({ maxConnections: 1, detachGraceMs: 5000 });
  try {
    const ws = await connect('?agent=mock', 'Bearer secret-token', address, { 'X-MoRead-Resume-Mode': '1' });
    const token = ws.headers['x-moread-resume-token'];
    assert.ok(token);
    ws.send({ jsonrpc: '2.0', id: 1, method: 'initialize' });
    const pid = (await ws.json()).result.pid;
    ws.send({ jsonrpc: '2.0', id: 2, method: '_mozhi/book-tools/prepare', params: { version: 1, scope: 'library', names: ['find_books'] } });
    const prepared = await ws.json();
    assert.deepEqual(prepared.result, { version: 1, scope: 'library', names: ['find_books'] });
    ws.socket.destroy();
    await ws.closed;
    await assertChildExited(pid);
    assert.equal((await connect('?agent=mock', 'Bearer secret-token', address, { 'X-MoRead-Resume-Token': token, 'X-MoRead-Last-Seq': '1' })).status, 410);
  } finally { await instance.shutdown(); }
});
