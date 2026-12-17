import test from 'node:test';
import assert from 'node:assert/strict';
import {createChatScrollState, reduceChatScroll} from '../chat/chatScroll.ts';
import {DETAILS_FADE, FOLDED, reduceDetailsFold} from '../chat/detailsFold.ts';
import {CONFIRM_STILL_MS, confirmPressedIn, confirmPressGoesThrough, confirmTouchAccepted, serviceConfirm} from './serviceConfirm.ts';

const SHA = 'fc189be2f38abbd6da37186f21fa6f9a94ca74c12cbb9417fc2a0f14981f6e23';
const FILES = `"images": "/data/local/agentos/work/3d/input/tempura_input.png" as "tempura_input.png" ("image/png", 488856 B, sha256:${SHA})`;

/** A pending card as the broker queues it (TakuServiceTools.card + glance) for the Hyper3D case. */
function pending({estimate = {label: 'Estimated cost', credits: '108 Credits', usd: '~$0.30'}, tier = 'Gen-2.5-High',
  effects = 'Uploads 1 image · Saves to this phone'} = {}) {
  const row = (label, value, style = 'fact') => ({label, value, style});
  return {key: 'c-1', method: 'phone/confirmAction', params: {threadId: 't', turnId: 'u',
    arguments: {title: 'Run hyper3d /rodin', summary: 'Taku will call /service/hyper3d/rodin on your Taku account (melo@taku.ai).',
      confirmLabel: 'Confirm', fields: [
        row('Estimated cost', estimate.usd ? `${estimate.credits} (${estimate.usd})` : estimate.credits, 'notice'),
        row('Endpoint', 'POST /service/hyper3d/rodin'),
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
  assert.equal(card.summary, 'Taku will call /service/hyper3d/rodin on your Taku account (melo@taku.ai).');
  assert.deepEqual(card.details.map(row => row.label), ['Endpoint', 'Field.tier', 'Field.geometry_file_format',
    'Field.material', 'Field.mesh_mode', 'Field.prompt', 'Files', 'Save to']);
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

/**
 * The card on screen as AgentChatScreen wires it, on a clock in ms: the card's own layout and every
 * scroll or resize of the list mark it moved ([movedAt]); [scrolls] counts the list's own scrolls.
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

/** A tap on Details at [at]: the list browses, and the card takes its new height at once or after its fade-out. */
function tappedDetails(card, at, still, distance) {
  const browsed = reduceChatScroll(card.scroll, {type: 'browse'});
  assert.equal(browsed.effect, 'none');
  let fold = reduceDetailsFold(card.fold, {type: 'toggle', still}), laidOutAt = at;
  if (!fold.open && fold.laidOut) {
    fold = reduceDetailsFold(fold, {type: 'fadedOut'});
    laidOutAt += DETAILS_FADE.outMs;
  }
  return resized({...card, scroll: browsed.state, fold}, laidOutAt, distance);
}

test('Confirm takes a touch only once the card has held still for 500 ms, a card that just appeared included', () => {
  assert.equal(CONFIRM_STILL_MS, 500);
  const card = onScreen(createChatScrollState(), 1000);
  assert.equal(confirmTouchAccepted(1000, card.movedAt), false, 'the card appeared under the finger');
  assert.equal(confirmTouchAccepted(1499, card.movedAt), false);
  assert.equal(confirmTouchAccepted(1500, card.movedAt), true);
});

test('the review sequence: Details folded, the keyboard opens, a second tap where Confirm now is does nothing', () => {
  for (const still of [false, true]) {
    // Details opened (the list browses), then the user scrolled back to the end: following again.
    let card = tappedDetails(onScreen(createChatScrollState(), 0), 1000, still, 260);
    card = dragged(card, 2000, 0);
    assert.equal(card.scroll.mode, 'following');
    // Folding them only stops the list following; their room goes with no scroll.
    card = tappedDetails(card, 5000, still, 0);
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
 * Confirm as AgentChatScreen wires it to Pressable, on touchClock in ms: [movedAt] is the card's
 * last move; pressIn gets the event's own timestamp; press answers if the touch goes through;
 * touchEnded is its onTouchEnd or onTouchCancel. [answered] counts the confirms sent.
 */
function confirmButton(movedAt) {
  let touch = null;
  const button = {
    answered: 0,
    pressIn: timestamp => { touch = confirmPressedIn(touch, timestamp, movedAt); },
    press: () => { if (confirmPressGoesThrough(touch)) button.answered++; },
    touchEnded: () => { touch = null; },
  };
  return button;
}

test('a touch is judged by when it began, not by when the busy JS thread runs its press-in', () => {
  const button = confirmButton(0);
  // The finger lands at 420; the handler only runs at 530, which alone would pass the 500 ms hold.
  assert.equal(confirmTouchAccepted(530, 0), true);
  button.pressIn(420);
  button.press();
  button.touchEnded();
  assert.equal(button.answered, 0);
});

test('one finger is judged once: sliding off and back onto Confirm keeps the refusal', () => {
  const button = confirmButton(0);
  button.pressIn(400);
  // Off the button (onPressOut, which touches no verdict), back on at 510: Pressable presses in again.
  button.pressIn(510);
  button.press();
  button.touchEnded();
  assert.equal(button.answered, 0);
  // The next finger is judged afresh.
  button.pressIn(900);
  button.press();
  button.touchEnded();
  assert.equal(button.answered, 1);
});

test('a cancelled touch leaves no verdict: the next TalkBack activation goes through at once', () => {
  const button = confirmButton(0);
  button.pressIn(100);
  // The list takes the gesture: onTouchCancel, and no onPress.
  button.touchEnded();
  // TalkBack activates by click: no touch, no press-in.
  button.press();
  assert.equal(button.answered, 1);
});
