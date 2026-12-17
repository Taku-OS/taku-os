/** An in-memory connector gateway for the component catalog and tests: no device, no network. */
import type {ConnectorApp, ConnectorDetail, ConnectorList, ConnectorPolicy, ConnectorRisk, ConnectorTool, ConnectorTrigger} from './model';
import type {ConnectorGateway} from './repository';

/** A copy of the broker's catalog (`Connectors.CATALOG`) for off-device use; `model.test.mjs` fails when it differs. */
const catalog: [id: string, name: string, category: string][] = [
  ['gmail', 'Gmail', 'communication'], ['slack', 'Slack', 'communication'], ['discord', 'Discord', 'communication'],
  ['zoom', 'Zoom', 'communication'], ['google-meet', 'Google Meet', 'communication'],
  ['notion', 'Notion', 'productivity'], ['google-calendar', 'Google Calendar', 'productivity'], ['google-docs', 'Google Docs', 'productivity'],
  ['google-sheets', 'Google Sheets', 'productivity'], ['google-slides', 'Google Slides', 'productivity'],
  ['google-drive', 'Google Drive', 'productivity'], ['google-tasks', 'Google Tasks', 'productivity'],
  ['instagram', 'Instagram', 'social'], ['reddit', 'Reddit', 'social'], ['youtube', 'YouTube', 'social'],
  ['figma', 'Figma', 'creative'], ['google-photos', 'Google Photos', 'creative'],
  ['github', 'GitHub', 'work'], ['google-ads', 'Google Ads', 'work'],
];

const standard: Record<ConnectorRisk, ConnectorPolicy> = {read: 'allow', write: 'ask', high_risk: 'ask'};
/** What a connected app offers in the fixture: three reads, two writes and two that send or delete. */
const tools: [name: string, risk: ConnectorTool['risk']][] = [
  ['LIST_ITEMS', 'read'], ['GET_ITEM', 'read'], ['SEARCH', 'read'], ['CREATE_ITEM', 'write'], ['UPDATE_ITEM', 'write'],
  ['SEND_ITEM', 'high_risk'], ['DELETE_ITEM', 'high_risk'],
];

/** What a connected app reports in the fixture: one the service recommends, one more, and one that asks for settings. */
const triggers: [name: string, label: string, recommended: boolean, needsSetup: boolean][] = [
  ['NEW_ITEM', 'New item', true, false], ['ITEM_UPDATED', 'Item updated', false, false], ['ITEM_IN_FOLDER', 'New item in a folder', false, true],
];

export type FixtureConnectorVariant = 'connected' | 'single' | 'many' | 'new' | 'signed-out' | 'unavailable';

/**
 * `connected`: Gmail, Google Calendar and Notion connected and Slack waiting to be authorized;
 * `single`: only Gmail connected; `many`: the first nine apps connected, more than the strip holds;
 * `new`: signed in with nothing connected; `signed-out`: no Taku account; `unavailable`: signed in
 * while the connector service fails, so nothing is known about the connections.
 * [faults] makes connect, permit or a trigger's switch fail with the error it returns, to show how a failure reads.
 */
export function createFixtureConnectorGateway(variant: FixtureConnectorVariant = 'connected',
  faults: {connect?: () => Error; permit?: () => Error; trigger?: () => Error} = {}): ConnectorGateway {
  const apps: ConnectorApp[] = catalog.map(([id, name, category]) => ({id, name, category, state: 'available'}));
  const find = (id: string) => apps.find(app => app.id === id);
  if (variant === 'connected') {
    Object.assign(find('gmail')!, {state: 'connected', accountLabel: 'ada@example.com'});
    Object.assign(find('google-calendar')!, {state: 'connected', accountLabel: 'ada@example.com'});
    Object.assign(find('notion')!, {state: 'connected'});
    Object.assign(find('slack')!, {state: 'authorizing'});
  }
  if (variant === 'single') Object.assign(find('gmail')!, {state: 'connected', accountLabel: 'ada@example.com'});
  if (variant === 'many') apps.slice(0, 9).forEach(app => Object.assign(app, {state: 'connected', accountLabel: 'ada@example.com'}));
  const signedIn = variant !== 'signed-out';
  const permissions: Record<string, Partial<Record<ConnectorRisk, ConnectorPolicy>>> = {};
  const switchedOn = new Set<string>();
  const slug = (id: string, name: string) => `${id.replace(/-/g, '').toUpperCase()}_${name}`;
  return {
    async list(): Promise<ConnectorList> {
      return {signedIn, ...(signedIn ? {} : {code: 'SIGN_IN_REQUIRED'}), ...(variant === 'unavailable' ? {code: 'GATEWAY_ERROR', statesKnown: false} : {}),
        apps: apps.map(app => ({...app}))};
    },
    async connect(id) {
      if (faults.connect) throw faults.connect();
      const app = find(id);
      if (!app) throw new Error('UNKNOWN_CONNECTOR');
      app.state = 'authorizing';
      return {state: app.state};
    },
    async disconnect(id) {
      const app = find(id);
      if (app) { app.state = 'available'; delete app.accountLabel; }
    },
    async detail(id): Promise<ConnectorDetail> {
      const app = find(id);
      if (!app) throw new Error('UNKNOWN_CONNECTOR');
      const connected = app.state === 'connected';
      const chosen = {...standard, ...permissions[id]};
      return {
        id, connected, permissions: chosen, options: {read: ['allow', 'ask', 'block'], write: ['allow', 'ask', 'block'], high_risk: ['ask', 'block']},
        counts: {read: connected ? 3 : 0, write: connected ? 2 : 0, high_risk: connected ? 2 : 0},
        tools: connected ? tools.map(([name, risk]) => ({tool: `${id.replace(/-/g, '').toUpperCase()}_${name}`, name, risk})) : [],
      };
    },
    async permit(id, risk, policy) {
      if (faults.permit) throw faults.permit();
      permissions[id] = {...permissions[id], [risk]: policy};
    },
    async triggers(id): Promise<ConnectorTrigger[]> {
      if (find(id)?.state !== 'connected') throw new Error('NOT_CONNECTED');
      return triggers.map(([name, label, recommended, needsSetup]) => ({trigger: slug(id, name), name: label, recommended, enabled: switchedOn.has(slug(id, name)), needsSetup, feed: recommended}));
    },
    async setTrigger(_id, trigger, enabled) {
      if (faults.trigger) throw faults.trigger();
      if (enabled) switchedOn.add(trigger);
      else switchedOn.delete(trigger);
    },
  };
}
