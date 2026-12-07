/**
 * Typed access to the `TakuSteward` native module (modules/taku-home, `steward/`): the standard
 * Android notification for a bridge event, the Activity island while sessions need attention, the Home pager hop to My projects, the session
 * window, the Feed card's height and the photo picker. Absent on web and in tests; every call
 * degrades to a no-op there.
 */
import {requireOptionalNativeModule} from 'expo';
import type {RequestAuth} from './client.ts';
import type {NotificationTrigger} from './contract.ts';

type NativeSteward = RequestAuth & {
  setComputers(json: string): void;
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
};

const native = requireOptionalNativeModule<NativeSteward>('TakuSteward');

export const bridgeAuth: RequestAuth | undefined = native ?? undefined;

export const hasSteward = (): boolean => native != null;

/** Credentials the notification's Approve once action needs without the JavaScript runtime. */
export interface NativeComputer {computerId: string; name: string; token: string; pairedUrl: string; urls: string[]}

export function mirrorComputers(computers: NativeComputer[]): void {
  try { native?.setComputers(JSON.stringify(computers)); } catch { /* the notification action then opens the session */ }
}

/** The lock-screen card's fields, mapped once so the native side stays a renderer. */
export function notificationPayload(trigger: NotificationTrigger, computerId: string) {
  return {
    requestId: trigger.requestId, approvalId: trigger.approvalId, eventId: trigger.eventId, kind: trigger.kind, computerId, computerName: trigger.computerName,
    sessionId: trigger.sessionId, provider: trigger.provider, title: trigger.project || trigger.title || 'My projects',
    sessionTitle: trigger.sessionTitle || trigger.title || 'Session',
    body: trigger.body || trigger.title, primary: trigger.primaryAction, secondary: trigger.secondaryAction,
  };
}

export function postNotification(trigger: NotificationTrigger, computerId: string): boolean {
  try { return native?.notify(JSON.stringify(notificationPayload(trigger, computerId))) ?? false; } catch { return false; }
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
