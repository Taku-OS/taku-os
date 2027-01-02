/**
 * Settings data as the system gateway reports it, and the pure rules the pages show it by. No
 * React here, so `model.test.mjs` covers them on the host.
 */
import type {Language} from '../i18n';
import type {AccountText} from '../i18n/accounts';
import type {SettingsText} from '../i18n/settings';
import {hasSettingsText} from '../i18n/settings';
import type {PageRef} from './kit';

export const TAKU_API_KEYS_URL = 'https://taku.ai/console/api-keys';

export type SystemAiModel = {id: string; name: string; kind?: string; textInput?: boolean; imageInput?: boolean};
export type ModelGroup = {id: string; name?: string; members: string[]};
export type UsageRecord = {consumer: string; model: string; at: number; elapsedMs: number; status: string; code?: string};
export type TakuCreditsPools = {
  monthly?: {remaining: number; cap: number; resetsAt?: string | null} | null;
  extraUsage?: {remaining: number; nextExpiryAt?: string | null} | null;
};
export type TakuAccountSummary = {
  authState: string;
  email?: string | null;
  providerRegistered?: boolean;
  transientOffline?: boolean;
  creditsBalance?: number | null;
  creditsUpdatedAt?: number;
  creditsPools?: TakuCreditsPools | null;
  relayGeneration?: string | null;
};

/** Match OnboardingRules.isNameSet: Memory uses 我 for an unset name. */
export function preferredName(userName?: string | null): string {
  const name = userName?.trim() ?? '';
  return name === '我' ? '' : name;
}

/** The native balance is memory-only. Don't turn the three-second Settings poll into a network poll. */
export function createCreditsRefresh() {
  let last: {session: string; at: number} | undefined;
  let pending = false;
  return (account: TakuAccountSummary | undefined, now: number, refresh: () => Promise<void>) => {
    if (pending || account?.authState !== 'signed_in') return;
    const updated = account.creditsUpdatedAt ?? 0;
    if (typeof account.creditsBalance === 'number' && updated > 0 && now >= updated && now - updated < 300_000) return;
    const session = account.relayGeneration ?? account.email ?? '';
    if (last?.session === session && now >= last.at && now - last.at < 60_000) return;
    last = {session, at: now};
    pending = true;
    return refresh().finally(() => { pending = false; });
  };
}

/** An account read may predate an automatic refresh. Never borrow a balance from another session. */
export function latestCredits(account: TakuAccountSummary, shared?: TakuAccountSummary): TakuAccountSummary {
  if (shared?.authState === 'signed_in' && account.authState === 'signed_in'
    && shared.relayGeneration === account.relayGeneration && shared.email === account.email
    && (shared.relayGeneration || shared.email) && (shared.creditsUpdatedAt ?? 0) > (account.creditsUpdatedAt ?? 0)) return shared;
  return account;
}

const enMonths = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

/** Clean credit figure: drop `.00` on whole amounts, keep two decimals otherwise. */
export function formatCreditsAmount(value: number): string {
  if (!Number.isFinite(value)) return '0';
  const rounded = Math.round(value * 100) / 100;
  return Number.isInteger(rounded) ? String(rounded) : rounded.toFixed(2);
}

/** Formats an ISO timestamp as a short UTC month/day label for pool reset & expiry notes. */
export function formatShortMonthDay(iso: string | null | undefined, language: Language): string | null {
  if (!iso) return null;
  const ms = Date.parse(iso);
  if (!Number.isFinite(ms)) return null;
  const date = new Date(ms);
  const month = date.getUTCMonth();
  const day = date.getUTCDate();
  return language === 'zh' ? `${month + 1}月${day}日` : `${enMonths[month]} ${day}`;
}

export type TakuCreditsDisplayRow = {
  key: 'monthly' | 'extraUsage' | 'total';
  label: string;
  value: string;
  note?: string;
  noteTone?: 'secondary' | 'destructive';
};

/**
 * Dual-pool rows (Monthly Credits + Extra Usage) when `/payment/balance` reports `pools`; falls
 * back to the single Taku Credits total row before balance loads or on older responses.
 */
export function takuCreditsRows(
  credits: TakuAccountSummary | null | undefined,
  loadingCredits: boolean,
  language: Language,
  t: AccountText,
): TakuCreditsDisplayRow[] {
  const availability = !credits ? undefined : credits.transientOffline ? t('takuOffline')
    : credits.providerRegistered ? undefined : t('takuConnecting');
  const availabilityTone: 'secondary' | 'destructive' = credits?.transientOffline ? 'destructive' : 'secondary';
  const pools = credits?.creditsPools;
  if (pools && (pools.monthly || pools.extraUsage)) {
    const rows: TakuCreditsDisplayRow[] = [];
    if (pools.monthly) {
      const remaining = formatCreditsAmount(pools.monthly.remaining);
      const hasCap = Number.isFinite(pools.monthly.cap) && pools.monthly.cap > 0;
      const value = hasCap
        ? t('takuMonthlyRatio', {remaining, cap: formatCreditsAmount(pools.monthly.cap)})
        : t('takuBalance', {balance: remaining});
      const resetDate = formatShortMonthDay(pools.monthly.resetsAt, language);
      rows.push({
        key: 'monthly',
        label: t('takuMonthlyCredits'),
        value,
        note: resetDate ? t('takuResetsOn', {date: resetDate}) : undefined,
        noteTone: 'secondary',
      });
    }
    if (pools.extraUsage) {
      const remaining = formatCreditsAmount(pools.extraUsage.remaining);
      const expiryDate = pools.extraUsage.remaining > 0
        ? formatShortMonthDay(pools.extraUsage.nextExpiryAt, language)
        : null;
      rows.push({
        key: 'extraUsage',
        label: t('takuExtraUsage'),
        value: t('takuBalance', {balance: remaining}),
        note: expiryDate ? t('takuEarliestExpiry', {date: expiryDate}) : undefined,
        noteTone: 'secondary',
      });
    }
    if (availability && rows.length > 0) {
      const last = rows[rows.length - 1];
      rows[rows.length - 1] = {
        ...last,
        note: last.note ? `${last.note} · ${availability}` : availability,
        noteTone: availabilityTone,
      };
    }
    return rows;
  }

  const balance = typeof credits?.creditsBalance === 'number'
    ? t('takuBalance', {balance: credits.creditsBalance.toFixed(2)})
    : t(loadingCredits ? 'takuBalanceLoading' : 'takuBalanceUnknown');
  return [{
    key: 'total',
    label: t('takuTitle'),
    value: balance,
    note: availability,
    noteTone: availabilityTone,
  }];
}

/** `readSystemAi`. */
export type SystemAiState = {
  enabled: boolean;
  assistScreenshotsEnabled: boolean;
  assistantMode: string;
  jevEnabled: boolean;
  models: SystemAiModel[];
  groups: ModelGroup[];
  bindings: Record<string, string>;
  assistantModel: string;
  connected: boolean;
  apps: {id: string; name: string; enabled: boolean}[];
  usage: UsageRecord[];
  audioAvailable: boolean;
  providers: {name: string; configured: boolean}[];
  takuAccount?: TakuAccountSummary;
};

/** `manageSystemAi readConnection`: the main assistant's model service while Codex runs it. */
export type Connection = {mode: string; model: string; models: SystemAiModel[]; running: boolean; message: string; version: string; defaultModel?: string};

/** composer/options/read for a new conversation, including the runtime's resolved fallback. */
export type AssistantCatalog = {
  /** The saved choices; `model` is the one `setAssistantModel` saved, null when following the default. */
  options?: {model?: string | null};
  effective: {model: string | null};
  models: {model: string; displayName?: string; isDefault?: boolean}[];
};

export function chatGptChoices(catalog: AssistantCatalog | null) {
  if (!catalog) return [];
  const saved = !!catalog.options?.model;
  return catalog.models.map(item => {
    const selected = item.model === catalog.effective.model;
    return {
      key: item.model,
      label: item.displayName || item.model,
      selected,
      // Selecting the default model again restores automatic selection.
      override: item.isDefault ? '' : item.model,
      // The default is checked while a saved choice still pins it (the saved model became the default,
      // or a stale one fell back to it): a tap on it clears that choice.
      reselect: selected && !!item.isDefault && saved,
    };
  });
}

/** Whether a tap on a model row does anything: an unselected model, a sign-in, or clearing a pinned default. */
export function choicePressable(choice: {selected: boolean; signIn?: boolean; reselect?: boolean}) {
  return !!choice.signIn || !choice.selected || !!choice.reselect;
}

/**
 * The active runtime, once `runtime/list` has been read and lists it; null while loading, after a
 * failed read, or when the list names an active runtime it does not contain. Model choices are
 * written for this runtime, so none are offered without it.
 */
export function activeRuntime(list: RuntimeList | null) {
  return list?.runtimes.find(runtime => runtime.id === list.active) ?? null;
}

/** `runtime/list`, one runtime. */
export type RuntimeAccount = {
  id?: string;
  provider?: string;
  connectionMode?: string;
  authMode?: string;
  authKind?: string;
  configured?: boolean;
  magpieModel?: string;
  openCode?: boolean;
  directModel?: string;
  /** Account-scoped model IDs discovered by the standalone agy host. */
  models?: string[];
  goModel?: string;
  goModels?: string[];
  keyMasked?: string;
  baseUrl?: string;
  supportsSubscription?: boolean;
  subscriptionLabel?: string;
  subscription?: {supported?: boolean; connected?: boolean; phase?: string; operation?: string; plans?: number[]; error?: string; plan?: string; code?: string; url?: string};
};
export type AgentRuntime = {
  id: string;
  name: string;
  transport?: string;
  command?: string;
  endpoint?: string;
  useMagpie?: boolean;
  builtIn?: boolean;
  installed?: boolean;
  running?: boolean;
  ready?: boolean;
  version?: string;
  hasToken?: boolean;
  capabilities?: Record<string, boolean>;
  account?: RuntimeAccount;
  /** Present for independently updatable runtimes. version above is the active version. */
  update?: {
    state: string;
    version?: string;
    quote?: string;
    totalBytes?: number;
    downloadedBytes?: number;
    requiredRom?: string;
    error?: string;
  };
  download?: {
    state: string;
    totalBytes: number;
    downloadedBytes: number;
    remainingBytes: number;
    transferredBytes?: number;
    updateTransferredBytes?: number;
    costConfirmed?: boolean;
    error?: string;
    busy: boolean;
  };
};
export type RuntimeList = {
  active: string;
  runtimes: AgentRuntime[];
  autoUpdate?: boolean;
  lastUpdateCheckAt?: number;
  nextAutoUpdateCheckAt?: number;
};

export const CODEX = 'codex';
export const AGY = 'agy';

// Older system images include the acronym in the built-in runtime's display name.
export function runtimeName({id, name}: {id: string; name?: string}): string {
  if (id === 'dsh' && (!name || name === 'DeepSeek Harness (DSH)')) return 'DeepSeek Harness';
  if (id === AGY) return AGY;
  if (id === CODEX && !name) return 'Codex';
  return name || id;
}

export const runtimeSize = (bytes: number) => Math.ceil(bytes / 1_000_000) + ' MB';

// The progress row may include cached files. Confirm the amount to download,
// and report the host's actual transfer counters separately from that progress.
export function runtimeCost(runtime: AgentRuntime, bytes: number, t: SettingsText) {
  if (!bytes) return t('rtCached');
  const size = runtime.id === AGY ? t('rtExactSize', {bytes: bytes.toLocaleString()}) : runtimeSize(bytes);
  return t('rtCost', {size});
}

export function runtimeTraffic(runtime: AgentRuntime, t: SettingsText, kind: 'install' | 'update') {
  if (runtime.id !== AGY) return;
  const bytes = kind === 'install' ? runtime.download?.transferredBytes : runtime.download?.updateTransferredBytes;
  if (typeof bytes !== 'number' || !Number.isSafeInteger(bytes) || bytes <= 0) return;
  return t(kind === 'install' ? 'rtTransferred' : 'rtUpdateTransferred', {bytes: bytes.toLocaleString()});
}

/** Only offer a transfer once the broker has checked shared files and quoted its cost. */
export function runtimeDownload(runtime: AgentRuntime, active: boolean, t: SettingsText) {
  const d = runtime.download;
  if (!d || runtime.id === CODEX) return null;
  const size = runtimeSize;
  const remaining = size(d.remainingBytes);
  const cost = d.remainingBytes ? t('rtCost', {size: remaining}) : t('rtCached');
  const checking = d.state === 'checking' || (d.state !== 'unavailable' && d.state !== 'installed' &&
    (d.costConfirmed !== true || !Number.isSafeInteger(d.remainingBytes) || d.remainingBytes < 0));
  const transferring = d.state === 'downloading';
  const pending = checking || transferring || d.busy || d.state === 'pausing' || d.state === 'removing';
  const idle = !pending && ['available', 'paused', 'failed'].includes(d.state);
  const summary = () => {
    switch (d.state) {
      case 'downloading': return d.remainingBytes === 0 ? t('rtVerifying')
        : t('rtProgress', {done: size(d.downloadedBytes), total: size(d.totalBytes)});
      case 'pausing': return t('rtPausing');
      case 'removing': return t('rtRemoving');
      case 'unavailable': return t(d.error === 'RUNTIME_UNAVAILABLE' ? 'rtOffline' : 'rtUnavailable');
      case 'installed': return '';
      default:
        if (checking) return t('rtChecking');
        if (d.busy) return t('rtBusy');
        if (d.state === 'paused') return t('rtPaused', {size: remaining});
        return cost;
    }
  };
  const pause = transferring && !checking && d.remainingBytes > 0;
  const cancel = runtime.id === AGY && !runtime.installed && (pause ||
    (idle && (d.state === 'paused' || (d.state === 'failed' && d.downloadedBytes > 0))));
  return {
    summary: summary(), cost, poll: pending && d.state !== 'unavailable',
    pause, cancel,
    install: idle && !runtime.installed ? t(d.state === 'paused' ? 'rtResume' : d.state === 'failed'
      ? 'retry' : d.remainingBytes ? 'rtDownload' : 'rtInstall') : null,
    remove: !active && !pending && !cancel && (runtime.installed && d.state === 'installed' ||
      (d.state === 'paused' || d.state === 'failed') && d.downloadedBytes > 0),
    fallback: runtime.id !== AGY && active && !runtime.installed && !pending,
  };
}

// A confirmation belongs to the quoted transfer. Re-read before submitting it.
export function acceptsRuntimeQuote(quoted: AgentRuntime, current: AgentRuntime, t: SettingsText): boolean {
  return current.id === quoted.id && !!current.download && !!quoted.download &&
    !!runtimeDownload(current, false, t)?.install && !!runtimeDownload(quoted, false, t)?.install &&
    current.download.remainingBytes <= quoted.download.remainingBytes &&
    (quoted.id !== AGY || (quoted.version === current.version && quoted.download.totalBytes === current.download.totalBytes));
}

export const chatGptAccountPage: PageRef = {name: 'runtime', params: {id: CODEX}};

/** The model-group features the Models page lists. The main assistant and Jev have their own rows. */
export const featureScenes = ['ime.vision', 'screen', 'memory.text', 'org.agentos.assistant.text'] as const;
export const builtInScenes = ['assistant', 'ime.vision', 'screen', 'memory.text', 'jev', 'org.agentos.assistant.text'];

export function sceneName(scene: string, t: SettingsText): string | undefined {
  const key = `scene.${scene}`;
  return hasSettingsText(key) ? t(key) : undefined;
}

/** A group's name for people: built-in names, else its own unless it is an ID or a migrated route. */
export function groupName(group: ModelGroup, t: SettingsText): string {
  const key = `group.${group.id}`;
  if (hasSettingsText(key)) return t(key);
  const name = group.name?.trim();
  if (!name || name === group.id || name.includes('/') || name.startsWith('原有路由') || name.startsWith('Legacy route') || /^route[-/]/.test(name))
    return t('customGroup');
  return name;
}

/** A model's name for people: the catalog's, else the last path part of its ID, capitalized. */
export function modelName(id: string, models: SystemAiModel[], t: SettingsText): string {
  const name = models.find(model => model.id === id)?.name;
  if (name && name !== id && !name.includes('/')) return name;
  const last = id.split('/').pop() || '';
  if (!last || /^(local|model)$/i.test(last)) return t('unnamedModel');
  return last.replace(/[-_]+/g, ' ').replace(/\b\w/g, c => c.toUpperCase()).replace(/\bGpt\b/g, 'GPT');
}

export function boundGroup(state: Pick<SystemAiState, 'bindings' | 'groups'>, scene: string): ModelGroup | undefined {
  const id = state.bindings[scene]?.replace(/^group\//, '');
  return state.groups.find(group => group.id === id);
}

/** Whether [group] can serve [scene], by the capabilities its catalog entry reports. */
export function compatible(scene: string, group: ModelGroup, models: SystemAiModel[]): boolean {
  const model = models.find(item => item.id === `group/${group.id}`);
  if (!model) return false;
  const decision = model.kind === 'decision';
  if (scene === 'jev') return decision && !!model.textInput;
  if (scene === 'memory.text') return !!model.textInput;
  if (decision) return false;
  return !!(scene === 'ime.vision' || scene === 'screen' ? model.imageInput : model.textInput);
}

export type JevChoice = {key: string; label: string; note: string; selected: boolean; bind: {action: 'bindSystemAi' | 'bindSystemAiModel'; params: {scene: 'jev'; group?: string; model?: string}}};

/**
 * What can decide for Jev: the compatible groups, then each decision model none of them serves alone
 * (Taku Credits' jev-latest comes without a group); choosing such a model gives it one.
 */
export function jevChoices(state: Pick<SystemAiState, 'bindings' | 'groups' | 'models'>, t: SettingsText): JevChoice[] {
  const bound = boundGroup(state, 'jev');
  const groups = state.groups.filter(group => compatible('jev', group, state.models));
  const servesOnly = (group: ModelGroup | undefined, id: string) => group?.members?.length === 1 && group.members[0] === id;
  const models = state.models.filter(model => model.kind === 'decision' && model.textInput && !model.id.startsWith('group/')
    && !groups.some(group => servesOnly(group, model.id)));
  return [
    ...groups.map((group): JevChoice => ({key: group.id, label: groupName(group, t), note: membersLine(group, state.models, t), selected: bound?.id === group.id,
      bind: {action: 'bindSystemAi', params: {scene: 'jev', group: group.id}}})),
    ...models.map((model): JevChoice => ({key: model.id, label: modelName(model.id, state.models, t), note: model.id, selected: servesOnly(bound, model.id),
      bind: {action: 'bindSystemAiModel', params: {scene: 'jev', model: model.id}}})),
  ];
}

export type BindingView = {value: string; unavailable: boolean};

export function bindingView(state: Pick<SystemAiState, 'bindings' | 'groups'>, scene: string, t: SettingsText): BindingView {
  if (!state.bindings[scene]) return {value: t('noModelGroup'), unavailable: false};
  const group = boundGroup(state, scene);
  return group ? {value: groupName(group, t), unavailable: false} : {value: t('groupUnavailable'), unavailable: true};
}

/** A group's members in order, by name, for a select row's note. */
export function membersLine(group: ModelGroup, models: SystemAiModel[], t: SettingsText): string {
  return group.members?.length ? group.members.map(id => modelName(id, models, t)).join(' → ') : t('noModels');
}

export type RuntimeStatus = {label: string; tone: 'active' | 'idle' | 'error'; signingIn: boolean; connected: boolean};

const signingInPhases = ['starting', 'pending', 'verifying', 'plan_required'];

/** Keep the standalone catalog separate from the Gemini provider inside Codex. */
export function agyRuntimeView(runtime: AgentRuntime) {
  const account = runtime.account;
  const sub = account?.subscription;
  // A failed status refresh may leave a previous account intact. It can still be
  // refreshed, signed out or reconfigured, but is not eligible for a new switch.
  const connected = runtime.id === AGY && runtime.installed === true && sub?.connected === true &&
    (sub.phase === 'connected' || sub.phase === 'failed');
  const models = connected && Array.isArray(account?.models)
    ? [...new Set(account.models.filter(id => typeof id === 'string' && id.trim().length > 0))] : [];
  // A stale selection stays unavailable until the user picks a model. Never infer a default.
  const selected = models.find(id => id === account?.directModel);
  const ready = !!selected && account?.configured === true && sub?.phase === 'connected' && !sub.error;
  return {connected, models, selected, ready};
}

export function agyModelParams(directModel: string) {
  return {id: AGY, connectionMode: 'direct', authKind: 'subscription', directModel};
}

/** Only the selected runtime's account matters. A stopped process can still be signed in.
 * Custom bridges own their authentication outside Settings, except for local OpenCode. */
export function runtimeSetupReminder(list: RuntimeList | null) {
  const runtime = activeRuntime(list);
  const account = runtime?.account;
  if (!runtime || !account || (runtime.builtIn === false && !account.openCode)) return null;
  const phase = account.subscription?.phase;
  if (phase === 'loading' || signingInPhases.includes(phase ?? '')) return {state: 'checking'} as const;
  // The broker resolves the selected route (subscription, API key or Magpie), including
  // any model required for that route. Unknown or incomplete reads aren't a sign-out.
  if (account.configured !== false || phase === 'unknown') return null;
  return {state: 'disconnected', id: runtime.id} as const;
}

type DictationOffer = {
  fal?: {configured?: boolean} | null;
  dictation?: Record<string, {isDefault?: boolean; backends?: {profileId: string; available: boolean}[]} | undefined> | null;
};

/**
 * After a fal key is saved: the `configureDictation` command that switches desktop and chat
 * dictation to fal Whisper, or null when there is nothing to offer. Only a scope with no saved
 * choice is offered, and only once fal Whisper is usable; a saved choice (local or cloud) is
 * never changed. Nothing is saved until the user confirms, so a key kept for translation or
 * Grok Voice never sends dictation audio to fal on its own.
 */
export function whisperDictationOffer(snapshot: DictationOffer | null) {
  const view = snapshot?.dictation?.['assistant-entry'];
  if (snapshot?.fal?.configured !== true || view?.isDefault !== true) return null;
  if (!view.backends?.some(backend => backend.profileId === 'fal-whisper' && backend.available)) return null;
  return {action: 'configureDictation', scope: 'assistant-entry', primaryProfileId: 'fal-whisper',
    fallbackProfileId: null, language: 'system'} as const;
}

/** The bundled adapter accepts automatic routing and a restricted model ID alphabet. */
export function runtimeMagpieModels(account: RuntimeAccount, models: SystemAiModel[], t: SettingsText) {
  if (!account.openCode) return models;
  const valid = (id: string) => /^[A-Za-z0-9._/-]{1,160}$/.test(id);
  const choices = models.filter(model => valid(model.id));
  const saved = account.magpieModel;
  if (account.configured && saved && valid(saved) && !choices.some(model => model.id === saved)) {
    choices.unshift({id: saved, name: saved});
  }
  return [{id: '', name: t('rtMagpieAuto')}, ...choices];
}

export function magpieAccountParams(account: RuntimeAccount, id: string, magpieModel: string) {
  return {id, connectionMode: 'magpie', authKind: 'none', magpieModel, baseUrl: account.openCode ? '' : account.baseUrl ?? ''};
}

export function goAccountParams(id: string, goModel: string) {
  return {id, connectionMode: 'direct', authKind: 'subscription', goModel};
}

/** How a runtime is connected, for its row in Account. */
export function runtimeStatus(runtime: AgentRuntime, t: SettingsText): RuntimeStatus {
  const account = runtime.account ?? {};
  const subscription = account.subscription ?? {};
  const signingIn = signingInPhases.includes(subscription.phase ?? '');
  if (signingIn) {
    const action = runtime.id === AGY ? subscription.operation : undefined;
    return {label: t(action === 'logout' ? 'rtAgySigningOut' : action === 'status' ? 'rtAgyRefreshing' : 'runtimeSigningIn'),
      tone: 'idle', signingIn, connected: false};
  }
  if (!runtime.installed && runtime.id !== CODEX) return {label: t('runtimeNotInstalled'), tone: 'idle', signingIn, connected: false};
  if (runtime.id === AGY) {
    const {connected, ready} = agyRuntimeView(runtime);
    if (subscription.error || subscription.phase === 'failed' || subscription.phase === 'reauth_required') {
      return {label: t('rtSetup'), tone: 'error', signingIn, connected: false};
    }
    return {label: t(connected ? 'runtimeSignedIn' : 'runtimeNotConnected'), tone: connected ? 'active' : 'idle', signingIn, connected: ready};
  }
  if (account.openCode && !account.configured) return {label: t('rtSetup'), tone: 'idle', signingIn, connected: false};
  if (account.connectionMode === 'magpie') return {label: t('runtimeViaMagpie'), tone: 'active', signingIn, connected: true};
  if (subscription.connected && (!account.openCode || account.authKind === 'subscription')) {
    const plan = planName(subscription.plan ?? '');
    return {label: plan ? t('runtimeSignedInPlan', {plan}) : t('runtimeSignedIn'), tone: 'active', signingIn, connected: true};
  }
  if (account.authKind === 'api_key' && account.configured) return {label: t('runtimeApiKey'), tone: 'active', signingIn, connected: true};
  return {label: t('runtimeNotConnected'), tone: 'idle', signingIn, connected: false};
}

/**
 * Account and the runtime picker share one decision. Opening a missing runtime must never
 * activate it. Custom bridges keep their own endpoint setup, independent of provider logins.
 */
export function runtimeEntry(runtime: AgentRuntime, active: boolean, t: SettingsText) {
  const status = runtimeStatus(runtime, t);
  const files = runtimeDownload(runtime, active, t);
  const missing = runtime.id !== CODEX && !runtime.installed;
  const bridge = runtime.builtIn === false && !runtime.account?.openCode;
  const setup = runtime.id !== CODEX && !bridge && !status.connected;
  const state = runtime.download?.state;
  const unavailable = missing && (!files || state === 'unavailable' || state === 'installed');
  const target: 'bridge' | 'runtime' | 'select' = missing && bridge ? 'bridge' : missing || setup ? 'runtime' : 'select';
  const download = !!files?.install && !unavailable;
  let label = status.label;
  if (missing) {
    if (bridge) label = t('runtimeNotInstalled');
    else if (unavailable) label = t('rtUnavailableShort');
    else if (files?.install) label = files.install;
    else if (runtime.download?.state === 'downloading' && files?.pause) {
      const {totalBytes, downloadedBytes} = runtime.download;
      label = totalBytes > 0 ? Math.floor(downloadedBytes * 100 / totalBytes) + '%' : t('rtDownload');
    } else label = t('rtPending');
  }
  const note = missing ? (bridge || unavailable ? label : files?.install ? files.install + ' · ' + files.cost : files?.summary)
    : setup ? (status.signingIn ? status.label : t('rtSetup')) : undefined;
  const tone: RuntimeStatus['tone'] = missing ? (state === 'failed' ? 'error' : 'idle') : status.tone;
  return {target, note, download, poll: !!files?.poll || (!missing && status.signingIn), status: {label, tone}};
}

export const planName = (plan: string) => plan ? plan.charAt(0).toUpperCase() + plan.slice(1) : '';

/** The direct option of a runtime other than Codex: which credential it would use, if any. */
export function directCredential(runtime: AgentRuntime): 'subscription' | 'api_key' | null {
  const account = runtime.account ?? {};
  if (runtime.id === AGY) return agyRuntimeView(runtime).connected ? 'subscription' : null;
  if (account.keyMasked && (account.authKind === 'api_key' || !account.subscription?.connected)) return 'api_key';
  if (account.subscription?.connected) return 'subscription';
  if (account.keyMasked) return 'api_key';
  return null;
}

/** Only the trusted sign-in hosts open from Settings; anything else is shown as unavailable. */
export function officialPage(url: string | undefined, hosts: string[]): string | null {
  if (!url) return null;
  const match = /^https:\/\/([^/?#@]+)(?:[/?#]|$)/.exec(url);
  return match && hosts.includes(match[1].toLowerCase()) ? url : null;
}

export type Metric = {key: string; label: string; value: string | number | boolean};
export type Limits = {limits?: Metric[]; usage?: Metric[]; limitsError?: string; usageError?: string};
export type LimitWindow = {id: string; minutes: number | null; usedPercent: number | null; resetsAt: number | null; name: string};

/**
 * The rate-limit windows in `readLimits`: metrics share a path such as `rateLimits.primary`, with
 * `usedPercent`, `windowDurationMins` and `resetsAt` beside each other. Windows are named by their
 * length, never by `primary` / `secondary`, which do not say how long they are.
 */
export function limitWindows(limits: Metric[] | undefined): LimitWindow[] {
  const windows = new Map<string, LimitWindow>();
  for (const metric of limits ?? []) {
    if (!['usedPercent', 'windowDurationMins', 'resetsAt', 'limitName'].includes(metric.key)) continue;
    const dot = metric.label.lastIndexOf('.');
    const id = dot < 0 ? '' : metric.label.slice(0, dot);
    const window = windows.get(id) ?? {id, minutes: null, usedPercent: null, resetsAt: null, name: ''};
    if (metric.key === 'usedPercent' && typeof metric.value === 'number') window.usedPercent = metric.value;
    if (metric.key === 'windowDurationMins' && typeof metric.value === 'number') window.minutes = metric.value;
    if (metric.key === 'resetsAt' && typeof metric.value === 'number') window.resetsAt = metric.value;
    if (metric.key === 'limitName' && typeof metric.value === 'string') window.name = metric.value;
    windows.set(id, window);
  }
  return [...windows.values()].filter(window => window.usedPercent !== null)
    .sort((a, b) => (a.minutes ?? Infinity) - (b.minutes ?? Infinity));
}

export function windowLabel(window: LimitWindow, t: SettingsText): string {
  const minutes = window.minutes;
  if (minutes === null) return window.name || t('groupLimits');
  if (minutes === 7 * 24 * 60) return t('weeklyLimit');
  if (minutes === 24 * 60) return t('dailyLimit');
  const duration = minutes % (24 * 60) === 0 ? t('days', {n: minutes / (24 * 60)})
    : minutes % 60 === 0 ? t('hours', {n: minutes / 60}) : t('minutes', {n: minutes});
  return t('windowLimit', {duration});
}

/** Token and cost figures, labelled without the gateway's field paths. */
export function tokenRows(usage: Metric[] | undefined): {label: string; value: string}[] {
  const names: Record<string, string> = {
    totalTokens: 'Total tokens', inputTokens: 'Input tokens', cachedInputTokens: 'Cached input tokens', outputTokens: 'Output tokens',
    reasoningOutputTokens: 'Reasoning tokens', totalCost: 'Cost', estimatedCostUsd: 'Estimated cost (USD)', costUsd: 'Cost (USD)',
    requestCount: 'Requests', count: 'Count', balance: 'Balance',
  };
  return (usage ?? []).filter(metric => names[metric.key]).map(metric => {
    const scope = metric.label.split('.').slice(0, -1).filter(part => !/^(usage|data|totals?)$/i.test(part)).join(' · ');
    const label = scope ? `${names[metric.key]} · ${scope}` : names[metric.key];
    const value = typeof metric.value === 'number' ? metric.value.toLocaleString() : String(metric.value);
    return {label, value};
  });
}

export function consumerName(consumer: string, t: SettingsText): string {
  const key = `consumer.${consumer}`;
  return hasSettingsText(key) ? t(key) : consumer;
}

export function callStatus(record: UsageRecord, t: SettingsText): string {
  return record.status === 'completed' ? t('callCompleted') : record.status === 'canceled' ? t('callCanceled') : t('callIncomplete');
}

/** Why a call did not complete, or null when it did. */
export function callReason(record: UsageRecord, t: SettingsText): string | null {
  if (record.status === 'completed' && !record.code) return null;
  const key = `reason.${record.code ?? ''}`;
  if (hasSettingsText(key)) return t(key);
  return record.status === 'canceled' ? null : t('reason.other');
}

/** Calls newest first, split into today and earlier by the phone's day. */
export function callSections(usage: UsageRecord[], now: number): {today: UsageRecord[]; earlier: UsageRecord[]} {
  const start = new Date(now);
  start.setHours(0, 0, 0, 0);
  const sorted = [...usage].sort((a, b) => b.at - a.at);
  return {today: sorted.filter(record => record.at >= start.getTime()), earlier: sorted.filter(record => record.at < start.getTime())};
}

const groupIdPattern = /^[A-Za-z0-9_-]{1,64}$/;
const sceneIdPattern = /^[A-Za-z0-9_.-]{1,128}$/;
const bridgeIdPattern = /^acp:[a-z0-9][a-z0-9-]{0,62}$/;

export const validGroupId = (id: string) => groupIdPattern.test(id);
export const validSceneId = (id: string) => sceneIdPattern.test(id);
export const validBridgeId = (id: string) => bridgeIdPattern.test(id);

/** Moves the item at [index] by [delta] places; out-of-range moves return the list unchanged. */
export function move<T>(items: T[], index: number, delta: number): T[] {
  const target = index + delta;
  if (index < 0 || index >= items.length || target < 0 || target >= items.length) return items;
  const next = [...items];
  const [item] = next.splice(index, 1);
  next.splice(target, 0, item);
  return next;
}

/** One or two letters for the account avatar. */
export function initials(name: string): string {
  const letters = name.replace(/@.*/, '').split(/[\s._-]+/).filter(Boolean).map(part => part[0]);
  return (letters.slice(0, 2).join('') || 'T').toUpperCase();
}

/** Remember the bottom edge independently of row heights while rows are still loading. */
export function settingsScrollPosition(y: number, height: number, viewport: number): number | 'end' {
  return y > 0 && height > viewport && y + viewport >= height - 1 ? 'end' : Math.max(0, y);
}

/** Deep-link sections (`/system-ai?section=…`, kept for native callers) and the page each opens. */
const sectionPages: Record<string, PageRef> = {
  taku: {name: 'account'}, account: {name: 'account'}, connection: {name: 'agent'}, usage: {name: 'usage'}, jev: {name: 'developer'},
  routing: {name: 'routing'}, voice: {name: 'voice'}, 'voice-input': {name: 'voiceInput'}, reading: {name: 'reading'},
  'video-translation': {name: 'translation', params: {page: 'video'}}, 'call-translation': {name: 'translation', params: {page: 'call'}},
  'audio-status': {name: 'audioStatus'}, keyboard: {name: 'keyboard'}, 'app-access': {name: 'appAccess'}, workspaces: {name: 'workspaces'},
};

/** The pages a link opens: Home, then the section's page (Voice pages over Settings › Voice, so Back goes there first). */
export function settingsStack(section: unknown, from: unknown): PageRef[] {
  if (section === 'live-provider') return [{name: 'home'}, {name: 'voice', params: {picker: 'live'}}];
  if (section === 'voice-keys') {
    const key = typeof from === 'string' && ['moss', 'fal', 'gemini'].includes(from) ? from : '';
    return [{name: 'home'}, {name: 'account', params: {from: 'voice', key}}];
  }
  const page = typeof section === 'string' && Object.hasOwn(sectionPages, section) ? sectionPages[section] : undefined;
  if (!page) return [{name: 'home'}];
  if (page.name === 'account' && from === 'connectors') return [{name: 'account', params: {from: 'connectors'}}];
  if (['voiceInput', 'reading', 'translation', 'audioStatus'].includes(page.name)) return [{name: 'home'}, {name: 'voice'}, page];
  return [{name: 'home'}, page];
}

/**
 * The voice and speed each reading language uses: the saved choice, else the engine's own default
 * (the language's first on-phone voice at 1×, as Taku Audio reads when nothing is saved).
 */
export function readingLanguages(snapshot: {reading: Record<string, {voiceId: string; speed: number}>; localVoices?: {id: string; language: string}[]}):
  {language: string; voiceId: string; speed: number; saved: boolean}[] {
  const voices = snapshot.localVoices ?? [];
  const languages = [...new Set([...voices.map(voice => voice.language), ...Object.keys(snapshot.reading)])].sort();
  return languages.map(language => {
    const saved = snapshot.reading[language];
    return saved ? {language, voiceId: saved.voiceId, speed: saved.speed, saved: true}
      : {language, voiceId: voices.find(voice => voice.language === language)?.id ?? '', speed: 1, saved: false};
  });
}
