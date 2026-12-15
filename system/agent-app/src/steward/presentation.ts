/**
 * What My projects says (Direction A, "Quiet Signal"): one sentence for the state, orange only for
 * the sessions that need a person, details one layer down. Pure functions over bridge data, shared
 * by the Home Feed card, the Panel and the session page.
 */
import {
  compactModelName, effortLabel, permissionModeKind, providerName, stepKind, PHONE_MODES,
  type ActivityStep, type Capabilities, type Choice, type Delivery, type DiffHunk, type Provider, type SessionStatus, type SessionSummary,
} from './contract.ts';

/**
 * What this phone remembers about one session, keyed `${computerId}/${sessionId}`. It never goes
 * back to the environment: the session's own records there stay as Codex or Claude Code wrote them.
 */
export interface SessionMark {
  /** The name shown instead of the agent's title; empty means the agent's own. */
  customTitle?: string;
  /** Set by Mark as unread; cleared by Mark as read or by opening the session. */
  markedUnread?: boolean;
  /** When the session was settled (archived) here; absent means it is not settled. */
  settledAt?: number;
  /** The session's `updatedAt` when it was settled: anything newer brings it back. */
  settledBaselineUpdatedAt?: number;
  /** Whether it already waited on an approval or a question when settled. */
  settledWhileWaiting?: boolean;
}

/** A session together with the computer that runs it; sessions are unique per computer only. */
export interface ScopedSession {computerId: string; computerName: string; session: SessionSummary; mark?: SessionMark}

export interface ComputerState {computerId: string; name: string; online: boolean; sessions: number}

const WORDS = ['No', 'One', 'Two', 'Three', 'Four', 'Five', 'Six', 'Seven', 'Eight', 'Nine', 'Ten'];
export const numberWord = (n: number): string => WORDS[n] ?? String(n);

export const sessionKey = (computerId: string, sessionId: string): string => `${computerId}/${sessionId}`;

/** "Just now", "2 min", "3 h", "2 d" (cards) or "now", "12m", "3h", "2d" (list rows). */
export function ago(at: number, now: number, style: 'long' | 'short' = 'long'): string {
  if (!at) return '';
  const minutes = Math.max(0, Math.floor((now - at) / 60000));
  if (minutes < 1) return style === 'long' ? 'Just now' : 'now';
  if (minutes < 60) return style === 'long' ? `${minutes} min` : `${minutes}m`;
  const hours = Math.floor(minutes / 60);
  if (hours < 24) return style === 'long' ? `${hours} h` : `${hours}h`;
  const days = Math.floor(hours / 24);
  return style === 'long' ? `${days} d` : `${days}d`;
}

export function clock(at: number): string {
  if (!at) return '';
  const date = new Date(at);
  return `${date.getHours()}:${String(date.getMinutes()).padStart(2, '0')}`;
}

export interface Groups {needsYou: ScopedSession[]; running: ScopedSession[]; review: ScopedSession[]; failed: ScopedSession[]; idle: ScopedSession[]}

const newestFirst = (a: ScopedSession, b: ScopedSession) => b.session.updatedAt - a.session.updatedAt;

export function groupSessions(sessions: ScopedSession[]): Groups {
  const by = (status: SessionStatus) => sessions.filter(s => s.session.status === status).sort(newestFirst);
  return {needsYou: by('needs_you'), running: by('running'), review: by('review'), failed: by('failed'), idle: by('idle')};
}

// ---- My projects panel: Needs you + Recent + Settled ---------------------------------------

/** Why a session sits in Needs you; null when it belongs in Recent. */
export type NeedKind = 'approval' | 'question' | 'failed' | 'unread';

export function needKind(scoped: ScopedSession): NeedKind | null {
  const {session, mark} = scoped;
  if (session.status === 'needs_you') return session.attentionKind === 'question' ? 'question' : 'approval';
  if (session.status === 'failed') return 'failed';
  return mark?.markedUnread ? 'unread' : null;
}

export const isSettled = (scoped: ScopedSession): boolean => !!scoped.mark?.settledAt;

export interface PanelZones {needsYou: ScopedSession[]; recent: ScopedSession[]; settled: ScopedSession[]}

/**
 * The Panel's three zones: approvals, questions, failed runs and sessions marked unread need a
 * person; everything else open is Recent (running first, then newest); settled ones wait below.
 */
export function panelZones(sessions: ScopedSession[]): PanelZones {
  const zones: PanelZones = {needsYou: [], recent: [], settled: []};
  for (const scoped of sessions) {
    if (isSettled(scoped)) zones.settled.push(scoped);
    else if (needKind(scoped)) zones.needsYou.push(scoped);
    else zones.recent.push(scoped);
  }
  zones.needsYou.sort(newestFirst);
  zones.recent.sort((a, b) => Number(b.session.status === 'running') - Number(a.session.status === 'running') || newestFirst(a, b));
  zones.settled.sort((a, b) => (b.mark?.settledAt ?? 0) - (a.mark?.settledAt ?? 0));
  return zones;
}

/**
 * A settled session comes back on its own once the environment reports something new: a later
 * update, or an approval or question it was not already waiting on when it was settled.
 */
export function shouldResurface(mark: SessionMark | undefined, session: SessionSummary): boolean {
  if (!mark?.settledAt) return false;
  if (session.updatedAt > (mark.settledBaselineUpdatedAt ?? 0)) return true;
  return session.status === 'needs_you' && !mark.settledWhileWaiting;
}

/** One line, collapsed whitespace, at most 200 characters; empty restores the agent's title. */
export function cleanTitle(value: string): string {
  return value.replace(/\s+/g, ' ').trim().slice(0, 200);
}

/** The compact Needs you line under the title: "payments-api · Wants to run a command". */
export function needLine(scoped: ScopedSession, kind: NeedKind): string {
  const {session} = scoped;
  const why = kind === 'approval' ? 'Wants to run a command' : kind === 'question' ? 'Asks a question'
    : kind === 'failed' ? (session.summary || session.reason || 'Stopped with an error') : 'Marked unread';
  return [session.project, why].map(piece => piece.trim()).filter(Boolean).join(' · ');
}

/** Needs you's dot: orange for approvals, questions and unread, red for a failed run. */
export const needDot = (kind: NeedKind): string => kind === 'failed' ? '#D13B2C' : '#FF5A1F';

/**
 * The zone trays' heights (dp), counting the tray's 8 dp inset and the 7 dp gap between session
 * tiles: Needs you shows three tiles and the top of a fourth, and widens while one tile is open;
 * Recent shows about four and a half and takes Needs you's room when nothing needs a person.
 */
export const PANEL_HEIGHTS = {needsCollapsed: 212, needsOpen: 336, recent: 286, recentAlone: 428, settledBar: 44, settledOpen: 230} as const;

/** Every zone is a soft glass tray of separate rounded session tiles: no dividers between them. */
export const TILE = {radius: 16, gap: 7, inset: 8, trayRadius: 24} as const;

export function zoneHeights(needsCount: number, open: boolean): {needs: number; recent: number} {
  return {
    needs: needsCount ? open ? PANEL_HEIGHTS.needsOpen : PANEL_HEIGHTS.needsCollapsed : 0,
    recent: needsCount ? PANEL_HEIGHTS.recent : PANEL_HEIGHTS.recentAlone,
  };
}

/** A row takes a horizontal drag only when it is clearly leftward (or closes one already open). */
export function swipeClaims(dx: number, dy: number, openOffset = 0): boolean {
  if (Math.abs(dx) <= Math.abs(dy) * 1.1) return false;
  return dx < -8 || (openOffset < 0 && dx > 8);
}

export const SWIPE = {button: 88, reveal: 46, settle: 150} as const;

export const UNDO_HEIGHT = 52;

export function panelFeedbackBottom(bottomInset: number, hasUndo: boolean) {
  const undo = Math.max(24, bottomInset - 12);
  return {undo, toast: undo + 4 + (hasUndo ? UNDO_HEIGHT + 8 : 0)};
}

/** Where a released row goes: settled by a deep drag, resting on its button, or back. */
export function swipeRelease(offset: number): 'settle' | 'reveal' | 'close' {
  if (offset < -SWIPE.settle) return 'settle';
  if (offset < -SWIPE.reveal) return 'reveal';
  return 'close';
}

export function clampTrayOffset(contentHeight: number, viewHeight: number, scrollY: number): number {
  return Math.max(0, Math.min(scrollY, contentHeight - viewHeight));
}

/** The scroll fade shows only while more rows wait below and no row is being swiped. */
export function showBottomFade(contentHeight: number, viewHeight: number, scrollY: number, swiping: boolean): boolean {
  return !swiping && contentHeight - viewHeight - scrollY > 2;
}

/** "today", "yesterday" or "Nov 18" for a Settled row. */
export function settledLabel(at: number, now: number): string {
  if (!at) return 'today';
  const day = (t: number) => { const d = new Date(t); return new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime(); };
  const days = Math.round((day(now) - day(at)) / 86_400_000);
  if (days <= 0) return 'today';
  if (days === 1) return 'yesterday';
  const months = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
  const date = new Date(at);
  return `${months[date.getMonth()]} ${date.getDate()}`;
}

/** The small line under a command: where it runs and how risky the environment judged it. */
export function approvalMeta(approval: {cwd: string; risk: string}): string {
  const risk = approval.risk.trim();
  return [approval.cwd.trim(), risk ? `${risk.charAt(0).toUpperCase()}${risk.slice(1)} risk` : ''].filter(Boolean).join(' · ');
}

/** Home Feed title: "Two agents need you.", or the calmer state when nothing does. */
export function feedHeadline(groups: Groups): string {
  const needs = groups.needsYou.length;
  if (needs === 1) return 'One agent needs you.';
  if (needs > 1) return `${numberWord(needs)} agents need you.`;
  if (groups.failed.length) return groups.failed.length === 1 ? 'One session failed' : `${numberWord(groups.failed.length)} sessions failed`;
  if (groups.review.length) return groups.review.length === 1 ? 'One change is ready to review.' : `${numberWord(groups.review.length)} changes are ready to review.`;
  if (groups.running.length) return groups.running.length === 1 ? 'One agent is working.' : `${numberWord(groups.running.length)} agents are working.`;
  return 'All quiet.';
}

/** One plain sentence per waiting session, in the bridge's own words when it gave them. */
export function attentionLine(scoped: ScopedSession): string {
  const {session} = scoped;
  const reason = session.reason.trim();
  if (reason) return /[.!?…]$/.test(reason) ? reason : `${reason}.`;
  const agent = providerName(session.provider);
  if (session.attentionKind === 'question') return `${agent} has a question about ${session.title.toLowerCase()}.`;
  if (session.attentionKind === 'approval') return `${agent} wants to run a command in ${session.project || 'a project'}.`;
  return `${agent} is waiting for you in ${session.project || session.title}.`;
}

export const attentionAction = (session: SessionSummary): string =>
  session.status === 'failed' ? 'Failed' : session.attentionKind === 'question' ? 'Answer' : 'Approve';

export function feedRows(groups: Groups): ScopedSession[] {
  return (groups.needsYou.length ? groups.needsYou : groups.failed).slice(0, 2);
}

export function modelPillLabel(provider: Provider, model: string, effort: string, speed: string): string {
  return [compactModelName(model) || providerName(provider), effort && effortLabel(effort),
    speed.toLowerCase() === 'fast' && 'Fast'].filter(Boolean).join(' · ');
}

export function modelChoices(provider: Provider, models: Choice[], current: string, selected: string): Choice[] {
  const retained = new Set([current, selected].filter(Boolean));
  const visible = provider === 'codex'
    ? models.filter(({id}) => /^(?:gpt-)?6\.[12](?:[._-]|$)/i.test(id) || retained.has(id))
    : models;
  const choices = new Map(visible.map(model => [model.id, model]));
  for (const id of retained) {
    if (!choices.has(id)) choices.set(id, {id, label: id, detail: ''});
  }
  return Array.from(choices.values(), model => ({...model, label: compactModelName(model.label)}));
}

/** "3 running · 2 ready to review" pieces for the Feed card footer; empty counts are left out. */
export function feedCounts(groups: Groups): {running: number; review: number} {
  return {running: groups.running.length, review: groups.review.length};
}

export function rowDetail(scoped: ScopedSession): string {
  const {session} = scoped;
  const pieces = session.status === 'review'
    ? [session.project, session.prLabel, session.testSummary]
    : [session.project, session.summary || session.reason];
  return pieces.map(piece => piece.trim()).filter(Boolean).join(' · ');
}

export function syncedLine(at: number, names: string[]): string {
  if (!at) return names.length ? names.join(', ') : '';
  return [`Synced ${clock(at)}`, names.join(', ')].filter(Boolean).join(' · ');
}

export const plural = (n: number, one: string, many = `${one}s`): string => `${n} ${n === 1 ? one : many}`;

export const statusColor = (status: SessionStatus): string => ({
  needs_you: '#F2551D', running: '#4F86C6', review: '#2FA24F', failed: '#D93A2B', idle: 'rgba(0,0,0,0.32)',
})[status];

export function statusLabel(status: SessionStatus): string {
  return ({needs_you: 'Needs you', running: 'Running', review: 'Ready to review', failed: 'Didn’t finish', idle: 'Idle'})[status];
}

/** "Claude Code wants to run npx prisma …" style lines stay at two lines on the lock screen. */
export function clampText(value: string, max: number): string {
  const single = value.replace(/\s+/g, ' ').trim();
  return single.length <= max ? single : `${single.slice(0, max - 1).trimEnd()}…`;
}

// ---- Session page: running steps, delivery notes ------------------------------------------

/**
 * The running strip's steps, newest last: the bridge's own (at most three) when it reports them,
 * otherwise one step read from the session's summary while it runs; nothing once it stopped.
 */
export function liveSteps(activity: ActivityStep[], session: Pick<SessionSummary, 'status' | 'summary' | 'reason' | 'updatedAt'>): ActivityStep[] {
  if (session.status !== 'running' && session.status !== 'needs_you') return [];
  if (activity.length) return activity.slice(-3);
  if (session.status !== 'running') return [];
  const line = (session.summary || session.reason).replace(/\s+/g, ' ').trim();
  return line ? [{id: 'summary', kind: stepKind(line), label: line, detail: '', status: 'running', at: session.updatedAt}] : [];
}

/** "8s", "3m", "1h" since a step started; empty when unknown. */
export function elapsed(at: number, now: number): string {
  if (!at || now < at) return '';
  const seconds = Math.floor((now - at) / 1000);
  if (seconds < 60) return `${Math.max(1, seconds)}s`;
  const minutes = Math.floor(seconds / 60);
  return minutes < 60 ? `${minutes}m` : `${Math.floor(minutes / 60)}h`;
}

/** The composer's one-line note after a send while the agent was busy (or not): Steering, Queued, 3 queued, Sent. */
export function deliveryNote(kind: Delivery, waiting = 1): string {
  if (kind === 'steer') return 'Steering';
  if (kind === 'queued') return waiting > 1 ? `${waiting} queued` : 'Queued';
  return 'Sent';
}

/** How long a Steering / Sent note stays; Queued stays while anything waits. */
export const DELIVERY_NOTE_MS = 6000;

// ---- Changes sheet: long lines -------------------------------------------------------------

/** A diff line longer than this is cut (minified files): wider rows stop rendering on some GPUs. */
export const MAX_DIFF_CHARS = 480;
/** JetBrains Mono's advance at the diff's 11.5 sp, rounded up; wide (CJK) characters take two. */
const DIFF_CHAR = 7;

/** One display line: tabs as four spaces, cut at [MAX_DIFF_CHARS]. */
export function diffLineText(value: string): string {
  const line = value.replace(/\t/g, '    ');
  return line.length > MAX_DIFF_CHARS ? `${line.slice(0, MAX_DIFF_CHARS - 1)}…` : line;
}

/** Monospace columns a line takes: wide East Asian characters and emoji count twice. */
export function diffColumns(value: string): number {
  let columns = 0;
  for (const char of value) {
    const code = char.codePointAt(0) ?? 0;
    columns += code >= 0x1100 && (code <= 0x115f || (code >= 0x2e80 && code <= 0xa4cf) || (code >= 0xac00 && code <= 0xd7a3)
      || (code >= 0xf900 && code <= 0xfaff) || (code >= 0xfe30 && code <= 0xfe4f) || (code >= 0xff00 && code <= 0xff60)
      || (code >= 0xffe0 && code <= 0xffe6) || code >= 0x1f300) ? 2 : 1;
  }
  return columns;
}

/**
 * The widths a file's rows need so a long line scrolls sideways at full length instead of wrapping
 * or being squeezed: the number column fits the largest line number, the row the longest line.
 */
export function diffWidths(hunks: DiffHunk[], screen: number): {number: number; row: number} {
  let digits = 2, columns = 0;
  for (const hunk of hunks) {
    columns = Math.max(columns, diffColumns(hunk.header));
    for (const line of hunk.lines) {
      digits = Math.max(digits, String(line.newLine ?? line.oldLine ?? '').length);
      columns = Math.max(columns, diffColumns(diffLineText(line.text)));
    }
  }
  const number = digits * DIFF_CHAR + 12;
  return {number, row: Math.max(screen, Math.ceil(number + 14 + columns * DIFF_CHAR * 1.04 + 28))};
}

// ---- Permissions ---------------------------------------------------------------------------

/** The permission choices to offer and which one is on: the bridge's own modes, else Approval / Auto. */
export function permissionChoices(caps: Pick<Capabilities, 'permissionModes'>, mode: string): {items: Choice[]; selected: string; local: boolean} {
  const local = !caps.permissionModes.length;
  const items = local ? PHONE_MODES : caps.permissionModes;
  const exact = items.find(item => item.id === mode);
  const kind = permissionModeKind(mode) || 'approval';
  const selected = exact?.id ?? items.find(item => permissionModeKind(item.id) === kind)?.id ?? items[0]?.id ?? '';
  return {items, selected, local};
}

