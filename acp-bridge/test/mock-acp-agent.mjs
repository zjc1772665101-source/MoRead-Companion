import readline from 'node:readline';
const write = obj => process.stdout.write(JSON.stringify(obj) + '\n');
const notify = (update, extra = {}) => write({ jsonrpc: '2.0', method: 'session/update', params: { sessionId: 's1', update: { sessionUpdate: update, ...extra } } });
let multitask = false;
const options = () => [{ id: 'multitask', name: 'Multitask', type: 'boolean', currentValue: multitask }];
for await (const line of readline.createInterface({ input: process.stdin })) {
  const msg = JSON.parse(line);
  if (msg.method === 'session/new' && process.env.MOCK_AUTH_REQUIRED === '1') { write({ jsonrpc: '2.0', id: msg.id, error: { code: -32000, message: 'Authentication required' } }); continue; }
  if (msg.method === 'session/set_config_option') { if (msg.params.configId !== 'multitask' || typeof msg.params.value !== 'boolean') { write({ jsonrpc: '2.0', id: msg.id, error: { code: -32602, message: 'Invalid option' } }); continue; } multitask = msg.params.value; write({ jsonrpc: '2.0', id: msg.id, result: { configOptions: options() } }); continue; }
  if (msg.method === 'mock/largeOutput') { write({ jsonrpc: '2.0', id: msg.id, result: { text: 'x'.repeat(1024) } }); continue; }
  if (msg.method === 'mock/delayedReply') {
    setTimeout(() => write({ jsonrpc: '2.0', id: msg.id, result: {} }), msg.params.delayMs).unref();
    continue;
  }
  if (msg.method === 'mock/burst') {
    const { delayMs = 0, count = 1, size = 16, prefix = 'chunk' } = msg.params ?? {};
    setTimeout(() => {
      for (let i = 0; i < count; i++) {
        notify('agent_message_chunk', { content: { type: 'text', text: `${prefix}-${i}-${'x'.repeat(size)}` } });
      }
      write({ jsonrpc: '2.0', id: msg.id, result: { stopReason: 'end_turn', count } });
    }, delayMs).unref();
    continue;
  }
  if (msg.method === 'mock/delayedPermission') {
    setTimeout(() => {
      write({ jsonrpc: '2.0', id: msg.params.permId ?? 901, method: 'session/request_permission', params: { sessionId: 's1', toolCall: { title: 'delayed' }, options: [] } });
      write({ jsonrpc: '2.0', id: msg.id, result: { ok: true } });
    }, msg.params.delayMs ?? 100).unref();
    continue;
  }
  if (msg.id === 900) { notify('tool_call_update'); notify('agent_message_chunk'); notify('config_option_update'); write({ jsonrpc: '2.0', id: 8, result: { stopReason: 'end_turn' } }); continue; }
  if (msg.method === 'session/cancel') { write({ jsonrpc: '2.0', method: 'mock/cancelled', params: {} }); continue; }
  if (msg.method === 'session/prompt') { notify('agent_thought_chunk'); notify('tool_call'); write({ jsonrpc: '2.0', id: 900, method: 'session/request_permission', params: {} }); continue; }
  if (msg.method === 'session/load') notify('agent_message_chunk', { content: { type: 'text', text: 'history' } });
  write({ jsonrpc: '2.0', id: msg.id, result: { method: msg.method, params: msg.params, pid: process.pid, ...(msg.method === 'initialize' ? { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { list: {} } }, ...(process.env.MOCK_LARGE_INITIALIZE === '1' ? { padding: 'x'.repeat(70000) } : {}) } : {}), ...(msg.method === 'session/new' ? { sessionId: 's1', configOptions: options() } : {}) } });
}
