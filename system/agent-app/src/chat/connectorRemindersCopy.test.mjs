import test from 'node:test';
import assert from 'node:assert/strict';
import {chatText} from './chatText.ts';
import {proactiveTextFor} from '../i18n/proactive.ts';

// Automatic reminders send connected apps' activity to the selected model. The filter that leaves out
// codes and private content is heuristic, so the copy must not promise that nothing sensitive is sent.
test('automatic reminders copy says filtering is best effort, in English and Chinese', () => {
  const en = chatText('en'), zh = chatText('zh');
  for (const key of ['connectorRemindersAbout', 'connectorRemindersDisclosure']) {
    assert.match(en(key), /best effort/, key);
    assert.match(en(key), /selected AI model/, key);
    assert.match(en(key), /can still/, key);
    assert.doesNotMatch(en(key), /never sent/, key);
    assert.match(zh(key), /无法保证完全准确/, key);
    assert.match(zh(key), /选择的 AI 模型/, key);
    assert.match(zh(key), /仍可能/, key);
    assert.doesNotMatch(zh(key), /不会发送/, key);
  }
  assert.match(proactiveTextFor('en')('receives.connector'), /best effort/);
  assert.match(proactiveTextFor('zh')('receives.connector'), /无法保证完全准确/);
});
