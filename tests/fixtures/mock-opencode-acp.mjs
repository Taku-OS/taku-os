// SPDX-License-Identifier: Apache-2.0
// Mock of the real `opencode acp` wire shapes (ACP protocol v1), verified against
// OpenCode v2.5.1: initialize -> agentInfo/authMethods, session/new requires
// {cwd, mcpServers}, session/prompt takes content blocks, updates arrive as
// params.update.sessionUpdate, permissions reply with an outcome object.
import readline from 'node:readline';

const rl = readline.createInterface({ input: process.stdin });
let nextId = 1000;
const pending = new Map();
let activeSlow = null;
let sessionMcpServers = [];

function send(obj) {
  process.stdout.write(`${JSON.stringify(obj)}\n`);
}
function update(sessionId, upd) {
  send({ jsonrpc: '2.0', method: 'session/update', params: { sessionId, update: upd } });
}
function chunk(sessionId, text) {
  update(sessionId, { sessionUpdate: 'agent_message_chunk', content: { type: 'text', text } });
}
function callHost(method, params) {
  const id = nextId++;
  return new Promise((resolve, reject) => {
    pending.set(id, { resolve, reject });
    send({ jsonrpc: '2.0', id, method, params });
  });
}

rl.on('line', async (line) => {
  const trimmed = line.trim();
  if (!trimmed) return;
  const msg = JSON.parse(trimmed);

  if (msg.id !== undefined && !msg.method) {
    const entry = pending.get(msg.id);
    if (!entry) return;
    pending.delete(msg.id);
    if (msg.error) entry.reject(new Error(msg.error.message));
    else entry.resolve(msg.result);
    return;
  }

  if (msg.method === 'initialize') {
    send({
      jsonrpc: '2.0',
      id: msg.id,
      result: {
        protocolVersion: 1,
        agentCapabilities: { loadSession: true, mcpCapabilities: { http: true, sse: false } },
        authMethods: [{ id: 'opencode-login', name: 'Login with opencode' }],
        agentInfo: { name: 'OpenCode', version: '2.5.1' },
      },
    });
    return;
  }

  if (msg.method === 'session/new') {
    if (!Array.isArray(msg.params?.mcpServers) || typeof msg.params?.cwd !== 'string') {
      send({ jsonrpc: '2.0', id: msg.id, error: { code: -32602, message: 'Invalid params' } });
      return;
    }
    sessionMcpServers = msg.params.mcpServers;
    send({
      jsonrpc: '2.0',
      id: msg.id,
      result: {
        sessionId: 'ses_mock1',
        configOptions: [{ id: 'model', category: 'model', currentValue: 'opencode/big-pickle', options: [] }],
      },
    });
    return;
  }

  if (msg.method === 'session/set_config_option') {
    send({ jsonrpc: '2.0', id: msg.id, result: { configOptions: [] } });
    return;
  }

  if (msg.method === 'session/cancel') {
    if (activeSlow) {
      clearInterval(activeSlow.timer);
      const { reqId } = activeSlow;
      activeSlow = null;
      send({ jsonrpc: '2.0', id: reqId, result: { stopReason: 'cancelled' } });
    }
    return;
  }

  if (msg.method === 'session/prompt') {
    const sid = msg.params.sessionId;
    const prompt = (msg.params.prompt || []).filter((b) => b.type === 'text').map((b) => b.text).join('\n');

    if (prompt.startsWith('FAIL:')) {
      const leaked = ['sk', 'mockleakedkey1234567890'].join('-');
      send({ jsonrpc: '2.0', id: msg.id, error: { code: -32603, message: `Upstream 502 with leaked key ${leaked}` } });
      return;
    }

    if (prompt.startsWith('APPROVE:')) {
      chunk(sid, 'Requesting approval... ');
      const reply = await callHost('session/request_permission', {
        sessionId: sid,
        toolCall: { toolCallId: 'call_1', title: prompt, kind: 'execute' },
        options: [
          { optionId: 'once', kind: 'allow_once', name: 'Allow once' },
          { optionId: 'always', kind: 'allow_always', name: 'Always allow' },
          { optionId: 'reject', kind: 'reject_once', name: 'Reject' },
        ],
      });
      const approved = reply?.outcome?.outcome === 'selected' && reply.outcome.optionId !== 'reject';
      chunk(sid, approved ? 'APPROVED_EXECUTED' : 'APPROVAL_DENIED');
      send({ jsonrpc: '2.0', id: msg.id, result: { stopReason: 'end_turn' } });
      return;
    }

    if (prompt.startsWith('SLOW:')) {
      let tick = 0;
      const timer = setInterval(() => {
        tick += 1;
        chunk(sid, `chunk-${tick} `);
        if (tick >= 20 && activeSlow) {
          clearInterval(timer);
          const { reqId } = activeSlow;
          activeSlow = null;
          send({ jsonrpc: '2.0', id: reqId, result: { stopReason: 'end_turn' } });
        }
      }, 25);
      activeSlow = { reqId: msg.id, timer };
      return;
    }

    // Default: a Taku tool exposed over MCP is invoked by the agent; the client
    // only observes tool_call updates. Echo which MCP servers were offered.
    chunk(sid, 'Checking calendar... ');
    update(sid, { sessionUpdate: 'tool_call', toolCallId: 'call_cal', title: 'calendar.list_events', kind: 'read', status: 'pending' });
    update(sid, { sessionUpdate: 'tool_call_update', toolCallId: 'call_cal', status: 'completed' });
    const names = sessionMcpServers.map((s) => s.name).join(',');
    chunk(sid, `Found: MATH 137 Review via mcp:${names}`);
    send({ jsonrpc: '2.0', id: msg.id, result: { stopReason: 'end_turn' } });
  }
});
