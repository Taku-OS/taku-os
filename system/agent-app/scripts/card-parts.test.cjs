const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const parts = path.join(__dirname, '../modules/taku-home/android/src/main/assets/parts');
/** A module with the page of one card. */
const load = (name, page) => new Function('document', fs.readFileSync(path.join(parts, name + '.js'), 'utf8') + '\nreturn ' + name)(page.document);

/** The bridge and the few elements the modules touch, by id or name. */
function card(initial, ids = [], names = []) {
  const values = {...initial}, handlers = {}, watchers = [], due = [], scheduled = {}, sources = {};
  let version = 0;
  const element = more => ({textContent: '', hidden: false, disabled: false, addEventListener() {}, ...more});
  const byId = Object.fromEntries(ids.map(id => [id, element()]));
  const byName = Object.fromEntries(names.map(name => { const li = element(); return [name, element({name, li, type: /^check_(?!new|add|clear)|_done$/.test(name) ? 'checkbox' : 'text', closest: () => li})]; }));
  const document = {getElementById: id => byId[id], querySelector: q => byName[q.slice(6, -1)] ?? null};
  const taku = {
    state: {
      get: async () => ({values: structuredClone(values), version}),
      set: async (next, base) => { assert.equal(base, version, 'a write names the version it read'); Object.assign(values, next); version++; },
      watch: fn => watchers.push(fn),
    },
    actions: {on: (name, fn) => { handlers[name] = fn; }, invoke: name => handlers[name]()},
    time: {onDue: fn => due.push(fn), schedule: async (key, at) => { scheduled[key] = at; }, cancel: async key => { delete scheduled[key]; }},
    data: {watch: async (name, fn) => { sources[name] = fn; }},
  };
  return {document, taku, values, handlers, byId, byName, scheduled, sources, type(next) { Object.assign(values, next); version++; watchers.forEach(fn => fn({values: {...values}, version})); }, fire: key => Promise.all(due.map(fn => fn({key})))};
}

test('a count adds what its button says, never goes below zero and starts again', async () => {
  const c = card({a: 0, b: 2}, ['x', 'y']);
  await load('tally', c)(c.taku, {counts: [{key: 'a', at: 'x'}, {key: 'b', at: 'y'}], buttons: {up: {a: 5}, down: {a: -19}, reset: {a: null, b: null}}});
  await c.handlers.up(); await c.handlers.up();
  assert.equal(c.byId.x.textContent, 10);
  await c.handlers.down();
  assert.deepEqual(c.values, {a: 0, b: 2});
  await c.handlers.reset();
  assert.equal(c.byId.y.textContent, 0);
});

test('a countdown survives a reload, a pause, more time and its end', async t => {
  t.mock.timers.enable({apis: ['Date', 'setInterval'], now: 1_000_000});
  const names = ['timer_start', 'timer_pause', 'timer_reset', 'timer_more'], ids = ['timer-clock', 'timer-note'], config = {seconds: 60, more: 30};
  const c = card({timer_used: 0, timer_since: 0, timer_more: 0}, ids, names), clock = c.byId['timer-clock'];
  await load('timer', c)(c.taku, config);
  assert.equal(clock.textContent, '01:00');
  await c.handlers.timer_start();
  assert.equal(c.scheduled.timer, 1_060_000);
  t.mock.timers.tick(20_000);
  assert.equal(clock.textContent, '00:40');
  const again = card(c.values, ids, names);
  await load('timer', again)(again.taku, config);
  assert.equal(again.byId['timer-clock'].textContent, '00:40', 'a page that opens later shows the same time');
  assert.equal(again.byName.timer_start.hidden, true);
  await again.handlers.timer_pause();
  t.mock.timers.tick(50_000);
  assert.equal(again.byId['timer-clock'].textContent, '00:40', 'a pause does not run');
  await again.handlers.timer_more();
  await again.handlers.timer_start();
  t.mock.timers.tick(70_000);
  await again.fire('timer');
  assert.equal(again.byId['timer-clock'].textContent, '00:00');
  assert.equal(again.byId['timer-note'].textContent, '时间到');
  assert.equal(again.byName.timer_start.disabled, true);
  await again.handlers.timer_more();
  assert.equal(again.byId['timer-clock'].textContent, '00:30');
  await again.handlers.timer_reset();
  assert.equal(again.byId['timer-clock'].textContent, '01:00');
});

test('a stopwatch counts up', async t => {
  t.mock.timers.enable({apis: ['Date', 'setInterval'], now: 5_000});
  const c = card({timer_used: 0, timer_since: 0, timer_more: 0}, ['timer-clock'], ['timer_start', 'timer_pause', 'timer_reset']);
  await load('timer', c)(c.taku, {seconds: 0, more: 0});
  await c.handlers.timer_start();
  t.mock.timers.tick(3_661_000);
  assert.equal(c.byId['timer-clock'].textContent, '1:01:01');
  assert.deepEqual(c.scheduled, {}, 'nothing comes due');
});

test('a checklist counts, takes new items and lets finished ones go', async () => {
  const own = {own0: '', own0_done: false, own1: '', own1_done: false};
  const c = card({check_a: false, check_a_gone: false, ...own, check_new: ''}, ['check-count'], ['check_a', 'own0', 'own0_done', 'own1', 'own1_done', 'check_new', 'check_add', 'check_clear']);
  await load('checklist', c)(c.taku, {given: ['check_a'], room: 2});
  assert.equal(c.byId['check-count'].textContent, '0 / 1');
  await c.handlers.check_add();
  assert.equal(c.values.own0, '', 'nothing typed, nothing added');
  c.type({check_new: ' 牛奶 '});
  await c.handlers.check_add();
  assert.equal(c.values.own0, '牛奶');
  assert.equal(c.byName.check_new.value, '');
  assert.equal(c.byName.own0.li.hidden, false);
  c.type({check_new: '面包'});
  await c.handlers.check_add();
  assert.equal(c.byName.check_add.disabled, true, 'no room left');
  c.type({check_a: true, own0_done: true});
  assert.equal(c.byId['check-count'].textContent, '2 / 3');
  await c.handlers.check_clear();
  assert.equal(c.byId['check-count'].textContent, '0 / 1');
  assert.equal(c.byName.check_a.li.hidden, true);
});

test('a calculation waits for every number and follows readings and counts', async () => {
  const c = card({price: '', tally0: 3}, ['r']);
  await load('calculation', c)(c.taku, {inputs: [{id: 'p', key: 'price'}, {id: 'n', key: 'tally0'}, {id: 'free', source: 'disk', path: '/free', per: 1000}],
    results: [{at: 'r', expr: 'round(p * n − 1, 1) + free > 10 ? min(p*n, 100) : 0'}]});
  assert.equal(c.byId.r.textContent, '–');
  c.type({price: '12.5'});
  assert.equal(c.byId.r.textContent, '–');
  c.sources.disk({value: {free: 2000}});
  assert.equal(c.byId.r.textContent, '37.5');
  c.sources.disk({value: null});
  assert.equal(c.byId.r.textContent, '–', 'no result from a reading that is gone');
  for (const expr of ['p +', 'p.constructor', 'alert(1)', 'q', '(p'])
    await assert.rejects(load('calculation', c)(c.taku, {inputs: [{id: 'p', key: 'price'}], results: [{at: 'r', expr}]}), /算式/, expr);
});
