/** The json-render store of a live card: an adapter over native `CardState`, never a second copy of it. */
import {getByPath, type StateModel, type StateStore} from '@json-render/core';
import {immutableSetByPath} from '@json-render/core/store-utils';

export type CardStateSource = {
  /** `TakuHome.getCardState`: `{"state":{…},"revision":n}`, or null when native holds no state for the card. */
  read(): string | null;
  /** `TakuHome.cardInput`: whether native took the write; null when this build has no such method. */
  write(path: string, valueJson: string): boolean | null;
  /** The card's own `ui.state`, shown while native has nothing. */
  initial(): StateModel;
};
export type CardStore = StateStore & {
  /** Re-read native state (`onCardState`, `onCardChanged`) and drop values shown ahead of it. */
  refresh(): void;
};

const isObject = (value: unknown): value is StateModel => typeof value === 'object' && value !== null && !Array.isArray(value);

export function createCardStore(source: CardStateSource): CardStore {
  const listeners = new Set<() => void>();
  let raw: string | null | undefined;
  let native: StateModel | null = null;
  let initialKey = '';
  /** Used only when native keeps no state (web gallery, tests, an older build): the previous in-memory behaviour. */
  let local: StateModel = {};
  /** Values a control wrote that native accepted but has not shown yet; gone on the next refresh. */
  let ahead: Record<string, unknown> = {};
  let snapshot: StateModel = {};

  const read = () => {
    let next: string | null = null;
    try { next = source.read(); } catch { next = null; }
    if (next !== raw) {
      raw = next;
      native = null;
      if (next) try {
        const parsed: unknown = JSON.parse(next);
        if (isObject(parsed) && isObject(parsed.state)) native = parsed.state;
      } catch { /* an unreadable answer is no state */ }
    }
    if (!native) {
      const initial = source.initial(), key = JSON.stringify(initial ?? {});
      // A republished card with new initial state starts from that state.
      if (key !== initialKey) { initialKey = key; local = JSON.parse(key); }
    }
  };
  const compose = (): boolean => {
    let next = native ?? local;
    for (const [path, value] of Object.entries(ahead)) next = immutableSetByPath(next, path, value);
    if (next === snapshot) return false;
    snapshot = next;
    return true;
  };
  const publish = () => { if (compose()) listeners.forEach(listener => listener()); };
  const same = (a: unknown, b: unknown) => a === b || JSON.stringify(a) === JSON.stringify(b);

  const update = (updates: Record<string, unknown>) => {
    for (const [path, value] of Object.entries(updates)) {
      if (same(getByPath(snapshot, path), value)) continue;
      let taken: boolean | null = null;
      try { taken = source.write(path, JSON.stringify(value ?? null)); } catch { taken = false; }
      if (taken === null && !native) local = immutableSetByPath(local, path, value);
      else if (taken) ahead[path] = value;
    }
    read();
    // What native already shows needs no stand-in; the rest is held until it reports the change.
    if (native) for (const [path, value] of Object.entries(ahead)) if (same(getByPath(native, path), value)) delete ahead[path];
    publish();
  };

  read();
  compose();
  return {
    get: path => getByPath(snapshot, path),
    set: (path, value) => update({[path]: value}),
    update,
    getSnapshot: () => snapshot,
    getServerSnapshot: () => snapshot,
    subscribe: listener => { listeners.add(listener); return () => { listeners.delete(listener); }; },
    refresh: () => { ahead = {}; read(); publish(); },
  };
}
