/**
 * The Connector page's view of the broker's connectors, through the `connectors` gateway action:
 * the same list, connect and disconnect an Agent reaches through the open-access interface.
 */
import {useCallback, useEffect, useRef, useState} from 'react';
import {AppState} from 'react-native';
import {AgentGatewayError, callAgent} from '../native/agent';
import {parseConnectorList, type ConnectorApp, type ConnectorList} from './model';

export type ConnectResult = {state: 'connected' | 'authorizing'; authorizeUrl?: string};
export type ConnectorGateway = {
  list(): Promise<ConnectorList>;
  connect(id: string): Promise<ConnectResult>;
  disconnect(id: string): Promise<void>;
};

export const connectorGateway: ConnectorGateway = {
  list: async () => parseConnectorList(await callAgent('connectors', {operation: 'list'})),
  connect: async id => {
    const result = await callAgent<{state?: string; authorizeUrl?: string}>('connectors', {operation: 'connect', id});
    return {state: result.state === 'connected' ? 'connected' : 'authorizing',
      ...(typeof result.authorizeUrl === 'string' ? {authorizeUrl: result.authorizeUrl} : {})};
  },
  disconnect: async id => { await callAgent('connectors', {operation: 'disconnect', id}); },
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
