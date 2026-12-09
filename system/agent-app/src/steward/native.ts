/**
 * Typed access to the `TakuSteward` native module (modules/taku-home, `steward/`): the standard
 * Android notification for a bridge event, the Activity island while sessions need attention, the Home pager hop to My projects, the session
 * window, the Feed card's height and the photo picker. Absent on web and in tests; every call
 * degrades to a no-op there.
 */
import {requireOptionalNativeModule} from 'expo';
import {BridgeClient, BridgeError} from './client.ts';
import {parseInfo, record} from './contract.ts';
import {receiveSse} from './sse.ts';
import type {ComputerRecord} from './runtime.ts';
import type {NotificationTrigger} from './contract.ts';
import type {RelayInspection, RelayMachine, RelayQuota} from './relayFlow.ts';

type Sub = {remove(): void};
type NativeStreamEvent = {key: string; kind: 'open' | 'chunk' | 'close'; chunk?: string; status?: number};
type NativeSteward = {
  addListener(event: 'stewardChanged', listener: (event: {accountChanged: boolean}) => void): Sub;
  addListener(event: 'stewardStream', listener: (event: NativeStreamEvent) => void): Sub;
  pairedComputers(): Promise<string>;
  removeComputer(id: string, version: string): Promise<string>;
  bridgeRequest(id: string, version: string, method: string, path: string, body: string | null, timeout: number): Promise<string>;
  mediaUri(id: string, version: string, path: string): string | null;
  openBridgeStream(key: string, id: string, version: string, cursor: string | null): boolean;
  closeBridgeStream(key: string): void;
  pendingRelayPair(): {id: string; code: string} | null;
  clearRelayPair(id: string): void;
  relayStatus(): Promise<string>;
  relayMachines(): Promise<string>;
  inspectRelayCode(code: string): Promise<string>;
  decideRelayCode(inspection: string, approve: boolean): Promise<string>;
  beginRelayBind(): string;
  cancelRelayBind(handle: string): void;
  bindRelayMachine(id: string, code: string | null, device: string, handle: string): Promise<string>;
  renameRelayMachine(id: string, name: string): Promise<string>;
  unlinkRelayMachine(id: string): Promise<string>;
  openRelayPreview(id: string): Promise<string>;
  openRelayAccount(): void;
  submitRelayLink(link: string): boolean;
  notify(json: string): boolean;
  cancelSession(computerId: string, sessionId: string): void;
  resolveSessionRequest?(computerId: string, sessionId: string, requestId: string): void;
  syncIsland(json: string): void;
  openMyProjects(): void;
  openSession(computerId: string, sessionId: string, openDiff: boolean): boolean;
  closeSession(): boolean;
  reportFeedCardHeight(heightDp: number): void;
  pickImage(): Promise<string | null>;
  notificationsAllowed(): boolean;
  requestNotifications(): Promise<boolean>;
  deviceName(): string;
  pairingCode?(): string;
};

const native = requireOptionalNativeModule<NativeSteward>('TakuSteward');

export const hasSteward = (): boolean => native != null;

function required(): NativeSteward {
  if (!native) throw new BridgeError('My projects is unavailable on this device', 'NATIVE_UNAVAILABLE');
  return native;
}

async function reply<T>(wire: Promise<string>): Promise<T> {
  const value = JSON.parse(await wire);
  if (value.error) throw new BridgeError(value.message ?? value.error, value.error, value.status, value.source, record(value.details));
  return value.result as T;
}

export function watchPairings(update: (event: {accountChanged: boolean}) => void): Sub | undefined { return native?.addListener('stewardChanged', update); }
export const pairedComputers = () => native ? reply<unknown>(native.pairedComputers()) : Promise.resolve([]);
export const removePairing = (id: string, version: string) => reply(required().removeComputer(id, version));

let streamSequence = 0;

export function nativeClient(computer: ComputerRecord): BridgeClient {
  const {computerId: id, version} = computer;
  return new BridgeClient({
    request: (method, path, body, timeout = 8000) => reply(required().bridgeRequest(id, version, method, path, body ?? null, timeout)),
    media: path => required().mediaUri(id, version, path),
    events(handlers, lastEventId) {
      const bridge = required();
      const key = String(++streamSequence);
      const chunk = receiveSse(handlers, lastEventId);
      const close = () => {
        subscription.remove();
        bridge.closeBridgeStream(key);
      };
      const subscription = bridge.addListener('stewardStream', event => {
        if (event.key !== key) return;
        if (event.kind === 'open') handlers.onOpen();
        if (event.kind === 'chunk' && event.chunk) {
          try { chunk(event.chunk); } catch { close(); handlers.onClose(0); }
        }
        if (event.kind === 'close') { close(); handlers.onClose(event.status ?? 0); }
      });
      if (!bridge.openBridgeStream(key, id, version, lastEventId ?? null)) {
        subscription.remove();
        queueMicrotask(() => handlers.onClose(0));
      }
      return {close};
    },
  });
}

export const relayPair = {
  pending: () => native?.pendingRelayPair() ?? null,
  clear: (id: string) => native?.clearRelayPair(id),
  scan: (link: string) => native?.submitRelayLink(link) ?? false,
  status: () => reply<{signedIn: boolean}>(required().relayStatus()),
  machines: () => reply<{machines: RelayMachine[]; quota: RelayQuota}>(required().relayMachines()),
  inspect: (code: string) => reply<RelayInspection>(required().inspectRelayCode(code)),
  decide: (inspection: string, approve: boolean) => reply(required().decideRelayCode(inspection, approve)),
  bind: async (id: string, code: string | undefined, signal: AbortSignal) => {
    if (signal.aborted) throw new BridgeError('Pairing stopped', 'BIND_CANCELLED');
    const bridge = required();
    const handle = bridge.beginRelayBind();
    const cancel = () => bridge.cancelRelayBind(handle);
    signal.addEventListener('abort', cancel);
    try { return parseInfo(await reply(bridge.bindRelayMachine(id, code ?? null, deviceName(), handle))); }
    finally { signal.removeEventListener('abort', cancel); cancel(); }
  },
  rename: (id: string, name: string) => reply(required().renameRelayMachine(id, name)),
  unlink: (id: string) => reply<{revoked: boolean; kicked: boolean}>(required().unlinkRelayMachine(id)),
  preview: (id: string) => reply(required().openRelayPreview(id)),
  /** Opens the Taku account sign-in (Google or email) in Taku Agent. */
  signIn: () => required().openRelayAccount(),
};

/** The lock-screen card's fields, mapped once so the native side stays a renderer. */
export function notificationPayload(trigger: NotificationTrigger, computerId: string) {
  return {
    requestId: trigger.requestId, approvalId: trigger.approvalId, eventId: trigger.eventId, kind: trigger.kind, computerId, computerName: trigger.computerName,
    sessionId: trigger.sessionId, provider: trigger.provider, title: trigger.project || trigger.title || 'My projects',
    sessionTitle: trigger.sessionTitle || trigger.title || 'Session',
    body: trigger.body || trigger.title, primary: trigger.primaryAction, secondary: trigger.secondaryAction,
  };
}

export function postNotification(trigger: NotificationTrigger, computerId: string, pairingVersion: string): boolean {
  try { return native?.notify(JSON.stringify({...notificationPayload(trigger, computerId), pairingVersion})) ?? false; } catch { return false; }
}

export function cancelSessionNotification(computerId: string, sessionId: string, resolved?: true | string): void {
  try {
    if (resolved && native?.resolveSessionRequest) native.resolveSessionRequest(computerId, sessionId, resolved === true ? '' : resolved);
    else native?.cancelSession(computerId, sessionId);
  } catch { /* nothing posted */ }
}

/** The sessions that need attention (island.ts `islandSnapshot`); the native side posts or cancels the island. */
export function syncIsland(snapshot: string): void {
  try { native?.syncIsland(snapshot); } catch { /* an older native module: no island */ }
}

/** Slides Taku Home to the My projects page (outside Home, brings Home forward first). */
export function openMyProjects(): boolean {
  if (!native) return false;
  native.openMyProjects();
  return true;
}

let lastOpened = {key: '', at: 0};

/**
 * Opens the session in its own light window (StewardSessionActivity) from any surface, Home pages
 * included; never through the chat host or its router, so one Back returns to where it was opened.
 */
export function openSessionPage(computerId: string, sessionId: string, openDiff = false): boolean {
  if (!native) return false;
  const key = JSON.stringify([computerId, sessionId, openDiff]);
  const now = Date.now();
  if (lastOpened.key === key && now - lastOpened.at < 300) return true;
  if (!native.openSession(computerId, sessionId, openDiff)) return false;
  lastOpened = {key, at: now};
  return true;
}

/** Finishes the session window; false outside it (the caller then goes back its own way). */
export function closeSessionWindow(): boolean {
  try { return native?.closeSession() ?? false; } catch { return false; }
}

export function reportFeedCardHeight(heightDp: number): void {
  if (heightDp > 0 && heightDp < 4000) native?.reportFeedCardHeight(heightDp);
}

export interface PickedImage {mime: string; data: string; width: number; height: number}

/** A photo from the system picker, downscaled and JPEG encoded for the bridge; null if cancelled. */
export async function pickImage(): Promise<PickedImage | null> {
  if (!native) throw new Error('Photos need the installed Android app');
  const raw = await native.pickImage();
  if (!raw) return null;
  const value = JSON.parse(raw) as PickedImage;
  return value?.data ? value : null;
}

export const notificationsAllowed = (): boolean => { try { return native?.notificationsAllowed() ?? false; } catch { return false; } };
export async function requestNotifications(): Promise<boolean> {
  try { return (await native?.requestNotifications()) ?? false; } catch { return false; }
}
export const deviceName = (): string => { try { return native?.deviceName() || 'Taku phone'; } catch { return 'Taku phone'; } };
export const nativePairingCode = (): string | null => {
  try {
    const code = native?.pairingCode?.();
    return code && /^[0-9]{6}$/.test(code) ? code : null;
  } catch {
    return null;
  }
};
