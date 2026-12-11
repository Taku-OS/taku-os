const assert = require('node:assert/strict');
const {test} = require('node:test');
const {createRequire} = require('node:module');
const cssSelect = require('css-select');
const {Element} = require('domhandler');
// Exercise the parser actually resolved by react-native-svg's selector engine.
const cssWhat = createRequire(require.resolve('css-select'))('css-what');

test('SVG selector engine keeps class, child, attribute and negation matching', () => {
  const visible = new Element('rect', {'data-fill': 'red'});
  const hidden = new Element('rect', {'data-fill': 'red', class: 'hidden'});
  const circle = new Element('circle', {});
  const group = new Element('g', {class: 'icon'}, [visible, hidden, circle]);
  const svg = new Element('svg', {}, [group]);
  group.parent = svg;
  for (const child of group.children) child.parent = group;
  assert.deepEqual(cssSelect.selectAll('svg > g.icon rect[data-fill="red"]:not(.hidden)', [svg]), [visible]);
  assert.deepEqual(cssSelect.default('g.icon > circle', [svg]), [circle]);
});

test('CSS parser rejects raw rule delimiters and preserves escaped identifiers', () => {
  assert.throws(() => cssWhat.parse('.safe}body{color:red}'), /Unmatched selector/);
  const escaped = String.raw`.safe\}body\{color\:red\}`;
  const tree = cssWhat.parse(escaped);
  assert.equal(cssWhat.stringify(tree), escaped);
  assert.deepEqual(cssWhat.parse(cssWhat.stringify(tree)), tree);
});

test('deep selector parsing and serialization do not exhaust the call stack', () => {
  const selector = ':not('.repeat(10000) + 'rect' + ')'.repeat(10000);
  assert.equal(cssWhat.stringify(cssWhat.parse(selector)), selector);
});
