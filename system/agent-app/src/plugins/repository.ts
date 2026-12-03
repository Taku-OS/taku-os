/**
 * The app's one view of plugins, from the same sources agents use: God Mode's plugin manager
 * (`pluginManager`) and the Codex marketplaces (`manageAssistant` `plugin/*`). Screens read it
 * through these hooks. `listInstalled` stays God Mode only: those are the plugins the composer's
 * `@` can attach (`composer/plugin/add` resolves them in God Mode).
 */
import {useCallback, useEffect, useState} from 'react';
import {callAgent} from '../native/agent';
import {createNativePluginRepository} from './nativeRepository';
import type {PluginDetails, PluginRepository, PluginSummary} from './contracts';

let shared: PluginRepository | null = null;
export const pluginRepository = (): PluginRepository => shared ??= createNativePluginRepository((action, params) => callAgent(action, params));

export type PluginList = {installed: PluginSummary[]; catalog: PluginSummary[]; loading: boolean; error: string; refresh: () => Promise<void>};

/**
 * The market's plugins, reloaded on [refresh]: [installed] is God Mode's installed plugins plus the
 * Codex marketplace plugins installed on this phone; [catalog] is every Codex marketplace plugin,
 * installed or not. Whatever one source returns still shows when the other fails; [error] then
 * carries the failed source's code.
 */
export function usePluginList(repository: PluginRepository = pluginRepository()): PluginList {
  const [state, setState] = useState({installed: [] as PluginSummary[], catalog: [] as PluginSummary[], loading: true, error: ''});
  const refresh = useCallback(async () => {
    setState(current => ({...current, loading: true}));
    const [installed, catalog] = await Promise.all([repository.listInstalled(), repository.listCatalog()]);
    const items = catalog.ok ? catalog.value.items : [];
    setState({installed: [...installed.ok ? installed.value : [], ...items.filter(item => item.installed)], catalog: items, loading: false,
      error: !installed.ok ? installed.code : !catalog.ok ? catalog.code : ''});
  }, [repository]);
  // Loads from the native plugin manager (external system) on mount.
  // eslint-disable-next-line react-hooks/set-state-in-effect
  useEffect(() => { void refresh(); }, [refresh]);
  return {...state, refresh};
}

/** One plugin's manifest-backed details (tools, skills, license), reloaded on [refresh]. */
export function usePluginDetails(id: string, repository: PluginRepository = pluginRepository()) {
  const [state, setState] = useState<{id: string; details: PluginDetails | null; error: string; loading: boolean}>({id, details: null, error: '', loading: true});
  const refresh = useCallback(async () => {
    if (!id) { setState({id, details: null, error: 'NOT_FOUND', loading: false}); return; }
    const result = await repository.getDetails(id);
    setState({id, details: result.ok ? result.value : null, error: result.ok ? '' : result.code, loading: false});
  }, [id, repository]);
  // Loads from the native plugin manager (external system) when the plugin changes.
  // eslint-disable-next-line react-hooks/set-state-in-effect
  useEffect(() => { void refresh(); }, [refresh]);
  return {...(state.id === id ? state : {id, details: null, error: '', loading: true}), refresh};
}
