/**
 * The Taku bridge wire contract (the desktop daemon that serves Codex and Claude Code sessions to
 * My projects). Every reader here is tolerant: an unknown or missing field degrades to an empty
 * value rather than throwing, because the bridge ships on the user's computer on its own schedule.
 * Pure functions, free of React and native imports, so the mapping is unit tested.
 */

export type Json = Record<string, unknown>;
export type Provider = 'codex' | 'claude';
export type SessionStatus = 'needs_you' | 'running' | 'review' | 'idle' | 'failed';
export type AttentionKind = 'approval' | 'question' | null;
export type NotificationKind = 'approval_requested' | 'question_asked' | 'review_ready' | 'run_failed';

export const DEFAULT_BRIDGE_URL = 'http://127.0.0.1:47928';
export const NOTIFICATION_KINDS: readonly NotificationKind[] = ['approval_requested', 'question_asked', 'review_ready', 'run_failed'];

export interface AgentInfo {provider: Provider; name: string; signedIn: boolean; projects: number | null; detail: string}
export interface BridgeInfo {
  computerId: string; name: string; os: string; agents: AgentInfo[]; version: string;
  pairingActive: boolean; lanUrls: string[]; location: string;
}
export interface DiffStat {files: number; added: number; removed: number}
export interface SessionSummary {
  id: string; provider: Provider; title: string; project: string; cwd: string; branch: string; worktree: string | boolean;
  status: SessionStatus; attentionKind: AttentionKind; reason: string; summary: string; updatedAt: number;
  model: string; reasoningEffort: string; speed: string; diffStat: DiffStat | null; testSummary: string;
  prLabel: string; prUrl: string;
  /** The agent's permission / approval mode as the bridge names it; empty when it does not say. */
  permissionMode: string;
}
export interface MessageImage {uri: string; headers?: Record<string, string>}
export interface SessionMessage {id: string; role: 'user' | 'assistant' | 'system'; text: string; createdAt: number; images: MessageImage[]}
export interface PendingApproval {allowSessionEligible: boolean; tool: string; cwd: string; risk: string; desktopOnly: boolean; id: string; command: string; detail: string; title: string}
export interface QuestionOption {id: string; label: string; description: string}
export interface PendingQuestion {id: string; text: string; options: QuestionOption[]; multiSelect: boolean}
export type DiffLineKind = 'add' | 'del' | 'context';
export interface DiffLine {kind: DiffLineKind; text: string; oldLine: number | null; newLine: number | null}
export interface DiffHunk {header: string; lines: DiffLine[]}
export interface DiffFile {path: string; added: number; removed: number; hunks: DiffHunk[]}
export interface SessionDiff {branch: string; baseBranch: string; worktree: string | boolean; files: DiffFile[]}
export interface Choice {id: string; label: string; detail: string}
export interface Capabilities {
  models: Choice[]; reasoningEfforts: Choice[]; speeds: Choice[];
  /** Modes the bridge can switch to with the next message; empty when it cannot (the phone then keeps its own). */
  permissionModes: Choice[];
  /** Approval decisions the bridge accepts, when it lists them; empty means unknown (allow_once and deny always work). */
  approvalDecisions: ApprovalDecision[];
}
export type ApprovalDecision = 'allow_once' | 'allow_session' | 'deny';
export type StepKind = 'command' | 'edit' | 'read' | 'search' | 'tool' | 'thinking';
/** One tool call or step of a running turn, newest last. */
export interface ActivityStep {id: string; kind: StepKind; label: string; detail: string; status: 'running' | 'done' | 'failed'; at: number}
/** How the bridge took a message: live into the running turn, queued after it, or as a new turn. */
export type Delivery = 'steer' | 'queued' | 'sent';
export interface SessionDetail {
  session: SessionSummary; messages: SessionMessage[]; pendingApproval: PendingApproval | null;
  pendingQuestion: PendingQuestion | null; diff: SessionDiff | null; capabilities: Capabilities;
  /** The running turn's steps when the bridge reports them; empty otherwise. */
  activity: ActivityStep[];
}
export interface BridgeProject {id: string; name: string; path: string; provider: Provider | null; shared: boolean}
export interface PairResult {token: string; computer: BridgeInfo; projects: BridgeProject[]}
export interface NotificationTrigger {
  approvalId: string; eventId: string; kind: NotificationKind; sessionId: string; provider: Provider; computerName: string;
  requestId?: string;
  project: string; branch: string; title: string; body: string; sessionTitle?: string;
  primaryAction: {id: string; label: string}; secondaryAction: {id: string; label: string};
}

export const record = (v: unknown): Json => v !== null && typeof v === 'object' && !Array.isArray(v) ? v as Json : {};
export const list = (v: unknown): unknown[] => Array.isArray(v) ? v : [];
export const text = (v: unknown): string => typeof v === 'string' ? v : typeof v === 'number' && Number.isFinite(v) ? String(v) : '';
const firstText = (...values: unknown[]): string => values.map(text).find(Boolean) ?? '';
const count = (v: unknown): number => {
  const n = typeof v === 'number' ? v : typeof v === 'string' && v.trim() ? Number(v) : NaN;
  return Number.isFinite(n) && n >= 0 ? Math.floor(n) : 0;
};
const optionalCount = (v: unknown): number | null => v === undefined || v === null || v === '' ? null : count(v);

/** Epoch milliseconds from an ISO string, seconds or milliseconds; 0 when absent. */
export function timeOf(v: unknown): number {
  if (typeof v === 'number' && Number.isFinite(v) && v > 0) return v < 1e12 ? v * 1000 : v;
  if (typeof v === 'string' && v) {
    const numeric = Number(v);
    if (Number.isFinite(numeric) && numeric > 0) return timeOf(numeric);
    const parsed = Date.parse(v);
    return Number.isFinite(parsed) ? parsed : 0;
  }
  return 0;
}

export function providerOf(v: unknown): Provider {
  const value = text(v).toLowerCase();
  return value.startsWith('claude') || value === 'anthropic' ? 'claude' : 'codex';
}
export const providerName = (provider: Provider): string => provider === 'claude' ? 'Claude Code' : 'Codex';

const STATUSES: readonly SessionStatus[] = ['needs_you', 'running', 'review', 'idle', 'failed'];
export function statusOf(v: unknown): SessionStatus {
  const value = text(v).toLowerCase().replace(/[\s-]+/g, '_');
  if ((STATUSES as readonly string[]).includes(value)) return value as SessionStatus;
  if (value === 'attention' || value === 'needs_attention' || value === 'waiting') return 'needs_you';
  if (value === 'ready' || value === 'ready_to_review' || value === 'completed' || value === 'done') return 'review';
  if (value === 'error' || value === 'stopped_with_error') return 'failed';
  return 'idle';
}

function attentionOf(v: unknown): AttentionKind {
  const value = text(v).toLowerCase();
  return value === 'approval' || value === 'question' ? value : null;
}

function diffStatOf(v: unknown): DiffStat | null {
  const value = record(v);
  if (!Object.keys(value).length) return null;
  const stat = {files: count(value.files), added: count(value.added ?? value.additions), removed: count(value.removed ?? value.deletions)};
  return stat.files || stat.added || stat.removed ? stat : null;
}

function agentOf(v: unknown): AgentInfo | null {
  if (typeof v === 'string' && v.trim()) {
    const provider = providerOf(v);
    return {provider, name: providerName(provider), signedIn: true, projects: null, detail: ''};
  }
  const value = record(v);
  const raw = firstText(value.provider, value.id, value.name);
  if (!raw) return null;
  const provider = providerOf(raw);
  const signedIn = value.signedIn === undefined && value.available === undefined && value.status === undefined
    ? true : value.signedIn === true || value.available === true || text(value.status) === 'ready' || text(value.status) === 'signed_in';
  return {provider, name: providerName(provider), signedIn, projects: optionalCount(value.projects ?? value.projectCount), detail: text(value.detail ?? value.message)};
}

export function parseInfo(v: unknown): BridgeInfo {
  const value = record(v);
  const agents = list(value.agents).map(agentOf).filter((agent): agent is AgentInfo => !!agent);
  return {
    computerId: firstText(value.computerId, value.id), name: firstText(value.name, value.computerName) || 'Environment',
    os: text(value.os), agents: agents.filter((agent, index) => agents.findIndex(a => a.provider === agent.provider) === index),
    version: text(value.version), pairingActive: value.pairingActive === true,
    lanUrls: list(value.lanUrls).map(text).filter(url => /^https?:\/\//.test(url)), location: text(value.location ?? value.label),
  };
}

export function parseSession(v: unknown): SessionSummary | null {
  const value = record(v);
  const id = text(value.id);
  if (!id) return null;
  const status = statusOf(value.status);
  return {
    id, provider: providerOf(value.provider), title: firstText(value.title, value.name) || 'Untitled session',
    project: text(value.project), cwd: text(value.cwd), branch: text(value.branch), worktree: typeof value.worktree === 'boolean' ? value.worktree : text(value.worktree),
    status, attentionKind: status === 'needs_you' ? attentionOf(value.attentionKind) : null,
    reason: text(value.reason), summary: text(value.summary), updatedAt: timeOf(value.updatedAt),
    model: text(value.model), reasoningEffort: text(value.reasoningEffort), speed: text(value.speed),
    diffStat: diffStatOf(value.diffStat), testSummary: text(value.testSummary), prLabel: text(value.prLabel), prUrl: safeWebUrl(value.prUrl),
    permissionMode: firstText(value.permissionMode, value.approvalMode, value.approvalPolicy),
  };
}

export function parseSessions(v: unknown): SessionSummary[] {
  const value = record(v);
  return list(Array.isArray(v) ? v : value.sessions).map(parseSession).filter((s): s is SessionSummary => !!s);
}

function imageOf(v: unknown, sessionId: string): MessageImage | null {
  const value = record(v);
  const url = typeof v === 'string' ? v : firstText(value.url, value.uri, value.dataUrl);
  const prefix = `/api/sessions/${encodeURIComponent(sessionId)}/images/`;
  if (sessionId && url.startsWith(prefix) && /^[a-f0-9]{24}$/.test(url.slice(prefix.length))) return {uri: url};
  if (url.startsWith('data:image/')) return {uri: url};
  const data = text(value.data ?? value.base64);
  const mime = firstText(value.mime, value.mimeType, value.mediaType) || 'image/png';
  return data && /^image\/[a-z0-9.+-]+$/i.test(mime) ? {uri: `data:${mime};base64,${data}`} : null;
}

function roleOf(v: unknown): SessionMessage['role'] {
  const value = text(v).toLowerCase();
  return value === 'user' || value === 'human' ? 'user' : value === 'system' ? 'system' : 'assistant';
}

function messageText(value: Json): string {
  const direct = firstText(value.text, value.markdown, value.content, value.body);
  if (direct) return direct;
  return list(value.content).map(part => text(record(part).text)).filter(Boolean).join('\n\n');
}

export function parseMessages(v: unknown, sessionId: string): SessionMessage[] {
  return list(v).map((raw, index) => {
    const value = record(raw);
    return {
      id: firstText(value.id) || `message-${index}`, role: roleOf(value.role ?? value.author), text: messageText(value),
      createdAt: timeOf(value.createdAt ?? value.at ?? value.timestamp),
      images: list(value.images ?? value.attachments).map(image => imageOf(image, sessionId)).filter((i): i is MessageImage => !!i),
    };
  }).filter(message => message.text.trim() || message.images.length);
}

export function parseApproval(v: unknown): PendingApproval | null {
  const value = record(v);
  const id = firstText(value.id, value.approvalId);
  if (!id) return null;
  const command = Array.isArray(value.command) ? value.command.map(text).join(' ') : text(value.command);
  return {id, command, allowSessionEligible: value.allowSessionEligible === true, tool: text(value.tool), cwd: text(value.cwd), risk: text(value.risk), desktopOnly: value.desktopOnly !== false, detail: firstText(value.detail, value.reason, value.description, value.summary), title: firstText(value.title)};
}

export function parseQuestion(v: unknown): PendingQuestion | null {
  const value = record(v);
  const id = firstText(value.id, value.questionId);
  if (!id) return null;
  const options = list(value.options).map((raw, index) => {
    if (typeof raw === 'string') return {id: raw, label: raw, description: ''};
    const option = record(raw);
    const label = firstText(option.label, option.title, option.text);
    return {id: firstText(option.id) || label || String(index), label, description: text(option.description)};
  }).filter(option => option.label);
  return {id, text: firstText(value.text, value.question, value.prompt), options, multiSelect: value.multiSelect === true || value.multiple === true};
}

/** A hunk is either structured lines or a raw unified-diff string; both become the same rows. */
export function parseHunk(v: unknown): DiffHunk {
  if (typeof v === 'string') return unifiedHunk(v);
  const value = record(v);
  if (typeof value.patch === 'string' || typeof value.diff === 'string') return unifiedHunk(text(value.patch ?? value.diff));
  const header = text(value.header);
  const start = hunkStart(header);
  let oldLine = start.old, newLine = start.new;
  const lines = list(value.lines).map((raw): DiffLine => {
    if (typeof raw === 'string') return lineFromPatch(raw);
    const line = record(raw);
    const kind = lineKind(line.kind ?? line.type ?? line.op);
    return {kind, text: text(line.text ?? line.content), oldLine: optionalCount(line.oldLine ?? line.oldNumber), newLine: optionalCount(line.newLine ?? line.newNumber)};
  }).map(line => {
    // Number lines the bridge left unnumbered from the hunk header, the way a unified diff reads.
    const numbered = {...line, oldLine: line.oldLine ?? (line.kind !== 'add' && oldLine ? oldLine : null),
      newLine: line.newLine ?? (line.kind !== 'del' && newLine ? newLine : null)};
    if (line.kind !== 'add' && oldLine) oldLine++;
    if (line.kind !== 'del' && newLine) newLine++;
    return numbered;
  });
  return {header, lines};
}

function lineKind(v: unknown): DiffLineKind {
  const value = text(v).toLowerCase();
  return value === 'add' || value === 'added' || value === '+' || value === 'insert' ? 'add'
    : value === 'del' || value === 'delete' || value === 'deleted' || value === 'remove' || value === 'removed' || value === '-' ? 'del' : 'context';
}

function lineFromPatch(raw: string): DiffLine {
  const sign = raw[0];
  return {kind: sign === '+' ? 'add' : sign === '-' ? 'del' : 'context', text: sign === '+' || sign === '-' || sign === ' ' ? raw.slice(1) : raw, oldLine: null, newLine: null};
}

function hunkStart(header: string): {old: number; new: number} {
  const match = /@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@/.exec(header);
  return match ? {old: Number(match[1]), new: Number(match[2])} : {old: 0, new: 0};
}

function unifiedHunk(patch: string): DiffHunk {
  const rows = patch.replace(/\r\n/g, '\n').split('\n');
  const headerIndex = rows.findIndex(row => row.startsWith('@@'));
  const header = headerIndex >= 0 ? rows[headerIndex] : '';
  const body = rows.slice(headerIndex + 1).filter((row, index, all) => !(index === all.length - 1 && row === ''))
    .filter(row => !row.startsWith('\\ No newline'));
  return parseHunk({header, lines: body.map(row => {
    const line = lineFromPatch(row);
    return {kind: line.kind, text: line.text};
  })});
}

export function parseDiff(v: unknown): SessionDiff | null {
  const value = record(v);
  const files = list(value.files).map((raw): DiffFile | null => {
    const file = record(raw);
    const path = firstText(file.path, file.file, file.name);
    if (!path) return null;
    const hunks = list(file.hunks).map(parseHunk);
    const added = file.added ?? file.additions, removed = file.removed ?? file.deletions;
    return {
      path, hunks,
      added: added === undefined ? hunks.reduce((sum, h) => sum + h.lines.filter(l => l.kind === 'add').length, 0) : count(added),
      removed: removed === undefined ? hunks.reduce((sum, h) => sum + h.lines.filter(l => l.kind === 'del').length, 0) : count(removed),
    };
  }).filter((file): file is DiffFile => !!file);
  if (!files.length && !text(value.branch) && typeof value.worktree !== 'boolean' && !text(value.worktree)) return null;
  return {branch: text(value.branch), baseBranch: firstText(value.baseBranch, value.base), worktree: typeof value.worktree === 'boolean' ? value.worktree : text(value.worktree), files};
}

function choices(v: unknown, label: (id: string) => string, detail: (id: string) => string = () => ''): Choice[] {
  return list(v).map(raw => {
    if (typeof raw === 'string') return {id: raw, label: label(raw), detail: detail(raw)};
    const value = record(raw);
    const id = firstText(value.id, value.value, value.name);
    return {id, label: firstText(value.label, value.name) || label(id), detail: firstText(value.description, value.detail) || detail(id)};
  }).filter(choice => choice.id);
}

const EFFORT_LABELS: Record<string, string> = {minimal: 'Minimal', low: 'Low', medium: 'Medium', high: 'High', xhigh: 'Extra high', extra_high: 'Extra high', max: 'Max'};
const SPEED_LABELS: Record<string, string> = {standard: 'Standard', fast: 'Fast'};
const titleCase = (id: string) => id ? id[0].toUpperCase() + id.slice(1).replace(/[_-]+/g, ' ') : id;
export const effortLabel = (id: string): string => EFFORT_LABELS[id.toLowerCase()] ?? titleCase(id);
export const speedLabel = (id: string): string => SPEED_LABELS[id.toLowerCase()] ?? titleCase(id);

const CLAUDE_MODEL_ID = /^claude-(opus|sonnet|haiku|fable)-(\d+)-(\d+)(?:-latest|-\d{8})?$/i;

/** The composer pill's short name: "Opus 5.5" for Claude ids and labels; other names stay as sent. */
export function compactModelName(label: string): string {
  const id = CLAUDE_MODEL_ID.exec(label);
  return id ? `${titleCase(id[1])} ${id[2]}.${id[3]}` : label.replace(/^Claude\s+(?=(Opus|Sonnet|Haiku|Fable)\b)/i, '');
}

/** The Model sheet's full name: "Claude Opus 5.5" for a bare Claude id; a label the environment sent stays whole. */
export function fullModelName(label: string): string {
  const id = CLAUDE_MODEL_ID.exec(label);
  return id ? `Claude ${titleCase(id[1])} ${id[2]}.${id[3]}` : label;
}

const DECISIONS: readonly ApprovalDecision[] = ['allow_once', 'allow_session', 'deny'];

export function parseCapabilities(v: unknown): Capabilities {
  const value = record(v);
  return {
    models: choices(value.models, id => id),
    reasoningEfforts: choices(value.reasoningEfforts, effortLabel),
    speeds: choices(value.speeds, speedLabel),
    permissionModes: choices(value.permissionModes ?? value.approvalModes, permissionModeLabel),
    approvalDecisions: list(value.approvalDecisions ?? value.decisions).map(text)
      .filter((d): d is ApprovalDecision => (DECISIONS as readonly string[]).includes(d)),
  };
}

// ---- Permission modes ---------------------------------------------------------------------

/** The phone's two plain modes; a bridge's own ids (on-request, acceptEdits, …) map onto them for display. */
export const PHONE_MODES: Choice[] = [
  {id: 'approval', label: 'Approval', detail: ''},
  {id: 'auto', label: 'Auto', detail: ''},
];
const AUTO_MODES = ['auto', 'full_auto', 'never', 'accept_edits', 'acceptedits', 'bypass_permissions', 'bypasspermissions', 'yolo', 'danger_full_access'];
const ASK_MODES = ['approval', 'ask', 'on_request', 'untrusted', 'on_failure', 'default', 'manual', 'read_only'];
const modeKey = (id: string) => id.trim().toLowerCase().replace(/[\s-]+/g, '_');

/** 'auto' when the mode approves requests on its own, 'approval' when it asks, '' when unknown. */
export function permissionModeKind(id: string): 'approval' | 'auto' | '' {
  const key = modeKey(id);
  if (!key) return '';
  if (AUTO_MODES.includes(key)) return 'auto';
  if (ASK_MODES.includes(key)) return 'approval';
  return key === 'plan' ? 'approval' : '';
}
export function permissionModeLabel(id: string): string {
  const key = modeKey(id);
  if (key === 'plan') return 'Plan';
  const kind = permissionModeKind(id);
  return kind === 'auto' ? 'Auto' : kind === 'approval' ? 'Approval' : titleCase(id);
}

// ---- Running steps ------------------------------------------------------------------------

/** What kind of step a label or tool name describes, for its icon. */
export function stepKind(raw: string): StepKind {
  const value = raw.toLowerCase();
  if (/\b(bash|shell|exec|command|run|running|ran|terminal|npm|npx|pnpm|yarn|git|make|pytest|cargo|go test)\b/.test(value)) return 'command';
  if (/\b(edit|edited|editing|write|wrote|writing|patch|apply|applied|update|updated|updating|create|created|multiedit|file_change)\b/.test(value)) return 'edit';
  if (/\b(read|reading|open|opened|view|cat|ls)\b/.test(value)) return 'read';
  if (/\b(search|searching|grep|glob|find|rg|web_?search|fetch)\b/.test(value)) return 'search';
  if (/\b(think|thinking|reason|reasoning|plan|planning)\b/.test(value)) return 'thinking';
  return 'tool';
}

export function parseStep(v: unknown, index = 0): ActivityStep | null {
  if (typeof v === 'string') return v.trim() ? {id: `step-${index}`, kind: stepKind(v), label: v.trim(), detail: '', status: 'done', at: 0} : null;
  const value = record(v);
  const command = Array.isArray(value.command) ? value.command.map(text).join(' ') : text(value.command);
  const label = firstText(command, value.label, value.title, value.summary, value.text, value.path, value.name, value.tool);
  if (!label.trim()) return null;
  const rawKind = firstText(value.kind, value.type, value.tool, value.name);
  const kinds: readonly string[] = ['command', 'edit', 'read', 'search', 'tool', 'thinking'];
  const status = text(value.status).toLowerCase();
  return {
    id: firstText(value.id, value.callId, value.itemId) || `step-${index}`,
    kind: command ? 'command' : kinds.includes(rawKind) ? rawKind as StepKind : stepKind(`${rawKind} ${label}`),
    label: label.replace(/\s+/g, ' ').trim(), detail: firstText(value.detail, value.path !== label ? value.path : '', value.cwd),
    status: status === 'running' || status === 'in_progress' || status === 'started' || status === 'pending' ? 'running'
      : status === 'failed' || status === 'error' ? 'failed' : 'done',
    at: timeOf(value.at ?? value.startedAt ?? value.createdAt ?? value.timestamp),
  };
}

export function parseActivity(v: unknown): ActivityStep[] {
  return list(v).map(parseStep).filter((s): s is ActivityStep => !!s).slice(-50);
}

/** Merges new or updated steps (by id) into [current], newest last, at most 50. */
export function mergeSteps(current: ActivityStep[], incoming: ActivityStep[]): ActivityStep[] {
  const out = [...current];
  for (const step of incoming) {
    const at = out.findIndex(s => s.id === step.id);
    if (at >= 0) out[at] = {...out[at], ...step, at: step.at || out[at].at};
    else out.push(step);
  }
  return out.slice(-50);
}

/** The bridge's answer to a message: `{delivery: 'steer' | 'queued'}` when it says how it took it. */
export function parseDelivery(v: unknown): Delivery | '' {
  const value = record(v);
  const raw = firstText(value.delivery, value.mode, value.status).toLowerCase();
  if (raw === 'steer' || raw === 'steered' || raw === 'steering' || raw === 'interrupt') return 'steer';
  if (raw === 'queued' || raw === 'queue' || raw === 'enqueued') return 'queued';
  return raw === 'sent' || raw === 'started' || raw === 'accepted' ? 'sent' : '';
}

/** A new session's id from `POST /api/sessions`. */
export function parseCreated(v: unknown): string {
  const value = record(v);
  return firstText(value.sessionId, value.id, record(value.session).id);
}

export function parseDetail(v: unknown): SessionDetail | null {
  const value = record(v);
  const session = parseSession(value.session);
  if (!session) return null;
  return {
    session, messages: parseMessages(value.messages, session.id), pendingApproval: parseApproval(value.pendingApproval),
    pendingQuestion: parseQuestion(value.pendingQuestion), diff: parseDiff(value.diff), capabilities: parseCapabilities(value.capabilities),
    activity: parseActivity(value.activity ?? value.steps),
  };
}

export function parseProjects(v: unknown): BridgeProject[] {
  const value = record(v);
  return list(Array.isArray(v) ? v : value.projects).map(raw => {
    const project = record(raw);
    const path = text(project.path ?? project.cwd);
    const id = firstText(project.id, path, project.name);
    if (!id) return null;
    const provider = project.provider === undefined ? null : providerOf(project.provider);
    const shared = project.shared ?? project.enabled ?? project.share;
    return {id, name: firstText(project.name) || path.split('/').filter(Boolean).pop() || id, path, provider, shared: shared !== false};
  }).filter((p): p is BridgeProject => !!p);
}

export function parsePair(v: unknown): PairResult | null {
  const value = record(v);
  const token = text(value.token);
  if (!token) return null;
  return {token, computer: parseInfo(value.computer), projects: parseProjects(value.projects)};
}

/** Only the four event kinds that warrant interrupting the user; never a running summary. */
export function parseTrigger(v: unknown): NotificationTrigger | null {
  const value = record(v);
  const kind = text(value.kind) as NotificationKind;
  const eventId = text(value.eventId), sessionId = text(value.sessionId);
  if (!NOTIFICATION_KINDS.includes(kind) || !eventId || !sessionId) return null;
  const action = (raw: unknown, fallback: {id: string; label: string}) => {
    const a = record(raw);
    return {id: text(a.id) || fallback.id, label: text(a.label) || fallback.label};
  };
  return {
    approvalId: text(value.approvalId), eventId, kind, sessionId, provider: providerOf(value.provider), computerName: text(value.computerName),
    requestId: firstText(value.requestId, kind === 'question_asked' ? value.questionId : value.approvalId) || undefined,
    project: text(value.project), branch: text(value.branch), title: text(value.title), body: text(value.body), sessionTitle: text(value.sessionTitle) || undefined,
    primaryAction: kind === 'approval_requested' && (!text(value.approvalId) || value.desktopOnly === true)
      ? {id: 'open_session', label: 'Open session'} : action(value.primaryAction, defaultPrimary(kind)),
    secondaryAction: action(value.secondaryAction, {id: 'open_session', label: 'Open session'}),
  };
}

export function defaultPrimary(kind: NotificationKind): {id: string; label: string} {
  switch (kind) {
    case 'approval_requested': return {id: 'approve_once', label: 'Approve once'};
    case 'question_asked': return {id: 'reply', label: 'Reply'};
    case 'review_ready': return {id: 'review_diff', label: 'Review diff'};
    default: return {id: 'open_session', label: 'View details'};
  }
}

export function safeWebUrl(v: unknown): string {
  const value = text(v).trim();
  return /^https:\/\/\S+$/.test(value) ? value : '';
}

/** A base URL the user typed: scheme optional, trailing slash and path dropped, default port kept. */
export function normalizeBaseUrl(input: string): string {
  const trimmed = input.trim();
  if (!trimmed) return '';
  const withScheme = /^https?:\/\//i.test(trimmed) ? trimmed : `http://${trimmed}`;
  const match = /^(https?):\/\/([^/?#\s]+)/i.exec(withScheme);
  if (!match) return '';
  const host = match[2];
  return `${match[1].toLowerCase()}://${/:\d+$/.test(host) ? host : `${host}:47928`}`;
}

/** A pairing QR: `taku-bridge://pair?url=…&code=…`, a bridge URL with `?code=`, or `{url, code}` JSON. */
export function parsePairingQr(raw: string): {baseUrl: string; code: string} | null {
  const value = raw.trim();
  let url = '', code = '';
  if (value.startsWith('{')) {
    try {
      const json = record(JSON.parse(value));
      url = firstText(json.url, json.baseUrl); code = text(json.code);
    } catch { return null; }
  } else {
    const query = value.includes('?') ? value.slice(value.indexOf('?') + 1) : '';
    const params = new URLSearchParams(query);
    if (/^taku-bridge:/i.test(value)) url = params.get('url') ?? '';
    else if (/^https?:\/\//i.test(value)) url = value.split('?')[0];
    code = params.get('code') ?? '';
  }
  const baseUrl = normalizeBaseUrl(url);
  const digits = code.replace(/\D/g, '');
  return baseUrl && digits.length === 6 ? {baseUrl, code: digits} : null;
}
