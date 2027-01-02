import http from 'node:http';
import { createHash, randomBytes, timingSafeEqual } from 'node:crypto';
import { pathToFileURL } from 'node:url';
import { loadConfig, configPathFromArgs, validateConfig } from './config.mjs';
import { acceptWebSocket } from './ws-server.mjs';
import { AcpProcessBridge } from './acp-process.mjs';

const parseTarget = target => { try { return new URL(target, 'http://localhost'); } catch { return null; } };
const hash = value => createHash('sha256').update(value).digest();
export function authorize(req, tokens) {
  const match = /^Bearer ([^\s]+)$/i.exec(req.headers.authorization ?? '');
  const candidate = hash(match?.[1] ?? ''); let valid = 0;
  for (const token of tokens) valid |= Number(timingSafeEqual(candidate, hash(token)));
  return !!match && !!valid;
}
function authDigest(req) {
  const match = /^Bearer ([^\s]+)$/i.exec(req.headers.authorization ?? '');
  return match ? hash(match[1]) : null;
}
const json = (res, status, data) => { res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' }); res.end(JSON.stringify(data)); };
const reject = (socket, status, text, extraHeaders = {}) => {
  const lines = [`HTTP/1.1 ${status} ${text}`, 'Connection: close', 'Content-Length: 0'];
  for (const [name, value] of Object.entries(extraHeaders)) {
    if (typeof value === 'string' && /^[A-Za-z0-9-]+$/.test(name) && !/[\r\n]/.test(value)) lines.push(`${name}: ${value}`);
  }
  socket.end(lines.join('\r\n') + '\r\n\r\n');
};
const tokenEqual = (a, b) => {
  const left = hash(a);
  const right = hash(b);
  return timingSafeEqual(left, right);
};

export const hasBridgeCapacity = (connections, processes, max) =>
  connections.size < max && processes.size < max;

export function createBridgeServer(input) {
  const config = input.agents instanceof Map ? input : validateConfig(input);
  const connections = new Set();
  const processes = new Set();
  const resumable = new Map();

  const findResumable = (candidateToken, digest, agentId) => {
    let matched = null;
    for (const [storedToken, entry] of resumable.entries()) {
      const sameToken = tokenEqual(storedToken, candidateToken);
      const sameAuth = digest !== null && timingSafeEqual(entry.authHash, digest);
      if (sameToken && sameAuth && entry.agentId === agentId) matched = entry;
    }
    return matched;
  };

  const server = http.createServer((req, res) => {
    const url = parseTarget(req.url);
    if (!url) return json(res, 400, { error: 'Bad Request' });
    if (req.method === 'GET' && url.pathname === '/healthz') return json(res, 200, { ok: true, bridgeVersion: 1 });
    if (req.method === 'GET' && url.pathname === '/v1/agents') {
      if (!authorize(req, config.authTokens)) return json(res, 401, { error: 'Unauthorized' });
      return json(res, 200, { bridgeVersion: 1, agents: [...config.agents.values()].map(a => ({ id: a.id, name: a.name, description: a.description ?? '', tags: a.tags })) });
    }
    return json(res, 404, { error: 'Not found' });
  });
  server.on('upgrade', (req, socket, head) => {
    socket.on('error', () => {});
    const url = parseTarget(req.url);
    if (!url) return reject(socket, 400, 'Bad Request');
    if (url.pathname !== '/v1/acp') return reject(socket, 404, 'Not Found');
    if (!authorize(req, config.authTokens)) return reject(socket, 401, 'Unauthorized');
    const ids = url.searchParams.getAll('agent');
    if (ids.length !== 1 || !ids[0] || !/^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$/.test(ids[0])) return reject(socket, 400, 'Bad Request');
    const agent = config.agents.get(ids[0]); if (!agent) return reject(socket, 404, 'Not Found');
    const digest = authDigest(req);

    const rawResumeToken = req.headers['x-moread-resume-token'];
    if (rawResumeToken !== undefined) {
      if (typeof rawResumeToken !== 'string' || !/^[A-Za-z0-9_-]{32,128}$/.test(rawResumeToken)) {
        return reject(socket, 400, 'Bad Request');
      }
      const rawLastSeq = req.headers['x-moread-last-seq'];
      if (typeof rawLastSeq !== 'string' || !/^\d+$/.test(rawLastSeq)) {
        return reject(socket, 400, 'Bad Request');
      }
      const lastSeq = Number(rawLastSeq);
      if (!Number.isSafeInteger(lastSeq) || lastSeq < 0) {
        return reject(socket, 400, 'Bad Request');
      }
      const entry = findResumable(rawResumeToken, digest, agent.id);
      if (!entry) return reject(socket, 410, 'Gone', { 'X-MoRead-Resume-Status': 'expired' });
      const check = entry.bridge.canReattach(lastSeq);
      if (!check.ok) {
        return reject(socket, 410, 'Gone', { 'X-MoRead-Resume-Status': check.reason });
      }
      const replacingConnected = entry.bridge.ws !== null && connections.has(entry.bridge.ws);
      const effectiveConnections = replacingConnected ? connections.size - 1 : connections.size;
      if (effectiveConnections >= config.maxConnections) return reject(socket, 503, 'Service Unavailable');
      const newToken = randomBytes(32).toString('base64url');
      resumable.delete(entry.token);
      entry.token = newToken;
      resumable.set(newToken, entry);
      const ws = acceptWebSocket(req, socket, head, config, {
        'X-MoRead-Resume-Status': 'attached',
        'X-MoRead-Resume-Token': newToken,
        'X-MoRead-Detach-Grace-Ms': String(config.detachGraceMs),
        'X-MoRead-Replay-From': String(check.replayFrom)
      });
      if (!ws) {
        resumable.delete(newToken);
        entry.bridge.stop();
        return reject(socket, 400, 'Bad Request');
      }
      connections.add(ws);
      ws.once('close', () => connections.delete(ws));
      entry.bridge.attachSocket(ws, lastSeq);
      return;
    }

    if (!hasBridgeCapacity(connections, processes, config.maxConnections)) return reject(socket, 503, 'Service Unavailable');
    const enableResume = req.headers['x-moread-resume-mode'] === '1' && config.detachGraceMs > 0;
    const resumeToken = enableResume ? randomBytes(32).toString('base64url') : null;
    const extraHeaders = resumeToken
      ? { 'X-MoRead-Resume-Token': resumeToken, 'X-MoRead-Detach-Grace-Ms': String(config.detachGraceMs) }
      : {};
    const ws = acceptWebSocket(req, socket, head, config, extraHeaders);
    if (!ws) return reject(socket, 400, 'Bad Request');
    connections.add(ws); ws.once('close', () => connections.delete(ws));
    let entry = null;
    const revoke = () => {
      if (entry) {
        resumable.delete(entry.token);
        entry = null;
      }
    };
    try {
      const bridge = new AcpProcessBridge(ws, agent, config, console, enableResume ? {
        enabled: true,
        onRevokeResume: revoke
      } : null);
      if (resumeToken && digest !== null) {
        entry = { token: resumeToken, bridge, authHash: digest, agentId: agent.id };
        resumable.set(resumeToken, entry);
      }
      processes.add(bridge);
      bridge.exited.then(() => { revoke(); processes.delete(bridge); });
    } catch {
      revoke();
      ws.close(1011, 'Agent unavailable');
    }
  });
  server.shutdown = async () => {
    resumable.clear();
    const closing = new Promise(resolve => server.close(() => resolve()));
    server.closeAllConnections?.();
    for (const ws of connections) { ws.close(1001, 'Server shutting down'); ws.destroy(); }
    await Promise.all([...processes].map(p => p.stop())); await closing;
  };
  return server;
}

async function main() {
  const config = await loadConfig(configPathFromArgs(process.argv.slice(2)));
  const server = createBridgeServer(config);
  server.listen(config.port, config.host, () => console.log(`ACP Bridge listening on ${config.host}:${server.address().port}`));
  let stopping = false; for (const signal of ['SIGINT', 'SIGTERM']) process.on(signal, async () => { if (stopping) return; stopping = true; await server.shutdown(); });
}
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) main().catch(err => { console.error(`ACP Bridge: ${err.message}`); process.exitCode = 1; });
