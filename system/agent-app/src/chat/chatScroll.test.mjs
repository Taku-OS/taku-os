import test from 'node:test';
import assert from 'node:assert/strict';
import {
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

test('a card moving its height owns the list until it rests, then the list follows only from the end', () => {
  const moving = reduceChatScroll(createChatScrollState(), {type: 'cardMotion', moving: true}).state;
  assert.equal(moving.cardMotion, true);
  // The card scrolls the list and resizes the content itself: no jump to the end in between.
  let step = reduceChatScroll(moving, {type: 'contentResized', withinPinSettle: false, distance: 260});
  assert.equal(step.effect, 'none');
  assert.equal(step.state, moving);
  step = reduceChatScroll(moving, {type: 'scrolled', distance: 260, byUser: false, spacerActive: false});
  assert.equal(step.state, moving);
  // Resting at the end: following again.
  step = reduceChatScroll(moving, {type: 'cardMotion', moving: false, distance: SCROLL_REJOIN_DISTANCE});
  assert.deepEqual([step.state.mode, step.state.cardMotion, step.state.showToBottom, step.effect], ['following', false, false, 'none']);
  // Resting with the opened card's top in view and more below: the list stays and offers the button.
  step = reduceChatScroll(moving, {type: 'cardMotion', moving: false, distance: SCROLL_LEAVE_DISTANCE + 1});
  assert.deepEqual([step.state.mode, step.state.showToBottom, step.effect], ['browsing', true, 'none']);
  // A finger mid-motion is the user, as always.
  step = reduceChatScroll(moving, {type: 'scrolled', distance: SCROLL_LEAVE_DISTANCE + 1, byUser: true, spacerActive: false});
  assert.deepEqual([step.state.mode, step.state.cardMotion], ['browsing', true]);
});

test('a pinned turn keeps its pin through a card motion', () => {
  const pinned = reduceChatScroll(createChatScrollState(), {type: 'anchorBound', userId: 'u1', turnId: 't1'}).state;
  const moving = reduceChatScroll(pinned, {type: 'cardMotion', moving: true}).state;
  // Late layout would re-pin; the card owns the frame until it rests.
  assert.equal(reduceChatScroll(moving, {type: 'contentResized', withinPinSettle: false, spacerActive: true}).effect, 'none');
  const rested = reduceChatScroll(moving, {type: 'cardMotion', moving: false, distance: 0}).state;
  assert.deepEqual([rested.mode, rested.cardMotion, rested.anchor], ['pinned', false, pinned.anchor]);
  assert.equal(reduceChatScroll(rested, {type: 'contentResized', withinPinSettle: false, spacerActive: true}).effect, 'toPinAnimated');
});

test('a card that leaves mid-motion hands the list back in its mode, and the list without it follows the reply', () => {
  const moving = reduceChatScroll(createChatScrollState(), {type: 'cardMotion', moving: true}).state;
  // Mid-motion the card scrolls the list and holds room under it: the list is 180 from that end.
  let state = reduceChatScroll(moving, {type: 'scrolled', distance: 180, byUser: false, spacerActive: false}).state;
  // Resting there would leave following (the card's top kept in view, the button offered)...
  assert.equal(reduceChatScroll(state, {type: 'cardMotion', moving: false, distance: 180}).state.mode, 'browsing');
  // ...but the card is answered mid-motion and leaves with its room.
  state = reduceChatScroll(state, {type: 'cardLeft'}).state;
  assert.deepEqual([state.mode, state.cardMotion, state.showToBottom], ['following', false, false]);
  // The content shrinks to the list without the card, and the reply streaming after it is followed.
  let step = reduceChatScroll(state, {type: 'contentResized', withinPinSettle: false, distance: 0});
  assert.deepEqual([step.state.mode, step.effect], ['following', 'toBottomInstant']);
  step = reduceChatScroll(step.state, {type: 'contentResized', withinPinSettle: false, distance: 40});
  assert.deepEqual([step.state.mode, step.effect], ['following', 'toBottomInstant']);

  // A finger that took the list mid-motion keeps it; a pinned turn keeps its pin.
  const dragged = reduceChatScroll(moving, {type: 'scrolled', distance: SCROLL_LEAVE_DISTANCE + 1, byUser: true, spacerActive: false}).state;
  const draggedLeft = reduceChatScroll(dragged, {type: 'cardLeft'}).state;
  assert.deepEqual([draggedLeft.mode, draggedLeft.showToBottom], ['browsing', true]);
  const pinned = reduceChatScroll(createChatScrollState(), {type: 'anchorBound', userId: 'u1', turnId: 't1'}).state;
  const left = reduceChatScroll(reduceChatScroll(pinned, {type: 'cardMotion', moving: true}).state, {type: 'cardLeft'}).state;
  assert.deepEqual([left.mode, left.anchor, left.cardMotion], ['pinned', pinned.anchor, false]);
  assert.equal(reduceChatScroll(left, {type: 'contentResized', withinPinSettle: false, spacerActive: true}).effect, 'toPinAnimated');
  // Another conversation was reset before the card's leaving arrived: nothing changes.
  const reset = reduceChatScroll(moving, {type: 'reset', browsing: true}).state;
  assert.equal(reduceChatScroll(reset, {type: 'cardLeft'}).state, reset);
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
