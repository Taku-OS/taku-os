import test from 'node:test';
import assert from 'node:assert/strict';
import {isReplyProse} from './replyProse.ts';

test('a reply card’s body text is prose; headings, captions, truncated or centred text keep their style', () => {
  assert.equal(isReplyProse({}), true);
  assert.equal(isReplyProse({variant: 'body-lg'}), true);
  assert.equal(isReplyProse({variant: 'body-lg', align: 'left'}), true);
  for (const props of [{variant: 'heading-xl'}, {variant: 'body-lg-medium'}, {variant: 'body-sm'}, {variant: 'body-md'},
    {lines: 2}, {align: 'center'}, {variant: 'body-lg', align: 'right'}])
    assert.equal(isReplyProse(props), false, JSON.stringify(props));
});
