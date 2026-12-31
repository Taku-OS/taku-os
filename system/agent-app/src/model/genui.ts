/**
 * The data records behind a reply: what native saved for a conversation, a poll or a pinned Panel.
 * They carry facts only. A card is drawn by its NSH project; without one its readable text is shown.
 */

type Json = Record<string, unknown>;
const record = (v: unknown): Json => v !== null && typeof v === 'object' && !Array.isArray(v) ? v as Json : {};
const bounded = (v: unknown, max: number): v is string => typeof v === 'string' && v.length <= max;
/** Images a record may name: a supplied HTTPS URL, a user's sent or cropped image, an app icon or a bundled asset. */
const IMAGE_PATTERN = /^(https:\/\/\S{1,490}|taku-media:\/\/attachment\/[A-Za-z0-9-]{1,64}|taku-media:\/\/(?:crop|cache)\/[a-f0-9]{64}|taku-media:\/\/app-icon\/[A-Za-z][A-Za-z0-9_]{0,63}(?:\.[A-Za-z0-9_]{1,64}){1,8}|asset:feed\/[A-Za-z0-9_-]+(?:[./][A-Za-z0-9_-]+)*)$/;
const id = (v: unknown): v is string => bounded(v, 64) && /^[a-z0-9-]+$/.test(v);
const imageUrl = (v: unknown): v is string => bounded(v, 500) && (!v || IMAGE_PATTERN.test(v));
const httpUrl = (v: unknown): v is string => bounded(v, 500) && (!v || /^https?:\/\/\S+$/.test(v));
const uniqueIds = (values: unknown[]) => values.every(v => id(record(v).id)) && new Set(values.map(v => record(v).id)).size === values.length;

const UI_KINDS = ['metric', 'collection', 'choices', 'timeline', 'route', 'media', 'progress', 'input', 'text', 'sources', 'overlay', 'preset'] as const;
type UiKind = typeof UI_KINDS[number];
interface UiValue {type: 'text' | 'number' | 'money' | 'boolean' | 'instant' | 'duration'; value: string | number | boolean | null; unit?: string; currency?: string; scale?: number; timeZone?: string}
interface UiItem {id: string; label: string; value: UiValue; detail: string; url: string; image: string; icon: string}
interface UiConfig {layout?: 'list' | 'horizontal' | 'table' | 'grid'; emphasis?: 'hero' | 'inline'; size?: 'full_size' | 'medium_size' | 'small_size'; group?: string; icon?: string; editor?: 'text' | 'number' | 'range' | 'toggle' | 'time'; min?: number; max?: number; step?: number; multi?: boolean; mediaType?: 'image' | 'audio' | 'video' | 'camera'; captureSource?: 'microphone' | 'playback'; language?: string; targetLanguage?: string; recordAudio?: boolean; imageFilter?: 'warm' | 'mono'; filterStrength?: number; analysisPrompt?: string;
  /** The preset an older reply's block was saved for; fallbackFrom names one whose data was invalid. */
  preset?: string; fallbackFrom?: string;
  /** A Panel module's own action IDs, drawn as its buttons. */
  actions?: string[]; span?: 'full' | 'half'}
/** data belongs to an older reply's preset block (kind preset only) and is kept as saved. */
interface UiBlock {id: string; kind: UiKind; title: string; text: string; value: UiValue; image: string; url: string; items: UiItem[]; config: UiConfig; data?: Json}
interface UiAction {id: string; label: string; reply: string; style: 'primary' | 'secondary'; actionRef?: string}
export interface UiRequest {version: 2; key: string; mode: 'card' | 'panel'; layout?: 'compose' | 'generate'; title: string; summary: string; blocks: UiBlock[]; actions: UiAction[]}

export interface MainReply {
  schema: 'taku.main-reply/1';
  id: string;
  key: string;
  revision: number;
  readableText: string;
  provenance: {kind: 'primary-assistant-reply'; threadId: string; turnId: string; anchorOrdinal: number; anchorHash: string; sourceItemIds: string[]; memoryCitations?: {id: string; revision: number}[]; contractHash: string};
  lifecycle: {phase: 'streaming' | 'sealed' | 'completed' | 'failed' | 'interrupted'; code?: string};
  card: {request: UiRequest} | null;
}
export type PrimaryCardPresentation = {kind: 'primary'; reply: MainReply & {card: NonNullable<MainReply['card']>}};
export type CardPresentation = PrimaryCardPresentation | {kind: 'matter'; request: UiRequest; sourceId: string};
export const presentationRequest = (presentation: CardPresentation): UiRequest => presentation.kind === 'primary' ? presentation.reply.card.request : presentation.request;
export const presentationSourceId = (presentation: CardPresentation): string => presentation.kind === 'primary' ? presentation.reply.id : presentation.sourceId;
export function sameMainReplySource(before: MainReply, after: MainReply): boolean {
  return before.id === after.id && before.key === after.key
    && before.provenance.threadId === after.provenance.threadId && before.provenance.turnId === after.provenance.turnId
    && before.provenance.anchorOrdinal === after.provenance.anchorOrdinal && before.provenance.anchorHash === after.provenance.anchorHash
    && before.provenance.contractHash === after.provenance.contractHash;
}

function validUiValue(raw: unknown): raw is UiValue {
  const v = record(raw);
  if (Object.keys(v).some(k => !['type', 'value', 'unit', 'currency', 'scale', 'timeZone'].includes(k))) return false;
  if (v.unit !== undefined && !bounded(v.unit, 40)) return false;
  if (v.currency !== undefined && (typeof v.currency !== 'string' || !/^[A-Z]{3}$/.test(v.currency))) return false;
  if (v.scale !== undefined && (!Number.isInteger(v.scale) || Number(v.scale) < 0 || Number(v.scale) > 6)) return false;
  if (v.timeZone !== undefined) {
    if (!bounded(v.timeZone, 80) || !v.timeZone) return false;
    try { new Intl.DateTimeFormat('en', {timeZone: v.timeZone}); } catch { return false; }
  }
  switch (v.type) {
    case 'text': return v.value === null || bounded(v.value, 1000);
    case 'number': return v.value === null || typeof v.value === 'number' && Number.isFinite(v.value);
    case 'boolean': return v.value === null || typeof v.value === 'boolean';
    case 'money': return typeof v.currency === 'string' && typeof v.scale === 'number' && (v.value === null || bounded(v.value, 200) && /^-?(0|[1-9][0-9]*)$/.test(v.value));
    case 'duration': return v.value === null || typeof v.value === 'number' && Number.isFinite(v.value) && v.value >= 0;
    case 'instant': {
      if (!v.timeZone) return false;
      try { new Intl.DateTimeFormat('en', {timeZone: String(v.timeZone)}); } catch { return false; }
      return v.value === null || bounded(v.value, 200) && /^\d{4}-\d{2}-\d{2}T.*(?:Z|[+-]\d{2}:\d{2})$/.test(v.value) && Number.isFinite(Date.parse(v.value));
    }
    default: return false;
  }
}

function validConfig(raw: unknown): raw is UiConfig {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return false;
  const c = record(raw);
  if (Object.keys(c).some(k => !['layout', 'emphasis', 'size', 'group', 'icon', 'editor', 'min', 'max', 'step', 'multi', 'mediaType', 'captureSource', 'language', 'targetLanguage', 'recordAudio', 'imageFilter', 'filterStrength', 'analysisPrompt', 'preset', 'fallbackFrom', 'actions', 'span'].includes(k))) return false;
  if (c.preset !== undefined && (typeof c.preset !== 'string' || !/^[a-z_]{1,40}$/.test(c.preset)) || c.fallbackFrom !== undefined && !bounded(c.fallbackFrom, 40)) return false;
  if (c.actions !== undefined && (!Array.isArray(c.actions) || c.actions.length > 3 || !c.actions.every(id))) return false;
  if (c.span !== undefined && c.span !== 'full' && c.span !== 'half') return false;
  for (const [key, options] of Object.entries({layout: ['list', 'horizontal', 'table', 'grid'], emphasis: ['hero', 'inline'], size: ['full_size', 'medium_size', 'small_size'], editor: ['text', 'number', 'range', 'toggle', 'time'], mediaType: ['image', 'audio', 'video', 'camera'], captureSource: ['microphone', 'playback'], imageFilter: ['warm', 'mono']}))
    if (c[key] !== undefined && !options.includes(String(c[key]))) return false;
  if (c.group !== undefined && !id(c.group) || c.icon !== undefined && !bounded(c.icon, 40)) return false;
  if (['min', 'max', 'step'].some(k => c[k] !== undefined && (typeof c[k] !== 'number' || !Number.isFinite(c[k])))) return false;
  if (c.multi !== undefined && typeof c.multi !== 'boolean') return false;
  if (c.recordAudio !== undefined && typeof c.recordAudio !== 'boolean') return false;
  if (['language', 'targetLanguage'].some(k => c[k] !== undefined && !bounded(c[k], 80))) return false;
  if (c.analysisPrompt !== undefined && !bounded(c.analysisPrompt, 1000)) return false;
  if (c.filterStrength !== undefined && (typeof c.filterStrength !== 'number' || !Number.isFinite(c.filterStrength) || c.filterStrength < 0 || c.filterStrength > 1)) return false;
  if (c.step !== undefined && Number(c.step) <= 0) return false;
  if (c.min !== undefined && c.max !== undefined && Number(c.min) >= Number(c.max)) return false;
  if (c.editor === 'range' && (c.min === undefined || c.max === undefined)) return false;
  return true;
}

function historicalConfig(raw: unknown): unknown {
  const config = record(raw);
  if (!Object.hasOwn(config, 'tone') && !Object.hasOwn(config, 'supportingColor') && !Object.hasOwn(config, 'gradient')) return raw;
  if (Object.hasOwn(config, 'tone') && config.tone !== 'light' && config.tone !== 'dark'
    || Object.hasOwn(config, 'supportingColor') && !bounded(config.supportingColor, 80)
    || Object.hasOwn(config, 'gradient') && (!Array.isArray(config.gradient) || config.gradient.length > 8 || !config.gradient.every(value => bounded(value, 80)))) return raw;
  return Object.fromEntries(Object.entries(config).filter(([key]) => key !== 'tone' && key !== 'supportingColor' && key !== 'gradient'));
}

/** Historical V1 records stay historical: no inferred identities or executable upgrades. */
export function parseUiRequest(raw: unknown): UiRequest | null {
  const r = record(raw);
  if (Object.keys(r).some(k => !['version', 'key', 'mode', 'layout', 'title', 'summary', 'blocks', 'actions'].includes(k)) || r.layout !== undefined && r.layout !== 'compose' && r.layout !== 'generate') return null;
  if (r.version !== 2 || !id(r.key) || !['card', 'panel'].includes(String(r.mode)) || !bounded(r.title, 80) || !bounded(r.summary, 160)) return null;
  if (!Array.isArray(r.blocks) || r.blocks.length < 1 || r.blocks.length > 8 || !uniqueIds(r.blocks) || !Array.isArray(r.actions) || r.actions.length > 32 || !uniqueIds(r.actions)) return null;
  let blocks = r.blocks;
  for (let index = 0; index < r.blocks.length; index++) {
    const original = record(r.blocks[index]), config = historicalConfig(original.config);
    const b = config === original.config ? original : {...original, config};
    if (b !== original) {
      if (blocks === r.blocks) blocks = [...r.blocks];
      blocks[index] = b;
    }
    if (Object.keys(b).some(k => !['id', 'kind', 'title', 'text', 'value', 'image', 'url', 'items', 'config', 'data'].includes(k))) return null;
    // A preset block names its preset and carries an object of data; no other block has either.
    if ((b.kind === 'preset') !== (b.data !== undefined) || (b.kind === 'preset') !== (record(b.config).preset !== undefined)
      || b.kind === 'preset' && (!b.data || typeof b.data !== 'object' || Array.isArray(b.data))) return null;
    if (!UI_KINDS.includes(b.kind as UiKind) || !bounded(b.title, 80) || !bounded(b.text, 1000) || !validUiValue(b.value) || !imageUrl(b.image) || !httpUrl(b.url) || !validConfig(b.config) || !Array.isArray(b.items) || b.items.length > 20 || !uniqueIds(b.items)) return null;
    for (const rawItem of b.items) {
      const i = record(rawItem);
      if (Object.keys(i).some(k => !['id', 'label', 'value', 'detail', 'url', 'image', 'icon'].includes(k))) return null;
      if (!bounded(i.label, 80) || !validUiValue(i.value) || !bounded(i.detail, 200) || !imageUrl(i.image) || !httpUrl(i.url) || !bounded(i.icon, 40)) return null;
    }
    if (b.kind === 'input') {
      const editor = b.config.editor ?? 'text';
      if ((editor === 'number' || editor === 'range') && b.value.type !== 'number' || editor === 'toggle' && b.value.type !== 'boolean' || editor === 'time' && b.value.type !== 'instant' || editor === 'text' && b.value.type !== 'text') return null;
    }
  }
  for (const rawAction of r.actions) {
    const a = record(rawAction);
    if (Object.keys(a).some(k => !['id', 'label', 'reply', 'style', 'actionRef'].includes(k))) return null;
    if (!bounded(a.label, 40) || !a.label.trim() || !bounded(a.reply, 300) || !a.reply.trim() || !['primary', 'secondary'].includes(String(a.style)) || a.actionRef !== undefined && (!bounded(a.actionRef, 200) || !a.actionRef.trim())) return null;
  }
  return (blocks === r.blocks ? raw : {...r, blocks}) as UiRequest;
}

export function isStateCardItem(item: Json): boolean {
  const tool = typeof item.tool === 'string' ? item.tool : '';
  const supported = /(^|__|\.|\/)with_state_card$/.test(tool) || /(^|__|\.|\/)matter$/.test(tool) && record(item.arguments).action === 'present';
  return item.type === 'dynamicToolCall' && supported && (tool.startsWith('taku_phone') || item.namespace === 'taku_phone');
}

const object = (v: unknown): v is Json => v !== null && typeof v === 'object' && !Array.isArray(v);
/** Native snapshots are the only source of a reply; one that is not exactly this shape is refused. */
export function parseMainReply(raw: unknown, threadId: string, turnId?: string): MainReply | null {
  if (!object(raw) || Object.keys(raw).some(key => !['schema', 'id', 'key', 'revision', 'readableText', 'provenance', 'lifecycle', 'card'].includes(key))
    || raw.schema !== 'taku.main-reply/1' || typeof raw.id !== 'string' || !raw.id || raw.id.length > 500
    || typeof raw.key !== 'string' || !/^[a-z0-9-]{1,64}$/.test(raw.key)
    || !Number.isSafeInteger(raw.revision) || Number(raw.revision) < 1
    || typeof raw.readableText !== 'string' || raw.readableText.length > 262144) return null;
  const provenance = raw.provenance, lifecycle = raw.lifecycle;
  if (!object(provenance) || Object.keys(provenance).some(key => !['kind', 'threadId', 'turnId', 'anchorOrdinal', 'anchorHash', 'sourceItemIds', 'memoryCitations', 'contractHash'].includes(key))
    || provenance.kind !== 'primary-assistant-reply' || provenance.threadId !== threadId
    || typeof provenance.turnId !== 'string' || !provenance.turnId || turnId !== undefined && provenance.turnId !== turnId
    || !Number.isSafeInteger(provenance.anchorOrdinal) || Number(provenance.anchorOrdinal) < 0
    || typeof provenance.anchorHash !== 'string' || !/^[a-f0-9]{64}$/.test(provenance.anchorHash)
    || typeof provenance.contractHash !== 'string' || !/^[a-f0-9]{64}$/.test(provenance.contractHash)
    || !Array.isArray(provenance.sourceItemIds) || provenance.sourceItemIds.length > 4096
    || provenance.sourceItemIds.some(id => typeof id !== 'string' || !id) || new Set(provenance.sourceItemIds).size !== provenance.sourceItemIds.length
    || !object(lifecycle) || Object.keys(lifecycle).some(key => !['phase', 'code', 'detail'].includes(key))
    || lifecycle.detail !== undefined && (typeof lifecycle.detail !== 'string' || lifecycle.detail.length > 300)
    || !['streaming', 'sealed', 'completed', 'failed', 'interrupted'].includes(String(lifecycle.phase))
    || lifecycle.code !== undefined && (typeof lifecycle.code !== 'string' || !/^[A-Z][A-Z0-9_]*$/.test(lifecycle.code))) return null;
  const refs = provenance.memoryCitations;
  if (refs !== undefined && (lifecycle.phase !== 'completed' || !Array.isArray(refs) || !refs.length || refs.length > 2
    || refs.some(ref => !object(ref) || Object.keys(ref).some(k => k !== 'id' && k !== 'revision')
      || typeof ref.id !== 'string' || !ref.id || !Number.isSafeInteger(ref.revision) || Number(ref.revision) < 1)
    || new Set(refs.map(ref => ref.id)).size !== refs.length)) return null;
  if (raw.card === null) return ['sealed', 'completed'].includes(String(lifecycle.phase)) ? null : raw as unknown as MainReply;
  // Replies saved before NSH cards also carry `view` and `assembly`, a layout nothing draws any more.
  if (!object(raw.card) || Object.keys(raw.card).some(key => !['request', 'view', 'assembly'].includes(key))) return null;
  const request = parseUiRequest(raw.card.request);
  if (!request || request.key !== raw.key || request.actions.some(action => action.actionRef !== undefined)) return null;
  return raw as unknown as MainReply;
}
