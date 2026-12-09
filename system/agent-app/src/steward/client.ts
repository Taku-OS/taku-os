import {
  parseCapabilities, parseCreated, parseDelivery, parseDetail, parseInfo, parseProjects, parseSessions, record,
  type ApprovalDecision, type BridgeInfo, type BridgeProject, type Delivery, type Provider, type SessionDetail, type SessionSummary,
} from './contract.ts';

import type {SseConnection, SseHandlers} from './sse.ts';

export class BridgeError extends Error {
  readonly code: string;
  readonly status: number;
  readonly source: string;
  readonly details?: Record<string, unknown>;
  constructor(message: string, code: string, status = 0, source = 'steward', details?: Record<string, unknown>) {
    super(message);
    this.code = code;
    this.status = status;
    this.source = source;
    this.details = details;
  }
}

export interface BridgeTransport {
  request(method: string, path: string, body?: string, timeoutMs?: number): Promise<unknown>;
  events(handlers: SseHandlers, lastEventId?: string): SseConnection;
  media(path: string): string | null;
}

export interface MessageInput {
  text: string; images?: {mime: string; data: string}[]; model?: string; reasoningEffort?: string; speed?: string;
  /** Sent only to a bridge that lists permission modes. */
  permissionMode?: string;
}
export interface NewSessionInput extends MessageInput {provider: Provider; cwd: string}

function messageBody(input: MessageInput): Record<string, unknown> {
  const body: Record<string, unknown> = {text: input.text};
  if (input.images?.length) body.images = input.images;
  if (input.model) body.model = input.model;
  if (input.reasoningEffort) body.reasoningEffort = input.reasoningEffort;
  if (input.speed) body.speed = input.speed;
  if (input.permissionMode) body.permissionMode = input.permissionMode;
  return body;
}

export class BridgeClient {
  private readonly transport: BridgeTransport;
  constructor(transport: BridgeTransport) { this.transport = transport; }

  private request(method: string, path: string, body?: unknown, timeoutMs = 8000): Promise<unknown> {
    return this.transport.request(method, path, body === undefined ? undefined : JSON.stringify(body), timeoutMs);
  }

  async projects(): Promise<BridgeProject[]> { return parseProjects(await this.request('GET', '/api/projects')); }

  async setProjectShared(id: string, shared: boolean): Promise<BridgeProject[]> {
    return parseProjects(await this.request('PATCH', '/api/projects', {projects: [{id, shared}]}));
  }

  async sessions(): Promise<{computer: BridgeInfo | null; sessions: SessionSummary[]}> {
    const json = await this.request('GET', '/api/sessions');
    const computer = record(record(json).computer);
    return {computer: Object.keys(computer).length ? parseInfo(computer) : null, sessions: parseSessions(json)};
  }

  async session(id: string): Promise<SessionDetail> {
    const json = await this.request('GET', `/api/sessions/${encodeURIComponent(id)}`);
    const detail = parseDetail(json);
    if (!detail || detail.session.id !== id) throw new BridgeError('The session is no longer available', 'NOT_FOUND', 404);
    if (!detail.capabilities.models.length) detail.capabilities = {...detail.capabilities, ...parseCapabilities(record(json).capabilities)};
    for (const message of detail.messages) {
      message.images = message.images.flatMap(image => {
        const uri = image.uri.startsWith('/') ? this.transport.media(image.uri) : null;
        return uri ? [{uri}] : [];
      });
    }
    return detail;
  }

  /** Sends the next message; returns how the bridge took it when it says (empty otherwise). */
  async send(id: string, input: MessageInput): Promise<Delivery | ''> {
    return parseDelivery(await this.request('POST', `/api/sessions/${encodeURIComponent(id)}/message`, messageBody(input), 20000));
  }

  /** `POST /api/sessions`: starts Codex or Claude Code in a shared folder with its first message. */
  async createSession(input: NewSessionInput): Promise<string> {
    const json = await this.request('POST', '/api/sessions', {provider: input.provider, cwd: input.cwd, ...messageBody(input)}, 30000);
    const id = parseCreated(json);
    if (!id) throw new BridgeError('The environment did not return the new session', 'NO_SESSION');
    return id;
  }

  /** [reason] goes back to the agent with a decline; a bridge that does not read it still declines. */
  async approve(id: string, approvalId: string, decision: ApprovalDecision, reason?: string): Promise<void> {
    const note = decision === 'deny' ? reason?.trim().slice(0, 2000) : '';
    await this.request('POST', `/api/sessions/${encodeURIComponent(id)}/approve`, {approvalId, decision, ...(note ? {reason: note} : {})});
  }

  async answer(id: string, questionId: string, selectedOptionIds: string[], note?: string): Promise<void> {
    await this.request('POST', `/api/sessions/${encodeURIComponent(id)}/answer`, {questionId, selectedOptionIds, ...(note?.trim() ? {note: note.trim()} : {})});
  }

  async stop(id: string): Promise<void> { await this.request('POST', `/api/sessions/${encodeURIComponent(id)}/stop`, {}); }

  async revokeGrants(id: string): Promise<void> { await this.request('DELETE', `/api/sessions/${encodeURIComponent(id)}/approval-grants`); }

  async patchSession(id: string, body: {permissionMode?: string}): Promise<void> { await this.request('PATCH', `/api/sessions/${encodeURIComponent(id)}`, body); }

  events(handlers: SseHandlers, lastEventId?: string): SseConnection {
    return this.transport.events(handlers, lastEventId);
  }
}
