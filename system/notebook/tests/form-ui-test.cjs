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

// With many lists the body scrolls; whatever explains a refused move stays outside it.
run(`groupSavedItems([{id: 'inbox', name: 'Temporary'}, ...Array.from({length: 40}, (_, i) => ({id: 'list-' + i, name: 'List ' + i}))])`);
form = sheet(`moveEntries('b')`).markup;
assert.equal(values(form).length, 41);
const css = fs.readFileSync('system/notebook/assets/library/library.css', 'utf8');
const scrollers = [...css.matchAll(/^\.([\w-]+) \{[^}]*overflow: auto/gm)].map(([, name]) => name);
assert(scrollers.includes('sheet-body'), 'The sheet body is what scrolls');
const scrollsAway = target => {
  const open = [];
  for (const [tag, close, name, attributes] of form.slice(0, form.indexOf(target)).matchAll(/<(\/?)(\w+)([^>]*)>/g)) {
    if (close) assert.equal(open.pop().name, name, `${tag} closes its element`);
    else if (name !== 'input') open.push({name, classes: attributes.match(/class="([^"]*)"/)?.[1].split(' ') || []});
  }
  return open.some(({classes}) => classes.some(name => scrollers.includes(name)));
};
const described = form.match(/role="radiogroup"[^>]*aria-describedby="([^"]+)"/)[1];
assert.equal(form.split(`id="${described}"`).length, 2, 'The list names one existing error');
assert(scrollsAway('value="list-39"') && !scrollsAway(`<p id="${described}"`) && !scrollsAway('<button type="submit"'),
  'The lists scroll; their error and the Move button do not');

// Where the screen, the system bars and the keyboard leave less than the fixed parts and one field need, the card scrolls as a whole.
assert.match(css, /^#sheet \{ container: sheet \/ size; [^}]*inset: 0 0 var\(--keyboard-inset, 0px\)/m, 'The measured space ends at the keyboard');
const short = css.match(/^@container sheet \(max-height: (\d+)px\) \{\n([\s\S]*?)\n\}/m);
assert(Number(short[1]) >= 184 + 95, 'The body keeps room for a field and its error until the card takes over');
assert.match(short[2], /^ {2}\.overlay-card \{ overflow: auto;/m);
assert.match(short[2], /^ {2}\.overlay-card > form, \.sheet-body \{ flex: none; overflow: visible; \}/m);
const revealed = [];
context.document.activeElement = {closest: selector => selector === '#sheet .field' && {scrollIntoView: options => revealed.push(options.block)}};
root.style.setProperty = () => {};
context.window.notebook.insets({top: 24, bottom: 24, left: 0, right: 0, keyboard: 741});
assert.deepEqual(revealed, ['nearest'], 'The focused field stays in view when the keyboard opens');
context.document.activeElement = null;

// A list name can be 100 characters: the button on the item page shortens what it shows, not what it is called.
const longName = '收藏'.repeat(50);
run(`entriesById.set('long', {id: 'long', title: 'Vase', category: '${longName}', listId: 'trips', hasImage: false, savedAt: 0}); page = {name: 'detail', value: 'long'}`);
assert.match(run('detail()'), new RegExp(`<button type="button" class="button compact" data-action="folder"[^>]*><svg class="icon"[^>]*>.*?</svg><span>${longName}</span></button>`));
assert.match(css, /^\.page-title \.button \{ max-width: 100%;/m);
assert.match(css, /^\.page-title \.button > span \{ min-width: 0; overflow: hidden; text-overflow: ellipsis; \}/m);

// Submitting: an empty required field is named, marked and focused, and nothing reaches Notebook.
function mutationForm(method, values, name, missing, describedBy = `${name}-error`) {
  const control = {attributes: {'aria-describedby': describedBy}, focused: 0, matches: selector => selector === 'input, textarea',
    getAttribute(key) { return this.attributes[key]; }, setAttribute(key, value) { this.attributes[key] = value; }, focus() { this.focused++; }};
  const error = {textContent: '', revealed: [], scrollIntoView() { this.revealed.push(this.textContent); }};
  const field = {dataset: {field: name, missing}};
  const formError = {textContent: '', revealed: [], scrollIntoView() { this.revealed.push(this.textContent); }};
  const submit = {disabled: false};
  const form = {dataset: {method}, values, elements: {}, busy: {}, matches: selector => selector === '#mutation-form',
    setAttribute(key, value) { this.busy[key] = value; }, removeAttribute(key) { delete this.busy[key]; },
    querySelectorAll: () => [field],
    querySelector: selector => ({'[type="submit"]': submit, '#form-error': formError, [`#${describedBy}`]: error,
      [`[data-field="${name}"]`]: field, [`[data-field="${name}"] [aria-describedby]`]: control})[selector] ?? null};
  return {form, control, error, formError, submit, send: () => listeners.submit({target: form, preventDefault() {}})};
}
const list = mutationForm('createList', {name: '   ', rule: ''}, 'name', 'Enter a list name.');
list.send();
assert.equal(mutations.length, 0, 'An empty name is not sent');
assert.deepEqual([list.error.textContent, list.control.attributes['aria-invalid'], list.control.focused], ['Enter a list name.', 'true', 1]);
assert.deepEqual(list.error.revealed, ['Enter a list name.'], 'The error is scrolled to once it has its text');
list.form.values.name = 'Ceramics';
list.send();
list.send();
assert.deepEqual(mutations, [['createList', {name: 'Ceramics', rule: ''}]], 'A second submit waits for the first');
assert(list.submit.disabled && list.form.busy['aria-busy'] === 'true');
placeholder.querySelector = () => list.form;
context.window.notebook.mutationResult('LIST_NAME_EXISTS');
assert.equal(list.error.textContent, 'A list already has that name. Choose a different name.', 'A rejected name is explained at the field');
assert(!list.submit.disabled && !('aria-busy' in list.form.busy), 'The form opens for another try');
list.send();
context.window.notebook.mutationResult('UNKNOWN');
assert.deepEqual(list.formError.revealed, ['Couldn’t save this change. Try again.'], 'An error of the whole form is scrolled to');
mutations.pop();
const move = mutationForm('editEntry', {id: 'a'}, 'listId', 'Choose a list.', described);
move.send();
assert.equal(mutations.length, 1, 'Moving without a list is not sent');
assert.deepEqual([move.error.textContent, move.control.attributes['aria-invalid'], move.control.focused], ['Choose a list.', 'true', 1]);
move.form.values.listId = 'trips';
move.send();
assert.deepEqual(mutations.at(-1), ['editEntry', {id: 'a', listId: 'trips'}]);
assert.equal(move.error.textContent, '', 'A sent move no longer shows the refusal');
run(`mutationForm('createList', input('List name', 'name', '', 100, 'Enter a list name.'), 'Create')`).match(/aria-describedby="name-error"[^>]* required/) || assert.fail('A field names its error');

context.window.notebook.theme('dark');
assert.equal(root.dataset.takuTheme, 'dark', 'Native names the appearance the tokens use');
context.window.notebook.theme('light');
assert.equal(root.dataset.takuTheme, 'light');
console.log('Notebook forms, choices and appearance: passed');
