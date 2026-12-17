/**
 * The Connector page's view of the broker's connectors, through the `connectors` gateway action:
 * the same list, connect and disconnect an Agent reaches through the open-access interface.
 */
import {useCallback, useEffect, useRef, useState} from 'react';
import {AppState} from 'react-native';
import {readPrimaryThread} from '../hooks/primaryThread';
import {DIGEST_WINDOWS} from '../model/proactiveEvents';
import {AgentGatewayError, callAgent} from '../native/agent';
import {createEventsRepository} from '../native/proactive';
import {parseConnectorDetail, parseConnectorList, parseConnectorTriggers,
  type ConnectorApp, type ConnectorDetail, type ConnectorList, type ConnectorPolicy, type ConnectorRisk, type ConnectorTrigger} from './model';

export type ConnectResult = {state: 'authorizing'; authorizeUrl?: string};
export type ConnectorGateway = {
  list(): Promise<ConnectorList>;
  connect(id: string): Promise<ConnectResult>;
  disconnect(id: string): Promise<void>;
  /** One app's permissions and, once connected, its tools. */
  detail(id: string): Promise<ConnectorDetail>;
  /** Chooses the permission for the app's tools of one kind. */
  permit(id: string, risk: ConnectorRisk, policy: ConnectorPolicy): Promise<void>;
  /** What a connected app can report to Taku, and which of it is switched on. */
  triggers(id: string): Promise<ConnectorTrigger[]>;
  /**
   * Switches one of them on or off. A trigger whose events become Home Feed cards ([feed]) needs
   * nothing more; for any other, switching on also sets Taku's own conversation to hear the app's events.
   */
  setTrigger(id: string, trigger: string, enabled: boolean, feed: boolean): Promise<void>;
};

/**
 * Has TAKU's own conversation hear what the app reports, unless a subscription already covers the
 * app (one the user paused on the Proactivity page stays paused). It is the event bus's `connector`
 * source, which only the user's surface can bind: a digest of five minutes that asks before each
 * wake and only reads, like the private sources the Proactivity page switches on. The subscription
 * is listed there, where the user changes or removes it.
 */
async function listenTo(id: string): Promise<void> {
  const events = createEventsRepository();
  const bindings = await events.bindings();
  if (!bindings.ok) throw new AgentGatewayError(bindings.message, bindings.code);
  if (bindings.value.some(binding => binding.source === 'connector' && !binding.once && (binding.matchKey === id || binding.matchKey === '*'))) return;
  const threadId = await readPrimaryThread();
  if (!threadId) throw new AgentGatewayError('Taku has no conversation yet', 'NO_CONVERSATION');
  const saved = await events.save({threadId, source: 'connector', matchKey: id, cadence: 'batch', ...DIGEST_WINDOWS, authorization: 'proposal', permissionMode: 'readOnly'});
  if (!saved.ok) throw new AgentGatewayError(saved.message, saved.code);
}

export const connectorGateway: ConnectorGateway = {
  list: async () => parseConnectorList(await callAgent('connectors', {operation: 'list'})),
  connect: async id => {
    const result = await callAgent<{state?: string; authorizeUrl?: string}>('connectors', {operation: 'connect', id});
    return {state: 'authorizing', ...(typeof result.authorizeUrl === 'string' ? {authorizeUrl: result.authorizeUrl} : {})};
  },
  disconnect: async id => { await callAgent('connectors', {operation: 'disconnect', id}); },
  detail: async id => parseConnectorDetail(await callAgent('connectors', {operation: 'detail', id})),
  permit: async (id, risk, policy) => { await callAgent('connectors', {operation: 'permit', id, risk, policy}); },
  triggers: async id => parseConnectorTriggers(await callAgent('connectors', {operation: 'triggers', id})),
  setTrigger: async (id, trigger, enabled, feed) => {
    // Listening first: a subscription with nothing switched on yet hears nothing, while a trigger nobody hears is queued for no one.
    // A trigger that makes Feed cards is shown there, so the conversation is not also asked about every one of its events.
    if (enabled && !feed) await listenTo(id);
    await callAgent('connectors', {operation: 'trigger', id, trigger, enabled});
  },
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

export type ConnectorTriggersState = {
  triggers: ConnectorTrigger[]; loading: boolean;
  /** Why the list could not be read, and why the last switch did not take. */
  error: string; saveError: string;
  /** The trigger whose switch is being saved. */
  saving: string;
  toggle: (item: ConnectorTrigger, enabled: boolean) => Promise<void>;
};

/**
 * What the app whose sheet is open can report to Taku, read once the app is [connected]. A switch
 * shows its new position at once and is read back from the broker, which has the last word; one
 * that did not take goes back and leaves [saveError] until the next switch.
 */
export function useConnectorTriggers(gateway: ConnectorGateway, id: string, connected: boolean): ConnectorTriggersState {
  const [state, setState] = useState({id: '', triggers: [] as ConnectorTrigger[], loading: false, error: '', saveError: '', saving: ''});
  const latest = useRef(0);
  const load = useCallback(async () => {
    const request = ++latest.current;
    if (!id || !connected) { setState({id, triggers: [], loading: false, error: '', saveError: '', saving: ''}); return; }
    setState(current => current.id === id ? {...current, loading: true, error: ''} : {id, triggers: [], loading: true, error: '', saveError: '', saving: ''});
    try {
      const triggers = await gateway.triggers(id);
      if (request === latest.current) setState(current => ({...current, id, triggers, loading: false, error: ''}));
    } catch (error) {
      if (request === latest.current) setState(current => ({...current, loading: false, error: connectorErrorCode(error)}));
    }
  }, [gateway, id, connected]);
  // Loads from the broker (external system) when the sheet opens and when the app connects or disconnects.
  useEffect(() => { void load(); }, [load]);
  const toggle = useCallback(async (item: ConnectorTrigger, enabled: boolean) => {
    const trigger = item.trigger;
    const place = (value: boolean) => (current: typeof state) => ({...current, triggers: current.triggers.map(item => item.trigger === trigger ? {...item, enabled: value} : item)});
    setState(current => ({...place(enabled)(current), saveError: '', saving: trigger}));
    try {
      await gateway.setTrigger(id, trigger, enabled, item.feed);
      setState(current => ({...current, saving: ''}));
    } catch (error) {
      // Not saved: the switch shows the earlier position again even if the read below fails too.
      setState(current => ({...place(!enabled)(current), saveError: connectorErrorCode(error), saving: ''}));
    }
    await load();
  }, [gateway, id, load]);
  const mine = state.id === id;
  return {triggers: mine ? state.triggers : [], loading: state.loading, error: mine ? state.error : '', saveError: mine ? state.saveError : '', saving: mine ? state.saving : '', toggle};
}
