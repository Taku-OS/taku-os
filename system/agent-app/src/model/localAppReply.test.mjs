import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {localAppReply} from './localAppReply.ts';

// Shared with the island's Kotlin port (modules/taku-home LocalAppReplyTest), so both apply one rule.
const {cases, partialReceiptSweeps} = JSON.parse(readFileSync(new URL('./localAppReply.cases.json', import.meta.url), 'utf8'));

test('the shared receipt cases', () => {
  for (const {name, text, active, interrupted, expect} of cases) {
    assert.deepEqual(localAppReply(text, active, interrupted), expect, name);
  }
});

test('a partial receipt is hidden while streaming and after an interruption, and never names an app', () => {
  for (const {name, before, receipt, active, interrupted, expectText} of partialReceiptSweeps) {
    for (let length = 1; length <= receipt.length; length++) {
      assert.deepEqual(localAppReply(before + receipt.slice(0, length), active, interrupted), {text: expectText}, `${name} at ${length}`);
    }
  }
});
