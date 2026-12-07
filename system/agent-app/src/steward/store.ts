/** The process-wide My projects runtime, wired to AsyncStorage, the bridge and the native module. */
import {useEffect} from 'react';
import {AppState} from 'react-native';
import AsyncStorage from '@react-native-async-storage/async-storage';
import {useStore} from 'zustand';
import {useShallow} from 'zustand/react/shallow';
import {BridgeClient} from './client.ts';
import {openSse} from './sse.ts';
import {bridgeAuth, cancelSessionNotification, mirrorComputers, postNotification, syncIsland} from './native.ts';
import {islandReady, islandSnapshot} from './island.ts';
import {StewardRuntime, type StewardState} from './runtime.ts';

const STORAGE_KEY = 'taku.steward/computers.v1';
/** Names, unread marks and Settled state kept on this phone only. */
const MARKS_KEY = 'taku.steward/marks.v1';
/** Unsent composer text per `${computerId}/${sessionId}`, kept until it is sent. */
const DRAFTS_KEY = 'taku.steward/drafts.v1';

export const steward = new StewardRuntime({
  readComputers: () => AsyncStorage.getItem(STORAGE_KEY),
  writeComputers: json => AsyncStorage.setItem(STORAGE_KEY, json),
  readMarks: () => AsyncStorage.getItem(MARKS_KEY),
  writeMarks: json => AsyncStorage.setItem(MARKS_KEY, json),
  readDrafts: () => AsyncStorage.getItem(DRAFTS_KEY),
  writeDrafts: json => AsyncStorage.setItem(DRAFTS_KEY, json),
  makeClient: (baseUrl, token) => new BridgeClient(baseUrl, token, undefined, 8000, bridgeAuth),
  openStream: openSse,
  notify: (trigger, computerId) => { postNotification(trigger, computerId); },
  cancelNotification: cancelSessionNotification,
  mirror: mirrorComputers,
  now: () => Date.now(),
});

let foregroundWatch: {remove(): void} | null = null;

// The Activity island follows the sessions that need attention; only a changed snapshot crosses the bridge.
let islandSent = '';
steward.store.subscribe((state, previous) => {
  if (state.loaded === previous.loaded && state.computers === previous.computers && state.live === previous.live &&
      state.details === previous.details && state.grants === previous.grants && state.marks === previous.marks) return;
  if (!islandReady(state)) return;
  const snapshot = islandSnapshot(state, Date.now());
  if (snapshot === islandSent) return;
  islandSent = snapshot;
  syncIsland(snapshot);
});

/** Starts the runtime once per process; any My projects surface may call it. */
export function startSteward(): void {
  void steward.start();
  // Back in front: probe and replace a dead stream at once (it resumes from its last event id);
  // leaving: write the unsent drafts before the process may go.
  foregroundWatch ??= AppState.addEventListener('change', status => {
    if (status === 'active') steward.resume();
    else steward.background();
  });
}

export function useSteward<T>(selector: (state: StewardState) => T): T {
  useEffect(startSteward, []);
  return useStore(steward.store, selector);
}

export function useProjectsOverview() {
  return useSteward(useShallow(({loaded, computers, live, marks, resurfaced}) => ({loaded, computers, live, marks, resurfaced})));
}
