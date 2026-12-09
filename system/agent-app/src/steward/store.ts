/** The process-wide My projects runtime, wired to AsyncStorage, the bridge and the native module. */
import {useEffect} from 'react';
import {AppState} from 'react-native';
import AsyncStorage from '@react-native-async-storage/async-storage';
import {useStore} from 'zustand';
import {useShallow} from 'zustand/react/shallow';
import {
  cancelSessionNotification, nativeClient, pairedComputers, postNotification,
  removePairing, syncIsland, watchPairings,
} from './native.ts';
import {islandReady, islandSnapshot} from './island.ts';
import {StewardRuntime, type StewardState} from './runtime.ts';

/** Names, unread marks and Settled state kept on this phone only. */
const MARKS_KEY = 'taku.steward/marks.v1';
/** Unsent composer text per `${computerId}/${sessionId}`, kept until it is sent. */
const DRAFTS_KEY = 'taku.steward/drafts.v1';

export const steward = new StewardRuntime({
  readComputers: pairedComputers,
  removeComputer: removePairing,
  readMarks: () => AsyncStorage.getItem(MARKS_KEY),
  writeMarks: json => AsyncStorage.setItem(MARKS_KEY, json),
  readDrafts: () => AsyncStorage.getItem(DRAFTS_KEY),
  writeDrafts: json => AsyncStorage.setItem(DRAFTS_KEY, json),
  makeClient: nativeClient,
  notify: postNotification,
  cancelNotification: cancelSessionNotification,
  now: () => Date.now(),
});

let pairingWatch: ReturnType<typeof watchPairings>;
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
  pairingWatch ??= watchPairings(({accountChanged}) => { void steward.syncPairings(accountChanged); });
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
