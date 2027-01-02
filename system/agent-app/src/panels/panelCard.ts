/**
 * What a Panel's page shows, read from the Assistant: the NSH project published as `panel:<panelId>`, or the matter
 * the panel was pinned from. Home reads the same two answers by the same rule (PanelReader.kt).
 */
import {genuiGetView, type NshProjectRef} from '../model/nshGenUi';
import {callAgent} from '../native/agent';
import {record} from '../model/session';
import {applyMatterSnapshot, ensureCard, parseMatterPresentation} from '../model/genuiStore';
import type {CardPresentation} from '../model/genui';
import type {PanelRecord} from '../model/panel';

export type PanelSource = Pick<PanelRecord, 'panelId' | 'matterId' | 'originThreadId' | 'sourceVersion'>;
export type PanelCard =
  | {state: 'loading' | 'missing' | 'failed'}
  | {state: 'ready'; presentation: CardPresentation}
  | {state: 'nsh'; nshProject: NshProjectRef};

const wait = (ms: number) => new Promise<void>(resolve => setTimeout(resolve, ms));
const BUSY_ATTEMPTS = 4, BUSY_PAUSE_MS = 150;

/** The gateway refuses a call it has no room for before running it, so that one is simply asked again. */
async function ask<T>(read: () => Promise<T>, pause: (ms: number) => Promise<void>): Promise<T> {
  for (let attempt = 1; ; attempt++) {
    try { return await read(); }
    catch (error) {
      if (record(error).code !== 'BUSY' || attempt >= BUSY_ATTEMPTS) throw error;
      await pause(BUSY_PAUSE_MS * attempt);
    }
  }
}

/** A list of panels asks for all its tiles at once; the gateway runs four calls, and the chat needs some of them. */
const AT_ONCE = 2;
let running = 0;
const queue: (() => void)[] = [];
async function inTurn<T>(read: () => Promise<T>): Promise<T> {
  if (running >= AT_ONCE) await new Promise<void>(resolve => queue.push(resolve));
  else running++;
  try { return await read(); }
  // The place goes to the next one waiting, if there is one.
  finally { const next = queue.shift(); if (next) next(); else running--; }
}

/**
 * The card of [panel] as the Assistant has it now. `missing` is its answer that there is none. A read that failed
 * throws instead, and says nothing about the panel: the caller asks again.
 */
export function readPanelCard(panel: PanelSource, pause: (ms: number) => Promise<void> = wait): Promise<PanelCard> {
  return inTurn(async () => {
    const ofProject = panel.matterId.startsWith('nsh:');
    const published = ask(() => genuiGetView(`panel:${panel.panelId}`), pause);
    // A panel pinned from a matter has that to show when its own project cannot be read.
    const view = await (ofProject ? published : published.catch(() => null));
    if (view && view.projectId && view.artifactKey && view.projectRevision > 0) return {state: 'nsh', nshProject: {
      schema: 'taku.nsh-genui/1',
      presentationRef: view.presentationRef,
      projectId: view.projectId,
      projectRevision: view.projectRevision,
      artifactKey: view.artifactKey,
      // The build tells the view a version that was published again from one that was put back.
      ...(view.buildId ? {buildId: view.buildId} : {}),
      ...(view.params ? {params: view.params} : {}),
      fallbackText: view.fallbackText,
    }};
    if (ofProject) return {state: 'missing'};
    const result = await ask(() => callAgent<{snapshot: unknown}>('readMatter', {matterId: panel.matterId}), pause);
    const raw = record(record(result).snapshot);
    const presentation = parseMatterPresentation(raw.presentation, panel.originThreadId);
    if (!presentation) return {state: 'missing'};
    ensureCard(panel.originThreadId, presentation);
    applyMatterSnapshot(raw);
    return {state: 'ready', presentation};
  });
}

/** How long after a failed read the next one is made; after the last the panel is shown as unavailable. */
export const READ_AGAIN_MS = [1000, 3000, 8000];
