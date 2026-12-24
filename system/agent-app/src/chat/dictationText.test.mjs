import test from 'node:test';
import assert from 'node:assert/strict';
import {settingsTextFor} from '../i18n/settings.ts';
import {chatText} from './chatText.ts';
import {dictationFadingEdge, dictationFailureText, insertDictation, dictationResult, failureOf} from './dictationText.ts';

test('dictation replaces only the captured selection and places the caret after the insert', () => {
  assert.deepEqual(insertDictation('say OLD now', {start: 4, end: 7}, ' new words '), {text: 'say new words now', caret: 13});
  assert.deepEqual(insertDictation('saynow', {start: 3, end: 3}, 'this'), {text: 'say this now', caret: 9});
  assert.deepEqual(insertDictation('帮我航班', {start: 2, end: 2}, '查一下'), {text: '帮我查一下航班', caret: 5});
  assert.deepEqual(insertDictation('Hi  ', {start: 4, end: 4}, 'there'), {text: 'Hi  there', caret: 9});
  assert.deepEqual(insertDictation('Hi', {start: 0, end: 2}, '   '), {text: 'Hi', caret: 2});
});

test('a missing fal key is its own failure, from the engine or from Home', () => {
  assert.equal(failureOf('PROVIDER_NOT_CONFIGURED'), 'falKeyMissing');
  assert.equal(failureOf('VOICE_FAL_KEY_MISSING'), 'falKeyMissing');
  assert.equal(dictationResult({kind: 'Failed', code: 'PROVIDER_NOT_CONFIGURED'}).reason, 'falKeyMissing');
  assert.equal(failureOf('PROVIDER_AUTH_FAILED'), 'unavailable', 'a saved but rejected key is not a missing one');
});

test('a denied microphone asks for the permission, not for the voice input switch', () => {
  const hint = (code, language) => chatText(language)(dictationFailureText[failureOf(code)]);
  assert.equal(hint('PERMISSION_DENIED', 'zh'), '设置 › 语音 › 允许使用麦克风');
  assert.equal(hint('PERMISSION_DENIED', 'en'), 'Settings › Voice › Allow microphone');
  for (const language of ['zh', 'en']) {
    // The toast cannot open the page and Android cuts it to two lines, so it leads with the path Settings shows.
    const label = settingsTextFor(language);
    assert.ok(hint('PERMISSION_DENIED', language).startsWith(['title', 'voice', 'microphoneAllow'].map(key => label(key)).join(' › ')));
    assert.doesNotMatch(hint('PERMISSION_DENIED', language), /Taku Audio/, 'Taku Audio has no launcher entry');
  }
  for (const code of ['POLICY_DISABLED', 'POLICY_REVOKED', 'CONSUMER_NOT_AUTHORIZED']) {
    assert.equal(hint(code, 'zh'), '语音输入已在 Taku AI 设置中关闭');
    assert.equal(hint(code, 'en'), 'Voice input is turned off in Taku AI settings');
  }
  for (const code of ['RESOURCE_BUSY', 'VOICE_BUSY', 'CAPTURE_SILENCED']) assert.equal(failureOf(code), 'busy');
  for (const code of ['CAPTURE_FAILED', 'ENGINE_UNAVAILABLE', undefined]) assert.equal(failureOf(code), 'unavailable');
});

test('only a successful outcome delivers, and it delivers its own complete text', () => {
  assert.deepEqual(dictationResult({kind: 'Success', text: 'the whole tail'}), {text: 'the whole tail'});
  // A failed session with a partial preview still fails: text alone never means success.
  assert.deepEqual(dictationResult({kind: 'Failed', code: 'PROCESSING_TIMEOUT'}), {reason: 'unavailable'});
  assert.deepEqual(dictationResult({kind: 'Failed', code: 'POLICY_DISABLED'}), {reason: 'disabled'});
  assert.equal(dictationResult({kind: 'Cancelled'}), null);
  assert.equal(dictationResult(null), null);
});

test('dictation fading edge stays off until the transcript overflows, then fades only the clipped start edge', () => {
  assert.equal(dictationFadingEdge(0, 0, 64), 0, 'unmeasured viewport does not fade');
  assert.equal(dictationFadingEdge(90, 220, 64), 0, 'short placeholder fits without fading');
  assert.equal(dictationFadingEdge(220, 220, 64), 0, 'exact fit does not fade');
  assert.equal(dictationFadingEdge(221, 220, 64), 0, 'sub-pixel/1dp rounding tolerance does not fade');
  assert.deepEqual(dictationFadingEdge(340, 220, 64), {start: 64, end: 0}, 'overflowing transcript fades only the clipped leading edge');
});
