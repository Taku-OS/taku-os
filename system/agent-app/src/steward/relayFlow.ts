/**
 * My projects' computer flow, free of React: which screen the account state lands on (signed out,
 * first setup, the computer list), the prompts the phone hands to the agent on a computer, how a
 * Relay machine reads in a row, which machine the phone binds on its own after setup, and how a
 * failed bind is retried. The screens in RelayHub and ManageComputers only render these answers.
 */
import {BridgeError} from './client.ts';
import {ago} from './presentation.ts';

export interface RelayQuota {used: number; limit: number; effectivePlan: string; overLimit: boolean; upgradeRequired: boolean}
export interface RelayInspection {
  inspection: string; displayName: string; hostname: string; os: string; arch: string;
  keyThumbprint: string; quota: RelayQuota;
}
export interface RelayMachine {
  id: string; displayName: string; hostname: string; status: string; online: boolean; preview: boolean;
  os?: string; lastSeenAt?: string; computerId?: string;
}

/** A pairing code lives ten minutes on the bridge; the phone replaces it rather than reuse it. */
export const CODE_LIFETIME_MS = 10 * 60_000;
/** How often the phone looks for a computer that just finished setup, or approved this phone. */
export const ARRIVAL_POLL_MS = 3_000;
export const ACCOUNT_POLL_MS = 15_000;
/** Disconnecting on this phone waits this long for Undo before the pairing goes. */
export const DISCONNECT_UNDO_MS = 5_000;

export const DEVICE_LOGIN_COMMAND = 'taku-relay login --device';
export const RESTART_COMMAND = 'taku-relay service start';

export function newPairingCode(random: () => number = secureRandom): string {
  let code = '';
  for (let i = 0; i < 6; i++) code += String(Math.floor(random() * 10) % 10);
  return code;
}

function secureRandom(): number {
  const crypto = (globalThis as {crypto?: {getRandomValues?: (array: Uint32Array) => Uint32Array}}).crypto;
  if (crypto?.getRandomValues) return crypto.getRandomValues(new Uint32Array(1))[0] / 0x100000000;
  return Math.random();
}

export const spacedCode = (code: string): string => `${code.slice(0, 3)} ${code.slice(3)}`;

/** An 8-character Relay device code as the user types it: upper case, grouped `XXXX-XXXX`. */
export function deviceCodeInput(raw: string): string {
  const clean = raw.toUpperCase().replace(/[^A-Z0-9]/g, '').slice(0, 8);
  return clean.length > 4 ? `${clean.slice(0, 4)}-${clean.slice(4)}` : clean;
}
export const deviceCodeReady = (value: string): boolean => value.replace(/-/g, '').length === 8;

export interface PromptPart {text: string; strong?: boolean}
const joined = (parts: PromptPart[]) => parts.map(part => part.text).join('');

/**
 * The setup prompt for Codex or Claude Code on a new computer. The bridge opens pairing with the
 * phone's own code, so once the computer shows up on the account the phone binds it by itself.
 */
export function setupPromptParts(code: string): PromptPart[] {
  return [
    {text: 'Set up '}, {text: 'Taku Relay', strong: true},
    {text: ' on this computer so my phone can follow my Codex and Claude Code sessions. ' +
      'Install the Taku bridge as a background service listening on 127.0.0.1:47928 and open its pairing with code '},
    {text: spacedCode(code), strong: true},
    {text: '. Install taku-relay and run taku-relay login so I can sign in to my '}, {text: 'Taku account', strong: true},
    {text: ' in the browser; without a browser, run taku-relay login --device and I’ll approve it on my phone. ' +
      'Then run taku-relay expose steward 127.0.0.1:47928 and taku-relay service install, ' +
      'and ask me which project folders to share.'},
  ];
}
export const setupPrompt = (code: string): string => joined(setupPromptParts(code));

/** Lets a computer already on the account approve this phone: its bridge opens pairing with the phone's code. */
export function approvePrompt(code: string): string {
  return `Approve my new phone for the Taku bridge on this computer: open the bridge's pairing with code ${spacedCode(code)}. ` +
    'Taku Relay is already set up here, so leave it running.';
}

// ---- Which screen -------------------------------------------------------------------------

export type HubScreen = 'loading' | 'signedOut' | 'setup' | 'computers';

/** Signed out → sign in; nothing on the account (or adding one) → setup; otherwise the computer list. */
export function hubScreen({signedIn, machines, adding}: {signedIn: boolean | null; machines: RelayMachine[] | null; adding: boolean}): HubScreen {
  if (signedIn === false) return 'signedOut';
  if (signedIn === null || machines === null) return 'loading';
  return adding || !visibleMachines(machines).length ? 'setup' : 'computers';
}

export const visibleMachines = (machines: readonly RelayMachine[]): RelayMachine[] => machines.filter(machine => machine.status !== 'revoked');

export const machineName = (machine: {displayName?: string; hostname?: string}): string => machine.displayName || machine.hostname || 'Computer';

// ---- How a computer reads -----------------------------------------------------------------

export interface PairedComputer {computerId: string; name: string; os: string; relay: boolean}

/** One computer row: a Relay machine on the account (bound on this phone or not), or a pairing that only this phone has. */
export interface ComputerRow {
  key: string; name: string; os: string; machine: RelayMachine | null; computerId: string | null;
  state: 'connected' | 'online' | 'offline' | 'suspended'; lastSeenAt: number;
}

export function computerRows(machines: readonly RelayMachine[], paired: readonly PairedComputer[], live: (computerId: string) => boolean): ComputerRow[] {
  const pairedIds = new Set(paired.map(computer => computer.computerId));
  const relay = visibleMachines(machines).map((machine): ComputerRow => {
    const computerId = machine.computerId && pairedIds.has(machine.computerId) ? machine.computerId : null;
    const state = machine.status === 'suspended' ? 'suspended' : !machine.online || machine.status !== 'active' ? 'offline'
      : computerId ? 'connected' : 'online';
    return {key: `relay:${machine.id}`, name: machineName(machine), os: osLabel(machine.os ?? ''), machine, computerId, state,
      lastSeenAt: Date.parse(machine.lastSeenAt ?? '') || 0};
  });
  const own = paired.filter(computer => !computer.relay).map((computer): ComputerRow => ({
    key: `local:${computer.computerId}`, name: computer.name, os: osLabel(computer.os), machine: null, computerId: computer.computerId,
    state: live(computer.computerId) ? 'connected' : 'offline', lastSeenAt: 0,
  }));
  return [...relay, ...own];
}

export function osLabel(os: string): string {
  const value = os.trim().toLowerCase();
  if (!value) return '';
  if (value === 'darwin' || value === 'macos' || value === 'mac') return 'macOS';
  if (value === 'linux') return 'Linux';
  if (value === 'windows' || value === 'win32') return 'Windows';
  return os.trim();
}

export type Tone = 'ok' | 'idle' | 'wait';

/** The status line under a computer's name: the list says what a tap does, Manage says where it is connected. */
export function rowStatus(row: ComputerRow, now: number, place: 'list' | 'manage'): {text: string; tone: Tone} {
  if (row.state === 'suspended') return {text: 'Suspended by Taku Relay', tone: 'idle'};
  if (row.state === 'offline') {
    const seen = row.lastSeenAt ? ago(row.lastSeenAt, now) : '';
    return {text: seen ? `Offline · seen ${seen === 'Just now' ? 'just now' : `${seen} ago`}` : 'Offline', tone: 'idle'};
  }
  if (row.state === 'connected') {
    if (place === 'manage') return {text: row.machine ? 'Connected on this phone' : 'Connected on this phone only', tone: 'ok'};
    return {text: row.os ? `Connected · ${row.os}` : 'Connected', tone: 'ok'};
  }
  if (place === 'manage') return {text: 'Online · not on this phone', tone: 'ok'};
  return {text: row.os ? `Online · ${row.os}` : 'Online', tone: 'ok'};
}

/** What the end of a row in the list offers. */
export function rowAction(row: ComputerRow): 'open' | 'connect' | 'restart' | null {
  if (row.state === 'connected') return 'open';
  if (row.state === 'online') return 'connect';
  return row.state === 'offline' && row.machine ? 'restart' : null;
}

export type ManageAction = 'folders' | 'rename' | 'preview' | 'disconnect' | 'unlink';

/** Manage: folders and Disconnect need this phone's pairing; Rename and Unlink act on the account. */
export function manageActions(row: ComputerRow): ManageAction[] {
  const actions: ManageAction[] = [];
  if (row.computerId) actions.push('folders');
  if (row.machine) actions.push('rename');
  if (row.machine?.preview && row.computerId && row.state === 'connected') actions.push('preview');
  if (row.computerId) actions.push('disconnect');
  if (row.machine) actions.push('unlink');
  return actions;
}

const planLabel = (plan: string): string => plan ? plan[0].toUpperCase() + plan.slice(1).toLowerCase() : 'Free';

export function quotaLine(quota: RelayQuota): string {
  return `${quota.used} of ${quota.limit} · ${planLabel(quota.effectivePlan)}${quota.overLimit ? ' · Over limit' : ''}`;
}

/** The signed-in account as the chip shows it: a masked email, or none when the account can't be read. */
export function accountLabel(email: string | null | undefined): {initial: string; label: string} | null {
  const value = (email ?? '').trim();
  const at = value.indexOf('@');
  if (at < 1 || at === value.length - 1) return null;
  const local = value.slice(0, at);
  const kept = local.slice(0, local.length > 4 ? 2 : 1);
  return {initial: kept[0].toUpperCase(), label: `${kept}•••${value.slice(at)}`};
}

// ---- Binding on its own -------------------------------------------------------------------

/** Only a unique, newly arrived computer is eligible for automatic pairing. */
export async function nextArrival(refresh: () => Promise<RelayMachine[] | null>, attempt: ReturnType<typeof setupAttempt>,
  signal: AbortSignal, issuedAt: number): Promise<RelayMachine | 'choose' | null> {
  const machines = await refresh();
  if (signal.aborted || !machines || Date.now() - issuedAt >= CODE_LIFETIME_MS) return null;
  const ready = machines.filter(m => !attempt.known.has(m.id) && m.status === 'active' && m.online && !m.computerId);
  if (ready.length > 1) return 'choose';
  const candidate = ready[0];
  return candidate && !attempt.refused.has(candidate.id) ? candidate : null;
}

/** Recopy keeps the original baseline and lets a previously refused arrival try the code again. */
export function setupAttempt(machines: readonly RelayMachine[], previous: {known: ReadonlySet<string>} | null) {
  return {known: previous?.known ?? new Set(machines.map(machine => machine.id)), refused: new Set<string>()};
}

/** Delay starts after the read/bind completes. Cancellation also retires an in-flight native bind. */
export function pollSerially(parent: AbortSignal, delay: number, tick: (signal: AbortSignal) => Promise<void>) {
  const run = new AbortController();
  let timer: ReturnType<typeof setTimeout>;
  const stop = () => {
    run.abort();
    clearTimeout(timer);
    parent.removeEventListener('abort', stop);
  };
  const next = async () => {
    if (run.signal.aborted) return;
    try { await tick(run.signal); }
    finally { if (!run.signal.aborted) timer = setTimeout(() => { void next(); }, delay); }
  };
  if (!parent.aborted) {
    parent.addEventListener('abort', stop);
    void next();
  }
  return stop;
}

/** Bridge pairing errors that mean the code was tried and refused. */
export function isRejectedPairingCode(error: unknown): boolean {
  return error instanceof BridgeError && error.source === 'steward' && (
    error.status === 401 || ['INVALID_CODE', 'CODE_MISMATCH', 'PAIRING_EXPIRED', 'UNAUTHORIZED'].includes(error.code)
  );
}

/** Errors while the computer is still setting up: the bridge isn't exposed or isn't pairing yet. */
const NOT_READY = new Set(['PAIRING_INACTIVE', 'PAIRING_CLOSED', 'TARGET_NOT_FOUND', 'MACHINE_OFFLINE', 'UNREACHABLE', 'TIMEOUT',
  'HTTP_502', 'HTTP_503', 'HTTP_504']);

/** After a failed bind: wait for the next poll, ask for the computer's own code, or stop and say why. */
export function bindRetry(error: unknown): 'retry' | 'needsCode' | 'rejected' | 'failed' {
  if (!(error instanceof BridgeError)) return 'failed';
  if (error.code === 'STEWARD_PAIR_REQUIRED') return 'needsCode';
  if (NOT_READY.has(error.code)) return 'retry';
  return isRejectedPairingCode(error) ? 'rejected' : 'failed';
}

/** The three setup steps: copied, the computer signed in and showed up, this phone connected. */
export function setupStep({copied, arriving, bound}: {copied: boolean; arriving: string | null; bound: boolean}): 0 | 1 | 2 | 3 {
  if (bound) return 3;
  if (arriving) return 2;
  return copied ? 1 : 0;
}

/** Runs [commit] after [ms] unless cancelled first; flush commits at once (the page closing). */
export function deferred(commit: () => void, ms: number, timers: {set: typeof setTimeout; clear: typeof clearTimeout} = {set: setTimeout, clear: clearTimeout}) {
  let pending = true;
  const timer = timers.set(() => { if (pending) { pending = false; commit(); } }, ms);
  return {
    cancel(): boolean { if (!pending) return false; pending = false; timers.clear(timer); return true; },
    flush(): void { if (!pending) return; pending = false; timers.clear(timer); commit(); },
  };
}

/** Subscribe for the lifetime of this undo window so background and page-close commit exactly once. */
export function deferDisconnect(commit: () => Promise<void>, failed: () => void, settled: () => void,
  onState: (change: (state: string) => void) => {remove(): void}) {
  const pending = deferred(() => {
    subscription.remove();
    void commit().catch(failed).finally(settled);
  }, DISCONNECT_UNDO_MS);
  const subscription = onState(state => {
    if (state === 'background' || state === 'inactive') pending.flush();
  });
  return {
    flush: pending.flush,
    cancel() {
      if (!pending.cancel()) return false;
      subscription.remove();
      return true;
    },
  };
}
