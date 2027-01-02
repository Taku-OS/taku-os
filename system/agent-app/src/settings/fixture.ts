/**
 * Deterministic gateway answers for the web catalog's Settings shots (`/components?settings=…`).
 * Never used on a device. [variant] picks a state: `signed-out`, `taku-off`, `claude`, `empty`, and for the
 * sign-in steps `code` (a device code showing), `browser` (waiting for the browser) and `failed` (a
 * sign-in that did not finish).
 */
import {AgentGatewayError, type AgentAction} from '../native/agent';
import type {Gateway} from './kit';
import type {DeviceGateway} from '../native/deviceSettings';

const day = 24 * 60 * 60 * 1000;

export function createSettingsFixture(variant: string): Gateway {
  const now = Date.UTC(2026, 11, 21, 9, 30);
  const signedOut = variant === 'signed-out';
  // The runtime and Gemini sign-ins: not started, showing a device code, or waiting on the browser.
  const signIn = signedOut ? 'idle' : variant === 'code' || variant === 'browser' ? 'pending' : variant === 'failed' ? 'failed' : '';
  const code = variant === 'code' ? 'FXA5-TIRRG' : '';
  const chatGpt = !signIn ? {connected: true, phase: 'connected', kind: 'chatgpt', plan: 'pro', code: '', url: ''}
    : {connected: false, phase: signIn, kind: '', plan: '', code, url: signIn === 'pending' ? 'https://auth.openai.com/codex/device' : ''};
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
      : {
          authState: 'signed_in',
          email: 'alex@taku.ai',
          providerRegistered: true,
          creditsBalance: 648.5,
          creditsPools: {
            monthly: {remaining: 320, cap: 500, resetsAt: '2027-01-01T00:00:00.000Z'},
            extraUsage: {remaining: 328.5, nextExpiryAt: '2027-06-15T00:00:00.000Z'},
          },
        },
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
        subscription: {supported: true, connected: false, phase: signIn || 'idle', code,
          url: signIn === 'pending' ? 'https://claude.ai/oauth/authorize' : ''}}),
      runtime('dsh', 'DeepSeek Harness', {connectionMode: 'direct', authKind: 'none', configured: false, supportsSubscription: false}),
      runtime('acp:host-claude', 'Host Claude', {connectionMode: 'direct', configured: false}, {builtIn: false, transport: 'acp_tcp', endpoint: '127.0.0.1:3435'}),
    ],
  };
  const answers: Partial<Record<AgentAction | string, unknown>> = {
    readSystemAi: system,
    'runtime/list': runtimes,
    takuAccountRead: system.takuAccount,
    'accounts/read': chatGpt,
    'accounts/refresh': chatGpt,
    'accounts/keys': {keys: [{id: 'k1', ref: 'r1', name: 'Personal', masked: 'sk-or-…9c1d', provider: 'openrouter'}]},
    'accounts/agyRead': {state: 'ready', checking: false, installed: true, configured: true, models: ['gemini-3-pro'], defaultModel: 'gemini-3-pro',
      plan: 'Google AI Pro', restingUntil: '', assistantModel: '', active: false, signIn: {phase: 'idle', url: '', error: ''},
      ...(signIn ? {state: 'needs_login', configured: false, plan: '',
        signIn: {phase: signIn, url: signIn === 'pending' ? 'https://accounts.google.com/o/oauth2/auth' : '', error: ''}} : {})},
    readAppPermissions: {revision: 1, mode: 'deny', allowRootInYolo: false, apps: [], recentEvents: []},
    'manageSystemAi:readConnection': {mode: system.assistantMode, model: 'openai/gpt-6-luna', running: true, message: '', version: '0.1.2204', defaultModel: 'gpt-6.1',
      models: [{id: 'openai/gpt-6.1-terra', name: 'GPT-6.1 Terra'}, {id: 'openai/gpt-6-luna', name: 'GPT-6 Luna'}]},
    'manageSystemAi:readAccount': {connected: true, type: 'chatgpt', planType: 'pro', requiresOpenaiAuth: false},
    'composer/options/read': {threadId: null, options: {}, effective: {model: 'gpt-6.1'},
      models: [{model: 'gpt-6.1', displayName: 'GPT-6.1'}, {model: 'gpt-6.1-mini', displayName: 'GPT-6.1 mini'}]},
    'manageSystemAi:readLimits': {limits: [
      {key: 'usedPercent', label: 'rateLimits.primary.usedPercent', value: 19},
      {key: 'windowDurationMins', label: 'rateLimits.primary.windowDurationMins', value: 300},
      {key: 'resetsAt', label: 'rateLimits.primary.resetsAt', value: Math.round((now + 3 * 3600_000) / 1000)},
      {key: 'usedPercent', label: 'rateLimits.secondary.usedPercent', value: 84},
      {key: 'windowDurationMins', label: 'rateLimits.secondary.windowDurationMins', value: 10080},
      {key: 'resetsAt', label: 'rateLimits.secondary.resetsAt', value: Math.round((now + 4 * day) / 1000)},
    ], usage: [{key: 'totalTokens', label: 'totals.totalTokens', value: 1284500}, {key: 'inputTokens', label: 'totals.inputTokens', value: 1020000}]},
    'manageSystemAi:readJev': {enabled: true, selected: 'group/taku-memory-jev', models: []},
    'workspaces/list': {policy: {revision: 3, allowBackground: true, maxActiveScreens: 2, blockedPackages: [], jevCloseEnabled: true},
      limits: {maxActiveScreens: {min: 1, max: 4}}, screens: variant === 'empty' ? [] : [
        {threadId: '0b5a7c1e-2f4d-4c8a-9e1f-3a2b4c5d6e7f', screenKey: 'task-0123456789abcdef0123', generation: '1f2e3d4c-5b6a-4987-8a1b-2c3d4e5f6a7b',
          packageName: 'com.figma.mirror', appLabel: 'Figma', taskTitle: 'Export the onboarding frames', status: 'running', controlOwner: 'agent',
          controlRevision: 1, admitted: true, activeTurnId: 'turn-1'}]},
  };
  return async <T,>(action: AgentAction, params: Record<string, unknown> = {}) => {
    const key = action === 'manageSystemAi' ? `${action}:${String(params.operation)}` : action === 'accounts/agyRefresh' ? 'accounts/agyRead' : action;
    if (key === 'events') throw new AgentGatewayError('offline', 'OFFLINE');
    if (!(key in answers)) return {} as T;
    return structuredClone(answers[key]) as T;
  };
}

/** Taku Audio and keyboard answers for the catalog's Voice and Keyboard shots. */
export function createDeviceFixture(): DeviceGateway {
  const key = (masked: string | null) => ({configured: masked !== null, masked, error: null});
  const audio = {
    enabled: true, audioEnabled: true, systemRevision: 1, audioRevision: 1,
    reading: {'en-US': {voiceId: 'en-US-local-0', speed: 1}, 'zh-CN': {voiceId: 'zh-CN-local-3', speed: 1.25}},
    dictation: {'assistant-entry': {primaryProfileId: 'zipformer', fallbackProfileId: 'fal-whisper', language: 'system', resolvedLanguage: 'zh-CN',
      isDefault: false, error: null, backends: [
        {profileId: 'zipformer', languages: ['zh-CN', 'en-US'], processing: 'LOCAL', available: true, unavailableReasons: []},
        {profileId: 'fal-whisper', languages: ['zh-CN', 'en-US'], processing: 'CLOUD_AUDIO', available: true, unavailableReasons: []}]}},
    fal: {...key('fal-…7c2e'), model: 'kotoba', models: [{id: 'kotoba', name: 'Kotoba STS'}, {id: 'grok', name: 'Grok Voice'}, {id: 'whisper', name: 'Whisper'}]},
    live: {configured: true, profileId: 'fal-grok', allowLockedReads: true, error: null, gemini: key(null), moss: key('moss-…11ab'),
      qwen: {...key('sk-…90ef'), workspace: 'ws-example'}, chatgptLiveSignedIn: false,
      local: {configured: true, endpoint: 'https://studio.lan/v1', model: 'qwen3-vl', key: key(null)},
      profiles: [['skydive', 'chatgpt'], ['qwen-omni', 'qwen'], ['moss-live', 'moss'], ['gemini-live', 'gemini'], ['fal-grok', 'fal'], ['local', 'local']]
        .map(([profileId, account]) => ({profileId, account, configured: !['chatgpt', 'gemini'].includes(account)}))},
    wake: {enabled: true, allowWhenLocked: false, state: 'listening', blockedReason: null},
    localVoices: [{id: 'zh-CN-local-3', language: 'zh-CN', label: 'Chinese female voice 1'}, {id: 'zh-CN-local-58', language: 'zh-CN', label: 'Chinese male voice 1'},
      {id: 'en-US-local-0', language: 'en-US', label: 'American English female voice 1'}, {id: 'en-US-local-1', language: 'en-US', label: 'American English female voice 2'}],
  };
  const page = {target: 'com.google.android.youtube', language: 'en-US', targetLanguage: 'zh-CN', profileId: 'fal-grok', voiceId: 'eve',
    voices: [{id: 'eve', label: 'Eve'}, {id: 'ara', label: 'Ara'}]};
  const translation = {
    video: {...page, speech: true, replace: false},
    call: {...page, target: 'com.whatsapp', profileId: 'fal-kotoba', voiceId: '', voices: [{id: '', label: ''}], outgoingProfileId: 'local-hybrid',
      outgoingVoiceId: '', outgoingVoices: [{id: '', label: '', followsReading: true}, {id: 'en-US-local-0', label: 'American English female voice 1'}]},
    languages: ['en-US', 'zh-CN', 'ja-JP', 'ko-KR'], profiles: {video: ['fal-kotoba', 'fal-grok', 'local-hybrid', 'fal-whisper'], call: ['fal-kotoba', 'fal-grok', 'local-hybrid']},
    apps: [{package: 'com.whatsapp', label: 'WhatsApp'}, {package: 'com.google.android.youtube', label: 'YouTube'}],
    overlay: {enabled: true, permitted: true}, session: {active: false, status: '', page: null},
  };
  const keyboard = {enabled: true, model: '', apps: ['com.whatsapp'], sceneGroup: {id: 'route-vision', name: 'Image model'},
    models: [{id: 'openai/gpt-6.1-terra', name: 'GPT-6.1 Terra'}],
    candidates: [{package: 'com.whatsapp', label: 'WhatsApp'}, {package: 'com.slack', label: 'Slack'}, {package: 'org.thoughtcrime.securesms', label: 'Signal'}]};
  return {
    audio: async <T,>(request: Record<string, unknown>) => structuredClone(String(request.action).endsWith('Translation') ? translation : audio) as T,
    keyboard: async <T,>() => structuredClone(keyboard) as T,
    memoryName: async <T,>() => ({userName: 'Alex'}) as T,
    audioKey: async <T,>() => structuredClone(audio) as T,
    permissions: () => ({microphone: true, notifications: true}),
    requestPermissions: async () => undefined,
    ensureWake: async () => undefined,
    openPage: async () => undefined,
  };
}
