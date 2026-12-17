import test from 'node:test';
import assert from 'node:assert/strict';
import {
  createChatScrollState,
  createScrollIntent,
  nextScrollIntent,
  findPinnedTurn,
  findSentUser,
  grownCardShift,
  knownUsers,
  pinnedSpacerHeight,
  reduceChatScroll,
  SCROLL_LEAVE_DISTANCE,
  SCROLL_REJOIN_DISTANCE,
} from './chatScroll.ts';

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

test('pinnedSpacerHeight reserves remaining viewport below pinned turn and shrinks to 0 as reply grows', () => {
  const initial = pinnedSpacerHeight({viewportHeight: 600, userHeight: 48, assistantHeight: 26, footerHeight: 0, itemGap: 20});
  assert.equal(initial, 486);

  const mid = pinnedSpacerHeight({viewportHeight: 600, userHeight: 48, assistantHeight: 300, footerHeight: 0, itemGap: 20});
  assert.equal(mid, 212);

  const overflow = pinnedSpacerHeight({viewportHeight: 600, userHeight: 48, assistantHeight: 700, footerHeight: 0, itemGap: 20});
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

test('a card that grew is shown in one move: its bottom clears the composer, its Details row never goes under the title row', () => {
  const band = {visibleTop: 96, visibleBottom: 700};
  // It still fits open: the list stays.
  assert.equal(grownCardShift({...band, cardBottom: 640, rowTop: 400}), 0);
  // It sat on the composer and grew by its details: the list moves by exactly that, so Confirm shows.
  assert.equal(grownCardShift({...band, cardBottom: 700 + 260, rowTop: 520}), 260);
  // Taller than the band: the Details row stops under the title row, the rest is read by scrolling on.
  assert.equal(grownCardShift({...band, cardBottom: 1500, rowTop: 500}), 500 - 96);
  // The Details row is already under the title row: the list never moves back for it.
  assert.equal(grownCardShift({...band, cardBottom: 900, rowTop: 60}), 0);
});

test('after showing a grown card the list follows only from its end, and a pinned turn keeps its pin', () => {
  // Following, the card at the end: shown with the list at its end, still following.
  let step = reduceChatScroll(createChatScrollState(), {type: 'cardRevealed', distance: 0});
  assert.deepEqual([step.state.mode, step.state.showToBottom, step.effect], ['following', false, 'none']);
  // Following, the Details row stopped under the title row: browsing, so later layout never jumps to
  // the end and lifts it under the title row; the button offers the rest.
  step = reduceChatScroll(createChatScrollState(), {type: 'cardRevealed', distance: 400});
  assert.deepEqual([step.state.mode, step.state.showToBottom, step.effect], ['browsing', true, 'none']);
  assert.equal(reduceChatScroll(step.state, {type: 'contentResized', withinPinSettle: false, distance: 400}).effect, 'none');
  // Browsing, the move landed at the end: following again.
  step = reduceChatScroll(createChatScrollState(true), {type: 'cardRevealed', distance: SCROLL_REJOIN_DISTANCE});
  assert.equal(step.state.mode, 'following');
  // A pinned turn keeps its pin, and once the spacer closes the list stays put.
  const pinned = reduceChatScroll(createChatScrollState(), {type: 'anchorBound', userId: 'u1', turnId: 't1'}).state;
  step = reduceChatScroll(pinned, {type: 'cardRevealed', distance: 120});
  assert.deepEqual([step.state.mode, step.state.anchor, step.effect], ['pinned', pinned.anchor, 'none']);
  assert.equal(reduceChatScroll(step.state, {type: 'contentResized', withinPinSettle: false, distance: 0, spacerActive: false}).effect, 'none');
});

test('folding a card, or a card leaving mid-fade, is a plain resize: the list keeps its mode and holds nothing for the card', () => {
  // The list's state has no field a card could leave behind.
  assert.deepEqual(Object.keys(createChatScrollState()).sort(), ['anchor', 'mode', 'pendingSend', 'showToBottom']);
  const shown = reduceChatScroll(createChatScrollState(), {type: 'cardRevealed', distance: 0}).state;
  // Following: the list keeps its end as the card shrinks or goes.
  let step = reduceChatScroll(shown, {type: 'contentResized', withinPinSettle: false, distance: 0});
  assert.deepEqual([step.state.mode, step.effect], ['following', 'toBottomInstant']);
  // Browsing: the list stays where the user is.
  const browsing = reduceChatScroll(createChatScrollState(), {type: 'cardRevealed', distance: 400}).state;
  step = reduceChatScroll(browsing, {type: 'contentResized', withinPinSettle: false, distance: 140});
  assert.deepEqual([step.state.mode, step.state.showToBottom, step.effect], ['browsing', true, 'none']);
  // Pinned: once the folded turn fits again its spacer opens and the turn re-pins.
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
