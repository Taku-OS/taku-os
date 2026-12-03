import type {
  Catalog,
  PluginDetails,
  PluginErrorCode,
  PluginOperationResult,
  PluginRepository,
  PluginSource,
  PluginSummary,
  PluginUpdate,
} from './contracts';

type JsonValue = null | boolean | number | string | JsonValue[] | {[key: string]: JsonValue};
type ManagerEnvelope = {ok: true; result?: JsonValue} | {ok: false; error?: {code?: string; message?: string}};
type ManagerRecord = {
  id: string;
  enabled?: boolean;
  state?: string;
  error?: string | null;
  manifest?: Record<string, unknown>;
  registrations?: {
    tools?: {name?: string; id?: string}[];
    skills?: string[];
  };
  generation?: string;
};
/**
 * The two gateway actions behind the market: God Mode's `pluginManager` (its own `{ok, result}`
 * envelope) and `manageAssistant`, whose Codex `plugin/*` operations answer with the result itself.
 */
type CallPluginManager = (action: 'pluginManager' | 'manageAssistant', params: Record<string, unknown>) => Promise<unknown>;

/** Codex `plugin/list` (app-server v2): every plugin of every marketplace, installed or not. */
type CodexPlugin = {
  id?: string; name?: string; installed?: boolean; enabled?: boolean; localVersion?: string | null;
  interface?: {displayName?: string; shortDescription?: string; longDescription?: string; developerName?: string;
    category?: string; capabilities?: unknown} | null;
};
type CodexMarket = {name?: string; path?: string | null; plugins?: CodexPlugin[]};
type CodexListing = {marketplaces?: CodexMarket[]; featuredPluginIds?: unknown};

/**
 * Codex plugin ids are `<plugin>@<marketplace>`; a God Mode id is a reverse-domain name
 * (Manifest.java: `[a-z][a-z0-9]*(\.[a-z][a-z0-9-]*)+`) and never holds an `@`.
 */
export const isCodexPluginId = (id: string) => id.includes('@');

const localSource: PluginSource = {
  id: 'local',
  name: 'God Mode / local',
  url: 'local',
  trust: 'local',
};

function strings(value: unknown): string[] {
  return Array.isArray(value) ? value.filter((item): item is string => typeof item === 'string') : [];
}

function object(value: unknown): Record<string, unknown> {
  return value && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {};
}

function summary(record: ManagerRecord): PluginSummary {
  const manifest = object(record.manifest);
  return {
    id: record.id,
    name: typeof manifest.name === 'string' ? manifest.name : record.id,
    author: typeof manifest.author === 'string' ? manifest.author : 'Local',
    version: typeof manifest.version === 'string' ? manifest.version : 'unknown',
    sourceId: localSource.id,
    trust: 'local',
    description: typeof manifest.description === 'string' ? manifest.description : 'Installed God Mode plugin',
    category: typeof manifest.category === 'string' ? manifest.category : 'Local',
    tags: strings(manifest.tags),
    capabilities: strings(manifest.capabilities),
    permissions: strings(manifest.permissions),
    installed: true,
    enabled: record.enabled === true,
    runtimeStatus: typeof record.state === 'string' ? record.state : undefined,
    error: typeof record.error === 'string' ? record.error : undefined,
  };
}

function codexSummary(market: CodexMarket, plugin: CodexPlugin, featured: ReadonlySet<string>): PluginSummary | null {
  const id = typeof plugin.id === 'string' ? plugin.id : '';
  if (!isCodexPluginId(id)) return null;
  const face = object(plugin.interface);
  const text = (value: unknown) => typeof value === 'string' ? value.trim() : '';
  const marketName = text(market.name) || id.slice(id.indexOf('@') + 1);
  return {
    id,
    name: text(face.displayName) || text(plugin.name) || id,
    author: text(face.developerName) || marketName,
    version: text(plugin.localVersion) || 'unknown',
    sourceId: `codex:${marketName}`,
    trust: 'community',
    description: text(face.shortDescription) || text(face.longDescription),
    category: text(face.category),
    tags: [],
    capabilities: strings(face.capabilities),
    permissions: [],
    recommended: featured.has(id),
    installed: plugin.installed === true,
    enabled: plugin.installed === true ? plugin.enabled === true : undefined,
  };
}

function codexDetails(summary: PluginSummary): PluginDetails {
  return {...summary, manifest: {}, tools: [], skills: [], hooks: [], license: ''};
}

/** A refused `manageAssistant` call: its gateway code where the contract has one, else a failed operation. */
function codexFailure<T = never>(error: unknown): PluginOperationResult<T> {
  const code = typeof error === 'object' && error !== null && typeof (error as {code?: unknown}).code === 'string' ? (error as {code: string}).code : '';
  const message = error instanceof Error ? error.message : String(error);
  return failure<T>({code: code === 'PLUGIN_NOT_FOUND' ? 'NOT_FOUND' : code || 'UNAVAILABLE', message});
}

function details(record: ManagerRecord): PluginDetails {
  const manifest = object(record.manifest);
  const registrations = object(record.registrations);
  const tools = Array.isArray(registrations.tools)
    ? registrations.tools.map(item => String(object(item).name ?? object(item).id ?? '')).filter(Boolean)
    : [];
  return {
    ...summary(record),
    manifest,
    tools,
    skills: strings(registrations.skills).length ? strings(registrations.skills) : strings(manifest.skills),
    hooks: strings(manifest.hooks),
    license: typeof manifest.license === 'string' ? manifest.license : '',
    fingerprint: typeof record.generation === 'string' ? record.generation : undefined,
  };
}

function failure<T = never>(error?: {code?: string; message?: string}): PluginOperationResult<T> {
  const raw = error?.code;
  const code: PluginErrorCode = raw === 'UNAVAILABLE' || raw === 'OFFLINE' || raw === 'INVALID_ARGUMENT' || raw === 'NOT_FOUND' ||
    raw === 'CONFLICT' || raw === 'PERMISSION_DENIED' ? raw : raw === 'USAGE' ? 'INVALID_ARGUMENT' : 'OPERATION_FAILED';
  return {ok: false, code, message: error?.message || code};
}

function unpack<T>(response: ManagerEnvelope): PluginOperationResult<T> {
  return response.ok ? {ok: true, value: response.result as T} : failure<T>(response.error);
}

export function createNativePluginRepository(call: CallPluginManager): PluginRepository {
  const invoke = (operation: string, argument?: string, extra: Record<string, unknown> = {}) =>
    call('pluginManager', {...extra, operation, ...(argument === undefined ? {} : {argument})}) as Promise<ManagerEnvelope>;
  const manage = <T>(operation: string, params: Record<string, unknown> = {}) => call('manageAssistant', {operation, ...params}) as Promise<T>;

  /** Every Codex marketplace entry with the marketplace it installs from. */
  const codexEntries = async (): Promise<PluginOperationResult<{summary: PluginSummary; market: CodexMarket; plugin: CodexPlugin}[]>> => {
    try {
      const listing = object(await manage<CodexListing>('plugin/list')) as CodexListing;
      const featured = new Set(strings(listing.featuredPluginIds));
      const entries = (Array.isArray(listing.marketplaces) ? listing.marketplaces : []).flatMap(market =>
        (Array.isArray(market?.plugins) ? market.plugins : []).flatMap(plugin => {
          const summary = codexSummary(market, plugin, featured);
          return summary ? [{summary, market, plugin}] : [];
        }));
      // One row per id: a plugin listed by two marketplaces shows once, installed copy first.
      const byId = new Map<string, (typeof entries)[number]>();
      for (const entry of entries) if (!byId.get(entry.summary.id)?.summary.installed) byId.set(entry.summary.id, entry);
      return {ok: true, value: [...byId.values()]};
    } catch (error) {
      return codexFailure(error);
    }
  };
  const codexEntry = async (id: string) => {
    const result = await codexEntries();
    if (!result.ok) return result;
    const entry = result.value.find(item => item.summary.id === id);
    return entry ? {ok: true as const, value: entry} : failure<never>({code: 'NOT_FOUND', message: id});
  };
  const codexChange = async (operation: string, params: Record<string, unknown>): Promise<PluginOperationResult> => {
    try { await manage(operation, params); return {ok: true, value: undefined}; }
    catch (error) { return codexFailure(error); }
  };

  const listRecords = async (): Promise<PluginOperationResult<ManagerRecord[]>> => {
    try {
      const response = await invoke('list');
      if (!response.ok) return failure<ManagerRecord[]>(response.error);
      const value = Array.isArray(response.result) ? response.result as ManagerRecord[] : [];
      return {ok: true, value};
    } catch (error) {
      return failure<ManagerRecord[]>({code: 'UNAVAILABLE', message: String(error)});
    }
  };

  return {
    async listInstalled() {
      const result = await listRecords();
      return result.ok ? {ok: true, value: result.value.map(summary)} : result;
    },
    /** The Codex marketplaces (`plugin/list`): every plugin they offer, each marked installed or not. */
    async listCatalog(): Promise<PluginOperationResult<Catalog>> {
      const result = await codexEntries();
      return result.ok ? {ok: true, value: {items: result.value.map(entry => entry.summary), offline: false}} : result;
    },
    async listUpdates(): Promise<PluginOperationResult<PluginUpdate[]>> {
      return {ok: true, value: []};
    },
    async getDetails(id) {
      if (isCodexPluginId(id)) {
        const entry = await codexEntry(id);
        return entry.ok ? {ok: true, value: codexDetails(entry.value.summary)} : entry;
      }
      try {
        const response = await invoke('show', id);
        if (!response.ok) return failure<PluginDetails>(response.error);
        return {ok: true, value: details(response.result as ManagerRecord)};
      } catch (error) {
        return failure<PluginDetails>({code: 'UNAVAILABLE', message: String(error)});
      }
    },
    async install(id) {
      if (isCodexPluginId(id)) {
        const entry = await codexEntry(id);
        if (!entry.ok) return entry;
        const {market, plugin} = entry.value;
        if (!market.path || !plugin.name) return {ok: false, code: 'UNAVAILABLE', message: 'This marketplace has no local path to install from'};
        return codexChange('plugin/install', {pluginName: plugin.name, marketplacePath: market.path});
      }
      try { return unpack(await invoke('install', id)); }
      catch (error) { return failure({code: 'UNAVAILABLE', message: String(error)}); }
    },
    async enable(id) {
      if (isCodexPluginId(id)) return codexChange('plugin/set-enabled', {pluginId: id, enabled: true});
      try { return unpack(await invoke('enable', id)); }
      catch (error) { return failure({code: 'UNAVAILABLE', message: String(error)}); }
    },
    async disable(id) {
      if (isCodexPluginId(id)) return codexChange('plugin/set-enabled', {pluginId: id, enabled: false});
      try { return unpack(await invoke('disable', id)); }
      catch (error) { return failure({code: 'UNAVAILABLE', message: String(error)}); }
    },
    async reload(id) {
      if (isCodexPluginId(id)) return {ok: false, code: 'UNAVAILABLE', message: 'Codex plugins reload with their MCP services'};
      try { return unpack(await invoke('reload', id)); }
      catch (error) { return failure({code: 'UNAVAILABLE', message: String(error)}); }
    },
    async remove(id) {
      if (isCodexPluginId(id)) return codexChange('plugin/uninstall', {pluginId: id});
      try { return unpack(await invoke('remove', id)); }
      catch (error) { return failure({code: 'UNAVAILABLE', message: String(error)}); }
    },
    async rollback() {
      return {ok: false, code: 'UNAVAILABLE', message: 'Version rollback is not exposed by this manager version'};
    },
    async listSources() {
      return {ok: true, value: [localSource]};
    },
    async addSource(sourceUrl) {
      if (!/^https:\/\//i.test(sourceUrl)) return {ok: false, code: 'INVALID_ARGUMENT', message: 'Only HTTPS indexes are supported'};
      return {ok: false, code: 'UNAVAILABLE', message: 'Remote source sync is not wired yet'};
    },
    async removeSource(id) {
      return id === localSource.id
        ? {ok: false, code: 'PERMISSION_DENIED', message: 'The built-in local source cannot be removed'}
        : {ok: false, code: 'NOT_FOUND', message: 'Unknown source'};
    },
    async syncSources() {
      return {ok: false, code: 'UNAVAILABLE', message: 'Remote source sync is not wired yet'};
    },
    async importLocal() {
      return {ok: false, code: 'UNAVAILABLE', message: 'Native file picker is not wired yet'};
    },
  };
}
