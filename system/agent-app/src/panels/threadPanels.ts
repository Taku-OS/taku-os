/**
 * The Panel directory as a conversation reads it: the panels a turn's answer made or changed, so the reply can lead to
 * them. What is shown comes from the directory alone and not from what the model wrote. One read serves every reply on
 * screen; it is taken again when the directory says it changed and when the app comes back.
 */
import {useSyncExternalStore} from 'react';
import {AppState} from 'react-native';
import {listAllPanels, requirePanelContract} from './client';
import {onPanelsChanged} from './host';
import {panelsByTurn, type PanelRecord, type TurnPanel} from '../model/panel';

const NONE: readonly TurnPanel[] = [];
let directory: readonly PanelRecord[] = [];
/** [directory] by conversation, worked out when a reply of that conversation first asks. */
let threads = new Map<string, Map<string, TurnPanel[]>>();
const readers = new Set<() => void>();
let watch: {remove(): void}[] = [];
let reading = 0;

async function read() {
  const ticket = ++reading;
  try {
    await requirePanelContract();
    const {items} = await listAllPanels();
    if (ticket !== reading) return;
    directory = items;
    threads = new Map();
    for (const reader of [...readers]) reader();
  } catch {
    // The replies stay as they are; the next change or return reads again.
  }
}

function subscribe(reader: () => void) {
  readers.add(reader);
  if (readers.size === 1) {
    watch = [onPanelsChanged(() => { void read(); }),
      AppState.addEventListener('change', status => { if (status === 'active') void read(); })];
    void read();
  }
  return () => {
    readers.delete(reader);
    if (readers.size) return;
    for (const subscription of watch) subscription.remove();
    watch = [];
    // A read still on its way belongs to nobody.
    reading++;
  };
}

/** The same list for as long as the directory is, as `useSyncExternalStore` needs it. */
export function turnPanels(threadId: string, turnId: string): readonly TurnPanel[] {
  if (!threadId || !turnId) return NONE;
  let turns = threads.get(threadId);
  if (!turns) threads.set(threadId, turns = panelsByTurn(directory, threadId));
  return turns.get(turnId) ?? NONE;
}

/** The panels the answer of [turnId] made or changed, current with the directory. */
export const useTurnPanels = (threadId: string, turnId: string): readonly TurnPanel[] =>
  useSyncExternalStore(subscribe, () => turnPanels(threadId, turnId));

/** Subscribes without React; for tests. */
export const watchTurnPanels = subscribe;
