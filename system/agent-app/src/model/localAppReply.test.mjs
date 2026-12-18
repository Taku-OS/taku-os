import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {localAppReceiptTags, localAppReply} from './localAppReply.ts';

// Shared with the island's Kotlin port (modules/taku-home LocalAppReplyTest), so both apply one rule.
const {cases, partialReceiptSweeps} = JSON.parse(readFileSync(new URL('./localAppReply.cases.json', import.meta.url), 'utf8'));

test('the shared receipt cases', () => {
  for (const {name, text, active, interrupted, expect} of cases) {
    assert.deepEqual(localAppReply(text, active, interrupted), expect, name);
  }
});

test('an incomplete receipt is hidden only while streaming, and never names an app', () => {
  for (const {name, before, receipt, active, interrupted, hidden} of partialReceiptSweeps) {
    for (let length = 1; length < receipt.length; length++) {
      const text = before + receipt.slice(0, length);
      assert.deepEqual(localAppReply(text, active, interrupted), {text: hidden ? before : text}, `${name} at ${length}`);
    }
  }
});

test('the chat\'s manifest declares exactly the receipts it reads', () => {
  const manifest = readFileSync(new URL('../../modules/taku-home/android/src/main/AndroidManifest.xml', import.meta.url), 'utf8');
  const declarations = [...manifest.matchAll(/<meta-data\b[^>]*>/g)].map(([element]) => element)
    .filter(element => element.includes('android:name="org.agentos.agent.LOCAL_APP_RECEIPTS"'));
  assert.equal(declarations.length, 1);
  const declared = declarations[0].match(/android:value="([^"]*)"/)?.[1].trim().split(/\s+/) ?? [];
  assert.deepEqual(declared.toSorted(), localAppReceiptTags.map(tag => tag.replace(/:$/, '')).toSorted());
});
