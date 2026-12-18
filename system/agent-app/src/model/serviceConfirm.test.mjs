import test from 'node:test';
import assert from 'node:assert/strict';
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
