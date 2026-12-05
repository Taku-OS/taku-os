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
import {COMMUNITY_CATEGORY} from './contracts.ts';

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
/** One plugin of God Mode's `market` listing: the community repository's newest record for it. */
type MarketPlugin = {
  name?: string; version?: string; description?: string; author?: string | null; capabilities?: unknown; permissions?: unknown;
  index?: string; package?: string; packageUrl?: string | null; sha256?: string | null;
};
type MarketListing = {source?: {id?: string; name?: string; url?: string}; revision?: string; stale?: boolean; error?: string; plugins?: MarketPlugin[]};
type CallPluginManager = (action: 'pluginManager', params: Record<string, unknown>) => Promise<ManagerEnvelope>;

const localSource: PluginSource = {
  id: 'local',
  name: 'God Mode / local',
  url: 'local',
  trust: 'local',
};

const communitySource: PluginSource = {
  id: 'community',
  name: 'Taku-OS/taku-os-plugins',
  url: 'https://github.com/Taku-OS/taku-os-plugins',
  trust: 'community',
};

/**
 * God Mode ids are reverse-domain names (Manifest.java: `[a-z][a-z0-9]*(\.[a-z][a-z0-9-]*)+`);
 * community plugin names (`^[a-z0-9][a-z0-9-]{0,63}$`) never hold a dot.
 */
export const isCommunityPluginId = (id: string) => /^[a-z0-9][a-z0-9-]{0,63}$/.test(id);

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

/**
 * Names the Codex plugin registry (`plugin/list`) reports installed: its ids are `name@marketplace`,
 * and community packages install into the workspace marketplace under their own name.
 */
export function registryInstalledNames(value: unknown): Set<string> {
  const names = new Set<string>();
  for (const market of Array.isArray(object(value).marketplaces) ? object(value).marketplaces as unknown[] : []) {
    for (const item of Array.isArray(object(market).plugins) ? object(market).plugins as unknown[] : []) {
      const plugin = object(item);
      if (plugin.installed !== true) continue;
      if (typeof plugin.id === 'string' && plugin.id) names.add(plugin.id.split('@')[0]);
      if (typeof plugin.name === 'string' && plugin.name) names.add(plugin.name);
    }
  }
  return names;
}

function communityDetails(plugin: MarketPlugin, listing: MarketListing, registry: Set<string> | null): PluginDetails | null {
  const name = typeof plugin.name === 'string' ? plugin.name : '';
  if (!isCommunityPluginId(name)) return null;
  const source = object(listing.source);
  const repository = typeof source.url === 'string' ? source.url : communitySource.url;
  return {
    id: name,
    name,
    author: typeof plugin.author === 'string' ? plugin.author : '',
    version: typeof plugin.version === 'string' ? plugin.version : 'unknown',
    sourceId: communitySource.id,
    trust: 'community',
    description: typeof plugin.description === 'string' ? plugin.description : '',
    category: COMMUNITY_CATEGORY,
    tags: [],
    capabilities: strings(plugin.capabilities),
    permissions: strings(plugin.permissions),
    installed: false,
    manifest: {},
    tools: [],
    skills: [],
    hooks: [],
    license: '',
    sourceName: typeof source.name === 'string' ? source.name : communitySource.name,
    sourceUrl: typeof listing.revision === 'string' && typeof plugin.index === 'string'
      ? `${repository}/blob/${listing.revision}/${plugin.index}` : repository,
    sha256: typeof plugin.sha256 === 'string' ? plugin.sha256 : undefined,
    registryInstalled: registry ? registry.has(name) : undefined,
  };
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

export function createNativePluginRepository(call: CallPluginManager,
  /** The Codex plugin registry's `plugin/list`, where community packages install; omitted, nothing is claimed. */
  listRegistry?: () => Promise<unknown>): PluginRepository {
  const invoke = (operation: string, argument?: string, extra: Record<string, unknown> = {}) =>
    call('pluginManager', {...extra, operation, ...(argument === undefined ? {} : {argument})});

  /** God Mode's `market` op: the community repository's plugins, none of them installed by listing. */
  let lastMarket: PluginDetails[] = [];
  const listMarket = async (): Promise<PluginOperationResult<{items: PluginDetails[]; offline: boolean}>> => {
    try {
      const [response, registry] = await Promise.all([invoke('market'),
        listRegistry ? listRegistry().then(registryInstalledNames, () => null) : Promise.resolve(null)]);
      if (!response.ok) return failure(response.error);
      const listing = object(response.result) as MarketListing;
      const items = (Array.isArray(listing.plugins) ? listing.plugins : []).flatMap(plugin => {
        const entry = communityDetails(object(plugin) as MarketPlugin, listing, registry);
        return entry ? [entry] : [];
      });
      lastMarket = items;
      return {ok: true, value: {items, offline: listing.stale === true}};
    } catch (error) {
      return failure({code: 'UNAVAILABLE', message: String(error)});
    }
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
    /** Every plugin the community repository publishes, read through God Mode's `market` op. */
    async listCatalog(): Promise<PluginOperationResult<Catalog>> {
      const result = await listMarket();
      return result.ok ? {ok: true, value: {items: result.value.items.map(({manifest: _m, tools: _t, skills: _s, hooks: _h, license: _l, ...item}) => item), offline: result.value.offline}} : result;
    },
    async listUpdates(): Promise<PluginOperationResult<PluginUpdate[]>> {
      return {ok: true, value: []};
    },
    async getDetails(id) {
      if (isCommunityPluginId(id)) {
        let entry = lastMarket.find(item => item.id === id);
        if (!entry) {
          const result = await listMarket();
          if (!result.ok) return result;
          entry = result.value.items.find(item => item.id === id);
        }
        return entry ? {ok: true, value: entry} : failure<PluginDetails>({code: 'NOT_FOUND', message: id});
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
      if (isCommunityPluginId(id)) return {ok: false, code: 'UNAVAILABLE', message: 'Community plugins are listed here but installed with taku-plugin for now'};
      try { return unpack(await invoke('install', id)); }
      catch (error) { return failure({code: 'UNAVAILABLE', message: String(error)}); }
    },
    async enable(id) {
      try { return unpack(await invoke('enable', id)); }
      catch (error) { return failure({code: 'UNAVAILABLE', message: String(error)}); }
    },
    async disable(id) {
      try { return unpack(await invoke('disable', id)); }
      catch (error) { return failure({code: 'UNAVAILABLE', message: String(error)}); }
    },
    async reload(id) {
      try { return unpack(await invoke('reload', id)); }
      catch (error) { return failure({code: 'UNAVAILABLE', message: String(error)}); }
    },
    async remove(id) {
      try { return unpack(await invoke('remove', id)); }
      catch (error) { return failure({code: 'UNAVAILABLE', message: String(error)}); }
    },
    async rollback() {
      return {ok: false, code: 'UNAVAILABLE', message: 'Version rollback is not exposed by this manager version'};
    },
    async listSources() {
      return {ok: true, value: [localSource, communitySource]};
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
