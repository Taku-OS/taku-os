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
  const element = more => ({textContent: '', style: {}, hidden: false, disabled: false, addEventListener() {}, ...more});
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
  assert.equal(c.byId.x.textContent, '10');
  await c.handlers.down();
  assert.deepEqual(c.values, {a: 0, b: 2});
  await c.handlers.reset();
  assert.equal(c.byId.y.textContent, '0');
});

test('a countdown survives a reload, a pause, more time and its end', async t => {
  t.mock.timers.enable({apis: ['Date', 'setInterval'], now: 1_000_000});
  const names = ['timer_start', 'timer_pause', 'timer_reset', 'timer_more'], ids = ['timer-clock', 'timer-note'], config = {seconds: 60, more: 30};
  const c = card({timer_used: 0, timer_since: 0, timer_more: 0, timer_length: 60}, ids, names), clock = c.byId['timer-clock'];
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

test('a length can be changed before the start, and time taken away later', async t => {
  t.mock.timers.enable({apis: ['Date', 'setInterval'], now: 1_000_000});
  const names = ['timer_start', 'timer_pause', 'timer_reset', 'timer_more', 'timer_less'], ids = ['timer-clock', 'timer-note'];
  const c = card({timer_used: 0, timer_since: 0, timer_more: 0, timer_length: 120}, ids, names), clock = c.byId['timer-clock'];
  await load('timer', c)(c.taku, {seconds: 120, more: 60, less: 60, note: '常用 2 分钟，可调'});
  assert.equal(c.byId['timer-note'].textContent, '常用 2 分钟，可调');
  await c.handlers.timer_more();
  assert.equal(clock.textContent, '03:00');
  assert.equal(c.byId['timer-note'].textContent, '', 'a changed length is no assumption');
  await c.handlers.timer_start();
  t.mock.timers.tick(30_000);
  await c.handlers.timer_less();
  assert.equal(clock.textContent, '01:30');
  await c.handlers.timer_less();
  assert.equal(clock.textContent, '00:30');
  assert.equal(c.byName.timer_less.disabled, true);
  await c.handlers.timer_less();
  assert.equal(clock.textContent, '00:30', 'it does not go below zero');
  await c.handlers.timer_reset();
  assert.equal(clock.textContent, '03:00', 'the chosen length stays');
});

test('time added by the build before this one keeps its meaning after an edit', async () => {
  const c = card({timer_used: 0, timer_since: 0, timer_more: 300_000, timer_length: 1500}, ['timer-clock', 'timer-note'], ['timer_start', 'timer_pause', 'timer_reset', 'timer_more', 'timer_less']);
  await load('timer', c)(c.taku, {seconds: 1500, more: 300, less: 300, note: ''});
  assert.equal(c.byId['timer-clock'].textContent, '30:00');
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

test('a count of fractions stays exact and a long one is written whole', async () => {
  const c = card({a: 0}, ['x']);
  await load('tally', c)(c.taku, {counts: [{key: 'a', at: 'x'}], buttons: {up: {a: 0.1}, lots: {a: 1234567}}});
  for (let i = 0; i < 3; i++) await c.handlers.up();
  assert.equal(c.byId.x.textContent, '0.3');
  assert.equal(c.byId.x.style.zoom, 1);
  await c.handlers.lots();
  assert.equal(c.byId.x.textContent, '1234567.3');
  assert.ok(c.byId.x.style.zoom < 1);
});

test('a calculation waits for every number and follows readings and counts', async () => {
  const c = card({price: '', tally0: 3}, ['r']);
  const run = new Function('document', fs.readFileSync(path.join(parts, 'calculation.js'), 'utf8') + `
return taku => calculation(taku,{inputs:[{id:'p',key:'price'},{id:'n',key:'tally0'},{id:'free',source:'disk',path:'/free',per:1000}],
  results:[{at:'r',value:({p,n,free}) => round(p * n - 1, 1) + free > 10 ? min(p*n, 100) : 0}]})`)(c.document);
  await run(c.taku);
  assert.equal(c.byId.r.textContent, '–');
  c.type({price: '12.5'});
  assert.equal(c.byId.r.textContent, '–');
  c.sources.disk({value: {free: 2000}});
  assert.equal(c.byId.r.textContent, '37.5');
  c.sources.disk({value: null});
  assert.equal(c.byId.r.textContent, '–', 'no result from a reading that is gone');
});

test('an assumption says so until another number takes its place', async () => {
  const c = card({c: '25'}, ['r', 'note']);
  const run = new Function('document', fs.readFileSync(path.join(parts, 'calculation.js'), 'utf8') + `
return taku => calculation(taku,{inputs:[{id:'c',key:'c',assumed:'note',as:'25'}],results:[{at:'r',value:({c}) => celsius(fahrenheit(c)) + fahrenheit(c)}]})`)(c.document);
  await run(c.taku);
  assert.deepEqual([c.byId.r.textContent, c.byId.note.hidden], ['102', false]);
  c.type({c: '100'});
  assert.deepEqual([c.byId.r.textContent, c.byId.note.hidden], ['312', true]);
});

test('a reading takes the words of its codes and the place it is really about', () => {
  const part = () => ({textContent: '', style: {}}), b = part(), small = part(), about = {textContent: '东京'};
  const el = {querySelector: q => q === 'b' ? b : small};
  const show = load('readings', {document: {getElementById: id => id === 'about' ? about : el}});
  const items = [{source: 'w', id: 'about', about: '/place', said: '东京'}, {source: 'w', id: 'c', look: 'value', display: {path: '/condition', codes: [{const: 'Rain', title: '雨'}, {type: 'string'}]}}];
  show({w: {status: 'pending', value: null}}, items);
  assert.deepEqual([about.textContent, b.textContent], ['东京', '–']);
  show({w: {status: 'ok', value: {place: '东京 · 日本', condition: 'Rain'}}}, items);
  assert.deepEqual([about.textContent, b.textContent], ['东京 · 日本', '雨']);
  show({w: {status: 'ok', value: {place: '东京 · 日本', condition: 'Weather code 7'}}}, items);
  assert.equal(b.textContent, 'Weather code 7');
  show({w: {status: 'denied', value: null}}, items);
  assert.equal(about.textContent, '东京', 'nothing of a reading stays when it is gone');
});
