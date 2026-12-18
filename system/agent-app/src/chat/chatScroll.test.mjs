import test from 'node:test';
import assert from 'node:assert/strict';
import {
  answerAndFollow,
  createChatScrollState,
  createScrollIntent,
  nextScrollIntent,
  findPinnedTurn,
  findSentUser,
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

test('touching a card in place: following or pinned, the list browses and nothing the card does moves it', () => {
  const pinned = reduceChatScroll(createChatScrollState(), {type: 'anchorBound', userId: 'u1', turnId: 't1'}).state;
  for (const [start, spacerActive] of [[createChatScrollState(), false], [pinned, true]]) {
    let step = reduceChatScroll(start, {type: 'browse'});
    assert.deepEqual([step.state.mode, step.effect], ['browsing', 'none']);
    // A pinned turn stays bound, so its spacer stays until the reply fills the screen.
    assert.equal(step.state.anchor, start.anchor);
    // The details opening, folding, the spacer catching up, the keyboard: no scroll, so the Details
    // row stays where it is; only the to-bottom button follows the distance.
    let state = step.state;
    for (const [distance, showToBottom] of [[260, true], [SCROLL_LEAVE_DISTANCE, false], [0, false]]) {
      step = reduceChatScroll(state, {type: 'contentResized', withinPinSettle: true, distance, spacerActive});
      assert.deepEqual([step.state.mode, step.state.showToBottom, step.effect], ['browsing', showToBottom, 'none']);
      state = step.state;
    }
  }
  // A send still waiting for its row is not pinned when the row lands.
  const sent = reduceChatScroll(createChatScrollState(), {type: 'sent'}).state;
  assert.equal(reduceChatScroll(sent, {type: 'browse'}).state.pendingSend, false);
});

test('answering a card hands a browsing list back to following, so the reply after it is followed', () => {
  let state = reduceChatScroll(createChatScrollState(), {type: 'browse'}).state;
  state = reduceChatScroll(state, {type: 'contentResized', withinPinSettle: false, distance: 260}).state;
  assert.equal(state.showToBottom, true);
  let step = reduceChatScroll(state, {type: 'answered'});
  // The answer itself moves nothing.
  assert.deepEqual([step.state.mode, step.state.showToBottom, step.effect], ['following', false, 'none']);
  // The card leaving and the reply streaming in are followed from the end.
  step = reduceChatScroll(step.state, {type: 'contentResized', withinPinSettle: false, distance: 180});
  assert.deepEqual([step.state.mode, step.effect], ['following', 'toBottomInstant']);
  // Following and a pinned turn stay as they were, as answers always left them.
  const pinned = reduceChatScroll(createChatScrollState(), {type: 'anchorBound', userId: 'u1', turnId: 't1'}).state;
  for (const start of [createChatScrollState(), pinned]) {
    assert.deepEqual(reduceChatScroll(start, {type: 'answered'}), {state: start, effect: 'none'});
  }
});

test('a failed answer leaves a browsing list where it was, its error shown in place', async () => {
  for (const [taken, mode, effect] of [[false, 'browsing', 'none'], [true, 'following', 'toBottomInstant']]) {
    let state = reduceChatScroll(createChatScrollState(), {type: 'browse'}).state;
    await answerAndFollow(async () => taken, event => { state = reduceChatScroll(state, event).state; });
    // The error row (or, once taken, the card leaving) resizes the content.
    const step = reduceChatScroll(state, {type: 'contentResized', withinPinSettle: false, distance: 260});
    assert.deepEqual([step.state.mode, step.effect], [mode, effect]);
  }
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
