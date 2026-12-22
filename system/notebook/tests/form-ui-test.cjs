// Forms and choices: what the page renders and what it lets through to Notebook. No browser.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

const listeners = {};
const mutations = [];
const themes = [];
const root = {dataset: {}, style: {}};
const placeholder = {addEventListener() {}, classList: {add() {}, remove() {}}, dataset: {}, style: {}, hidden: true,
  querySelector: () => ({focus() {}}), focus() {}};
const context = vm.createContext({
  document: {documentElement: root, activeElement: null, querySelector: () => placeholder,
    addEventListener: (type, listener) => { listeners[type] = listener; }},
  window: {}, navigator: {language: 'en-US'}, console, setTimeout, clearTimeout,
  Notebook: {ready() {}, mutate: (method, data) => mutations.push([method, JSON.parse(data)]), setTheme: theme => themes.push(theme)},
  FormData: class {
    constructor(form) { this.values = form.values; }
    get(name) { return this.values[name] ?? null; }
    [Symbol.iterator]() { return Object.entries(this.values)[Symbol.iterator](); }
  },
});
vm.runInContext(fs.readFileSync('system/notebook/assets/library/library.js', 'utf8'), context);
const run = code => vm.runInContext(code, context);
run(`let shown = []; showSheet = (title, markup, kind) => shown.push({title, markup, kind});
  groupSavedItems([{id: 'inbox', name: 'Temporary'}, {id: 'food', name: 'Food <&> drink'}, {id: 'trips', name: 'Trips'}]);
  for (const entry of [{id: 'a', title: 'Ramen', listId: 'food'}, {id: 'b', title: 'Kyoto', listId: 'inbox', filingPending: true}]) entriesById.set(entry.id, entry);`);
const sheet = code => run(`shown = []; ${code}; shown.at(-1)`);
const values = markup => [...markup.matchAll(/<input type="radio" name="\w+" value="([^"]*)"( checked)?>/g)].map(([, value, on]) => value + (on ? '*' : ''));

// One self-drawn selection list everywhere; no system picker and no browser validation bubble.
let form = sheet(`moveEntries('a')`).markup;
assert.deepEqual(values(form), ['inbox', 'trips'], 'Moving one item leaves its own list out and preselects nothing');
assert(form.includes('role="radiogroup"') && form.includes('aria-required="true"') && form.includes('novalidate'));
assert.deepEqual(values(sheet(`moveEntries('b')`).markup), ['inbox', 'food', 'trips'], 'An item still being organized can go anywhere');
run(`selected = new Set(['a', 'b'])`);
form = sheet(`moveEntries('')`).markup;
assert.deepEqual(values(form), ['inbox', 'food', 'trips'], 'A batch can go to every list');
assert(form.includes('Food &lt;&amp;&gt; drink') && !form.includes('Food <&>'), 'List names are escaped');
run(`selected = null; page = {name: 'search', source: '', list: 'food', period: '7'}`);
form = sheet('filterSheet()').markup;
assert.deepEqual(values(form), ['', '1', '7*', '30', '*', '', 'inbox', 'food*', 'trips'], 'Filters show the active choice');
assert.equal((form.match(/<details class="picker" name="picker">/g) || []).length, 3, 'Filters open one picker at a time');
const removal = sheet(`deleteEntries('a')`);
assert(removal.kind === 'dialog' && removal.markup.includes('button destructive'), 'Deleting asks in the destructive dialog');
run(`settingsModel = {language: 'en', appearance: 'dark'}; page = {name: 'settings'}`);
assert.deepEqual(values(run('settingsContent()')), ['system', 'light', 'dark*'], 'Settings show the chosen appearance');
listeners.change({target: {name: 'theme', value: 'light', closest: () => null}});
assert.deepEqual(themes, ['light']);

// Submitting: an empty required field is named, marked and focused, and nothing reaches Notebook.
function mutationForm(method, values, name, missing) {
  const control = {attributes: {}, focused: 0, matches: selector => selector === 'input, textarea',
    setAttribute(key, value) { this.attributes[key] = value; }, focus() { this.focused++; }};
  const error = {textContent: ''};
  const field = {dataset: {field: name, missing}, querySelector: selector => selector === '.error' ? error : control};
  const submit = {disabled: false};
  const form = {dataset: {method}, values, elements: {}, busy: {}, matches: selector => selector === '#mutation-form',
    setAttribute(key, value) { this.busy[key] = value; }, removeAttribute(key) { delete this.busy[key]; },
    querySelectorAll: () => [field],
    querySelector: selector => selector === '[type="submit"]' ? submit : selector === `[data-field="${name}"]` ? field
      : selector.startsWith('[data-field') ? null : {textContent: ''}};
  return {form, control, error, submit, send: () => listeners.submit({target: form, preventDefault() {}})};
}
const list = mutationForm('createList', {name: '   ', rule: ''}, 'name', 'Enter a list name.');
list.send();
assert.equal(mutations.length, 0, 'An empty name is not sent');
assert.deepEqual([list.error.textContent, list.control.attributes['aria-invalid'], list.control.focused], ['Enter a list name.', 'true', 1]);
list.form.values.name = 'Ceramics';
list.send();
list.send();
assert.deepEqual(mutations, [['createList', {name: 'Ceramics', rule: ''}]], 'A second submit waits for the first');
assert(list.submit.disabled && list.form.busy['aria-busy'] === 'true');
placeholder.querySelector = () => list.form;
context.window.notebook.mutationResult('LIST_NAME_EXISTS');
assert.equal(list.error.textContent, 'A list already has that name. Choose a different name.', 'A rejected name is explained at the field');
assert(!list.submit.disabled && !('aria-busy' in list.form.busy), 'The form opens for another try');
const move = mutationForm('editEntry', {id: 'a'}, 'listId', 'Choose a list.');
move.send();
assert.equal(mutations.length, 1, 'Moving without a list is not sent');
assert.equal(move.error.textContent, 'Choose a list.');
run(`mutationForm('createList', input('List name', 'name', '', 100, 'Enter a list name.'), 'Create')`).match(/aria-describedby="name-error"[^>]* required/) || assert.fail('A field names its error');

context.window.notebook.theme('dark');
assert.equal(root.dataset.takuTheme, 'dark', 'Native names the appearance the tokens use');
context.window.notebook.theme('light');
assert.equal(root.dataset.takuTheme, 'light');
console.log('Notebook forms, choices and appearance: passed');
