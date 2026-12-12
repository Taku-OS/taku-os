// SPDX-License-Identifier: Apache-2.0
// OpenCode ACP runtime adapter & switcher obeying adapters/runtime-contract.md:
// - Receives Taku taskId, prompt, context, and dynamicTools.
// - Translates lifecycle events and terminal states (completed | cancelled | failed)
//   without introducing a second TaskBroker queue.
// - Blocks runtime switching while any task/turn is active and preserves thread history & drafts.

import { spawn } from 'node:child_process';
import { EventEmitter } from 'node:events';
import readline from 'node:readline';
import { redactSecrets, requireSafeAcpProvider } from './acp-policy.mjs';

export const TERMINAL_STATES = Object.freeze(['completed', 'cancelled', 'failed']);

/**
 * Bridges a single OpenCode ACP subprocess (`opencode acp`) to Taku's runtime contract.
 */
export class OpenCodeAcpAdapter extends EventEmitter {
  /**
   * @param {object} options
   * @param {object} [options.provider] - Provider config validated by requireSafeAcpProvider (for on-device use).
   * @param {string} [options.command] - Executable command (e.g. '/data/local/agentos/acp/bin/opencode').
   * @param {string[]} [options.args] - Command arguments (defaults to ['acp']).
   * @param {string} [options.cwd] - Working directory for the ACP session.
   * @param {boolean} [options.skipPolicyCheck] - Only true for host-side unit tests using a mock stdio binary.
   * @param {string} [options.home] - Private profile HOME (defaults to provider acp.home).
   * @param {object[]} [options.mcpServers] - ACP MCP servers exposing Taku tools to OpenCode.
   * @param {object} [options.env] - Extra environment for host tests only (e.g. a proxy).
   * @param {Function} [options.onApprovalRequest] - Async handler `(req) => { approved: boolean }`.
   */
  constructor(options = {}) {
    super();
    if (!options.skipPolicyCheck && options.provider) {
      requireSafeAcpProvider(options.provider);
    }
    this.command = options.command || options.provider?.acp?.binary || '/data/local/agentos/acp/bin/opencode';
    this.args = options.args || ['acp'];
    this.cwd = options.cwd || options.provider?.acp?.cwd || process.cwd();
    this.home = options.home || options.provider?.acp?.home || '/data/local/agentos/acp/opencode-profile';
    this.mcpServers = options.mcpServers || [];
    this.extraEnv = options.env || {};
    this.onApprovalRequest = options.onApprovalRequest || null;
    this.agentInfo = null;
    this.authMethods = [];

    this._proc = null;
    this._rl = null;
    this._nextId = 1;
    this._pending = new Map();
    this._sessionId = null;
    this._activeTask = null;
    this._closed = false;
  }

  get activeTaskId() {
    return this._activeTask ? this._activeTask.taskId : null;
  }

  get isBusy() {
    return this._activeTask !== null;
  }

  async start() {
    if (this._proc) {
      return;
    }
    this._closed = false;
    // Never forward host ambient secrets; keep minimal sanitized environment.
    const cleanEnv = {
      PATH: '/system/bin:/system_ext/bin:/usr/bin:/bin',
      HOME: this.home,
      XDG_CONFIG_HOME: `${this.home}/.config`,
      XDG_DATA_HOME: `${this.home}/.local/share`,
      XDG_CACHE_HOME: `${this.home}/.cache`,
      XDG_STATE_HOME: `${this.home}/.local/state`,
      ...this.extraEnv,
    };

    this._proc = spawn(this.command, this.args, {
      cwd: this.cwd,
      env: cleanEnv,
      stdio: ['pipe', 'pipe', 'pipe'],
    });

    this._rl = readline.createInterface({ input: this._proc.stdout });
    this._rl.on('line', (line) => this._handleLine(line));

    this._proc.stderr.on('data', (chunk) => {
      const safe = redactSecrets(chunk.toString('utf8')).trim();
      if (safe) {
        this.emit('stderr', safe);
      }
    });

    this._proc.on('error', (err) => {
      for (const [, entry] of this._pending) entry.reject(err);
      this._pending.clear();
      if (this._activeTask && !this._activeTask.settled) {
        this._finishActiveTask('failed', { error: redactSecrets(err.message) });
      }
      this._proc = null;
    });

    this._proc.on('exit', (code, signal) => {
      const err = new Error(`ACP process exited (code=${code}, signal=${signal})`);
      for (const [, entry] of this._pending) {
        entry.reject(err);
      }
      this._pending.clear();
      if (this._activeTask && !this._activeTask.settled) {
        this._finishActiveTask('failed', { error: redactSecrets(err.message) });
      }
      this._proc = null;
    });

    const init = await this._rpc('initialize', {
      protocolVersion: 1,
      clientCapabilities: {
        fs: { readTextFile: false, writeTextFile: false },
        terminal: false,
      },
      clientInfo: { name: 'taku-os', version: '0.1.0' },
    });
    this.agentInfo = init?.agentInfo || null;
    this.authMethods = init?.authMethods || [];
    return init;
  }

  async createSession({ cwd = this.cwd, mcpServers = this.mcpServers } = {}) {
    if (!this._proc) {
      await this.start();
    }
    // Taku tools reach OpenCode as MCP servers, the only tool channel ACP defines.
    const res = await this._rpc('session/new', { cwd, mcpServers });
    this._sessionId = res.sessionId;
    this.configOptions = res.configOptions || [];
    return this._sessionId;
  }

  async setModel(model) {
    if (!this._sessionId) await this.createSession({});
    return this._rpc('session/set_config_option', {
      sessionId: this._sessionId,
      configId: 'model',
      value: model,
    });
  }

  /**
   * Execute one Taku task turn against the ACP session.
   * Enforces single active turn (no hidden internal queue).
   */
  async runTask({ taskId, prompt, context = {}, mcpServers } = {}) {
    if (!taskId || typeof taskId !== 'string') {
      throw new Error('taskId is required');
    }
    if (this.isBusy) {
      throw new Error(`RUNTIME_BUSY: active task ${this._activeTask.taskId} must finish before starting ${taskId}`);
    }
    if (!this._sessionId) {
      await this.createSession({ cwd: context.cwd || this.cwd, ...(mcpServers ? { mcpServers } : {}) });
    }

    const record = {
      taskId,
      sessionId: this._sessionId,
      chunks: [],
      toolCalls: [],
      approvals: [],
      settled: false,
      state: 'running',
      error: null,
    };
    this._activeTask = record;
    this.emit('lifecycle', { taskId, state: 'running', runtime: 'opencode' });

    try {
      const blocks = [{ type: 'text', text: String(prompt) }];
      if (context && Object.keys(context).length > 0) {
        blocks.push({
          type: 'text',
          text: JSON.stringify(context),
          annotations: { audience: ['assistant'] },
        });
      }
      const result = await this._rpc('session/prompt', {
        sessionId: this._sessionId,
        prompt: blocks,
      });

      if (record.settled) {
        return this._snapshot(record);
      }
      const stopReason = result?.stopReason || 'end_turn';
      const terminal = stopReason === 'cancelled' ? 'cancelled' : 'completed';
      return this._finishActiveTask(terminal, { stopReason });
    } catch (err) {
      if (record.settled) {
        return this._snapshot(record);
      }
      const msg = redactSecrets(err?.message || String(err));
      return this._finishActiveTask('failed', { error: msg });
    }
  }

  /**
   * Stop the currently running task mid-turn via ACP `session/cancel`.
   */
  async stopTask(taskId) {
    if (!this._activeTask) {
      return { stopped: false, reason: 'NO_ACTIVE_TASK' };
    }
    if (taskId && this._activeTask.taskId !== taskId) {
      throw new Error(`TASK_MISMATCH: active=${this._activeTask.taskId}, requested=${taskId}`);
    }
    this._notify('session/cancel', { sessionId: this._sessionId });
    return { stopped: true, taskId: this._activeTask.taskId };
  }

  async close() {
    this._closed = true;
    if (this._rl) {
      this._rl.close();
      this._rl = null;
    }
    if (this._proc) {
      this._proc.kill('SIGTERM');
      this._proc = null;
    }
    this._sessionId = null;
  }

  _finishActiveTask(terminalState, meta = {}) {
    const record = this._activeTask;
    if (!record || record.settled) {
      return record ? this._snapshot(record) : null;
    }
    record.settled = true;
    record.state = terminalState;
    record.error = meta.error || null;
    this._activeTask = null;
    this.emit('lifecycle', {
      taskId: record.taskId,
      state: terminalState,
      runtime: 'opencode',
      ...meta,
    });
    return this._snapshot(record);
  }

  _snapshot(record) {
    return {
      taskId: record.taskId,
      sessionId: record.sessionId,
      state: record.state,
      text: record.chunks.join(''),
      toolCalls: [...record.toolCalls],
      approvals: [...record.approvals],
      error: record.error,
    };
  }

  _rpc(method, params) {
    if (!this._proc || !this._proc.stdin.writable) {
      return Promise.reject(new Error('ACP process is not running'));
    }
    const id = this._nextId++;
    const payload = JSON.stringify({ jsonrpc: '2.0', id, method, params });
    return new Promise((resolve, reject) => {
      this._pending.set(id, { resolve, reject });
      this._proc.stdin.write(`${payload}\n`);
    });
  }

  _notify(method, params) {
    if (!this._proc || !this._proc.stdin.writable) {
      return;
    }
    const payload = JSON.stringify({ jsonrpc: '2.0', method, params });
    this._proc.stdin.write(`${payload}\n`);
  }

  _reply(id, result, error = null) {
    if (!this._proc || !this._proc.stdin.writable) {
      return;
    }
    const frame = error
      ? { jsonrpc: '2.0', id, error: { code: -32000, message: redactSecrets(String(error)) } }
      : { jsonrpc: '2.0', id, result };
    this._proc.stdin.write(`${JSON.stringify(frame)}\n`);
  }

  async _handleLine(line) {
    const trimmed = line.trim();
    if (!trimmed) {
      return;
    }
    let msg;
    try {
      msg = JSON.parse(trimmed);
    } catch {
      this.emit('stderr', redactSecrets(trimmed));
      return;
    }

    // Response to our outbound request
    if (msg.id !== undefined && !msg.method) {
      const entry = this._pending.get(msg.id);
      if (!entry) {
        return;
      }
      this._pending.delete(msg.id);
      if (msg.error) {
        entry.reject(new Error(redactSecrets(msg.error.message || 'ACP_RPC_ERROR')));
      } else {
        entry.resolve(msg.result);
      }
      return;
    }

    // Inbound notification from ACP agent (`session/update`)
    if (msg.method === 'session/update' && msg.id === undefined) {
      const update = msg.params?.update || {};
      if (this._activeTask) {
        if (update.sessionUpdate === 'agent_message_chunk' && update.content?.type === 'text') {
          const safeText = redactSecrets(update.content.text || '');
          this._activeTask.chunks.push(safeText);
          this.emit('delta', { taskId: this._activeTask.taskId, text: safeText });
        } else if (update.sessionUpdate === 'tool_call' || update.sessionUpdate === 'tool_call_update') {
          const entry = {
            toolCallId: update.toolCallId,
            title: update.title,
            kind: update.kind,
            status: update.status,
          };
          this._activeTask.toolCalls.push(entry);
          this.emit('tool_call', { taskId: this._activeTask.taskId, ...entry });
        }
      }
      return;
    }

    // Inbound request from ACP agent: approval / permission prompt.
    // ACP reply shape: { outcome: { outcome: 'selected', optionId } | { outcome: 'cancelled' } }
    if (msg.method === 'session/request_permission' && msg.id !== undefined) {
      const req = msg.params || {};
      const options = Array.isArray(req.options) ? req.options : [];
      const pick = (kind) => options.find((o) => o.kind === kind)?.optionId;
      let approved = false;
      if (this.onApprovalRequest) {
        try {
          const decision = await this.onApprovalRequest({
            taskId: this._activeTask?.taskId || null,
            ...req,
          });
          approved = Boolean(decision?.approved);
        } catch {
          approved = false;
        }
      }
      if (this._activeTask) {
        this._activeTask.approvals.push({ toolCall: req.toolCall, approved });
      }
      this.emit('approval', { taskId: this._activeTask?.taskId || null, approved });
      const optionId = approved ? pick('allow_once') || pick('allow_always') : pick('reject_once') || pick('reject_always');
      this._reply(msg.id, {
        outcome: optionId ? { outcome: 'selected', optionId } : { outcome: 'cancelled' },
      });
      return;
    }

    // Any other inbound request (fs/*, terminal/*) is not offered by this client.
    if (msg.method && msg.id !== undefined) {
      this._reply(msg.id, null, `METHOD_NOT_SUPPORTED: ${msg.method}`);
    }
  }
}

/**
 * Runtime Switcher contract for Issue #231:
 * - Lists installed runtimes (e.g. `codex`, `opencode`).
 * - Blocks switching while any task is running (`RUNTIME_BUSY`).
 * - Preserves conversation history and drafts across runtime switches.
 */
export class RuntimeSwitcher {
  constructor({ installed = ['codex', 'opencode'], active = 'codex', isBusy = () => false } = {}) {
    if (!installed.includes(active)) {
      throw new Error(`Active runtime '${active}' is not installed`);
    }
    this._installed = [...new Set(installed)];
    this._active = active;
    this._isBusy = isBusy;
    this.history = [];
    this.drafts = new Map();
  }

  list() {
    return [...this._installed];
  }

  current() {
    return this._active;
  }

  appendMessage(entry) {
    this.history.push({ ...entry, runtime: this._active });
  }

  setDraft(threadId, text) {
    this.drafts.set(threadId, text);
  }

  getDraft(threadId) {
    return this.drafts.get(threadId) || '';
  }

  select(targetRuntime) {
    if (this._isBusy()) {
      throw new Error('RUNTIME_BUSY: Tasks are still running or queued. Switch runtimes after they finish.');
    }
    if (!this._installed.includes(targetRuntime)) {
      throw new Error(`UNKNOWN_RUNTIME: '${targetRuntime}' is not installed`);
    }
    const previous = this._active;
    this._active = targetRuntime;
    return {
      previous,
      active: this._active,
      historyCount: this.history.length,
      draftCount: this.drafts.size,
    };
  }
}
