/**
 * One Taku bridge over HTTP. Paired calls sign the exact method, path and body. Public discovery and pairing use no credentials,
 * and answers with the tolerant contract readers; a non-2xx reply becomes a [BridgeError] that
 * keeps the bridge's own `code` when it sent one. `fetch` is injectable for tests.
 */
import {
  parseCapabilities, parseCreated, parseDelivery, parseDetail, parseInfo, parsePair, parseProjects, parseSessions, record, text,
  type ApprovalDecision, type BridgeInfo, type BridgeProject, type Delivery, type PairResult, type Provider, type SessionDetail, type SessionSummary,
} from './contract.ts';

export class BridgeError extends Error {
  readonly code: string;
  readonly status: number;
  constructor(message: string, code: string, status = 0) {
    super(message);
    this.code = code;
    this.status = status;
  }
}

export interface RequestAuth {
  peerChallenge(token: string, computerId: string): [string, string, string];
  requestAuthorization(token: string, method: string, path: string, body: string): string;
}

type Fetch = (url: string, init: {method: string; headers: Record<string, string>; body?: string; redirect: 'error'; signal?: AbortSignal}) =>
  Promise<{ok: boolean; status: number; url?: string; text(): Promise<string>}>;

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
  readonly baseUrl: string;
  private readonly token: string | null;
  private readonly fetchImpl: Fetch;
  private readonly timeoutMs: number;

  private readonly auth?: RequestAuth;

  constructor(baseUrl: string, token: string | null, fetchImpl?: Fetch, timeoutMs = 8000, auth?: RequestAuth) {
    this.auth = auth;
    this.baseUrl = baseUrl;
    this.token = token;
    this.fetchImpl = fetchImpl ?? ((url, init) => fetch(url, init));
    this.timeoutMs = timeoutMs;
  }

  headersFor(method: string, path: string, body = ''): Record<string, string> {
    if (!this.token) return {};
    if (!this.auth) throw new BridgeError('Secure pairing is unavailable', 'AUTH_UNAVAILABLE');
    return {Authorization: this.auth.requestAuthorization(this.token, method, path, body)};
  }

  async verifyPeer(computerId: string): Promise<void> {
    if (!this.auth || !this.token) throw new BridgeError('Secure pairing is unavailable', 'AUTH_UNAVAILABLE');
    const [device, nonce, expected] = this.auth.peerChallenge(this.token, computerId);
    const info = record(await this.request('GET', '/api/info?device=' + device + '&nonce=' + nonce, undefined, 3000));
    if (info.computerId !== computerId || !expected || info.proof !== expected) {
      throw new BridgeError('Cannot verify the paired environment', 'WRONG_ENVIRONMENT');
    }
  }

  private async request(method: string, path: string, body?: unknown, timeoutMs = this.timeoutMs): Promise<unknown> {
    const controller = typeof AbortController === 'function' ? new AbortController() : null;
    const timer = setTimeout(() => controller?.abort(), timeoutMs);
    const publicCall = path.split('?')[0] === '/api/info' || path === '/api/pair/confirm';
    const serialized = body === undefined ? undefined : JSON.stringify(body);
    let response, raw;
    try {
      response = await this.fetchImpl(`${this.baseUrl}${path}`, {
        method, redirect: 'error', signal: controller?.signal,
        headers: {Accept: 'application/json', ...(publicCall ? {} : this.headersFor(method, path, serialized)), ...(body === undefined ? {} : {'Content-Type': 'application/json'})},
        ...(serialized === undefined ? {} : {body: serialized}),
      });
      if (response.url && new URL(response.url).origin !== new URL(this.baseUrl).origin) {
        throw new BridgeError('The request was redirected', 'WRONG_ENVIRONMENT');
      }
      raw = await response.text();
    } catch (error) {
      if (error instanceof BridgeError) throw error;
      const aborted = controller?.signal.aborted;
      throw new BridgeError(aborted ? 'The environment did not answer in time' : error instanceof Error ? error.message : 'The environment is unreachable',
        aborted ? 'TIMEOUT' : 'UNREACHABLE');
    } finally {
      clearTimeout(timer);
    }
    let json: unknown = null;
    try { json = raw ? JSON.parse(raw) : null; } catch { json = null; }
    if (!response.ok) {
      const error = record(record(json).error ?? json);
      const code = text(error.code) || (response.status === 401 || response.status === 403 ? 'UNAUTHORIZED' : response.status === 404 ? 'NOT_FOUND' : 'BRIDGE_ERROR');
      throw new BridgeError(text(error.message) || text(record(json).error) || `The bridge answered ${response.status}`, code, response.status);
    }
    return json;
  }

  async info(timeoutMs?: number): Promise<BridgeInfo> { return parseInfo(await this.request('GET', '/api/info', undefined, timeoutMs)); }

  async pair(code: string, deviceName: string): Promise<PairResult> {
    const result = parsePair(await this.request('POST', '/api/pair/confirm', {code, deviceName}));
    if (!result) throw new BridgeError('The environment did not return a pairing token', 'PAIRING_FAILED');
    return result;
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
      message.images = message.images.map(image => image.uri.startsWith('/') ? {
        uri: this.baseUrl + image.uri, headers: this.headersFor('GET', image.uri),
      } : image);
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

  eventsUrl(): string { return `${this.baseUrl}/api/events`; }
}
