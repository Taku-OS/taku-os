import test from 'node:test';
import assert from 'node:assert/strict';
import {codeStillFresh, emailCodeWorking, normalizeTakuEmail, resendSeconds} from './takuEmailCode.ts';

const sentAt = 1_700_000_000_000;
const resendAt = sentAt + 60_000;

test('keyboard Send and Resend share one countdown for the address just sent to', () => {
  // The Resend button shows and is disabled by resendSeconds; keyboard Send asks codeStillFresh.
  for (const now of [sentAt, sentAt + 30_000, resendAt - 1]) {
    assert.ok(resendSeconds(resendAt, now) > 0);
    assert.equal(codeStillFresh(' Alice@Taku.ai ', 'alice@taku.ai', resendAt, now), true);
  }
  assert.equal(resendSeconds(resendAt, sentAt + 30_000), 30);
  assert.equal(resendSeconds(resendAt, resendAt), 0);
  assert.equal(codeStillFresh('alice@taku.ai', 'alice@taku.ai', resendAt, resendAt), false);
});

test('another address, or none sent yet, sends right away', () => {
  assert.equal(codeStillFresh('bob@taku.ai', 'alice@taku.ai', resendAt, sentAt), false);
  assert.equal(codeStillFresh('alice@taku.ai', '', resendAt, sentAt), false);
  assert.equal(normalizeTakuEmail('  Bob@Taku.AI '), 'bob@taku.ai');
});

test('sending and checking are work in progress; sent, failed and none are settled', () => {
  for (const state of ['sending', 'verifying']) assert.equal(emailCodeWorking({email: 'a@b.c', state, error: null, resendAt: 0}), true);
  for (const state of ['sent', 'failed', 'idle']) assert.equal(emailCodeWorking({email: 'a@b.c', state, error: null, resendAt: 0}), false);
  assert.equal(emailCodeWorking(null), false);
});
