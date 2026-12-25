import {callAgent} from '../native/agent';
import {record} from './session';

/** Authoritative NSH GenUI project reference shared across Chat, Panels, and Home Feed. */
export interface NshProjectRef {
  schema: 'taku.nsh-genui/1';
  presentationRef: string;
  projectId: string;
  projectRevision: number;
  artifactKey: string;
  buildId?: string;
  derivedFrom?: {projectId: string; projectRevision: number} | null;
  reused?: boolean;
  params?: Record<string, unknown>;
  fallbackText?: string;
}

export interface GenUiBuildRecord {
  buildId: string;
  requestId: string;
  presentationRef: string;
  projectId: string;
  projectRevision: number;
  artifactKey: string;
  reused: boolean;
  state: 'queued' | 'compiling' | 'compiled' | 'failed' | 'cancelled' | 'superseded';
  diagnostics?: {code: string; message: string} | null;
  bundleBytes?: number;
  compileMs?: number;
}

export interface GenUiViewSnapshot {
  presentationRef: string;
  projectId: string;
  projectRevision: number;
  artifactKey: string;
  buildId?: string;
  params?: Record<string, unknown>;
  dataRevision: number;
  mountOutcome: 'mounting' | 'mounted' | 'failed' | 'unmounted' | 'closed';
  visible: boolean;
  firstFrameMs: number;
  stateRevision: number;
  state: Record<string, unknown>;
  operations: {id: string; description?: string; args?: Record<string, unknown>}[];
  fallbackText?: string;
  error?: string | null;
}

export function extractNshProjectRef(raw: unknown): NshProjectRef | null {
  const obj = record(raw);
  const direct = obj.schema === 'taku.nsh-genui/1' ? obj : record(obj.nshProject ?? obj.project);
  const projectId = typeof direct.projectId === 'string' ? direct.projectId.trim() : '';
  const artifactKey = typeof direct.artifactKey === 'string' ? direct.artifactKey.trim() : '';
  const presentationRef = typeof direct.presentationRef === 'string' ? direct.presentationRef.trim() : '';
  const projectRevision = typeof direct.projectRevision === 'number' ? direct.projectRevision : 0;
  if (!projectId || !artifactKey || !presentationRef || projectRevision <= 0) return null;
  const derivedRaw = record(direct.derivedFrom);
  const derivedFrom = typeof derivedRaw.projectId === 'string' && typeof derivedRaw.projectRevision === 'number'
    ? {projectId: derivedRaw.projectId, projectRevision: derivedRaw.projectRevision}
    : null;
  return {
    schema: 'taku.nsh-genui/1',
    presentationRef,
    projectId,
    projectRevision,
    artifactKey,
    ...(typeof direct.buildId === 'string' ? {buildId: direct.buildId} : {}),
    derivedFrom,
    reused: direct.reused === true,
    ...(direct.params && typeof direct.params === 'object' ? {params: direct.params as Record<string, unknown>} : {}),
    ...(typeof direct.fallbackText === 'string' ? {fallbackText: direct.fallbackText} : {}),
  };
}

export async function genuiCapabilities() {
  return callAgent<Record<string, unknown>>('genui/capabilities', {});
}

export async function genuiFindProjects(presentationRef: string, query: string, cursor?: string) {
  return callAgent<{projects: Record<string, unknown>[]; totalCount: number; nextCursor?: string}>(
    'genui/projects/find',
    {presentationRef, query, ...(cursor ? {cursor} : {})},
  );
}

export async function genuiGetProject(projectId: string, projectRevision: number) {
  return callAgent<Record<string, unknown>>('genui/projects/get', {projectId, projectRevision});
}

export async function genuiSubmitBuild(params: Record<string, unknown>) {
  return callAgent<GenUiBuildRecord>('genui/builds/submit', params);
}

export async function genuiGetBuild(buildId: string) {
  return callAgent<GenUiBuildRecord>('genui/builds/get', {buildId});
}

export async function genuiListBuilds(presentationRef: string, cursor?: string) {
  return callAgent<{builds: GenUiBuildRecord[]; totalCount: number; nextCursor?: string}>(
    'genui/builds/list',
    {presentationRef, ...(cursor ? {cursor} : {})},
  );
}

export async function genuiCancelBuild(buildId: string, requestId: string) {
  return callAgent<GenUiBuildRecord>('genui/builds/cancel', {buildId, requestId});
}

export async function genuiOpenBuild(buildId: string) {
  return callAgent<{buildId: string; presentationRef: string; status: string}>('genui/builds/open', {buildId});
}

export async function genuiGetView(presentationRef: string) {
  return callAgent<GenUiViewSnapshot>('genui/views/get', {presentationRef});
}

export async function genuiPushData(presentationRef: string, data: Record<string, unknown>) {
  return callAgent<{presentationRef: string; dataRevision: number; delivered: boolean}>(
    'genui/views/pushData',
    {presentationRef, data},
  );
}

export async function genuiDispatch(
  presentationRef: string,
  projectRevision: number,
  requestId: string,
  operationId: string,
  args: Record<string, unknown> = {},
  expectedDataRevision?: number,
) {
  return callAgent<Record<string, unknown>>('genui/views/dispatch', {
    presentationRef,
    projectRevision,
    requestId,
    operationId,
    args,
    ...(expectedDataRevision !== undefined ? {expectedDataRevision} : {}),
  });
}

export async function genuiGetReceipt(receiptId: string) {
  return callAgent<Record<string, unknown>>('genui/views/receipts/get', {receiptId});
}
