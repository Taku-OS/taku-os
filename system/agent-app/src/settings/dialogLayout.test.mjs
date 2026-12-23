import test from 'node:test';
import assert from 'node:assert/strict';
import {keyboardTop} from '../model/sheetGeometry.ts';
import {dialogSpace, pinsDialogActions, revealOffset} from './dialogLayout.ts';

const insets = {insetTop: 24, insetBottom: 24, margin: 16, minHeight: 96};
const card = {title: 24, actions: 56, frame: 64, minBody: 96};

/** The card's edges in its host when its content is as tall as it may be. */
function tallest(hostHeight, space) {
  return {top: space.paddingTop, bottom: hostHeight - space.paddingBottom, height: space.maxHeight};
}

test('without a keyboard the card stays between the system bars', () => {
  const space = dialogSpace({hostHeight: 914, keyboardTop: null, ...insets});
  assert.deepEqual(space, {paddingTop: 40, paddingBottom: 40, maxHeight: 834});
  assert.equal(pinsDialogActions({maxHeight: space.maxHeight, ...card}), true);
});

test('with a tall keyboard the card ends above it, stays on screen and keeps its buttons in place', () => {
  const keyboard = 420;
  const space = dialogSpace({hostHeight: 914, keyboardTop: 914 - keyboard, ...insets});
  const edges = tallest(914, space);
  assert.equal(edges.bottom, 914 - keyboard - 16);
  assert.equal(edges.top, 40);
  assert.equal(edges.bottom - edges.top, edges.height);
  assert.equal(pinsDialogActions({maxHeight: space.maxHeight, ...card}), true);
});

test('the keyboard is taken off once, whichever of the host and the native geometry is resized first', () => {
  for (const [windowHeight, imeBottom] of [[914, 320], [411, 220]]) {
    const resized = windowHeight - imeBottom;
    const cardSpace = (hostHeight, rootHeight) => tallest(hostHeight, dialogSpace({hostHeight, ...insets,
      keyboardTop: keyboardTop({windowHeight, rootTop: 0, rootHeight, imeBottom, visible: true})}));
    const edgeToEdge = cardSpace(windowHeight, windowHeight);
    assert.equal(edgeToEdge.height, resized - 24 - 2 * 16);
    // The host is already shorter while the last native snapshot still has the full root under the keyboard.
    assert.deepEqual(cardSpace(resized, windowHeight), edgeToEdge);
    assert.deepEqual(cardSpace(windowHeight, resized), edgeToEdge);
    assert.deepEqual(cardSpace(resized, resized), edgeToEdge);
  }
});

test('the keyboard and the navigation bar under it do not add up', () => {
  const space = dialogSpace({hostHeight: 914, keyboardTop: 914 - 320, ...insets});
  assert.equal(space.paddingBottom, 320 + 16);
});

test('in landscape with the keyboard the whole card scrolls', () => {
  const space = dialogSpace({hostHeight: 411, keyboardTop: 411 - 220, ...insets});
  assert.equal(space.maxHeight, 135);
  assert.equal(pinsDialogActions({maxHeight: space.maxHeight, ...card}), false);
});

test('a title and buttons grown by large text give way to the content', () => {
  const space = dialogSpace({hostHeight: 640, keyboardTop: 640 - 300, ...insets});
  assert.equal(pinsDialogActions({maxHeight: space.maxHeight, ...card}), true);
  assert.equal(pinsDialogActions({maxHeight: space.maxHeight, ...card, title: 120}), false);
});

test('where nothing fits the card keeps a height to scroll in and stays in its host', () => {
  // The space above the card goes first: here it still ends above the keyboard.
  assert.deepEqual(dialogSpace({hostHeight: 411, keyboardTop: 120, ...insets}), {paddingTop: 8, paddingBottom: 307, maxHeight: 96});
  assert.deepEqual(dialogSpace({hostHeight: 300, keyboardTop: 0, ...insets}), {paddingTop: 0, paddingBottom: 204, maxHeight: 96});
  assert.deepEqual(dialogSpace({hostHeight: 80, keyboardTop: null, ...insets}), {paddingTop: 0, paddingBottom: 0, maxHeight: 80});
});

test('Add scene with forty model groups scrolls to its first and last row within the card', () => {
  const {maxHeight} = dialogSpace({hostHeight: 914, keyboardTop: 914 - 320, ...insets});
  const viewport = maxHeight - card.title - card.actions - card.frame;
  const content = 72 + 8 + 16 + 8 + 40 * 56;
  assert.ok(viewport >= card.minBody && viewport < content);
  const last = revealOffset({offset: 0, viewport, top: content - 56, height: 56, margin: 0, align: 'start'});
  assert.equal(last, content - viewport);
  assert.equal(revealOffset({offset: last, viewport, top: 0, height: 72, margin: 8, align: 'start'}), 0);
});

test('a visible field does not move; a hidden one moves just into view', () => {
  for (const align of ['start', 'end']) {
    const field = {viewport: 200, height: 48, margin: 8, align};
    assert.equal(revealOffset({...field, offset: 100, top: 150}), 100);
    assert.equal(revealOffset({...field, offset: 0, top: 300}), 300 + 48 + 8 - 200);
    assert.equal(revealOffset({...field, offset: 400, top: 300}), 300 - 8);
    assert.equal(revealOffset({...field, offset: 100, top: 0}), 0);
  }
});

test('a field taller than the viewport shows the end it is aligned to, from wherever it is scrolled', () => {
  // The input at 104–152 and an error of several lines at 160–272.
  const field = {viewport: 96, top: 104, height: 48 + 8 + 112, margin: 8};
  for (const offset of [0, 104, 150, 176, 300]) {
    assert.equal(revealOffset({...field, offset, align: 'end'}), 272 - 96);
    assert.equal(revealOffset({...field, offset, align: 'start'}), 104);
  }
});
