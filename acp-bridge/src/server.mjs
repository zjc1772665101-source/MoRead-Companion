import http from 'node:http';
import { createHash, timingSafeEqual } from 'node:crypto';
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
const json = (res, status, data) => { res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' }); res.end(JSON.stringify(data)); };
const reject = (socket, status, text) => { socket.end(`HTTP/1.1 ${status} ${text}\r\nConnection: close\r\nContent-Length: 0\r\n\r\n`); };

export const hasBridgeCapacity = (connections, processes, max) =>
  connections.size < max && processes.size < max;

export function createBridgeServer(input) {
  const config = input.agents instanceof Map ? input : validateConfig(input);
  const connections = new Set(); const processes = new Set();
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
    if (!hasBridgeCapacity(connections, processes, config.maxConnections)) return reject(socket, 503, 'Service Unavailable');
    const ids = url.searchParams.getAll('agent');
    if (ids.length !== 1 || !ids[0] || !/^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$/.test(ids[0])) return reject(socket, 400, 'Bad Request');
    const agent = config.agents.get(ids[0]); if (!agent) return reject(socket, 404, 'Not Found');
    const ws = acceptWebSocket(req, socket, head, config); if (!ws) return reject(socket, 400, 'Bad Request');
    connections.add(ws); ws.once('close', () => connections.delete(ws));
    try { const bridge = new AcpProcessBridge(ws, agent, config); processes.add(bridge); bridge.exited.then(() => processes.delete(bridge)); }
    catch { ws.close(1011, 'Agent unavailable'); }
  });
  server.shutdown = async () => {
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
