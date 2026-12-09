/** An in-memory connector gateway for the component catalog and tests: no device, no network. */
import type {ConnectorApp, ConnectorList} from './model';
import type {ConnectorGateway} from './repository';

/** A copy of the broker's catalog (`Connectors.CATALOG`) for off-device use; `model.test.mjs` fails when it differs. */
const catalog: [id: string, name: string, category: string, kind?: 'instant'][] = [
  ['gmail', 'Gmail', 'communication'], ['slack', 'Slack', 'communication'], ['discord', 'Discord', 'communication'],
  ['zoom', 'Zoom', 'communication'], ['google-meet', 'Google Meet', 'communication'],
  ['notion', 'Notion', 'productivity'], ['google-calendar', 'Google Calendar', 'productivity'], ['google-docs', 'Google Docs', 'productivity'],
  ['google-sheets', 'Google Sheets', 'productivity'], ['google-slides', 'Google Slides', 'productivity'],
  ['google-drive', 'Google Drive', 'productivity'], ['google-tasks', 'Google Tasks', 'productivity'],
  ['instagram', 'Instagram', 'social'], ['reddit', 'Reddit', 'social'], ['youtube', 'YouTube', 'social'],
  ['figma', 'Figma', 'creative'], ['higgsfield', 'Higgsfield', 'creative'], ['google-photos', 'Google Photos', 'creative'],
  ['github', 'GitHub', 'work'], ['google-ads', 'Google Ads', 'work'],
  ['google-maps', 'Google Maps', 'life'], ['yelp', 'Yelp', 'life', 'instant'],
];

/**
 * `connected`: Gmail, Google Calendar and Notion connected and Slack waiting to be authorized;
 * `new`: signed in with nothing connected; `signed-out`: no Taku account; `unavailable`: signed in
 * while the connector service fails, so nothing is known about the connections.
 */
export function createFixtureConnectorGateway(variant: 'connected' | 'new' | 'signed-out' | 'unavailable' = 'connected'): ConnectorGateway {
  const apps: ConnectorApp[] = catalog.map(([id, name, category, kind]) => ({id, name, category, kind: kind ?? 'oauth', state: 'available'}));
  const find = (id: string) => apps.find(app => app.id === id);
  if (variant === 'connected') {
    Object.assign(find('gmail')!, {state: 'connected', accountLabel: 'ada@example.com'});
    Object.assign(find('google-calendar')!, {state: 'connected', accountLabel: 'ada@example.com'});
    Object.assign(find('notion')!, {state: 'connected'});
    Object.assign(find('slack')!, {state: 'authorizing'});
  }
  const signedIn = variant !== 'signed-out';
  return {
    async list(): Promise<ConnectorList> {
      return {signedIn, ...(signedIn ? {} : {code: 'SIGN_IN_REQUIRED'}), ...(variant === 'unavailable' ? {code: 'GATEWAY_ERROR', statesKnown: false} : {}),
        apps: apps.map(app => ({...app}))};
    },
    async connect(id) {
      const app = find(id);
      if (!app) throw new Error('UNKNOWN_CONNECTOR');
      app.state = app.kind === 'instant' ? 'connected' : 'authorizing';
      return {state: app.state};
    },
    async disconnect(id) {
      const app = find(id);
      if (app) { app.state = 'available'; delete app.accountLabel; }
    },
  };
}
