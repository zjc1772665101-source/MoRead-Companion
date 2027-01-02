import { readFile } from 'node:fs/promises';
import path from 'node:path';

const object = value => value !== null && typeof value === 'object' && !Array.isArray(value);
const strings = value => Array.isArray(value) && value.every(x => typeof x === 'string');

export function validateConfig(raw) {
  if (!object(raw)) throw new Error('Configuration must be an object');
  const { host = '127.0.0.1', port = 8787, maxFrameBytes = 4 * 1024 * 1024, maxConnections = 16, maxFragments = 256, fragmentTimeoutMs = 30_000, maxQueuedBytes = 8 * 1024 * 1024 } = raw;
  const { heartbeatIntervalMs = 30_000, idleTimeoutMs = 1_800_000, detachGraceMs = 90_000, maxReplayEvents = 512, maxReplayBytes = 1_048_576 } = raw;
  if (typeof host !== 'string' || !host.trim()) throw new Error('Invalid host');
  if (!Number.isInteger(port) || port < 0 || port > 65535) throw new Error('Invalid port');
  if (!Number.isSafeInteger(maxFrameBytes) || maxFrameBytes < 1) throw new Error('Invalid maxFrameBytes');
  if (!Number.isSafeInteger(maxConnections) || maxConnections < 1) throw new Error('Invalid maxConnections');
  if (!Number.isSafeInteger(maxFragments) || maxFragments < 1) throw new Error('Invalid maxFragments');
  if (!Number.isSafeInteger(fragmentTimeoutMs) || fragmentTimeoutMs < 1 || fragmentTimeoutMs > 2_147_483_647) throw new Error('Invalid fragmentTimeoutMs');
  if (!Number.isSafeInteger(maxQueuedBytes) || maxQueuedBytes < 1) throw new Error('Invalid maxQueuedBytes');
  for (const [name, value] of Object.entries({ heartbeatIntervalMs, idleTimeoutMs })) {
    if (!Number.isSafeInteger(value) || (value !== 0 && (value < 100 || value > 2_147_483_647))) {
      throw new Error(`Invalid ${name}: expected 0 or an integer between 100 and 2147483647`);
    }
  }
  if (!Number.isSafeInteger(detachGraceMs) || (detachGraceMs !== 0 && (detachGraceMs < 1000 || detachGraceMs > 600_000))) {
    throw new Error('Invalid detachGraceMs: expected 0 or an integer between 1000 and 600000');
  }
  if (!Number.isSafeInteger(maxReplayEvents) || maxReplayEvents < 1 || maxReplayEvents > 4096) {
    throw new Error('Invalid maxReplayEvents: expected an integer between 1 and 4096');
  }
  if (!Number.isSafeInteger(maxReplayBytes) || maxReplayBytes < 4096 || maxReplayBytes > 16_777_216) {
    throw new Error('Invalid maxReplayBytes: expected an integer between 4096 and 16777216');
  }
  if (!strings(raw.authTokens) || !raw.authTokens.length || raw.authTokens.some(x => !x.trim())) throw new Error('Invalid authTokens');
  if (!object(raw.agents) && !Array.isArray(raw.agents)) throw new Error('Invalid agents');
  const entries = Array.isArray(raw.agents) ? raw.agents.map(a => [undefined, a]) : Object.entries(raw.agents);
  const agents = new Map();
  for (const [key, value] of entries) {
    if (!object(value)) throw new Error('Invalid agent');
    const a = { ...value, id: value.id ?? key };
    if (key !== undefined && value.id !== undefined && value.id !== key) throw new Error('Agent id does not match key');
    if (typeof a.id !== 'string' || !/^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$/.test(a.id) || agents.has(a.id)) throw new Error('Invalid or duplicate agent id');
    if (typeof a.name !== 'string' || !a.name.trim() || typeof a.command !== 'string' || !a.command.trim()) throw new Error('Invalid agent name or command');
    if (typeof a.cwd !== 'string' || !(path.posix.isAbsolute(a.cwd) || path.win32.isAbsolute(a.cwd))) throw new Error('Agent cwd must be absolute');
    if (a.description !== undefined && typeof a.description !== 'string') throw new Error('Invalid description');
    if (a.args !== undefined && !strings(a.args)) throw new Error('Invalid args');
    if (a.tags !== undefined && !strings(a.tags)) throw new Error('Invalid tags');
    if (a.env !== undefined && (!object(a.env) || Object.values(a.env).some(v => typeof v !== 'string'))) throw new Error('Invalid env');
    if (a.mcpServers !== undefined && !Array.isArray(a.mcpServers)) throw new Error('Invalid mcpServers');
    agents.set(a.id, { ...a, args: a.args ?? [], env: a.env ?? {}, tags: a.tags ?? [] });
  }
  return { host, port, maxFrameBytes, maxConnections, maxFragments, fragmentTimeoutMs, maxQueuedBytes, heartbeatIntervalMs, idleTimeoutMs, detachGraceMs, maxReplayEvents, maxReplayBytes, authTokens: raw.authTokens.map(x => x.trim()), agents };
}

export async function loadConfig(configPath, env = process.env) {
  const file = configPath ?? env.ACP_BRIDGE_CONFIG ?? './config.json';
  const raw = JSON.parse(await readFile(file, 'utf8'));
  if (env.ACP_BRIDGE_HOST !== undefined) raw.host = env.ACP_BRIDGE_HOST;
  if (env.ACP_BRIDGE_PORT !== undefined) {
    if (!/^\d+$/.test(env.ACP_BRIDGE_PORT)) throw new Error('Invalid port');
    raw.port = Number(env.ACP_BRIDGE_PORT);
  }
  if (env.ACP_BRIDGE_TOKEN !== undefined) raw.authTokens = env.ACP_BRIDGE_TOKEN.split(',');
  return validateConfig(raw);
}

export function configPathFromArgs(args) {
  if (args.length === 0) return undefined;
  if (args.length !== 2 || args[0] !== '--config' || !args[1]) throw new Error('Usage: node src/server.mjs [--config <path>]');
  return args[1];
}
