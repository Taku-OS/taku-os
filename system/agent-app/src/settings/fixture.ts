/**
 * Deterministic gateway answers for the web catalog's Settings shots (`/components?settings=…`).
 * Never used on a device. [variant] picks a state: `signed-out`, `taku-off`, `claude`, `empty`.
 */
import {AgentGatewayError, type AgentAction} from '../native/agent';
import type {Gateway} from './kit';

const day = 24 * 60 * 60 * 1000;

export function createSettingsFixture(variant: string): Gateway {
  const now = Date.UTC(2026, 11, 21, 9, 30);
  const signedOut = variant === 'signed-out';
  const system = {
    enabled: variant !== 'taku-off',
    assistScreenshotsEnabled: true,
    assistantMode: variant === 'claude' ? 'magpie' : 'openai',
    jevEnabled: true,
    assistantModel: 'gpt-6.1-terra',
    connected: true,
    audioAvailable: true,
    models: [
      {id: 'group/route-assistant', name: 'Main assistant model', textInput: true, imageInput: true},
      {id: 'group/route-vision', name: 'Image model', textInput: true, imageInput: true},
      {id: 'group/route-memory', name: 'Text model', textInput: true},
      {id: 'group/taku-memory-jev', name: 'Memory model', kind: 'decision', textInput: true},
      {id: 'openai/gpt-6.1-terra', name: 'GPT-6.1 Terra'}, {id: 'openai/gpt-6-luna', name: 'GPT-6 Luna'},
    ],
    groups: [
      {id: 'route-assistant', name: 'Main assistant model', members: ['openai/gpt-6.1-terra']},
      {id: 'route-vision', name: 'Image model', members: ['openai/gpt-6.1-terra', 'openai/gpt-6-luna']},
      {id: 'route-memory', name: 'Text model', members: ['openai/gpt-6-luna']},
      {id: 'taku-memory-jev', name: 'Taku Memory', members: ['openai/gpt-6-luna']},
    ],
    bindings: {
      assistant: 'group/route-assistant', 'ime.vision': 'group/route-vision', screen: 'group/route-vision',
      'memory.text': 'group/route-memory', jev: 'group/taku-memory-jev', 'org.agentos.assistant.text': 'group/route-memory',
    },
    apps: [
      {id: 'agent-ui', name: 'Agent UI cards', enabled: true}, {id: 'ime', name: 'Input method', enabled: true},
      {id: 'memory', name: 'Memory', enabled: true}, {id: 'org.agentos.audio', name: 'Taku Audio', enabled: false},
    ],
    usage: variant === 'empty' ? [] : [
      {consumer: 'memory', model: 'openai/gpt-6-luna', at: now - 20 * 60 * 1000, elapsedMs: 1200, status: 'completed'},
      {consumer: 'ime', model: 'group/route-vision', at: now - 90 * 60 * 1000, elapsedMs: 2400, status: 'completed'},
      {consumer: 'agent-ui', model: 'openai/gpt-6.1-terra', at: now - 2 * 60 * 60 * 1000, elapsedMs: 30000, status: 'failed', code: 'timeout'},
      {consumer: 'memory', model: 'openai/gpt-6-luna', at: now - day - 3600_000, elapsedMs: 900, status: 'completed'},
    ],
    providers: [{name: 'OpenRouter', configured: true}],
    takuAccount: signedOut ? {authState: 'signed_out', providerRegistered: false}
      : {authState: 'signed_in', email: 'alex@taku.ai', providerRegistered: true, creditsBalance: 42.5},
  };
  const runtime = (id: string, name: string, account: Record<string, unknown>, extra: Record<string, unknown> = {}) =>
    ({id, name, transport: id === 'codex' ? 'app_server' : 'acp_stdio', endpoint: '', builtIn: true, installed: true, running: false, ready: true,
      version: '1.0', capabilities: {mcpTools: true, streamingText: true}, account: {id, ...account}, ...extra});
  const runtimes = {
    active: variant === 'claude' ? 'claude' : 'codex',
    runtimes: [
      runtime('codex', 'Codex', {connectionMode: 'direct', authKind: 'subscription', configured: true, supportsSubscription: true,
        subscription: {supported: true, connected: true, phase: 'connected', plan: 'pro'}}),
      runtime('claude', 'Claude Code', {connectionMode: variant === 'claude' ? 'magpie' : 'direct', authKind: 'api_key', configured: true,
        keyMasked: 'sk-ant-…4f2a', magpieModel: 'openai/gpt-6-luna', supportsSubscription: true, subscriptionLabel: 'Claude subscription',
        subscription: {supported: true, connected: false, phase: 'idle'}}),
      runtime('dsh', 'DeepSeek Harness', {connectionMode: 'direct', authKind: 'none', configured: false, supportsSubscription: false}),
      runtime('acp:host-claude', 'Host Claude', {connectionMode: 'direct', configured: false}, {builtIn: false, transport: 'acp_tcp', endpoint: '127.0.0.1:3435'}),
    ],
  };
  const answers: Partial<Record<AgentAction | string, unknown>> = {
    readSystemAi: system,
    'runtime/list': runtimes,
    takuAccountRead: system.takuAccount,
    'accounts/read': {connected: true, phase: 'connected', kind: 'chatgpt', plan: 'pro', code: '', url: ''},
    'accounts/keys': {keys: [{id: 'k1', ref: 'r1', name: 'Personal', masked: 'sk-or-…9c1d', provider: 'openrouter'}]},
    'accounts/agyRead': {state: 'ready', checking: false, installed: true, configured: true, models: ['gemini-3-pro'], defaultModel: 'gemini-3-pro',
      plan: 'Google AI Pro', restingUntil: '', assistantModel: '', active: false, signIn: {phase: 'idle', url: '', error: ''}},
    readAppPermissions: {revision: 1, mode: 'deny', allowRootInYolo: false, apps: [], recentEvents: []},
    'manageSystemAi:readConnection': {mode: system.assistantMode, model: 'openai/gpt-6-luna', running: true, message: '', version: '0.1.2204',
      models: [{id: 'openai/gpt-6.1-terra', name: 'GPT-6.1 Terra'}, {id: 'openai/gpt-6-luna', name: 'GPT-6 Luna'}]},
    'manageSystemAi:readAccount': {connected: true, type: 'chatgpt', planType: 'pro', requiresOpenaiAuth: false},
    'manageSystemAi:readLimits': {limits: [
      {key: 'usedPercent', label: 'rateLimits.primary.usedPercent', value: 19},
      {key: 'windowDurationMins', label: 'rateLimits.primary.windowDurationMins', value: 300},
      {key: 'resetsAt', label: 'rateLimits.primary.resetsAt', value: Math.round((now + 3 * 3600_000) / 1000)},
      {key: 'usedPercent', label: 'rateLimits.secondary.usedPercent', value: 84},
      {key: 'windowDurationMins', label: 'rateLimits.secondary.windowDurationMins', value: 10080},
      {key: 'resetsAt', label: 'rateLimits.secondary.resetsAt', value: Math.round((now + 4 * day) / 1000)},
    ], usage: [{key: 'totalTokens', label: 'totals.totalTokens', value: 1284500}, {key: 'inputTokens', label: 'totals.inputTokens', value: 1020000}]},
    'manageSystemAi:readJev': {enabled: true, selected: 'group/taku-memory-jev', models: []},
  };
  return async <T,>(action: AgentAction, params: Record<string, unknown> = {}) => {
    const key = action === 'manageSystemAi' ? `${action}:${String(params.operation)}` : action;
    if (key === 'events') throw new AgentGatewayError('offline', 'OFFLINE');
    if (!(key in answers)) return {} as T;
    return structuredClone(answers[key]) as T;
  };
}
