import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {connectedApps, connectorButton, connectorSheetButton, connectorToolLabel, parseConnectorDetail, connectorDescriptions, connectorErrorKey, connectorSections, connectorServiceKey, connectorTileColor, parseConnectorList,
  connectorEventsNoteKey, connectorTriggerRows, parseConnectorTriggers} from './model.ts';
import {createFixtureConnectorGateway} from './fixtureGateway.ts';

const app = (id, name, category, state = 'available', extra = {}) => ({id, name, category, state, ...extra});
const apps = [
  app('gmail', 'Gmail', 'communication', 'connected', {accountLabel: 'ada@example.com'}),
  app('slack', 'Slack', 'communication', 'authorizing'),
  app('notion', 'Notion', 'productivity'),
  app('google-docs', 'Google Docs', 'productivity', 'connected'),
  app('github', 'GitHub', 'work'),
  app('mystery', 'Mystery', 'unlisted'),
];

test('connected apps lead the page; the rest group by category in page order', () => {
  assert.deepEqual(connectedApps(apps, '', 'en').map(item => item.id), ['gmail', 'google-docs']);
  const sections = connectorSections(apps, '', 'en');
  assert.deepEqual(sections.map(section => section.title), ['Communication', 'Productivity', 'Work', 'Other']);
  assert.deepEqual(sections[0].items.map(item => item.id), ['slack'], 'an app being authorized stays in its category');
  assert.deepEqual(sections[1].items.map(item => item.id), ['notion'], 'a connected app leaves its category');
  assert.deepEqual(connectorSections(apps, '', 'zh').map(section => section.title), ['沟通', '效率', '工作', '其他']);
});

test('search filters both lists by name and description', () => {
  assert.deepEqual(connectedApps(apps, 'docs', 'en').map(item => item.id), ['google-docs']);
  assert.deepEqual(connectorSections(apps, 'messages', 'en').flatMap(section => section.items.map(item => item.id)), ['slack']);
  assert.deepEqual(connectorSections(apps, '仓库', 'zh').flatMap(section => section.items.map(item => item.id)), ['github']);
  assert.deepEqual(connectorSections(apps, 'zzz', 'en'), []);
});

test('the list parser keeps valid entries and drops malformed ones', () => {
  const list = parseConnectorList({signedIn: true, apps: [
    {id: 'gmail', name: 'Gmail', category: 'communication', state: 'connected', accountLabel: 'ada@example.com'},
    {id: 'slack', name: 'Slack', category: 'communication', state: 'authorizing', needsAttention: true},
    {id: 'github', name: 'GitHub', category: 'work', state: 'available'},
    {id: 'bad', name: 'Bad', state: 'installed'}, {name: 'No id', state: 'available'}, null,
  ]});
  assert.equal(list.signedIn, true);
  assert.deepEqual(list.apps.map(item => item.id), ['gmail', 'slack', 'github']);
  assert.equal(list.apps[0].accountLabel, 'ada@example.com');
  assert.equal(list.apps[1].needsAttention, true);
  assert.deepEqual(parseConnectorList({signedIn: false, code: 'SIGN_IN_REQUIRED'}), {signedIn: false, code: 'SIGN_IN_REQUIRED', apps: []});
  assert.deepEqual(parseConnectorList(null), {signedIn: false, apps: []});
});

test('a service failure keeps the catalog and says what is wrong', async () => {
  const list = parseConnectorList({signedIn: true, code: 'GATEWAY_ERROR', statesKnown: false, gateway: {status: 500},
    apps: [{id: 'gmail', name: 'Gmail', category: 'communication', state: 'available'}]});
  assert.deepEqual([list.signedIn, list.code, list.statesKnown, list.apps.length], [true, 'GATEWAY_ERROR', false, 1]);
  assert.equal(connectorServiceKey('GATEWAY_ERROR', false), 'connectorUnavailable');
  assert.equal(connectorServiceKey('GATEWAY_ERROR', true), 'connectorOutOfDate');
  assert.equal(connectorServiceKey('OFFLINE', false), 'connectorOffline');
  assert.equal(connectorServiceKey('RATE_LIMITED', true), 'connectorBusy');
  const unavailable = await createFixtureConnectorGateway('unavailable').list();
  assert.deepEqual([unavailable.signedIn, unavailable.code, unavailable.statesKnown, unavailable.apps.length], [true, 'GATEWAY_ERROR', false, 19]);
});

test('the row button has four states and the tile takes the logo\'s ground', () => {
  assert.equal(connectorButton({state: 'available'}, false), 'connect');
  assert.equal(connectorButton({state: 'authorizing'}, false), 'authorize');
  assert.equal(connectorButton({state: 'available'}, true), 'authorizing');
  assert.equal(connectorButton({state: 'authorizing'}, true), 'authorizing');
  assert.equal(connectorButton({state: 'connected'}, false), 'connected');
  assert.equal(connectorButton({state: 'connected'}, true), 'connected');
  assert.equal(connectorTileColor({id: 'gmail'}), '#FFFFFF');
  assert.equal(connectorTileColor({id: 'figma'}), '#000000');
});

test('an app\'s detail keeps valid permissions and tools and falls back to the standard ones', async () => {
  const detail = parseConnectorDetail({id: 'gmail', connected: true, permissions: {read: 'allow', write: 'allow', high_risk: 'always'},
    options: {read: ['allow', 'ask', 'block'], write: ['ask'], high_risk: ['ask', 'block', 'never']}, counts: {read: 1, write: 1},
    tools: [{tool: 'GMAIL_FETCH_EMAILS', name: 'Fetch emails', risk: 'read'}, {tool: 'GMAIL_SEND_EMAIL', risk: 'high_risk'}, {tool: 'X', risk: 'admin'}, null]});
  assert.deepEqual(detail.permissions, {read: 'allow', write: 'allow', high_risk: 'ask'}, 'an unknown permission is the standard one');
  assert.deepEqual(detail.options.write, ['allow', 'ask'], 'the permission in force is always among the choices');
  assert.deepEqual(detail.options.high_risk, ['ask', 'block']);
  assert.deepEqual(detail.tools.map(tool => [tool.tool, tool.name, tool.risk]), [['GMAIL_FETCH_EMAILS', 'Fetch emails', 'read'], ['GMAIL_SEND_EMAIL', 'GMAIL_SEND_EMAIL', 'high_risk']]);
  assert.deepEqual(detail.counts, {read: 1, write: 1, high_risk: 1}, 'a missing count is counted from the tools');
  assert.deepEqual(parseConnectorDetail(null).permissions, {read: 'allow', write: 'ask', high_risk: 'ask'});
  assert.equal(connectorToolLabel('GMAIL_SEND_EMAIL'), 'send_email');
  assert.equal(connectorToolLabel('SEARCH'), 'search');
  assert.deepEqual(['available', 'authorizing', 'connected'].map(state => connectorSheetButton({state}, false)), ['connect', 'authorize', 'connected']);
  assert.equal(connectorSheetButton({state: 'available'}, true), 'connecting');
  assert.equal(connectorSheetButton({state: 'connected'}, true), 'connected');
  const gateway = createFixtureConnectorGateway('connected');
  assert.equal((await gateway.detail('gmail')).tools.length, 7);
  assert.equal((await gateway.detail('slack')).connected, false);
  await gateway.permit('gmail', 'write', 'allow');
  assert.equal((await gateway.detail('gmail')).permissions.write, 'allow');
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
  return [...source.matchAll(/(?:\bapp\(|new App\()"([a-z0-9-]+)", "([^"]+)", "[a-z0-9_]+", "([a-z]+)"/g)]
    .map(match => ({id: match[1], name: match[2], category: match[3]}));
}

test('every app in the broker catalog has a logo, a description and a known category', () => {
  const catalog = brokerCatalog();
  assert.equal(catalog.length, 19);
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
  const skill = readFileSync(new URL('../../../assistant/assets/skills/taku-open-access/references/services.md', import.meta.url), 'utf8');
  const line = skill.split('\n').find(text => text.startsWith('App ids: '));
  assert.ok(line, 'the Connectors section names the app ids');
  assert.deepEqual([...line.matchAll(/`([a-z0-9-]+)`/g)].map(match => match[1]), brokerCatalog().map(entry => entry.id));
});

test('the catalog fixture lists the broker catalog and walks the three states', async () => {
  const catalog = brokerCatalog();
  const gateway = createFixtureConnectorGateway('new');
  assert.deepEqual((await gateway.list()).apps.map(({id, name, category}) => ({id, name, category})), catalog, 'same apps, names and categories, in order');
  assert.equal((await gateway.connect('gmail')).state, 'authorizing');
  await gateway.disconnect('gmail');
  assert.equal((await gateway.list()).apps.find(item => item.id === 'gmail').state, 'available');
  const signedOut = await createFixtureConnectorGateway('signed-out').list();
  assert.equal(signedOut.signedIn, false);
  assert.equal(signedOut.code, 'SIGN_IN_REQUIRED');
  assert.deepEqual((await createFixtureConnectorGateway('connected').list()).apps.filter(item => item.state === 'connected').map(item => item.id), ['gmail', 'notion', 'google-calendar']);
});

test('an app\'s events: which become home feed cards, and the note that says so', async () => {
  const triggers = parseConnectorTriggers({triggers: [
    {trigger: 'GMAIL_NEW_GMAIL_MESSAGE', name: 'New message', recommended: true, enabled: false, feed: true},
    {trigger: 'GMAIL_EMAIL_SENT_TRIGGER', name: 'Email sent', recommended: false, enabled: false},
    {trigger: 'GMAIL_LABELLED', recommended: false, enabled: false, requires: ['labelId']},
    {name: 'no slug'},
  ]});
  assert.deepEqual(triggers.map(item => [item.trigger, item.feed, item.needsSetup]),
    [['GMAIL_NEW_GMAIL_MESSAGE', true, false], ['GMAIL_EMAIL_SENT_TRIGGER', false, false], ['GMAIL_LABELLED', false, true]]);
  const rows = connectorTriggerRows(triggers);
  assert.deepEqual([rows.main.map(item => item.trigger), rows.more.map(item => item.trigger)], [['GMAIL_NEW_GMAIL_MESSAGE'], ['GMAIL_EMAIL_SENT_TRIGGER']]);
  assert.equal(connectorEventsNoteKey([...rows.main, ...rows.more]), 'connectorEventsMixedNote');
  assert.equal(connectorEventsNoteKey(rows.main), 'connectorEventsFeedNote');
  assert.equal(connectorEventsNoteKey(rows.more), 'connectorEventsNote');
  const gateway = createFixtureConnectorGateway('connected');
  const offered = await gateway.triggers('gmail');
  assert.ok(offered.some(item => item.feed) && offered.every(item => item.feed === item.recommended), 'the fixture marks its suggested events as feed events');
  await gateway.setTrigger('gmail', offered[0].trigger, true, offered[0].feed);
  assert.equal((await gateway.triggers('gmail'))[0].enabled, true);
});
