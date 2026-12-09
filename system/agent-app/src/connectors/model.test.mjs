import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {connectedApps, connectorDescriptions, connectorErrorKey, connectorSections, connectorServiceKey, parseConnectorList} from './model.ts';
import {createFixtureConnectorGateway} from './fixtureGateway.ts';

const app = (id, name, category, state = 'available', extra = {}) => ({id, name, category, kind: 'oauth', state, ...extra});
const apps = [
  app('gmail', 'Gmail', 'communication', 'connected', {accountLabel: 'ada@example.com'}),
  app('slack', 'Slack', 'communication', 'authorizing'),
  app('notion', 'Notion', 'productivity'),
  app('google-docs', 'Google Docs', 'productivity', 'connected'),
  app('yelp', 'Yelp', 'life', 'available', {kind: 'instant'}),
  app('mystery', 'Mystery', 'unlisted'),
];

test('connected apps lead the page; the rest group by category in page order', () => {
  assert.deepEqual(connectedApps(apps, '', 'en').map(item => item.id), ['gmail', 'google-docs']);
  const sections = connectorSections(apps, '', 'en');
  assert.deepEqual(sections.map(section => section.title), ['Communication', 'Productivity', 'Life', 'Other']);
  assert.deepEqual(sections[0].items.map(item => item.id), ['slack'], 'an app being authorized stays in its category');
  assert.deepEqual(sections[1].items.map(item => item.id), ['notion'], 'a connected app leaves its category');
  assert.deepEqual(connectorSections(apps, '', 'zh').map(section => section.title), ['沟通', '效率', '生活', '其他']);
});

test('search filters both lists by name and description', () => {
  assert.deepEqual(connectedApps(apps, 'docs', 'en').map(item => item.id), ['google-docs']);
  assert.deepEqual(connectorSections(apps, 'messages', 'en').flatMap(section => section.items.map(item => item.id)), ['slack']);
  assert.deepEqual(connectorSections(apps, '商家', 'zh').flatMap(section => section.items.map(item => item.id)), ['yelp']);
  assert.deepEqual(connectorSections(apps, 'zzz', 'en'), []);
});

test('the list parser keeps valid entries and drops malformed ones', () => {
  const list = parseConnectorList({signedIn: true, apps: [
    {id: 'gmail', name: 'Gmail', category: 'communication', kind: 'oauth', state: 'connected', accountLabel: 'ada@example.com'},
    {id: 'slack', name: 'Slack', category: 'communication', kind: 'oauth', state: 'authorizing', needsAttention: true},
    {id: 'yelp', name: 'Yelp', category: 'life', kind: 'instant', state: 'available'},
    {id: 'bad', name: 'Bad', state: 'installed'}, {name: 'No id', state: 'available'}, null,
  ]});
  assert.equal(list.signedIn, true);
  assert.deepEqual(list.apps.map(item => item.id), ['gmail', 'slack', 'yelp']);
  assert.equal(list.apps[0].accountLabel, 'ada@example.com');
  assert.equal(list.apps[1].needsAttention, true);
  assert.equal(list.apps[2].kind, 'instant');
  assert.deepEqual(parseConnectorList({signedIn: false, code: 'SIGN_IN_REQUIRED'}), {signedIn: false, code: 'SIGN_IN_REQUIRED', apps: []});
  assert.deepEqual(parseConnectorList(null), {signedIn: false, apps: []});
});

test('a service failure keeps the catalog and says what is wrong', async () => {
  const list = parseConnectorList({signedIn: true, code: 'GATEWAY_ERROR', statesKnown: false, gateway: {status: 500},
    apps: [{id: 'gmail', name: 'Gmail', category: 'communication', kind: 'oauth', state: 'available'}]});
  assert.deepEqual([list.signedIn, list.code, list.statesKnown, list.apps.length], [true, 'GATEWAY_ERROR', false, 1]);
  assert.equal(connectorServiceKey('GATEWAY_ERROR', false), 'connectorUnavailable');
  assert.equal(connectorServiceKey('GATEWAY_ERROR', true), 'connectorOutOfDate');
  assert.equal(connectorServiceKey('OFFLINE', false), 'connectorOffline');
  assert.equal(connectorServiceKey('RATE_LIMITED', true), 'connectorBusy');
  const unavailable = await createFixtureConnectorGateway('unavailable').list();
  assert.deepEqual([unavailable.signedIn, unavailable.code, unavailable.statesKnown, unavailable.apps.length], [true, 'GATEWAY_ERROR', false, 22]);
});

test('failure codes map to their messages', () => {
  assert.equal(connectorErrorKey('SIGN_IN_REQUIRED'), 'connectorSignIn');
  assert.equal(connectorErrorKey('ACCOUNT_SETUP_REQUIRED'), 'connectorAccountSetup');
  assert.equal(connectorErrorKey('OFFLINE'), 'connectorOffline');
  assert.equal(connectorErrorKey('RATE_LIMITED'), 'connectorBusy');
  assert.equal(connectorErrorKey('GATEWAY_ERROR'), 'connectorFailed');
});

/** The broker's catalog (`Connectors.CATALOG`), read from its source: the one list every copy below must follow. */
function brokerCatalog() {
  const source = readFileSync(new URL('../../../assistant/broker/org/agentos/lab/Connectors.java', import.meta.url), 'utf8');
  return [...source.matchAll(/(?:\bapp\(|new App\()"([a-z0-9-]+)", "([^"]+)", "[a-z0-9_]+", "([a-z]+)"(?:, Kind\.([A-Z]+))?/g)]
    .map(match => ({id: match[1], name: match[2], category: match[3], kind: match[4] === 'INSTANT' ? 'instant' : 'oauth'}));
}

test('every app in the broker catalog has a logo, a description and a known category', () => {
  const catalog = brokerCatalog();
  assert.equal(catalog.length, 22);
  const logos = JSON.parse(readFileSync(new URL('./logos.json', import.meta.url), 'utf8'));
  const titles = connectorSections(catalog.map(entry => app(entry.id, entry.id, entry.category)), '', 'en').map(section => section.title);
  assert.equal(titles.includes('Other'), false, 'every catalog category has a place on the page');
  for (const {id} of catalog) {
    assert.match(logos[id] ?? '', /^<svg[\s\S]*<\/svg>$/, `${id}: logo`);
    assert.ok(connectorDescriptions[id]?.en && connectorDescriptions[id]?.zh, `${id}: description`);
  }
  const ids = catalog.map(entry => entry.id);
  assert.deepEqual(Object.keys(logos).sort(), [...ids].sort(), 'no logo without an app');
  assert.deepEqual(Object.keys(connectorDescriptions).sort(), [...ids].sort(), 'no description without an app');
});

test('the agent documentation lists exactly the broker catalog', () => {
  const skill = readFileSync(new URL('../../../assistant/assets/skills/taku-open-access/SKILL.md', import.meta.url), 'utf8');
  const line = skill.split('\n').find(text => text.startsWith('App ids: '));
  assert.ok(line, 'the Connectors section names the app ids');
  assert.deepEqual([...line.matchAll(/`([a-z0-9-]+)`/g)].map(match => match[1]), brokerCatalog().map(entry => entry.id));
});

test('the catalog fixture lists the broker catalog and walks the three states', async () => {
  const catalog = brokerCatalog();
  const gateway = createFixtureConnectorGateway('new');
  assert.deepEqual((await gateway.list()).apps.map(({id, name, category, kind}) => ({id, name, category, kind})), catalog, 'same apps, names, categories and kinds, in order');
  assert.equal((await gateway.connect('gmail')).state, 'authorizing');
  assert.equal((await gateway.connect('yelp')).state, 'connected', 'a no-sign-in app connects at once');
  await gateway.disconnect('yelp');
  assert.equal((await gateway.list()).apps.find(item => item.id === 'yelp').state, 'available');
  const signedOut = await createFixtureConnectorGateway('signed-out').list();
  assert.equal(signedOut.signedIn, false);
  assert.equal(signedOut.code, 'SIGN_IN_REQUIRED');
  assert.deepEqual((await createFixtureConnectorGateway('connected').list()).apps.filter(item => item.state === 'connected').map(item => item.id), ['gmail', 'notion', 'google-calendar']);
});
