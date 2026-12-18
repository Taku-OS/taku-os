import test from 'node:test';
import assert from 'node:assert/strict';
import {createChatScrollState, reduceChatScroll} from '../chat/chatScroll.ts';
import {chatMotion} from '../chat/chatTheme.ts';
import {DETAILS_FADE, FOLDED, reduceDetailsFold} from '../chat/detailsFold.ts';
import {CONFIRM_STILL_MS, confirmPressedIn, confirmPressGoesThrough, confirmTouchAccepted, confirmTouchEnded, serviceConfirm} from './serviceConfirm.ts';

const SHA = 'fc189be2f38abbd6da37186f21fa6f9a94ca74c12cbb9417fc2a0f14981f6e23';
const FILES = `"images": "/data/local/agentos/work/3d/input/tempura_input.png" as "tempura_input.png" ("image/png", 488856 B, sha256:${SHA})`;

/** A pending card as the broker queues it (TakuServiceTools.card + glance) for the Hyper3D case. */
function pending({estimate = {label: 'Estimated cost', credits: '108 Credits', usd: '~$0.30'}, tier = 'Gen-2.5-High',
  effects = 'Uploads 1 image · Saves to this phone'} = {}) {
  const row = (label, value, style = 'fact') => ({label, value, style});
  return {key: 'c-1', method: 'phone/confirmAction', params: {threadId: 't', turnId: 'u',
    arguments: {title: 'Run hyper3d /rodin', summary: 'Taku will call /service/hyper3d/rodin on your Taku account.',
      confirmLabel: 'Confirm', fields: [
        row('Estimated cost', estimate.usd ? `${estimate.credits} (${estimate.usd})` : estimate.credits, 'notice'),
        row('Endpoint', 'POST /service/hyper3d/rodin'), row('Account', 'melo@taku.ai'),
        row('Field.tier', '"Gen-2.5-High"'), row('Field.geometry_file_format', '"glb"'), row('Field.material', '"PBR"'),
        row('Field.mesh_mode', '"Raw"'), row('Field.prompt', '"A tempura-shaped plush character"'),
        row('Files', FILES), row('Save to', '"/data/local/agentos/work/3d/tempura"')]},
    takuService: {confirmedByBroker: true, glance: {service: 'Hyper3D', tier, effects, estimate}}}};
}

test('the collapsed layer is the broker glance: service, tier, effects and the estimate split for the settlement line', () => {
  const card = serviceConfirm(pending());
  assert.equal(card.service, 'Hyper3D');
  assert.equal(card.tier, 'Gen-2.5-High');
  assert.equal(card.effects, 'Uploads 1 image · Saves to this phone');
  assert.deepEqual(card.estimate, {label: 'Estimated cost', credits: '108 Credits', usd: '~$0.30'});
  assert.equal(card.confirmLabel, 'Confirm');
});

test('the details keep the summary and every hashed row except the estimate, each on a row of its own', () => {
  const card = serviceConfirm(pending());
  assert.equal(card.summary, 'Taku will call /service/hyper3d/rodin on your Taku account.');
  assert.deepEqual(card.details.map(row => row.label), ['Endpoint', 'Account', 'Field.tier', 'Field.geometry_file_format',
    'Field.material', 'Field.mesh_mode', 'Field.prompt', 'Files', 'Save to']);
  assert.equal(card.details.find(row => row.label === 'Account').value, 'melo@taku.ai', 'the paying account is a detail');
  assert.equal(card.details.find(row => row.label === 'Files').value, FILES, 'the full sha256 stays in the Files row');
  assert.equal(card.details.find(row => row.label === 'Save to').value, '"/data/local/agentos/work/3d/tempura"');
});

test('each estimate case reaches the settlement line as the broker stated it', () => {
  assert.deepEqual(serviceConfirm(pending()).estimate, {label: 'Estimated cost', credits: '108 Credits', usd: '~$0.30'});
  assert.deepEqual(serviceConfirm(pending({estimate: {label: 'Estimated cost', credits: '0 Credits', usd: ''}})).estimate,
    {label: 'Estimated cost', credits: '0 Credits', usd: ''});
  const unknown = serviceConfirm(pending({estimate: {label: 'Estimated cost', credits: 'Unavailable', usd: ''}, tier: '', effects: ''}));
  assert.deepEqual(unknown.estimate, {label: 'Estimated cost', credits: 'Unavailable', usd: ''});
  assert.equal(unknown.tier, '');
  assert.equal(unknown.effects, '');
});

test('only a broker-made taku_service confirmation becomes the two-layer card', () => {
  const plain = pending();
  delete plain.params.takuService;
  assert.equal(serviceConfirm(plain), null, 'a model or connector confirmation keeps its own card');
  assert.equal(serviceConfirm({...pending(), method: 'phone/askUser'}), null);
});

test('Confirm takes a touch only once the card has held still for 500 ms, a card that just appeared included', () => {
  assert.equal(CONFIRM_STILL_MS, 500);
  const movedAt = 1000;
  assert.equal(confirmTouchAccepted(1000, movedAt), false, 'the card appeared under the finger');
  assert.equal(confirmTouchAccepted(1499, movedAt), false);
  assert.equal(confirmTouchAccepted(1500, movedAt), true);
});

/**
 * The card on screen as AgentChatScreen wires it, on the touch clock in ms: every markMoved (a
 * scroll, a resize of the list or of its content, the card's own layout, a tap on Details) sets
 * [movedAt]; [scrolls] counts the list's own scrolls.
 */
const onScreen = (scroll, at) => ({scroll, fold: FOLDED, movedAt: at, scrolls: 0});

function resized(card, at, distance) {
  const {state, effect} = reduceChatScroll(card.scroll, {type: 'contentResized', withinPinSettle: false, distance});
  return {...card, scroll: state, movedAt: at, scrolls: card.scrolls + (effect === 'none' ? 0 : 1)};
}

function dragged(card, at, distance) {
  const {state} = reduceChatScroll(card.scroll, {type: 'scrolled', distance, byUser: true, spacerActive: false});
  return {...card, scroll: state, movedAt: at};
}

/** A tap on Details at [at]: the list browses, the tap marks a move, and the fold toggles. */
function tappedDetails(card, at, still) {
  const browsed = reduceChatScroll(card.scroll, {type: 'browse'});
  assert.equal(browsed.effect, 'none');
  return {...card, scroll: browsed.state, fold: reduceDetailsFold(card.fold, {type: 'toggle', still}), movedAt: at};
}

/** The card takes its new height: at once when opening or with no fade, after the 100 ms fade-out when folding. */
function laidOut(card, at, distance) {
  const fading = !card.fold.open && card.fold.laidOut;
  const fold = fading ? reduceDetailsFold(card.fold, {type: 'fadedOut'}) : card.fold;
  return resized({...card, fold}, fading ? at + DETAILS_FADE.outMs : at, distance);
}

test('a touch that begins while the folding details fade out is refused, before the card takes its new height', () => {
  let card = onScreen(createChatScrollState(), 0);
  card = laidOut(tappedDetails(card, 1000, false), 1000, 260);
  assert.equal(card.fold.open, true);
  // Folding at 3000: the details fade out over 100 ms in their room, so nothing has resized yet.
  card = tappedDetails(card, 3000, false);
  assert.deepEqual(card.fold, {open: false, laidOut: true});
  // Judged against the last resize alone (the opening at 1000) the touch would have gone through.
  assert.equal(confirmTouchAccepted(3050, 1000), true);
  assert.equal(confirmPressedIn(null, 3050, card.movedAt), false);
  // The fade ends and the card takes its folded height: the hold starts again from there.
  card = laidOut(card, 3000, 0);
  assert.equal(card.movedAt, 3000 + DETAILS_FADE.outMs);
  assert.equal(confirmPressedIn(null, 3000 + DETAILS_FADE.outMs + CONFIRM_STILL_MS - 1, card.movedAt), false);
  assert.equal(confirmPressedIn(null, 3000 + DETAILS_FADE.outMs + CONFIRM_STILL_MS, card.movedAt), true);
});

test('the review sequence: Details folded, the keyboard opens, a second tap where Confirm now is does nothing', () => {
  for (const still of [false, true]) {
    // Details opened (the list browses), then the user scrolled back to the end: following again.
    let card = laidOut(tappedDetails(onScreen(createChatScrollState(), 0), 1000, still), 1000, 260);
    card = dragged(card, 2000, 0);
    assert.equal(card.scroll.mode, 'following');
    // Folding them only stops the list following; their room goes with no scroll.
    card = laidOut(tappedDetails(card, 5000, still), 5000, 0);
    assert.deepEqual([card.scroll.mode, card.scrolls], ['browsing', 0]);
    // The keyboard opens: browsing, the list does not scroll to its end, yet the rows moved.
    card = resized(card, 5180, 0);
    assert.deepEqual([card.scroll.mode, card.scrolls], ['browsing', 0]);
    assert.equal(confirmTouchAccepted(5300, card.movedAt), false);
    // Had the list still been following, the keyboard's scroll to the end is a move all the same.
    const following = resized({...card, scroll: createChatScrollState()}, 5180, 0);
    assert.equal(following.scrolls, 1);
    assert.equal(confirmTouchAccepted(5300, following.movedAt), false);
    // Once nothing has moved for 500 ms the same touch goes through.
    assert.equal(confirmTouchAccepted(5180 + CONFIRM_STILL_MS, card.movedAt), true);
  }
});

/**
 * Confirm as the card wires it, in ms on the touch clock: [movedAt] is the card's last move;
 * touchStart is the wrapper's onTouchStart with the event's own timestamp; press is the Button's
 * onPress; touchEnd is onTouchEnd with how many fingers are left; touchCancel is onTouchCancel.
 * [answered] counts the confirms sent.
 */
function confirmButton(movedAt) {
  let touch = null;
  const button = {
    answered: 0,
    touchStart: timestamp => { touch = confirmPressedIn(touch, timestamp, movedAt); },
    press: () => { if (confirmPressGoesThrough(touch)) button.answered++; },
    touchEnd: fingersLeft => { touch = confirmTouchEnded(touch, fingersLeft); },
    touchCancel: () => { touch = null; },
  };
  return button;
}

test('a touch is judged by when it began, not by when the busy JS thread runs its handler', () => {
  const button = confirmButton(0);
  // The finger lands at 420; the handler only runs at 530, which alone would pass the 500 ms hold.
  assert.equal(confirmTouchAccepted(530, 0), true);
  button.touchStart(420);
  button.press();
  button.touchEnd(0);
  assert.equal(button.answered, 0);
  // The next finger is judged afresh.
  button.touchStart(900);
  button.press();
  button.touchEnd(0);
  assert.equal(button.answered, 1);
});

/**
 * The sidebar over the card as AgentChatScreen wires it: while it is open or sliding out the chat
 * takes no touch; the slide runs on the native driver, so the list fires neither onScroll nor
 * onLayout; the commit that clears the sidebar marks a move. Returns when the chat takes touches again.
 */
function sidebarClosed(card, closeAt) {
  const backAt = closeAt + chatMotion.drawerCloseMs;
  return {card: {...card, movedAt: backAt}, backAt};
}

test('the conversation sliding back from the sidebar: Confirm refuses a touch for 500 ms from when the chat takes touches again', () => {
  // The card has held still since 1000; the sidebar opens at 4000 and slides out at 9000.
  const before = onScreen(createChatScrollState(), 1000);
  const {card, backAt} = sidebarClosed(before, 9000);
  // Judged against the move before the sidebar, the card sliding back under the finger would pay.
  assert.equal(confirmTouchAccepted(backAt, before.movedAt), true);
  for (const [touchAt, answered] of [[backAt, 0], [backAt + CONFIRM_STILL_MS - 1, 0], [backAt + CONFIRM_STILL_MS, 1]]) {
    const button = confirmButton(card.movedAt);
    button.touchStart(touchAt);
    button.press();
    button.touchEnd(0);
    assert.equal(button.answered, answered, `a touch ${touchAt - backAt} ms after the chat came back`);
  }
});

test('two fingers: lifting one keeps the refusal until the other is up, and the second finger is not judged again', () => {
  const button = confirmButton(0);
  button.touchStart(400);
  // A second finger lands at 600, past the hold: the touch keeps the first finger's refusal.
  button.touchStart(600);
  // The first finger lifts: one is still down, so the verdict stays for the second one's release.
  button.touchEnd(1);
  button.press();
  button.touchEnd(0);
  assert.equal(button.answered, 0);
  // With both up the next touch is judged afresh.
  button.touchStart(900);
  button.press();
  button.touchEnd(0);
  assert.equal(button.answered, 1);
});

test('a cancelled touch leaves no verdict: the next TalkBack activation goes through at once', () => {
  const button = confirmButton(0);
  button.touchStart(100);
  // The list takes the gesture: onTouchCancel, and no onPress.
  button.touchCancel();
  // TalkBack activates by click: no touch, no touch start.
  button.press();
  assert.equal(button.answered, 1);
});
