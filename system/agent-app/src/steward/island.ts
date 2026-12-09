import type {Provider} from './contract.ts';
import {grantCovers, type StewardState} from './runtime.ts';
import {cleanTitle, sessionKey} from './presentation.ts';

export interface IslandSession {
  computerId: string; sessionId: string; provider: Provider; title: string; summary: string; requestId: string; approvalId: string;
  pairingVersion: string; status: 'needs_you'; attention: 'approval' | 'question'; updatedAt: number;
}

/** A computer that stopped answering keeps its sessions on the island this long, then they leave. */
export const ISLAND_OFFLINE_GRACE_MS = 120_000;
export const ISLAND_SESSION_LIMIT = 16;

type IslandState = Pick<StewardState, 'loaded' | 'computers' | 'live' | 'marks' | 'grants' | 'details'>;

/** Every computer read at least once: before that an empty list would only mean "not known yet". */
export const islandReady = (state: IslandState): boolean =>
  state.loaded && state.computers.every(c => (state.live[c.computerId]?.checkedAt ?? 0) > 0);

const followed = (state: IslandState, computerId: string, now: number): boolean => {
  const live = state.live[computerId];
  return !!live && live.syncedAt > 0 && (live.online || now - live.syncedAt < ISLAND_OFFLINE_GRACE_MS);
};

export function islandSessions(state: IslandState, now: number): IslandSession[] {
  const rows: IslandSession[] = [];
  for (const computer of state.computers) {
    if (!followed(state, computer.computerId, now)) continue;
    for (const session of state.live[computer.computerId]?.sessions ?? []) {
      if (session.status !== 'needs_you') continue;
      const key = sessionKey(computer.computerId, session.id);
      const detail = state.details[key]?.detail;
      const current = detail?.session.updatedAt === session.updatedAt && detail.session.status === session.status ? detail : undefined;
      const attention = session.attentionKind ?? (current?.pendingQuestion ? 'question' : current?.pendingApproval ? 'approval' : null);
      if (!attention) continue;
      const approval = current?.pendingApproval;
      const grant = state.grants[key];
      if (attention === 'approval' && grantCovers(grant, approval ?? null)) continue;
      const request = attention === 'question' ? current?.pendingQuestion?.text : approval?.command || approval?.title || approval?.detail;
      rows.push({
        computerId: computer.computerId, sessionId: session.id, provider: session.provider, pairingVersion: computer.version,
        title: cleanTitle(state.marks[key]?.customTitle || session.title) || 'Session',
        summary: request?.trim() || session.reason.trim(),
        requestId: (attention === 'question' ? current?.pendingQuestion?.id : approval?.id) || '',
        approvalId: attention === 'approval' && approval?.desktopOnly === false ? approval.id : '',
        status: 'needs_you', attention, updatedAt: session.updatedAt,
      });
    }
  }
  return rows.sort((a, b) => b.updatedAt - a.updatedAt).slice(0, ISLAND_SESSION_LIMIT);
}

/**
 * The native snapshot: the sessions plus each followed computer's last successful read, which
 * lets the native side drop a request it learnt from an event once a newer read no longer shows it.
 */
export function islandSnapshot(state: IslandState, now: number): string {
  const synced: Record<string, number> = {};
  for (const computer of state.computers) {
    if (followed(state, computer.computerId, now)) synced[computer.computerId] = state.live[computer.computerId].syncedAt;
  }
  return JSON.stringify({synced, sessions: islandSessions(state, now)});
}
