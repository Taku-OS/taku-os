/**
 * The main assistant's connection as Taku AI settings show it: ChatGPT (Codex), Magpie (Codex
 * through the local gateway) or Gemini (Antigravity) run directly through `agy acp`. Pure view
 * rules, shared by the settings screen and its tests.
 */

export type ConnectionMode = 'openai' | 'magpie' | 'agy_acp' | string;
export type ConnectionModel = {id: string; name?: string};

/** `manageSystemAi readConnection`: the broker's model connection view. */
export type AssistantConnection = {
  mode: ConnectionMode;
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
export function connectionSummary(mode: ConnectionMode | undefined, model = ''): string {
  if (mode === 'claude_acp') return 'Claude Code';
  if (isAgy(mode)) return model ? `Gemini (Antigravity) · ${model}` : 'Gemini (Antigravity) · direct';
  if (mode === 'magpie') return 'Magpie model service';
  if (mode === 'openai') return 'ChatGPT subscription';
  return 'Connection status unavailable';
}

/** The "Accounts and model services" row: no Magpie availability claim while Gemini runs directly. */
export function accountsSummary(mode: ConnectionMode | undefined, magpieConnected: boolean): string {
  if (mode === 'claude_acp') return 'Claude Code · ChatGPT sign-in and API keys';
  if (isAgy(mode)) return 'Gemini (Antigravity) direct · ChatGPT sign-in and API keys';
  return magpieConnected ? 'Magpie connected · ChatGPT sign-in and API keys' : 'Magpie unavailable · ChatGPT sign-in and API keys';
}

/** Every row the connection page offers, in order: ChatGPT, Gemini (direct), then Magpie models. */
export function connectionChoices(connection: AssistantConnection): ConnectionChoice[] {
  const rows: ConnectionChoice[] = [{
    key: 'openai', title: 'ChatGPT subscription', sub: 'Use the connected ChatGPT account',
    selected: connection.mode === 'openai', select: {mode: 'openai', model: ''},
  }];
  const agy = connection.agy;
  const agyModels = agy?.models ?? [];
  if (agy?.installed && agy.state === 'ready' && agyModels.length) {
    for (const model of agyModels) rows.push({
      key: `agy:${model.id}`, title: `Gemini · ${model.name || model.id}`, sub: 'Antigravity · Google subscription, direct',
      selected: isAgy(connection.mode) && connection.model === model.id, select: {mode: AGY_MODE, model: model.id},
    });
  } else if (isAgy(connection.mode) && connection.model) {
    rows.push({key: `agy:${connection.model}`, title: `Gemini · ${connection.model}`, sub: 'Antigravity · Google subscription, direct',
      selected: true, select: {mode: AGY_MODE, model: connection.model}});
  } else if (agy?.installed !== false) {
    rows.push({key: 'agy', title: 'Gemini (Antigravity)', sub: agy?.state === 'checking' ? 'Checking the Google sign-in…' : 'Sign in under Accounts and model services',
      selected: false, select: null});
  }
  for (const model of connection.models) rows.push({
    key: `magpie:${model.id}`, title: model.name || model.id, sub: 'Magpie model service',
    selected: connection.mode === 'magpie' && connection.model === model.id, select: {mode: 'magpie', model: model.id},
  });
  return rows;
}

/** Magpie-only warnings: none while Gemini runs directly. */
export function connectionWarnings(connection: AssistantConnection): string[] {
  if (!showsMagpieStatus(connection.mode)) return [];
  const warnings: string[] = [];
  if (!connection.models.length) warnings.push('No models are available. Add a service in Magpie, then refresh.');
  if (connection.mode === 'magpie' && !connection.models.some(model => model.id === connection.model))
    warnings.push('The selected model is unavailable. Your selection is preserved.');
  return warnings;
}

export const engines = ['codex', 'agy_acp', 'claude_acp'] as const;
export type Engine = typeof engines[number];

export function isDirect(mode: string | undefined): boolean {
  return isAgy(mode) || mode === 'claude_acp';
}

export function defaultEngine(mode: string | undefined): Engine | undefined {
  if (mode === 'openai' || mode === 'magpie') return 'codex';
  return mode === 'agy_acp' || mode === 'claude_acp' ? mode : undefined;
}

export function engineName(engine: Engine): string {
  return {codex: 'Codex', agy_acp: 'Antigravity', claude_acp: 'Claude Code'}[engine];
}

export type ChatEngineBinding = {threadId: string; runtime: Engine; revision?: string};

/** A task and TAKU are separate conversations. Only the selected ID can name the target. */
export function engineRows(connection: AssistantConnection, selected?: Engine) {
  const magpie = connection.codex === 'magpie' || connection.mode === 'magpie';
  return engines.map(engine => {
    const state = engine === 'claude_acp' ? connection.claude?.state :
      engine === 'agy_acp' ? (connection.agy?.installed === false ? 'missing' : connection.agy?.state) :
        !magpie && connection.chatgptConnected === false ? 'needs_login' : 'ready';
    const subtitle = engine === 'codex' ? (magpie ? 'Magpie' : 'ChatGPT') : engine === 'agy_acp' ? 'Gemini' : 'Claude';
    return {engine, title: engineName(engine), checked: selected === engine, subtitle, state};
  });
}

/** Returning to Codex must preserve its provider. Never silently replace a missing Magpie model. */
export function defaultSelection(engine: Engine, connection: AssistantConnection): {mode: string; model: string} | null {
  if (engine === 'claude_acp') return connection.claude?.state === 'ready' ? {mode: engine, model: ''} : null;
  if (engine === 'agy_acp') {
    const agy = connection.agy;
    if (!agy?.installed || agy.state !== 'ready') return null;
    const model = agy.models?.find(row => row.id === connection.model) ?? agy.models?.[0];
    return model ? {mode: engine, model: model.id} : null;
  }
  if (connection.mode === 'magpie' || connection.codex === 'magpie') {
    const model = connection.mode === 'magpie' ? connection.model : connection.codexModel;
    return model && connection.models.some(row => row.id === model) ? {mode: 'magpie', model} : null;
  }
  return {mode: 'openai', model: ''};
}
