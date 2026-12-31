import {useEffect, useLayoutEffect} from 'react';
import {useStore} from 'zustand';
import {callAgent} from '../native/agent';
import type {CardPresentation} from '../model/genui';
import {record} from '../model/session';
import {applyMatterSnapshot, applyPresentation, canSyncMatter, ensureCard, getCard, genUiStore, updateCard} from '../model/genuiStore';
import {getPanel, openPanel, pinPanel, unpinPanel} from '../panels/client';
import {openMatterSurface} from '../panels/matterDemand';

const hydrations = new Map<string, Promise<void>>();
/**
 * A finished reply's saved state (its source and pin capability) can lag the reply itself: the native
 * record appears once the reply is projected (e.g. after a pending panel update). Its content is
 * already complete and shown, so a failed load is retried quietly instead of reported.
 */
const QUIET_HYDRATION_DELAYS = [1000, 3000, 8000, 20000];
const hydrationRetries = new Map<string, number>();

const errorCode = (error: unknown) => typeof record(error).code === 'string' ? String(record(error).code)
  : error instanceof Error ? error.message : 'UNAVAILABLE';

/**
 * What the long-press menu may offer for a card: `pin` only for a reply the agent made a panel
 * (`mode:"panel"`, requested by the user or suited to one) that native says can be pinned;
 * `pinned` (Open panel, Unpin) for one already on Panels. Null otherwise: no pin action at all.
 */
export function cardPanelActions(id: string): {pinned: boolean} | null {
  const card = getCard(id);
  if (!card?.hydrated || !card.pin) return null;
  if (card.pin.panelId) return {pinned: true};
  return card.request.mode === 'panel' && card.pin.canPin && card.pin.source ? {pinned: false} : null;
}

/** Only a committed native receipt reports Pinned; a failure leaves the previous capability. */
export async function pinCardToPanels(id: string) {
  const pin = getCard(id).pin;
  if (!pin?.canPin || !pin.source) throw new Error('REPLY_INCOMPLETE');
  const receipt = await pinPanel(pin.source);
  updateCard(id, current => ({...current, pin: current.pin && receipt.listRevision >= current.pin.listRevision
    ? {...current.pin, panelId: receipt.panel.panelId, listRevision: receipt.listRevision} : current.pin}));
  return receipt.panel;
}

export async function unpinCard(id: string) {
  const pin = getCard(id).pin;
  if (!pin?.panelId) throw new Error('PANEL_NOT_FOUND');
  const current = await getPanel(pin.panelId);
  const receipt = await unpinPanel(pin.panelId, current.listRevision);
  updateCard(id, current => ({...current, pin: current.pin && receipt.listRevision >= current.pin.listRevision
    ? {...current.pin, panelId: null, listRevision: receipt.listRevision} : current.pin}));
  await refresh(id);
  return receipt;
}

export async function openPinnedCard(id: string) {
  const pin = getCard(id).pin;
  if (!pin?.panelId) throw new Error('PANEL_NOT_FOUND');
  await openPanel(pin.panelId);
}

/** Native matter snapshots are the whole hydration: content and pin capability together. */
async function hydrate(id: string): Promise<void> {
  if (getCard(id).hydrated) return;
  const existing = hydrations.get(id);
  if (existing) return existing;
  const pending = (async () => {
    try {
      const result = await callAgent<{snapshot: unknown}>('readMatter', {matterId: id});
      if (!applyMatterSnapshot(result.snapshot)) throw new Error('SOURCE_UNAVAILABLE');
      hydrationRetries.delete(id);
    } catch (error) {
      const code = errorCode(error);
      if (getCard(id).presentation.kind === 'primary' && code === 'MATTER_UNAVAILABLE') {
        // The record is not projected yet. Nothing the user sees is missing: no error, no Retry;
        // Pin waits until the load succeeds.
        const attempt = hydrationRetries.get(id) ?? 0;
        if (attempt < QUIET_HYDRATION_DELAYS.length) {
          hydrationRetries.set(id, attempt + 1);
          setTimeout(() => { void hydrate(id); }, QUIET_HYDRATION_DELAYS[attempt]);
        } else hydrationRetries.delete(id); // A later mount or card action starts a fresh round.
        return;
      }
      // Any other failure (a revoked lease, an unreadable snapshot) is real and gets Retry.
      hydrationRetries.delete(id);
      updateCard(id, card => ({...card, hydrationError: code}));
    }
  })();
  hydrations.set(id, pending);
  try { await pending; }
  finally { if (hydrations.get(id) === pending) hydrations.delete(id); }
}

async function refresh(id: string): Promise<void> {
  if (!getCard(id).hydrated) return;
  try {
    const result = await callAgent<{snapshot: unknown}>('readMatter', {matterId: id});
    applyMatterSnapshot(result.snapshot);
  } catch (error) { updateCard(id, card => ({...card, syncError: errorCode(error)})); }
}

export function useGenUiCard(threadId: string, presentation: CardPresentation, active = true, preload = false) {
  const id = ensureCard(threadId, presentation);
  const card = useStore(genUiStore, state => state.cards[id]);
  const matterAdmitted = canSyncMatter(card.presentation);
  useLayoutEffect(() => {
    if (!active) return;
    if (applyPresentation(id, presentation) && getCard(id).hydrated) void refresh(id);
  }, [active, id, presentation]);
  useEffect(() => {
    if (!active || !matterAdmitted) return;
    void hydrate(id);
  }, [active, id, matterAdmitted]);
  // Each mounted card owns one surface; the shared coordinator unions them into <=2 native leases.
  useEffect(() => {
    if (!active || !card.hydrated || !matterAdmitted) return;
    const surface = openMatterSurface(`card:${id}`);
    surface.setDemand(preload ? {preload: [id]} : {visible: [id]});
    return () => surface.release();
  }, [active, id, card.hydrated, matterAdmitted, preload]);
  return {
    request: card.request, presentation: card.presentation, hydrated: card.hydrated,
    syncError: card.syncError, hydrationError: card.hydrationError, meta: card.meta, pin: card.pin,
    async retry() {
      if (!getCard(id).hydrated) await hydrate(id);
      updateCard(id, current => current.syncError ? {...current, syncError: ''} : current);
      await refresh(id);
    },
    pinToPanels: () => pinCardToPanels(id),
    unpin: () => unpinCard(id),
    openPinned: () => openPinnedCard(id),
  };
}
