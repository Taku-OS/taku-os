import test from 'node:test';
import assert from 'node:assert/strict';
import {sheetSpace} from '../model/sheetGeometry.ts';
import {dialogSpace, pinsDialogActions, revealOffset} from './dialogLayout.ts';

const insets = {insetTop: 24, insetBottom: 24, margin: 16};
const card = {title: 24, actions: 56, frame: 64, minBody: 96};

/** The card's edges in its host when its content is as tall as it may be. */
function tallest(hostHeight, space) {
  return {top: space.paddingTop, bottom: hostHeight - space.paddingBottom, height: space.maxHeight};
}

test('without a keyboard the card stays between the system bars', () => {
  const space = dialogSpace({hostHeight: 914, keyboard: 0, ...insets});
  assert.deepEqual(space, {paddingTop: 40, paddingBottom: 40, maxHeight: 834});
  assert.equal(pinsDialogActions({maxHeight: space.maxHeight, ...card}), true);
});

test('with a tall keyboard the card ends above it, stays on screen and keeps its buttons in place', () => {
  const keyboard = 420;
  const space = dialogSpace({hostHeight: 914, keyboard, ...insets});
  const edges = tallest(914, space);
  assert.equal(edges.bottom, 914 - keyboard - 16);
  assert.equal(edges.top, 40);
  assert.equal(edges.bottom - edges.top, edges.height);
  assert.equal(pinsDialogActions({maxHeight: space.maxHeight, ...card}), true);
});

test('the keyboard is taken off once, whether or not Android resized the host for it', () => {
  const windowHeight = 914, imeBottom = 320;
  const cardSpace = rootHeight => {
    const covered = sheetSpace({windowHeight, rootTop: 0, rootHeight, imeBottom, visible: true}, windowHeight, 0).bottom;
    return tallest(rootHeight, dialogSpace({hostHeight: rootHeight, keyboard: covered, ...insets, insetBottom: 0}));
  };
  const edgeToEdge = cardSpace(windowHeight);
  const resized = cardSpace(windowHeight - imeBottom);
  assert.deepEqual(edgeToEdge, resized);
  assert.equal(edgeToEdge.height, windowHeight - imeBottom - 24 - 2 * 16);
});

test('the keyboard and the navigation bar under it do not add up', () => {
  const space = dialogSpace({hostHeight: 914, keyboard: 320, ...insets});
  assert.equal(space.paddingBottom, 320 + 16);
});

test('in landscape with the keyboard the whole card scrolls', () => {
  const space = dialogSpace({hostHeight: 411, keyboard: 220, ...insets});
  assert.equal(space.maxHeight, 135);
  assert.equal(pinsDialogActions({maxHeight: space.maxHeight, ...card}), false);
});

test('a title and buttons grown by large text give way to the content', () => {
  const space = dialogSpace({hostHeight: 640, keyboard: 300, ...insets});
  assert.equal(pinsDialogActions({maxHeight: space.maxHeight, ...card}), true);
  assert.equal(pinsDialogActions({maxHeight: space.maxHeight, ...card, title: 120}), false);
});

test('a keyboard as tall as the host leaves no negative height', () => {
  assert.equal(dialogSpace({hostHeight: 300, keyboard: 300, ...insets}).maxHeight, 0);
});

test('Add scene with forty model groups scrolls to its first and last row within the card', () => {
  const {maxHeight} = dialogSpace({hostHeight: 914, keyboard: 320, ...insets});
  const viewport = maxHeight - card.title - card.actions - card.frame;
  const content = 72 + 8 + 16 + 8 + 40 * 56;
  assert.ok(viewport >= card.minBody && viewport < content);
  const last = revealOffset({offset: 0, viewport, top: content - 56, height: 56, margin: 0});
  assert.equal(last, content - viewport);
  assert.equal(revealOffset({offset: last, viewport, top: 0, height: 72, margin: 8}), 0);
});

test('a visible field does not move; a hidden one moves just into view', () => {
  const field = {viewport: 200, height: 48, margin: 8};
  assert.equal(revealOffset({...field, offset: 100, top: 150}), 100);
  assert.equal(revealOffset({...field, offset: 0, top: 300}), 300 + 48 + 8 - 200);
  assert.equal(revealOffset({...field, offset: 400, top: 300}), 300 - 8);
  assert.equal(revealOffset({...field, offset: 100, top: 0}), 0);
});

test('a field taller than the viewport shows its end', () => {
  assert.equal(revealOffset({offset: 0, viewport: 64, top: 40, height: 96, margin: 8}), 40 + 96 - 64);
  assert.equal(revealOffset({offset: 300, viewport: 64, top: 40, height: 96, margin: 8}), 40 + 96 - 64);
});
