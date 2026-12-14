import {connectionTextFor, type ConnectionText} from '../i18n/connections.ts';
/**
 * The main assistant's connection as Taku AI settings show it: ChatGPT (Codex), Magpie (Codex
 * through the local gateway) or Gemini (Antigravity) run directly through `agy acp`. Pure view
 * rules, shared by the settings screen and its tests.
 */

export type ConnectionMode = string;
export type ConnectionModel = {id: string; name?: string};

/** `manageSystemAi readConnection`: the broker's model connection view. */
export type AssistantConnection = {
  mode: ConnectionMode;
  runtimes?: RuntimeDescriptor[];
  defaultRuntime?: Engine;
  model: string;
  models: ConnectionModel[];
  running: boolean;
  message: string;
  version: string;
  codex?: 'magpie' | 'openai';
  codexModel?: string;
  claude?: {state: string};
  chatgptConnected?: boolean;
  /** The direct Gemini lane's cached status; never Magpie or Codex state. */
  agy?: {installed?: boolean; state?: string; models?: ConnectionModel[] | null; efforts?: ConnectionModel[] | null};
};

export type ConnectionChoice = {
  key: string;
  title: string;
  sub: string;
  selected: boolean;
  /** What selecting this row sends; null means "open Accounts to sign in first". */
  select: {mode: ConnectionMode; model: string} | null;
};

export const AGY_MODE = 'agy_acp';

export function isAgy(mode: ConnectionMode | undefined): boolean {
  return mode === AGY_MODE;
}

/** Magpie's version, running state and errors belong only to the Magpie and ChatGPT lanes. */
export function showsMagpieStatus(mode: ConnectionMode | undefined): boolean {
  return !isDirect(mode);
}

/** One line for the "Main assistant connection" row. */
export function connectionSummary(mode: ConnectionMode | undefined, model = '', text: ConnectionText = connectionTextFor('en'), displayName?: string): string {
  if (isDirect(mode) && !isAgy(mode)) return engineName(mode, displayName);
  if (isAgy(mode)) return model ? `Gemini (Antigravity) · ${model}` : text('directGemini');
  if (mode === 'magpie') return text('gatewayService');
  if (mode === 'openai') return text('openaiSubscription');
  return text('connectionUnknown');
}

/** The "Accounts and model services" row: no Magpie availability claim while Gemini runs directly. */
export function accountsSummary(mode: ConnectionMode | undefined, magpieConnected: boolean, text: ConnectionText = connectionTextFor('en'), displayName?: string): string {
  if (isDirect(mode) && !isAgy(mode)) return text('externalAccounts', {name: engineName(mode, displayName)});
  if (isAgy(mode)) return text('geminiAccounts');
  return magpieConnected ? text('gatewayOnline') : text('gatewayOffline');
}

/** Every row the connection page offers, in order: ChatGPT, Gemini (direct), then Magpie models. */
export function connectionChoices(connection: AssistantConnection, text: ConnectionText = connectionTextFor('en')): ConnectionChoice[] {
  const choices = runtimeDescriptors(connection).filter(item => item.capabilities.includes('default'));
  const codex = choices.find(item => item.id === 'codex');
  const google = choices.find(item => item.setup === 'google' && item.connections.includes('google'));
  const rows: ConnectionChoice[] = codex?.connections.includes('chatgpt') ? [{
    key: 'openai', title: text('openaiSubscription'), sub: text('useConnected'),
    selected: connection.mode === 'openai', select: {mode: 'openai', model: ''},
  }] : [];
  const agy = google ? connection.agy : undefined;
  const agyModels = agy?.models ?? [];
  if (agy?.installed && agy.state === 'ready' && agyModels.length) {
    for (const model of agyModels) rows.push({
      key: `agy:${model.id}`, title: `Gemini · ${model.name || model.id}`, sub: text('directGoogle'),
      selected: isAgy(connection.mode) && connection.model === model.id, select: {mode: AGY_MODE, model: model.id},
    });
  } else if (google && isAgy(connection.mode) && connection.model) {
    rows.push({key: `agy:${connection.model}`, title: `Gemini · ${connection.model}`, sub: text('directGoogle'),
      selected: true, select: {mode: AGY_MODE, model: connection.model}});
  } else if (google && agy?.installed !== false) {
    rows.push({key: 'agy', title: 'Gemini (Antigravity)', sub: agy?.state === 'checking' ? text('checkingGoogle') : text('signInServices'),
      selected: false, select: null});
  }
  if (!codex?.connections.some(kind => kind === 'openai_api' || kind === 'custom_api')) return rows;
  for (const model of connection.models) rows.push({
    key: `magpie:${model.id}`, title: model.name || model.id, sub: text('gatewayService'),
    selected: connection.mode === 'magpie' && connection.model === model.id, select: {mode: 'magpie', model: model.id},
  });
  return rows;
}

/** Magpie-only warnings: none while Gemini runs directly. */
export function connectionWarnings(connection: AssistantConnection, text: ConnectionText = connectionTextFor('en')): string[] {
  if (!showsMagpieStatus(connection.mode)) return [];
  const warnings: string[] = [];
  if (!connection.models.length) warnings.push(text('noModels'));
  if (connection.mode === 'magpie' && !connection.models.some(model => model.id === connection.model))
    warnings.push(text('modelMissing'));
  return warnings;
}

export type Engine = 'codex' | `${string}_acp`;
export type RuntimeDescriptor = {
  id: Engine; name: string; subtitle: string; transport: 'app-server' | 'acp';
  setup: 'codex' | 'google' | 'provisioned'; modelSelection: 'connection' | 'catalog' | 'native';
  connections: string[]; state: string; capabilities: string[];
};

export function isDirect(mode: string | undefined): mode is Exclude<Engine, 'codex'> {
  return typeof mode === 'string' && /^[a-z][a-z0-9_]{0,41}_acp$/.test(mode);
}

export function isEngine(id: string): id is Engine {
  return typeof id === 'string' && (id === 'codex' || isDirect(id));
}

export function defaultEngine(mode: string | undefined): Engine | undefined {
  if (mode === 'openai' || mode === 'magpie') return 'codex';
  return isDirect(mode) ? mode : undefined;
}

export function engineName(engine: Engine, supplied?: string): string {
  if (supplied) return supplied;
  return legacyNames[engine] ?? engine;
}

export type ChatEngineBinding = {threadId: string; runtime: Engine; runtimeName?: string; revision?: string};

// Compatibility only for brokers predating readConnection.runtimes. Never add
// entries to a returned list or infer a provider when a descriptor is invalid.
const legacyNames: Partial<Record<Engine,string>> = {codex: 'Codex', agy_acp: 'Antigravity', claude_acp: 'Claude Code'};
function legacyDescriptors(connection: AssistantConnection): RuntimeDescriptor[] {
  const caps = ['chat','default'];
  return [
    {id:'codex',name:'Codex',subtitle:'ChatGPT',transport:'app-server',setup:'codex',modelSelection:'connection',
      connections:['chatgpt','openai_api','custom_api'],state:'configured',capabilities:caps},
    {id:'agy_acp',name:'Antigravity',subtitle:'Gemini',transport:'acp',setup:'google',modelSelection:'catalog',
      connections:['google'],state:connection.agy?.installed === false ? 'missing' : connection.agy?.state ?? 'unavailable',capabilities:caps},
    {id:'claude_acp',name:'Claude Code',subtitle:'Claude',transport:'acp',setup:'provisioned',modelSelection:'native',
      connections:['provisioned'],state:connection.claude?.state ?? 'unavailable',capabilities:caps},
  ];
}

export function runtimeDescriptors(connection: AssistantConnection): RuntimeDescriptor[] {
  const rows = connection.runtimes;
  if (rows === undefined) return legacyDescriptors(connection);
  if (!Array.isArray(rows)) return [];
  const ids = new Set<string>();
  for (const row of rows) {
    if (!row || !isEngine(row.id) || ids.has(row.id) || typeof row.name !== 'string' || !row.name.trim() ||
        typeof row.subtitle !== 'string' || typeof row.state !== 'string' ||
        !Array.isArray(row.connections) || !Array.isArray(row.capabilities) ||
        (row.id === 'codex' ? row.transport !== 'app-server' || row.setup !== 'codex' || row.modelSelection !== 'connection'
          : row.transport !== 'acp' || !['provisioned','google'].includes(row.setup) ||
            !['native','catalog'].includes(row.modelSelection))) return [];
    ids.add(row.id);
  }
  return rows;
}

export function codexConnections(connection: AssistantConnection) {
  return runtimeDescriptors(connection).find(driver => driver.id === 'codex')?.connections ?? [];
}

export function engineRows(connection: AssistantConnection, selected?: Engine, scope: 'chat' | 'default' = 'chat') {
  const magpie = connection.codex === 'magpie' || connection.mode === 'magpie';
  return runtimeDescriptors(connection).filter(driver => driver.capabilities.includes(scope)).map(driver => {
    const native = driver.id === 'codex' && driver.transport === 'app-server' && driver.setup === 'codex';
    const setup = native ? 'codex' : driver.setup === 'google' && driver.connections.includes('google') ? 'google' : 'provisioned';
    const state = native && driver.state === 'configured'
      ? (magpie ? (connection.running ? 'ready' : 'unavailable') : connection.chatgptConnected === false ? 'needs_login' : 'ready')
      : driver.state;
    const subtitle = native && magpie ? 'Magpie' : driver.subtitle;
    return {engine: driver.id, title: driver.name, checked: selected === driver.id, subtitle, setup, state};
  });
}

/** Returning to Codex must preserve its provider. Never silently replace a missing Magpie model. */
export function defaultSelection(engine: Engine, connection: AssistantConnection): {mode: string; model: string} | null {
  const driver = runtimeDescriptors(connection).find(row => row.id === engine && row.capabilities.includes('default'));
  if (!driver) return null;
  if (driver.transport === 'acp') {
    if (driver.state !== 'ready') return null;
    if (driver.modelSelection === 'native') return driver.connections.includes('provisioned') ? {mode: engine, model: ''} : null;
    if (driver.modelSelection !== 'catalog' || driver.setup !== 'google' || !connection.agy?.installed) return null;
    const models = connection.agy.models;
    const model = models?.find(row => row.id === connection.model) ?? models?.[0];
    return model ? {mode: engine, model: model.id} : null;
  }
  if (driver.id !== 'codex' || driver.setup !== 'codex') return null;
  if (connection.mode === 'magpie' || connection.codex === 'magpie') {
    const model = connection.mode === 'magpie' ? connection.model : connection.codexModel;
    return model && connection.models.some(row => row.id === model) ? {mode: 'magpie', model} : null;
  }
  return driver.connections.includes('chatgpt') ? {mode: 'openai', model: ''} : null;
}
