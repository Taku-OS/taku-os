import {isEngine, type ChatEngineBinding, type Engine} from './assistantConnection.ts';

export type SettingsChat = Readonly<{threadId: string; title: string; main: boolean}>;
export type EngineScope = 'chat' | 'default';

// The settings route may outlive the chat component. Pass only a nonce through
// the URL: neither arbitrary thread IDs nor stale links may select a target.
let latest: {nonce: string; chat: SettingsChat} | undefined;
export function rememberSettingsChat(nonce: string, chat: SettingsChat): string {
  latest = chat.threadId ? {nonce, chat: {...chat}} : undefined;
  return nonce;
}

export function settingsChat(nonce?: string): SettingsChat | undefined {
  return nonce && latest?.nonce === nonce ? latest.chat : undefined;
}

export function currentSelection(nonce: string | undefined, binding: ChatEngineBinding | undefined) {
  const chat = settingsChat(nonce);
  return chat && binding?.threadId === chat.threadId && binding.revision && isEngine(binding.runtime)
    ? binding : undefined;
}

/** Run on confirmation, including the case where another task has opened settings in the meantime. */
export function switchRequest(nonce: string | undefined, binding: ChatEngineBinding, engine: Engine) {
  const current = currentSelection(nonce, binding);
  if (!current || !isEngine(engine) || current.runtime === engine) return null;
  return {operation: 'selectRuntime', threadId: current.threadId, runtime: engine,
    expectedRevision: current.revision, shareHistory: true} as const;
}
