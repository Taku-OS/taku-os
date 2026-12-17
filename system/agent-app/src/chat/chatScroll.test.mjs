import test from 'node:test';
import assert from 'node:assert/strict';
import {
  createChatScrollState,
  createScrollIntent,
  distanceFromBottom,
  nextScrollIntent,
  findPinnedTurn,
  findSentUser,
  knownUsers,
  pinnedRoomHeight,
  reduceChatScroll,
  SCROLL_LEAVE_DISTANCE,
  SCROLL_REJOIN_DISTANCE,
} from './chatScroll.ts';
import {FOLDED, reduceDetailsFold} from './detailsFold.ts';

test('non-user scroll never breaks following mode, while user drag past leave threshold enters browsing', () => {
  let state = createChatScrollState();
  // Streaming / layout spike without a finger on screen keeps following.
  let step = reduceChatScroll(state, {type: 'scrolled', distance: 180, byUser: false, spacerActive: false});
  state = step.state;
  assert.equal(state.mode, 'following');
  assert.equal(step.effect, 'none');

  // Small user nudge within leave threshold keeps following.
  step = reduceChatScroll(state, {type: 'scrolled', distance: SCROLL_LEAVE_DISTANCE - 1, byUser: true, spacerActive: false});
  state = step.state;
  assert.equal(state.mode, 'following');

  // Deliberate user drag above leave threshold switches to browsing and shows scroll-to-bottom.
  step = reduceChatScroll(state, {type: 'scrolled', distance: SCROLL_LEAVE_DISTANCE + 1, byUser: true, spacerActive: false});
  state = step.state;
  assert.equal(state.mode, 'browsing');
  assert.equal(state.showToBottom, true);

  // Returning within rejoin threshold by hand rejoins following.
  step = reduceChatScroll(state, {type: 'scrolled', distance: SCROLL_REJOIN_DISTANCE, byUser: true, spacerActive: false});
  state = step.state;
  assert.equal(state.mode, 'following');
  assert.equal(state.showToBottom, false);
});

test('send pins user message to top, settles smoothly, then stays put when reply overflows one screen', () => {
  let state = createChatScrollState();
  let step = reduceChatScroll(state, {type: 'sent'});
  state = step.state;
  assert.equal(state.mode, 'pinned');
  assert.equal(state.pendingSend, true);

  step = reduceChatScroll(state, {type: 'anchorBound', userId: 'optimistic/r1/user', turnId: 't1'});
  state = step.state;
  assert.equal(state.mode, 'pinned');
  assert.equal(state.pendingSend, false);
  assert.deepEqual(state.anchor, {userId: 'optimistic/r1/user', turnId: 't1'});
  assert.equal(step.effect, 'toPinAnimated');

  // During initial settle window (IME dismissing), content resize keeps aligning smoothly.
  step = reduceChatScroll(state, {type: 'contentResized', withinPinSettle: true, distance: 120});
  assert.equal(step.effect, 'toPinAnimated');

  // After settle window, reply overflowing past one screen does NOT pull the viewport down,
  // and turns on the scroll-to-bottom button so the user can jump when ready.
  step = reduceChatScroll(state, {type: 'contentResized', withinPinSettle: false, distance: 240});
  state = step.state;
  assert.equal(state.mode, 'pinned');
  assert.equal(step.effect, 'none');
  assert.equal(state.showToBottom, true);
});

test('user drag during pinned mode yields immediately to browsing, and tapping to-bottom resumes following', () => {
  let state = reduceChatScroll(createChatScrollState(), {type: 'anchorBound', userId: 'u1', turnId: 't1'}).state;
  let step = reduceChatScroll(state, {type: 'scrolled', distance: 90, byUser: true, spacerActive: true});
  state = step.state;
  assert.equal(state.mode, 'browsing');
  assert.equal(state.showToBottom, true);

  // Content resize while browsing never moves the page.
  step = reduceChatScroll(state, {type: 'contentResized', withinPinSettle: false, distance: 200});
  assert.equal(step.effect, 'none');

  // Tapping scroll-to-bottom smoothly returns to following.
  step = reduceChatScroll(state, {type: 'tappedToBottom'});
  state = step.state;
  assert.equal(state.mode, 'following');
  assert.equal(state.showToBottom, false);
  assert.equal(step.effect, 'toBottomAnimated');
});

test('pinnedRoomHeight reserves remaining viewport below pinned turn and shrinks to 0 as reply grows', () => {
  const initial = pinnedRoomHeight({viewportHeight: 600, userHeight: 48, assistantHeight: 26, itemGap: 20});
  assert.equal(initial, 486);

  const mid = pinnedRoomHeight({viewportHeight: 600, userHeight: 48, assistantHeight: 300, itemGap: 20});
  assert.equal(mid, 212);

  const overflow = pinnedRoomHeight({viewportHeight: 600, userHeight: 48, assistantHeight: 700, itemGap: 20});
  assert.equal(overflow, 0);
});

test('findPinnedTurn survives optimistic-to-native user block ID handoff via turnId', () => {
  const blocks = [
    {id: 'native-u1', role: 'user', turnId: 'turn-1'},
    {id: 'native-a1', role: 'assistant', turnId: 'turn-1'},
  ];
  const match = findPinnedTurn(blocks, {userId: 'optimistic/req-1/user', turnId: 'turn-1'});
  assert.deepEqual(match, {userIndex: 0, userId: 'native-u1', assistantId: 'native-a1'});
});

test('pinned: while the spacer is open late layout re-pins and never shows the to-bottom button', () => {
  let state = reduceChatScroll(createChatScrollState(), {type: 'anchorBound', userId: 'u1', turnId: 't1'}).state;
  // IME closing after the settle window grows the spacer: still re-aligns to the pin.
  let step = reduceChatScroll(state, {type: 'contentResized', withinPinSettle: false, distance: 400, spacerActive: true});
  assert.equal(step.effect, 'toPinAnimated');
  assert.equal(step.state.showToBottom, false);
  // The programmatic settle animation passing through large distances is not content below.
  step = reduceChatScroll(state, {type: 'scrolled', distance: 400, byUser: false, spacerActive: true});
  assert.equal(step.state.mode, 'pinned');
  assert.equal(step.state.showToBottom, false);
  // Once the reply fills the screen (spacer closed) the page stays put and offers the button.
  step = reduceChatScroll(state, {type: 'contentResized', withinPinSettle: false, distance: 240, spacerActive: false});
  state = step.state;
  assert.equal(step.effect, 'none');
  assert.equal(state.showToBottom, true);
});

/**
 * The chat list around a taku_service card, as AgentChatScreen drives it. Content runs [head], then
 * the footer (at least [room] tall under a pinned turn), then [tail] (the room over the composer).
 * The details open under the Details row, so Confirm and what follows move by them and nothing
 * above does. The offset changes only by a scroll effect, or by the ScrollView clamping to its end.
 */
const DETAILS_ROW = 32, CONFIRM = 48;
const contentHeight = list => list.head + Math.max(list.room, list.footer + list.details) + list.tail;
const band = (list, at, height) => [list.head + at - list.offset, list.head + at + height - list.offset];
const detailsBand = list => band(list, list.detailsAt, DETAILS_ROW);
const confirmBand = list => band(list, list.confirmAt + list.details, CONFIRM);
const inside = (y, [top, bottom]) => y >= top && y <= bottom;

function cardList({mode = 'following', offset, viewport = 860, head = 1500, footer = 308, room = 0, tail = 165,
  detailsAt = 144, confirmAt = 244, grows = 260}) {
  const list = {viewport, head, footer, room, tail, detailsAt, confirmAt, grows, details: 0, offset: 0};
  list.offset = offset ?? Math.max(0, contentHeight(list) - viewport);
  const scroll = mode === 'pinned'
    ? reduceChatScroll(createChatScrollState(), {type: 'anchorBound', userId: 'u1', turnId: 't1'}).state
    : createChatScrollState(mode === 'browsing');
  return {list, scroll, fold: FOLDED};
}

/** One fold event as useDetailsFold and the screen handle it. */
function foldEvent(chat, event) {
  const fold = reduceDetailsFold(chat.fold, event);
  if (fold.laidOut === chat.fold.laidOut) return {...chat, fold};
  const before = contentHeight(chat.list);
  let list = {...chat.list, details: fold.laidOut ? chat.list.grows : 0};
  const height = contentHeight(list);
  // The card's layout effect reads the committed layout, before the ScrollView clamps or the list hears of it.
  const resized = reduceChatScroll(chat.scroll, {type: 'cardResized', distance: distanceFromBottom(height, list.viewport, list.offset)});
  assert.equal(resized.effect, 'none');
  let scroll = resized.state;
  list = {...list, offset: Math.min(list.offset, Math.max(0, height - list.viewport))};
  if (height !== before) {
    const step = reduceChatScroll(scroll, {type: 'contentResized', withinPinSettle: false,
      distance: distanceFromBottom(height, list.viewport, list.offset), spacerActive: list.room > list.footer + list.details});
    assert.notEqual(step.effect, 'toPinAnimated');
    if (step.effect !== 'none') list = {...list, offset: Math.max(0, height - list.viewport)};
    scroll = step.state;
  }
  return {list, scroll, fold};
}

/** A tap on Details, and with motion on, the fade-out it may start. */
function tapDetails(chat, still) {
  const tapped = foldEvent(chat, {type: 'toggle', still});
  return tapped.fold.open || !tapped.fold.laidOut ? tapped : foldEvent(tapped, {type: 'fadedOut'});
}

const modeOf = chat => [chat.scroll.mode, chat.scroll.showToBottom];

/** Taps Details and checks the row stayed where the finger is; returns the chat and the mode it took. */
function tapInPlace(chat, still) {
  const details = detailsBand(chat.list);
  const tapped = tapDetails(chat, still);
  assert.deepEqual(detailsBand(tapped.list), details);
  return tapped;
}

test('double-tapping Details with the card under the composer: the second tap lands on Details again, never on Confirm', () => {
  for (const still of [false, true]) {
    // Browsing 113 dp above the end: Details at 644-676, Confirm at 744-792 under the composer (top 715).
    let chat = cardList({mode: 'browsing', offset: 1000});
    assert.deepEqual([detailsBand(chat.list), confirmBand(chat.list)], [[644, 676], [744, 792]]);
    chat = tapDetails(chat, still);
    // Details stay under the finger; Confirm moved down by the details, out of reach.
    assert.deepEqual([detailsBand(chat.list), confirmBand(chat.list)], [[644, 676], [1004, 1052]]);
    assert.deepEqual(modeOf(chat), ['browsing', true]);
    assert.ok(inside(660, detailsBand(chat.list)) && !inside(660, confirmBand(chat.list)));
    chat = tapDetails(chat, still);
    assert.equal(chat.fold.open, false);
    assert.deepEqual([detailsBand(chat.list), confirmBand(chat.list)], [[644, 676], [744, 792]]);
    assert.deepEqual(modeOf(chat), ['browsing', true]);
  }
});

test('following at the end: unfolding keeps Details still, and the mode comes from the layout with the latest bottom room', () => {
  for (const still of [false, true]) {
    // No pinned turn: the details push Confirm past the end, so the list browses and offers the button.
    let chat = tapInPlace(cardList({}), still);
    assert.deepEqual(modeOf(chat), ['browsing', true]);
    // Folding them again with the list untouched brings it back to its end: following.
    chat = tapInPlace(chat, still);
    assert.deepEqual(modeOf(chat), ['following', false]);
    // A pinned turn's room under the footer takes the details in the same layout: still at the end.
    assert.deepEqual(modeOf(tapInPlace(cardList({room: 700}), still)), ['following', false]);
    // The room takes only part of them: the rest is below the end.
    assert.deepEqual(modeOf(tapInPlace(cardList({room: 400}), still)), ['browsing', true]);
  }
});

test('pinned: unfolding never re-pins, Details stay still and the list follows only from its end', () => {
  for (const still of [false, true]) {
    let chat = tapInPlace(cardList({mode: 'pinned', room: 700}), still);
    assert.deepEqual(modeOf(chat), ['following', false]);
    assert.deepEqual(modeOf(tapInPlace(chat, still)), ['following', false]);
    chat = tapInPlace(cardList({mode: 'pinned', room: 400}), still);
    assert.deepEqual(modeOf(chat), ['browsing', true]);
    // The turn stays bound: the room under it stays until the reply fills the screen.
    assert.equal(chat.scroll.anchor.userId, 'u1');
  }
});

test('Details right under the title row: unfolding keeps them on screen instead of jumping to the end', () => {
  for (const still of [false, true]) {
    // Following at the end of a tall card whose Details row sits at 100, just under the title row.
    const chat = cardList({footer: 739, confirmAt: 600, grows: 369});
    assert.deepEqual(detailsBand(chat.list), [100, 132]);
    assert.deepEqual(modeOf(tapInPlace(chat, still)), ['browsing', true]);
  }
});

test('a card that leaves (answered, cancelled, switched away) is a plain resize: the list keeps its mode and holds nothing for the card', () => {
  // The list's state has no field a card could leave behind.
  assert.deepEqual(Object.keys(createChatScrollState()).sort(), ['anchor', 'mode', 'pendingSend', 'showToBottom']);
  // Following: the list keeps its end as the card goes.
  let step = reduceChatScroll(createChatScrollState(), {type: 'contentResized', withinPinSettle: false, distance: 0});
  assert.deepEqual([step.state.mode, step.effect], ['following', 'toBottomInstant']);
  // Browsing: the list stays where the user is.
  step = reduceChatScroll(createChatScrollState(true), {type: 'contentResized', withinPinSettle: false, distance: 140});
  assert.deepEqual([step.state.mode, step.state.showToBottom, step.effect], ['browsing', true, 'none']);
  // Pinned: once the turn fits again its room opens and the turn re-pins.
  const pinned = reduceChatScroll(createChatScrollState(), {type: 'anchorBound', userId: 'u1', turnId: 't1'}).state;
  step = reduceChatScroll(pinned, {type: 'contentResized', withinPinSettle: false, distance: 0, spacerActive: true});
  assert.deepEqual([step.state.mode, step.effect], ['pinned', 'toPinAnimated']);
});

test('scroll intent: Android momentum from a programmatic smooth scroll is not the user', () => {
  let intent = createScrollIntent();
  // scrollToEnd({animated: true}) on Android emits onMomentumScrollBegin with no drag.
  intent = nextScrollIntent(intent, 'programmatic');
  intent = nextScrollIntent(intent, 'momentumBegin');
  assert.equal(intent.byUser, false);
  intent = nextScrollIntent(intent, 'momentumEnd');

  // A drag, then its fling, is the user throughout.
  intent = nextScrollIntent(intent, 'dragBegin');
  assert.equal(intent.byUser, true);
  intent = nextScrollIntent(intent, 'dragEnd');
  assert.equal(intent.byUser, false);
  intent = nextScrollIntent(intent, 'momentumBegin');
  assert.equal(intent.byUser, true);
  intent = nextScrollIntent(intent, 'momentumEnd');
  assert.equal(intent.byUser, false);

  // A drag that ends without a fling leaves the fling armed only until the next programmatic scroll.
  intent = nextScrollIntent(nextScrollIntent(intent, 'dragBegin'), 'dragEnd');
  intent = nextScrollIntent(intent, 'programmatic');
  intent = nextScrollIntent(intent, 'momentumBegin');
  assert.equal(intent.byUser, false);
});

test('sent message binds to the new row, not an earlier row that changed id or gained neighbours', () => {
  const before = [
    {id: 'n1', role: 'user', turnId: 't1'}, {id: 'a1', role: 'assistant', turnId: 't1'},
    {id: 'optimistic/r2/user', role: 'user', turnId: 't2'}, {id: 'optimistic/r2/assistant', role: 'assistant', turnId: 't2'},
  ];
  const known = knownUsers(before);
  // Nothing new yet.
  assert.equal(findSentUser(before, known), null);
  // The previous request settles and is pruned: its row goes back to the native id, same turn.
  const pruned = [before[0], before[1], {id: 'n2', role: 'user', turnId: 't2'}, {id: 'a2', role: 'assistant', turnId: 't2'}];
  assert.equal(findSentUser(pruned, known), null);
  // A row appended after the last user row (status, reply) is not a sent message either.
  assert.equal(findSentUser([...before, {id: 'a2b', role: 'assistant', turnId: 't2'}], known), null);
  // The new optimistic row appears (turn is its request prefix until the native turn arrives).
  const sent = {id: 'optimistic/r3/user', role: 'user', turnId: 'optimistic/r3'};
  assert.equal(findSentUser([...pruned, sent, {id: 'optimistic/r3/assistant', role: 'assistant', turnId: 'optimistic/r3'}], known), sent);
});
