import test from 'node:test';
import assert from 'node:assert/strict';
import {keyboardTop, sheetSpace} from './sheetGeometry.ts';
const full = {windowHeight: 900, rootTop: 0, rootHeight: 900, imeBottom: 0, visible: false};

test('edge-to-edge half sheet clears IME in the same geometry update', () => {
  const {available, bottom} = sheetSpace({...full, imeBottom: 350, visible: true}, 900, 24);
  assert.equal(bottom, 350);
  assert.equal(available * .55, 289.3);
  assert.equal(900 - bottom, 550);
});
test('Android already resized the root: do not avoid the same keyboard twice', () => {
  assert.deepEqual(sheetSpace({...full, rootHeight: 550, imeBottom: 350, visible: true}, 900, 24), {bottom: 0, available: 526});
});
test('a delayed JS onLayout cannot mix an old height into a new native snapshot', () => {
  const native = {...full, rootHeight: 550, imeBottom: 350, visible: true};
  assert.deepEqual(sheetSpace(native, 900, 24), sheetSpace(native, 550, 24));
  assert.deepEqual(sheetSpace(full, 550, 24), {bottom: 0, available: 876});
});
test('window-relative root origin and partially resized roots calculate only actual overlap', () => {
  assert.deepEqual(sheetSpace({...full, rootTop: 24, rootHeight: 700, imeBottom: 350, visible: true}, 900, 0), {bottom: 174, available: 526});
});
test('the keyboard starts at the same place whether or not the root is resized; hidden or floating, nowhere', () => {
  const open = {...full, imeBottom: 350, visible: true};
  assert.equal(keyboardTop(open), 550);
  assert.equal(keyboardTop({...open, rootHeight: 550}), 550);
  assert.equal(keyboardTop({...open, rootTop: 24, rootHeight: 876}), 526);
  for (const none of [null, full, {...full, visible: true}, {...open, rootHeight: NaN}]) assert.equal(keyboardTop(none), null);
});
test('floating keyboards and malformed initial geometry do not invent bottom occlusion', () => {
  assert.deepEqual(sheetSpace({...full, visible: true}, 900, 24), {bottom: 0, available: 876});
  assert.deepEqual(sheetSpace({...full, rootHeight: NaN}, 900, 24), {bottom: 0, available: 876});
});
