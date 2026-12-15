// My projects v4 surfaces read from source: Approve once never submits a desktop-only approval.
import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

const read = name => readFileSync(new URL(`./${name}`, import.meta.url), 'utf8');
/** Source without comments, so a remark never satisfies or breaks a check. */
const code = name => read(name).split('\n').filter(line => !/^\s*(\/\/|\*|\/\*\*|\{\/\*)/.test(line)).join('\n');

test('Approve once in the Needs you card sends the shown approval id and never a desktop-only one', () => {
  const cards = code('SessionCards.tsx');
  assert.match(cards, /const approvalId = detail\?\.pendingApproval\?\.desktopOnly \? undefined : detail\?\.pendingApproval\?\.id;/);
  assert.match(cards, /steward\.approve\(computerId, session\.id, 'allow_once', id\)/);
  assert.match(cards, /\{approvalId && <PillButton label="Approve once" onPress=\{\(\) => approve\(approvalId\)\}/);
  assert.match(cards, /approval\?\.desktopOnly \? 'Confirm on desktop'/);
  assert.match(cards, /approvalMeta\(approval\)/);
  const screen = code('SessionScreen.tsx');
  assert.match(screen, /\{!approval\.desktopOnly && <PillButton label="Approve once"/);
  assert.match(screen, /approvalMeta\(approval\)/);
});
