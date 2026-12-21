import test from 'node:test';
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {mkdtempSync, readFileSync, rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {FEED_CATALOG, repairFeedSpec, validateFeedSpec} from './feedCatalog.ts';
import {cardInstructions, finalizeInstructions, prepareFeedGeneration} from './feedGeneration.ts';
import {createCardStore} from './cardStore.ts';

/** Real model answers from the live-card experiments: `astra-*` after finalising, `beh-*` first drafts. */
const fixtures = JSON.parse(readFileSync(new URL('./liveCardFixtures.json', import.meta.url), 'utf8'));
const sample = JSON.parse(readFileSync(new URL('../../modules/taku-home/android/src/main/assets/feed/sample-feed.json', import.meta.url), 'utf8'));

// ---- A stand-in for native CardState, for these tests only: derived values computed, timers as native reports them.
const isObject = value => value !== null && typeof value === 'object' && !Array.isArray(value);
const OPS = ['$state', '$add', '$sub', '$mul', '$div', '$mod', '$min', '$max', '$round', '$random', '$pick', '$at', '$length', '$if', '$eq', '$lt', '$gt'];
const isExpr = value => isObject(value) && Object.keys(value).length === 1 && OPS.includes(Object.keys(value)[0]);
const read = (state, path) => path.split('/').filter(Boolean).reduce((at, key) => at?.[key], state);
function write(state, path, value) {
  const keys = path.split('/').filter(Boolean), last = keys.pop();
  let at = state;
  for (const key of keys) at = (at[key] ??= {});
  at[last] = value;
}
function evaluate(expr, state) {
  if (Array.isArray(expr)) return expr.map(item => evaluate(item, state));
  if (!isExpr(expr)) return expr;
  const [op] = Object.keys(expr), args = expr[op], n = index => Number(evaluate(args[index], state));
  switch (op) {
    case '$state': return read(state, args);
    case '$add': return n(0) + n(1);
    case '$sub': return n(0) - n(1);
    case '$mul': return n(0) * n(1);
    case '$div': return n(1) ? n(0) / n(1) : 0;
    case '$mod': return n(1) ? n(0) % n(1) : 0;
    case '$min': return Math.min(n(0), n(1));
    case '$max': return Math.max(n(0), n(1));
    case '$round': { const factor = 10 ** (Number(args[1]) || 0); return Math.round(n(0) * factor) / factor; }
    case '$random': return n(0);
    case '$pick': { const list = evaluate(args, state); return Array.isArray(list) && list.length ? list[0] : null; }
    case '$at': { const list = evaluate(args[0], state); return Array.isArray(list) ? list[n(1)] ?? null : null; }
    case '$length': { const list = evaluate(args, state); return Array.isArray(list) || typeof list === 'string' ? list.length : 0; }
    case '$if': return evaluate(args[0], state) ? evaluate(args[1], state) : evaluate(args[2], state);
    case '$eq': return evaluate(args[0], state) === evaluate(args[1], state);
    case '$lt': return n(0) < n(1);
    default: return n(0) > n(1);
  }
}
function clock(seconds, long) {
  const h = Math.floor(seconds / 3600), m = Math.floor(seconds % 3600 / 60), s = seconds % 60, two = value => String(value).padStart(2, '0');
  return long || h ? `${h}:${two(m)}:${two(s)}` : `${two(m)}:${two(s)}`;
}
function realise(initial = {}) {
  const state = structuredClone(initial), derived = [];
  const walk = (node, path) => {
    for (const [key, value] of Object.entries(node)) {
      if (isExpr(value)) { derived.push([`${path}/${key}`, value]); node[key] = null; }
      else if (isObject(value) && (typeof value.seconds === 'number' || typeof value.until === 'string')) {
        const until = typeof value.until === 'string', total = until ? 5400 : value.seconds;
        node[key] = {total, left: total, running: until, clock: clock(total, until)};
      } else if (isObject(value)) walk(value, `${path}/${key}`);
    }
  };
  walk(state, '');
  for (let round = 0; round < 3; round++) for (const [path, expr] of derived) write(state, path, evaluate(expr, state));
  return state;
}

const element = (type, props, extra = {}) => ({type, props, children: [], ...extra});
const press = actionId => ({press: {action: 'dispatch', params: {actionId}}});
/** One element under a Column root, repaired against `state`. */
function repaired(candidate, state = {}, actions) {
  const spec = {root: 'card', elements: {card: {type: 'Column', props: {gap: 12}, children: ['it']}, it: candidate}};
  const notes = repairFeedSpec(spec, state, actions);
  return {spec, notes, it: spec.elements.it, issues: validateFeedSpec(spec, state, actions && new Set(Object.keys(actions)))};
}

test('repair leaves sound specs exactly as they are', () => {
  const cards = [...sample.cards, ...Object.entries(fixtures).filter(([name]) => name.startsWith('astra-')).map(([, fixture]) => fixture.card)];
  assert.ok(cards.length > 12);
  for (const card of cards) {
    const state = realise(card.ui.state);
    if (validateFeedSpec(card.ui.spec, state, new Set(Object.keys(card.actions ?? {}))).length) continue;
    const before = JSON.stringify(card.ui.spec);
    assert.deepEqual(repairFeedSpec(card.ui.spec, state, card.actions), [], card.id ?? card.summary);
    assert.equal(JSON.stringify(card.ui.spec), before);
  }
  assert.deepEqual(repairFeedSpec(null), []);
  assert.deepEqual(repairFeedSpec({root: 'a'}), []);
});

test('a number, boolean or empty value read into a string prop goes through $template', () => {
  const state = {ui: {count: 3, on: true, winner: null, name: 'Ann', list: [1]}};
  for (const [type, prop, rest] of [['Text', 'text', {}], ['Button', 'label', {}], ['AppHeader', 'title', {}], ['AppHeader', 'trailing', {}], ['Value', 'text', {}]]) {
    const fixed = repaired(element(type, {...rest, [prop]: {$state: '/ui/count'}}, type === 'Button' ? {on: press('go')} : {}), state, {go: {}});
    assert.deepEqual(fixed.it.props[prop], {$template: '${/ui/count}'}, `${type}.${prop}`);
    assert.deepEqual(fixed.notes, [`${type} it: ${prop} reads /ui/count through $template`]);
    assert.deepEqual(fixed.issues, []);
  }
  assert.deepEqual(repaired(element('Text', {text: {$state: '/ui/on'}}), state).it.props.text, {$template: '${/ui/on}'});
  assert.deepEqual(repaired(element('Text', {text: {$state: '/ui/winner'}}), state).issues, []);
  // A string stays a plain read; a missing path or a list is a real fault and is left for validation.
  assert.deepEqual(repaired(element('Text', {text: {$state: '/ui/name'}}), state).notes, []);
  for (const path of ['/ui/missing', '/ui/list']) {
    const left = repaired(element('Text', {text: {$state: path}}), state);
    assert.deepEqual(left.notes, []);
    assert.equal(left.issues.length, 1);
  }
  // A number prop bound to a number is not a string prop.
  assert.deepEqual(repaired(element('ProgressBar', {value: {$state: '/ui/count'}}), {ui: {count: 0.5}}).notes, []);
});

test('a plain string that reads state becomes a $template', () => {
  const fixed = repaired(element('Text', {text: '${/ui/count} / 8 cups'}), {ui: {count: 2}});
  assert.deepEqual(fixed.it.props.text, {$template: '${/ui/count} / 8 cups'});
  assert.deepEqual(fixed.notes, ['Text it: text reads state through $template']);
  assert.deepEqual(fixed.issues, []);
  const nested = repaired(element('Tags', {items: ['${/ui/count} left', 'plain']}), {ui: {count: 2}});
  assert.deepEqual(nested.it.props.items, [{$template: '${/ui/count} left'}, 'plain']);
  assert.deepEqual(repaired(element('Text', {text: 'costs ${5} or ${name}'})).notes, []);
  assert.deepEqual(repaired(element('Text', {text: {$template: '${/ui/count}'}}), {ui: {count: 2}}).notes, []);
});

test('event bindings end up in the element field on', () => {
  const actions = {add: {label: 'Add', intent: {type: 'local', do: [{set: '/ui/count', to: 1}]}}};
  const inside = repaired(element('Button', {label: 'Add', on: press('add')}), {}, actions);
  assert.deepEqual(inside.notes, ['Button it: moved on out of props']);
  assert.deepEqual(inside.it, element('Button', {label: 'Add'}, {on: press('add')}));
  assert.deepEqual(inside.issues, []);

  const renamed = repaired(element('Button', {label: 'Add'}, {events: press('add')}), {}, actions);
  assert.deepEqual(renamed.notes, ['Button it: renamed events to on']);
  assert.deepEqual(renamed.it, element('Button', {label: 'Add'}, {on: press('add')}));
  assert.deepEqual(renamed.issues, []);

  // A binding already in place wins over a stray one for the same event.
  const both = repaired(element('Button', {label: 'Add', on: press('other')}, {on: press('add')}), {}, actions);
  assert.deepEqual(both.it.on, press('add'));
  // Switch has a real prop called on.
  const toggle = repaired(element('Switch', {on: true, label: 'Lamp'}, {on: press('add')}), {}, actions);
  assert.deepEqual(toggle.notes, []);
  assert.equal(toggle.it.props.on, true);

  const named = repaired(element('Button', {label: 'Add'}, {on: {press: {action: 'add'}}}), {}, actions);
  assert.deepEqual(named.it.on, press('add'));
  assert.deepEqual(named.notes, ['Button it: on.press runs add through dispatch']);
  assert.deepEqual(named.issues, []);
  // An action name that is not a card action is not guessed at.
  assert.deepEqual(repaired(element('Button', {label: 'Add'}, {on: {press: {action: 'setState'}}}), {}, actions).notes, []);

  // A binding for an event the component never emits stays, and stays reported.
  const dead = repaired(element('Text', {text: 'Hi'}, {on: {change: {action: 'dispatch', params: {actionId: 'add'}}}}), {}, actions);
  assert.deepEqual(dead.notes, []);
  assert.deepEqual(dead.issues, [{element: 'it', message: 'Text has no change event'}]);
});

test('props outside the component schema are dropped, also inside preset data', () => {
  const fixed = repaired(element('Text', {text: 'Hi', color: '#f00', fontSize: 20, tone: 'primary'}));
  assert.deepEqual(fixed.it.props, {text: 'Hi', tone: 'primary'});
  assert.deepEqual(fixed.notes, ['Text it: dropped unknown prop color', 'Text it: dropped unknown prop fontSize']);
  assert.deepEqual(fixed.issues, []);

  const seats = structuredClone(fixtures['beh-seats-0'].card);
  const preset = Object.values(seats.ui.spec.elements).find(item => item.type === 'ChecklistPreset');
  preset.props.data.colour = 'red';
  preset.props.data.items[0].seat = 4;
  const state = realise(seats.ui.state);
  const notes = repairFeedSpec(seats.ui.spec, state, seats.actions);
  assert.ok(notes.includes('ChecklistPreset checklist: dropped unknown data.colour'), notes.join('\n'));
  assert.ok(notes.includes('ChecklistPreset checklist: dropped unknown data.items.0.seat'), notes.join('\n'));
  assert.equal('colour' in preset.props.data, false);
  assert.equal('seat' in preset.props.data.items[0], false);
  assert.deepEqual(validateFeedSpec(seats.ui.spec, state, new Set(Object.keys(seats.actions ?? {}))), [{element: 'checklist', message: 'ChecklistPreset has no change event'}]);
});

test('an optional prop that fails validation is dropped; a required one never is', () => {
  const header = repaired(element('AppHeader', {title: 'Party', icon: 'party-popper'}));
  assert.deepEqual(header.it.props, {title: 'Party'});
  assert.deepEqual(header.notes, ['AppHeader it: dropped invalid optional icon']);
  assert.deepEqual(header.issues, []);
  assert.deepEqual(repaired(element('Text', {text: 'Hi', variant: 'title'})).it.props, {text: 'Hi'});

  // Only the faulty optional key goes, wherever it sits.
  const timeline = repaired(element('Timeline', {items: [{marker: '1', badge: '19:00', title: 'Doors', image: '', note: 'x'}]}));
  assert.deepEqual(timeline.it.props.items, [{marker: '1', badge: '19:00', title: 'Doors', note: 'x'}]);
  assert.deepEqual(timeline.issues, []);

  for (const broken of [element('Image', {src: 'party.png'}), element('Button', {label: 7}, {on: press('go')}), element('Timeline', {items: [{marker: '19:00', badge: '', title: 'Doors'}]}),
    element('ProgressBar', {value: 4})]) {
    const left = repaired(structuredClone(broken), {}, {go: {}});
    assert.deepEqual(left.notes, [], broken.type);
    assert.deepEqual(left.it, broken);
    assert.equal(left.issues.length, 1, broken.type);
  }
  // A bound optional prop keeps its binding even when the state it reads is wrong.
  const bound = repaired(element('Segmented', {options: [{id: 'a', label: 'A'}, {id: 'b', label: 'B'}], value: {$bindState: '/ui/choice'}}), {ui: {choice: 4}});
  assert.deepEqual(bound.notes, []);
  assert.equal(bound.issues.length, 1);
});

test('a Value that is too long for a Value is shown as Text', () => {
  const fixed = repaired(element('Value', {text: 'Not drawn yet, press the button', size: '2xl', tone: 'secondary'}));
  assert.deepEqual(fixed.it, element('Text', {text: 'Not drawn yet, press the button', variant: 'heading-2xl', tone: 'secondary'}));
  assert.deepEqual(fixed.notes, ['Value it: text is longer than a Value holds; shown as Text']);
  assert.deepEqual(fixed.issues, []);
  assert.equal(repaired(element('Value', {text: {$state: '/ui/winner'}}), {ui: {winner: 'Nobody has been drawn yet'}}).it.type, 'Text');
  assert.deepEqual(repaired(element('Value', {text: '23°'})).notes, []);
});

test('missing children and props are added', () => {
  const spec = {root: 'card', elements: {card: {type: 'Column', children: ['text']}, text: {type: 'Text', props: {text: 'Hi'}}}};
  assert.deepEqual(repairFeedSpec(spec), ['Column card: added props {}', 'Text text: added children []']);
  assert.deepEqual(validateFeedSpec(spec), []);
});

test('NumberInput is part of taku-feed-1', () => {
  const actions = {save: {}};
  const ok = props => repaired(element('NumberInput', props, {on: {change: {action: 'dispatch', params: {actionId: 'save', select: ['/ui/total']}}}}), {ui: {total: 12.5, empty: null, text: 'x'}}, actions);
  assert.deepEqual(ok({label: 'Total', value: {$bindState: '/ui/total'}}).issues, []);
  assert.deepEqual(ok({label: 'Total', value: {$bindState: '/ui/empty'}}).issues, []);
  assert.deepEqual(ok({label: 'Total', value: {$bindState: '/ui/unset'}}).issues, []);
  assert.deepEqual(ok({label: 'Total', value: 3}).issues, []);
  assert.deepEqual(ok({label: 'Total', value: null}).issues, []);
  assert.equal(ok({label: 'Total', value: {$bindState: '/ui/text'}}).issues.length, 1);
  assert.equal(ok({label: 'Total', value: '3'}).issues.length, 1);
  assert.equal(ok({value: 3}).issues.length, 1);
  assert.equal(validateFeedSpec({root: 'n', elements: {n: element('NumberInput', {label: 'Total', value: 1}, {on: press('save')})}}, {}, new Set(['save'])).length, 1);

  // The slip the drafts made: the binding beside the value instead of in it.
  for (const stray of [{$bindState: '/ui/total'}, {bindState: {$bindState: '/ui/total'}}, {bindState: '/ui/total'}]) {
    const fixed = repaired(element('NumberInput', {label: 'Total', value: null, ...stray}), {ui: {total: 0}});
    assert.deepEqual(fixed.it.props, {label: 'Total', value: {$bindState: '/ui/total'}});
    assert.deepEqual(fixed.notes, ['NumberInput it: bound value to /ui/total']);
    assert.deepEqual(fixed.issues, []);
  }
});

test('real answers validate against the realised state after repair', () => {
  const check = name => {
    const card = structuredClone(fixtures[name].card), state = realise(card.ui.state);
    const notes = repairFeedSpec(card.ui.spec, state, card.actions);
    return {notes, issues: validateFeedSpec(card.ui.spec, state, new Set(Object.keys(card.actions ?? {})))};
  };
  const finalised = Object.keys(fixtures).filter(name => name.startsWith('astra-'));
  const sound = finalised.filter(name => check(name).issues.length === 0);
  assert.ok(sound.length >= 8, `${sound.length} of ${finalised.length} finalised answers validate`);
  assert.equal(sound.length, finalised.length);
  // They use the behaviour vocabulary, so the unrealised state alone would not do.
  const local = finalised.filter(name => Object.values(fixtures[name].card.actions ?? {}).some(action => action.intent?.type === 'local'));
  assert.ok(local.length >= 6);
  const timer = fixtures['astra-focus-0'].card;
  assert.notDeepEqual(validateFeedSpec(timer.ui.spec, timer.ui.state, new Set(Object.keys(timer.actions))), []);

  // First drafts that only pass once repaired.
  for (const name of ['beh-bill-0', 'beh-bill-1', 'beh-budget-0', 'beh-lucky-0']) {
    const card = fixtures[name].card;
    assert.notDeepEqual(validateFeedSpec(card.ui.spec, realise(card.ui.state), new Set(Object.keys(card.actions ?? {}))), [], name);
    const {notes, issues} = check(name);
    assert.ok(notes.length > 0, name);
    assert.deepEqual(issues, [], name);
  }
  assert.deepEqual(check('beh-water-0').notes, ['Text title: text reads state through $template']);
  // What cannot be mended safely is still reported: a required marker that is too long, buttons with no action.
  assert.match(check('beh-agenda-1').issues[0].message, /marker/);
  assert.match(check('beh-drinks-0').issues[0].message, /unknown action/);
  assert.deepEqual(check('beh-seats-0').issues, [{element: 'checklist', message: 'ChecklistPreset has no change event'}]);
});

test('instructions carry the behaviour vocabulary and stay within the generation limit', () => {
  const card = cardInstructions(), finalize = finalizeInstructions();
  for (const phrase of ['DESIGN', 'heading-2xl', 'timer/running', 'LOCAL BEHAVIOUR', '{type:"local",do:[step,...]}', 'Prefer local over ask-taku', '{"set":"/ui/path","to":expr}', '{"timer":"/ui/path","run":"start"|"pause"|"reset"}',
    '"$add"', '"$sub"', '"$mul"', '"$div"', '"$mod"', '"$min"', '"$max"', '"$round"', '"$random"', '"$pick"', '"$at"', '"$length"', '"$if"', '"$eq"', '"$lt"', '"$gt"',
    'Division by zero is 0', '{"seconds":1500}', '{"until":"21:00"}', '/ui/timer/clock', '"H:MM:SS"', 'never in props', '{"$template":"${/ui/count}"}',
    'NumberInput {label:string, value:number|null}', '- NumberInput {', '{"$length":{"$state":"/ui/done"}}', 'type:"ask-taku"', 'type:"open-app"', 'type:"open-url"',
    '"Current card:"', '"Change requested:"', 'Keep element ids and state paths stable', 'never "events"']) {
    assert.ok(card.includes(phrase), phrase);
  }
  assert.equal(card.includes('FINALISING'), false);
  assert.ok(finalize.startsWith(card));
  assert.match(finalize.slice(card.length), /^\n\nFINALISING\. .*pressed twice and three seconds passed.*correct DESIGN violations.*/s);
  assert.ok(card.length < 60000 && finalize.length < 60000, `${card.length} ${finalize.length}`);
});

test('a model answer with a local action is repaired, then validated', async () => {
  const answer = {
    summary: 'Count the glasses of water',
    ui: {catalog: 'taku-feed-1', state: {ui: {count: 0}}, spec: {root: 'card', elements: {
      card: {type: 'Column', props: {gap: 12}, children: ['count', 'add']},
      count: {type: 'Value', props: {text: {$state: '/ui/count'}, color: 'blue'}},
      add: {type: 'Button', props: {label: 'One more', variant: 'primary', on: {press: {action: 'dispatch', params: {actionId: 'add'}}}}, children: []},
    }}},
    actions: {add: {label: 'One more', intent: {type: 'local', do: [{set: '/ui/count', to: {$add: [{$state: '/ui/count'}, 1]}}]}}},
  };
  assert.notDeepEqual(validateFeedSpec(answer.ui.spec, answer.ui.state, new Set(['add'])), []);
  let asked;
  const made = await prepareFeedGeneration({kind: 'prompt', prompt: 'A water counter'}, {id: 'agent-generated:1', createdAt: 1},
    async args => { asked = args; return {text: JSON.stringify(answer), model: 'some/model'}; });
  // A card published into the Feed is told nothing about local behaviour: that belongs to live cards.
  assert.ok(!asked.instructions.includes('LOCAL BEHAVIOUR') && !asked.instructions.includes('"local"'));
  assert.ok(cardInstructions().includes('LOCAL BEHAVIOUR') && cardInstructions().startsWith(asked.instructions.slice(0, 2000)));
  assert.equal(asked.catalogVersion, FEED_CATALOG);
  assert.equal(made.model, 'some/model');
  assert.deepEqual(made.card.actions, answer.actions);
  assert.deepEqual(made.card.ui.spec.elements, {
    card: {type: 'Column', props: {gap: 12}, children: ['count', 'add']},
    count: {type: 'Value', props: {text: {$template: '${/ui/count}'}}, children: []},
    add: {type: 'Button', props: {label: 'One more', variant: 'primary'}, children: [], on: {press: {action: 'dispatch', params: {actionId: 'add'}}}},
  });
  assert.deepEqual(validateFeedSpec(made.card.ui.spec, made.card.ui.state, new Set(['add'])), []);

  // What repair cannot mend still fails, and a card a caller supplies is judged exactly as written.
  const hopeless = structuredClone(answer);
  hopeless.actions = {};
  await assert.rejects(prepareFeedGeneration({kind: 'prompt', prompt: 'A water counter'}, {id: 'x', createdAt: 1}, async () => ({text: JSON.stringify(hopeless), model: 'm'})), {code: 'INVALID_SPEC'});
  const supplied = {schema: 'taku.feed-card/1', id: 'file', ...structuredClone(answer)};
  await assert.rejects(prepareFeedGeneration({kind: 'card', card: supplied}, {id: 'x', createdAt: 1}, async () => assert.fail('no model call')), {code: 'INVALID_SPEC'});
  assert.equal(supplied.ui.spec.elements.add.props.on !== undefined, true);
});

test('the contract export writes both instruction texts and the catalog id', t => {
  const directory = mkdtempSync(join(tmpdir(), 'taku-feed-contract-'));
  t.after(() => rmSync(directory, {recursive: true, force: true}));
  execFileSync(process.execPath, ['--no-warnings', fileURLToPath(new URL('../../scripts/export-feed-contract.ts', import.meta.url)), directory], {stdio: 'pipe'});
  assert.equal(readFileSync(join(directory, 'card-instructions.txt'), 'utf8'), cardInstructions());
  assert.equal(readFileSync(join(directory, 'finalize-instructions.txt'), 'utf8'), finalizeInstructions());
  assert.equal(readFileSync(join(directory, 'catalog.txt'), 'utf8'), FEED_CATALOG);
});

test('the card store shows native state and sends writes to native', () => {
  let native = {state: {ui: {count: 1, double: 2}}, revision: 1};
  const writes = [];
  const store = createCardStore({
    read: () => JSON.stringify(native),
    write: (path, valueJson) => {
      writes.push([path, valueJson]);
      if (path === '/ui/double') return false;
      const count = JSON.parse(valueJson);
      native = {state: {ui: {count, double: count * 2}}, revision: native.revision + 1};
      return true;
    },
    initial: () => ({ui: {count: 99}}),
  });
  let notified = 0;
  const unsubscribe = store.subscribe(() => notified++);
  assert.deepEqual(store.getSnapshot(), {ui: {count: 1, double: 2}});
  assert.equal(store.getSnapshot(), store.getSnapshot());

  store.set('/ui/count', 5);
  assert.deepEqual(writes, [['/ui/count', '5']]);
  assert.deepEqual(store.getSnapshot(), {ui: {count: 5, double: 10}});
  assert.equal(notified, 1);
  store.set('/ui/count', 5);
  assert.equal(writes.length, 1);

  // Native refuses a derived value: nothing changes here either.
  store.set('/ui/double', 7);
  assert.equal(store.get('/ui/double'), 10);
  assert.equal(notified, 1);

  // An action ran in native; the event makes the store re-read.
  native = {state: {ui: {count: 6, double: 12}}, revision: 9};
  assert.equal(store.get('/ui/count'), 5);
  store.refresh();
  assert.deepEqual(store.getSnapshot(), {ui: {count: 6, double: 12}});
  assert.equal(notified, 2);
  store.refresh();
  assert.equal(notified, 2);
  unsubscribe();
  store.update({'/ui/count': null});
  assert.deepEqual(writes.at(-1), ['/ui/count', 'null']);
  assert.equal(notified, 2);
});

test('a write native has taken but not shown yet is held until native reports', () => {
  let native = {state: {ui: {total: null}}, revision: 1};
  const store = createCardStore({read: () => JSON.stringify(native), write: () => true, initial: () => ({})});
  store.set('/ui/total', 12);
  assert.equal(store.get('/ui/total'), 12);
  native = {state: {ui: {total: 12, share: 3}}, revision: 2};
  store.refresh();
  assert.deepEqual(store.getSnapshot(), {ui: {total: 12, share: 3}});
  // Native is the authority: a value it changed its mind about is not kept.
  store.set('/ui/total', 40);
  native = {state: {ui: {total: 20, share: 5}}, revision: 3};
  store.refresh();
  assert.equal(store.get('/ui/total'), 20);
});

test('without native state the card store keeps the card state in memory', () => {
  let initial = {ui: {page: 0}};
  const store = createCardStore({read: () => null, write: () => null, initial: () => initial});
  let notified = 0;
  store.subscribe(() => notified++);
  assert.deepEqual(store.getSnapshot(), {ui: {page: 0}});
  store.set('/ui/page', 2);
  assert.equal(store.get('/ui/page'), 2);
  assert.equal(initial.ui.page, 0);
  assert.equal(notified, 1);
  store.refresh();
  assert.equal(store.get('/ui/page'), 2);
  // A republished card with new initial state starts from that state.
  initial = {ui: {page: 0, size: 'm'}};
  store.refresh();
  assert.deepEqual(store.getSnapshot(), {ui: {page: 0, size: 'm'}});
  // A broken native answer is no state, not a crash.
  const broken = createCardStore({read: () => '{', write: () => { throw new Error('gone'); }, initial: () => ({ui: {a: 1}})});
  assert.deepEqual(broken.getSnapshot(), {ui: {a: 1}});
  broken.set('/ui/a', 2);
  assert.equal(broken.get('/ui/a'), 1);
});
