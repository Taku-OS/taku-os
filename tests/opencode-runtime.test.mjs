// SPDX-License-Identifier: Apache-2.0
// End-to-end host tests for adapters/opencode-runtime (Issue #231).
import test from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  OPENCODE_DATA_BINARY,
  OPENCODE_HOME,
  OPENCODE_PROVIDER_ID,
  OPENCODE_SYSTEM_BINARY,
  buildOpencodeProvider,
  ensureOpencodeProvider,
  isSafeAcpProvider,
  redactSecrets,
  requireSafeAcpProvider,
} from '../adapters/opencode-runtime/acp-policy.mjs';
import {
  OpenCodeAcpAdapter,
  RuntimeSwitcher,
} from '../adapters/opencode-runtime/opencode-acp-bridge.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const MOCK_ACP_SCRIPT = path.join(__dirname, 'fixtures', 'mock-opencode-acp.mjs');

test('ACP policy accepts Taku-owned OpenCode provider paths and rejects unsafe overrides', () => {
  const devProvider = buildOpencodeProvider(OPENCODE_DATA_BINARY);
  const sysProvider = buildOpencodeProvider(OPENCODE_SYSTEM_BINARY);
  assert.equal(isSafeAcpProvider(devProvider), true);
  assert.equal(isSafeAcpProvider(sysProvider), true);
  assert.equal(isSafeAcpProvider({ id: 'plain', chat: 'https://example.test/v1' }), true);

  const badAcpConfigs = [
    { binary: '/data/local/tmp/opencode' },
    { binary: '/sdcard/opencode' },
    { binary: '/data/local/agentos/acp/bin/../../tmp/opencode' },
    { binary: 'opencode' },
    { binary: '/system_ext/bin//opencode' },
    { env: ['LD_PRELOAD=/data/local/tmp/evil.so'] },
    { args: ['--danger'] },
    { home: '/data/local/tmp/profile' },
    { cwd: '/' },
    { appDataDir: '../escape' },
    { search: 'yes' },
  ];

  for (const acp of badAcpConfigs) {
    assert.throws(
      () => requireSafeAcpProvider({ id: 'bad', acp }),
      `Expected unsafe ACP config to be rejected: ${JSON.stringify(acp)}`
    );
  }
});

test('ensureOpencodeProvider is idempotent and repairs tampered ACP blocks while keeping user name', () => {
  const config = {
    providers: [{ id: 'alpha' }],
    groups: [{ id: 'g1', members: ['alpha/m1'] }],
    scenes: { assistant: 'group/g1' },
  };
  const untouched = JSON.stringify({ groups: config.groups, scenes: config.scenes });

  assert.equal(ensureOpencodeProvider(config, OPENCODE_DATA_BINARY), true);
  assert.equal(ensureOpencodeProvider(config, OPENCODE_DATA_BINARY), false);
  assert.equal(config.providers.length, 2);

  const oc = config.providers.find((p) => p.id === OPENCODE_PROVIDER_ID);
  assert.equal(oc.acp.home, OPENCODE_HOME);

  // Tamper with binary and inject env; keep user display name
  oc.name = 'My OpenCode';
  oc.acp.binary = '/data/local/tmp/opencode';
  oc.acp.env = ['X=1'];

  assert.equal(ensureOpencodeProvider(config, OPENCODE_SYSTEM_BINARY), true);
  assert.equal(oc.name, 'My OpenCode');
  assert.equal(oc.acp.binary, OPENCODE_SYSTEM_BINARY);
  assert.equal('env' in oc.acp, false);
  assert.equal(isSafeAcpProvider(oc), true);
  assert.equal(JSON.stringify({ groups: config.groups, scenes: config.scenes }), untouched);
});

test('redactSecrets strips Bearer tokens, API keys, and JSON credential fields', () => {
  const raw = `Authorization: Bearer ${'secret' + '_token_1234567890'} key=${['sk', 'testkey1234567890'].join('-')} {"access_token":"xyz-secret"}`;
  const safe = redactSecrets(raw);
  assert.equal(safe.includes('secret_token_1234567890'), false);
  assert.equal(safe.includes('testkey' + '1234567890'), false);
  assert.equal(safe.includes('xyz-secret'), false);
  assert.match(safe, /\[REDACTED\]/);
});

test('OpenCodeAcpAdapter streams deltas, observes MCP tool calls, and completes turn', async () => {
  const deltas = [];
  const lifecycle = [];
  const adapter = new OpenCodeAcpAdapter({
    command: process.execPath,
    args: [MOCK_ACP_SCRIPT],
    skipPolicyCheck: true,
    home: '/tmp/taku-opencode-test-profile',
    mcpServers: [{ type: 'http', name: 'taku-tools', url: 'http://127.0.0.1:9/mcp', headers: [] }],
  });

  adapter.on('delta', (d) => deltas.push(d.text));
  adapter.on('lifecycle', (ev) => lifecycle.push(ev));

  try {
    await adapter.start();
    assert.equal(adapter.agentInfo.name, 'OpenCode');
    const res = await adapter.runTask({
      taskId: 'task-calendar-1',
      prompt: 'Check my calendar events',
    });

    assert.equal(res.state, 'completed');
    assert.equal(res.toolCalls[0].title, 'calendar.list_events');
    assert.match(res.text, /MATH 137 Review via mcp:taku-tools/);
    assert.ok(deltas.length >= 2);
    assert.deepEqual(
      lifecycle.map((e) => e.state),
      ['running', 'completed']
    );
  } finally {
    await adapter.close();
  }
});

test('OpenCodeAcpAdapter handles approval-gated actions (approved and denied)', async () => {
  let allow = true;
  const adapter = new OpenCodeAcpAdapter({
    command: process.execPath,
    args: [MOCK_ACP_SCRIPT],
    skipPolicyCheck: true,
    onApprovalRequest: async (req) => ({
      approved: allow,
      reason: allow ? 'user-approved' : 'user-denied',
    }),
  });

  try {
    await adapter.start();

    const approvedRes = await adapter.runTask({
      taskId: 'task-approve-1',
      prompt: 'APPROVE: send test message',
    });
    assert.equal(approvedRes.state, 'completed');
    assert.equal(approvedRes.approvals[0].approved, true);
    assert.match(approvedRes.text, /APPROVED_EXECUTED/);

    allow = false;
    const deniedRes = await adapter.runTask({
      taskId: 'task-approve-2',
      prompt: 'APPROVE: delete test file',
    });
    assert.equal(deniedRes.state, 'completed');
    assert.equal(deniedRes.approvals[0].approved, false);
    assert.match(deniedRes.text, /APPROVAL_DENIED/);
  } finally {
    await adapter.close();
  }
});

test('OpenCodeAcpAdapter supports mid-turn stop via session/cancel and resolves to cancelled', async () => {
  const adapter = new OpenCodeAcpAdapter({
    command: process.execPath,
    args: [MOCK_ACP_SCRIPT],
    skipPolicyCheck: true,
  });

  try {
    await adapter.start();
    const runningPromise = adapter.runTask({
      taskId: 'task-stop-1',
      prompt: 'SLOW: count forever',
    });

    // Wait briefly until first streaming chunk arrives, then stop mid-turn
    await new Promise((resolve) => {
      adapter.once('delta', resolve);
    });
    assert.equal(adapter.isBusy, true);
    const stopRes = await adapter.stopTask('task-stop-1');
    assert.equal(stopRes.stopped, true);

    const finalRes = await runningPromise;
    assert.equal(finalRes.state, 'cancelled');
    assert.equal(adapter.isBusy, false);
  } finally {
    await adapter.close();
  }
});

test('OpenCodeAcpAdapter propagates error states with secrets redacted', async () => {
  const adapter = new OpenCodeAcpAdapter({
    command: process.execPath,
    args: [MOCK_ACP_SCRIPT],
    skipPolicyCheck: true,
  });

  try {
    await adapter.start();
    const res = await adapter.runTask({
      taskId: 'task-error-1',
      prompt: 'FAIL: trigger upstream error',
    });
    assert.equal(res.state, 'failed');
    assert.equal(res.error.includes('sk-live-secret-999999999'), false);
    assert.match(res.error, /\[REDACTED\]/);
  } finally {
    await adapter.close();
  }
});

test('RuntimeSwitcher blocks switch while busy and preserves history & drafts across switches', () => {
  let busy = false;
  const switcher = new RuntimeSwitcher({
    installed: ['codex', 'opencode'],
    active: 'codex',
    isBusy: () => busy,
  });

  switcher.appendMessage({ role: 'user', text: 'Hi from Codex' });
  switcher.setDraft('thread-1', 'Unsent draft message');

  busy = true;
  assert.throws(() => switcher.select('opencode'), /RUNTIME_BUSY/);

  busy = false;
  const s1 = switcher.select('opencode');
  assert.equal(s1.previous, 'codex');
  assert.equal(s1.active, 'opencode');
  assert.equal(switcher.history.length, 1);
  assert.equal(switcher.getDraft('thread-1'), 'Unsent draft message');

  switcher.appendMessage({ role: 'assistant', text: 'Reply from OpenCode' });
  const s2 = switcher.select('codex');
  assert.equal(s2.active, 'codex');
  assert.equal(switcher.history.length, 2);
  assert.equal(switcher.getDraft('thread-1'), 'Unsent draft message');
});
