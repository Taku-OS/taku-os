// SPDX-License-Identifier: Apache-2.0
// Runs Surf's generated Vault fill script against a minimal fake DOM and checks what it leaves
// behind: secret controls get autocomplete=off and are emptied on pagehide.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import vm from 'node:vm';

const source = readFileSync(process.argv[2], 'utf8');

class FakeElement {
  constructor(tag, attrs) {
    this.tagName = tag;
    this.attrs = {...attrs};
    this.type = attrs.type || 'text';
    this.id = attrs.id || '';
    this.disabled = false;
    this.readOnly = false;
    this.isContentEditable = false;
    this.form = null;
    this.style = {};
    this._value = '';
  }
  getAttribute(name) { return name in this.attrs ? this.attrs[name] : null; }
  setAttribute(name, value) { this.attrs[name] = String(value); }
  hasAttribute(name) { return name in this.attrs; }
  getBoundingClientRect() { return {left: 10, top: 20, width: 200, height: 40}; }
  closest() { return null; }
  focus() {}
  dispatchEvent() { return true; }
}
class HTMLInputElement extends FakeElement {}
class HTMLTextAreaElement extends FakeElement {}
class HTMLSelectElement extends FakeElement {}
for (const type of [HTMLInputElement, HTMLTextAreaElement, HTMLSelectElement]) {
  Object.defineProperty(type.prototype, 'value', {
    get() { return this._value; },
    set(value) { this._value = String(value); },
    configurable: true,
  });
}

const number = new HTMLInputElement('INPUT', {name: 'cardnumber', autocomplete: 'cc-number', id: 'n'});
const cvv = new HTMLInputElement('INPUT', {name: 'cvc', autocomplete: 'cc-csc', id: 'c'});
const holder = new HTMLInputElement('INPUT', {name: 'cardholder', autocomplete: 'cc-name', id: 'h'});
const controls = [number, cvv, holder];
const listeners = {};
const sandbox = {
  location: {origin: 'https://shop.example', href: 'https://shop.example/checkout'},
  devicePixelRatio: 2,
  HTMLInputElement, HTMLTextAreaElement, HTMLSelectElement,
  Event: class { constructor(type, init) { this.type = type; Object.assign(this, init); } },
  CSS: {escape: value => value},
  getComputedStyle: () => ({visibility: 'visible', display: 'block'}),
  document: {
    querySelectorAll: () => controls,
    querySelector: () => null,
  },
  addEventListener(type, listener) { (listeners[type] ||= []).push(listener); },
};
sandbox.window = sandbox;
sandbox.top = sandbox;
vm.createContext(sandbox);
const result = vm.runInContext(source, sandbox);

assert.equal(result.status, 'ok');
assert.deepEqual([...result.filledFields].sort(), ['cvv', 'holder', 'number']);
assert.equal(number.value, '4242424242424242');
assert.equal(cvv.value, '737');
assert.equal(number.getAttribute('autocomplete'), 'off', 'a filled card number stays out of saved form state');
assert.equal(cvv.getAttribute('autocomplete'), 'off', 'a filled CVV stays out of saved form state');
assert.equal(holder.getAttribute('autocomplete'), 'cc-name', 'non-secret fields keep their hints');
assert.equal((listeners.pagehide || []).length, 1, 'the fill script empties secrets when the page is left');

for (const listener of listeners.pagehide) listener({type: 'pagehide', persisted: true});
assert.equal(number.value, '', 'the card number is gone from a page kept in the back/forward cache');
assert.equal(cvv.value, '', 'the CVV is gone from a page kept in the back/forward cache');
assert.equal(holder.value, 'Ada Lovelace', 'non-secret fields are left alone');
console.log('Surf Vault fill script: autocomplete=off and pagehide clearing hold');
