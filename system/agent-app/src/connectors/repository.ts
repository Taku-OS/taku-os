/**
 * The Connector page's view of the broker's connectors, through the `connectors` gateway action:
 * the same list, connect and disconnect an Agent reaches through the open-access interface.
 */
import {useCallback, useEffect, useRef, useState} from 'react';
import {AppState} from 'react-native';
import {AgentGatewayError, callAgent} from '../native/agent';
import {parseConnectorDetail, parseConnectorList,
  type ConnectorApp, type ConnectorDetail, type ConnectorList, type ConnectorPolicy, type ConnectorRisk} from './model';

export type ConnectResult = {state: 'authorizing'; authorizeUrl?: string};
export type ConnectorGateway = {
  list(): Promise<ConnectorList>;
  connect(id: string): Promise<ConnectResult>;
  disconnect(id: string): Promise<void>;
  /** One app's permissions and, once connected, its tools. */
  detail(id: string): Promise<ConnectorDetail>;
  /** Chooses the permission for the app's tools of one kind. */
  permit(id: string, risk: ConnectorRisk, policy: ConnectorPolicy): Promise<void>;
  /**
   * Switches the app's automatic reminders on or off: the broker switches its default triggers,
   * starts or stops reading it, and withdraws its Feed cards when off.
   */
  setReminders(id: string, enabled: boolean): Promise<void>;
};

export const connectorGateway: ConnectorGateway = {
  list: async () => parseConnectorList(await callAgent('connectors', {operation: 'list'})),
  connect: async id => {
    const result = await callAgent<{state?: string; authorizeUrl?: string}>('connectors', {operation: 'connect', id});
    return {state: 'authorizing', ...(typeof result.authorizeUrl === 'string' ? {authorizeUrl: result.authorizeUrl} : {})};
  },
  disconnect: async id => { await callAgent('connectors', {operation: 'disconnect', id}); },
  detail: async id => parseConnectorDetail(await callAgent('connectors', {operation: 'detail', id})),
  permit: async (id, risk, policy) => { await callAgent('connectors', {operation: 'permit', id, risk, policy}); },
  setReminders: async (id, enabled) => { await callAgent('connectors', {operation: 'reminders', id, enabled}); },
};

export const connectorErrorCode = (error: unknown): string => error instanceof AgentGatewayError ? error.code : 'GATEWAY_UNAVAILABLE';

export type Connectors = {
  apps: ConnectorApp[]; signedIn: boolean; accountCode: string;
  /** A service failure the list came back with (the catalog is still listed), and whether the states could be read. */
  serviceCode: string; statesKnown: boolean;
  loading: boolean; error: string; refresh: () => Promise<void>;
};

/**
 * The connector list, read on mount and again whenever the app returns to the foreground: that is
 * when the user comes back from authorizing in the browser.
 */
export function useConnectors(gateway: ConnectorGateway = connectorGateway): Connectors {
  const [state, setState] = useState({apps: [] as ConnectorApp[], signedIn: true, accountCode: '', serviceCode: '', statesKnown: true, loading: true, error: ''});
  const latest = useRef(0);
  const refresh = useCallback(async () => {
    const request = ++latest.current;
    try {
      const list = await gateway.list();
      if (request === latest.current) setState({apps: list.apps, signedIn: list.signedIn, accountCode: list.signedIn ? '' : list.code ?? '',
        serviceCode: list.signedIn ? list.code ?? '' : '', statesKnown: list.statesKnown !== false, loading: false, error: ''});
    } catch (error) {
      if (request === latest.current) setState(current => ({...current, loading: false, error: connectorErrorCode(error)}));
    }
  }, [gateway]);
  // Loads from the broker (external system) on mount and on every return to the foreground.
  useEffect(() => {
    void refresh();
    const subscription = AppState.addEventListener('change', next => { if (next === 'active') void refresh(); });
    return () => subscription.remove();
  }, [refresh]);
  return {...state, refresh};
}

export type ConnectorDetailState = {
  detail: ConnectorDetail | null; loading: boolean;
  /** Why the detail could not be read, and why the last permission chosen was not saved. */
  error: string; saveError: string;
  permit: (risk: ConnectorRisk, policy: ConnectorPolicy) => Promise<void>;
};

/**
 * The detail of the app whose sheet is open, read when the sheet opens and again whenever the
 * app's connection changes ([connected]). A permission is shown as chosen at once and read back
 * from the broker, which has the last word. One that could not be saved goes back to what it was
 * and leaves [saveError], which stays through the read that follows until the next choice.
 */
export function useConnectorDetail(gateway: ConnectorGateway, id: string, connected: boolean): ConnectorDetailState {
  const [state, setState] = useState({id: '', detail: null as ConnectorDetail | null, loading: false, error: '', saveError: ''});
  const latest = useRef(0);
  const load = useCallback(async () => {
    const request = ++latest.current;
    if (!id) { setState({id: '', detail: null, loading: false, error: '', saveError: ''}); return; }
    setState(current => current.id === id ? {...current, loading: true, error: ''} : {id, detail: null, loading: true, error: '', saveError: ''});
    try {
      const detail = await gateway.detail(id);
      if (request === latest.current) setState(current => ({id, detail, loading: false, error: '', saveError: current.id === id ? current.saveError : ''}));
    } catch (error) {
      if (request === latest.current) setState(current => ({...current, loading: false, error: connectorErrorCode(error)}));
    }
  }, [gateway, id]);
  // Loads from the broker (external system) when the sheet opens and when the app connects or disconnects.
  useEffect(() => { void load(); }, [load, connected]);
  const before = state.id === id ? state.detail?.permissions : undefined;
  const permit = useCallback(async (risk: ConnectorRisk, policy: ConnectorPolicy) => {
    const previous = before?.[risk];
    setState(current => current.detail ? {...current, detail: {...current.detail, permissions: {...current.detail.permissions, [risk]: policy}}, saveError: ''} : current);
    try {
      await gateway.permit(id, risk, policy);
    } catch (error) {
      // Not saved: the row shows the earlier choice again even if the read below fails too.
      setState(current => ({...current, saveError: connectorErrorCode(error),
        detail: current.detail && previous ? {...current.detail, permissions: {...current.detail.permissions, [risk]: previous}} : current.detail}));
    }
    await load();
  }, [gateway, id, load, before]);
  return {detail: state.id === id ? state.detail : null, loading: state.loading, error: state.error, saveError: state.id === id ? state.saveError : '', permit};
}

export type ConnectorRemindersState = {
  /** The switch's position: the broker's, or the one just chosen while it is being saved. */
  on: boolean; saving: boolean;
  /** Why the last switch did not take; empty after the next. */
  error: string;
  toggle: (enabled: boolean) => Promise<void>;
};

/**
 * An app's automatic reminders switch, starting from the list's [reminders] (on unless switched
 * off). The switch moves at once; one that did not take goes back and leaves [error].
 */
export function useConnectorReminders(gateway: ConnectorGateway, id: string, reminders: boolean | undefined): ConnectorRemindersState {
  const [state, setState] = useState({id, on: reminders ?? true, saving: false, error: ''});
  // A new app, or a fresh list, sets the switch again.
  useEffect(() => { setState({id, on: reminders ?? true, saving: false, error: ''}); }, [id, reminders]);
  const toggle = useCallback(async (enabled: boolean) => {
    setState(current => ({...current, on: enabled, saving: true, error: ''}));
    try {
      await gateway.setReminders(id, enabled);
      setState(current => ({...current, saving: false}));
    } catch (error) {
      setState(current => ({...current, on: !enabled, saving: false, error: connectorErrorCode(error)}));
    }
  }, [gateway, id]);
  const mine = state.id === id;
  return {on: mine ? state.on : reminders ?? true, saving: mine && state.saving, error: mine ? state.error : '', toggle};
}
