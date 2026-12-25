import assert from 'node:assert/strict';
import test from 'node:test';
import {replaceModules} from '../testing/replaceModules.mjs';
import {NEW_TASK} from '../model/singleChat.ts';

await replaceModules(import.meta.url, [['expo', 'data:text/javascript,export const requireOptionalNativeModule = () => null;']]);
const {attachmentPreviewUri} = await import('./composerPicker.ts');

test('attachment previews follow the draft even before a session exists', () => {
  for (const draftSessionId of [NEW_TASK, '', 'existing']) {
    const screen = {draftSessionId, session: null};
    const uri = new URL(attachmentPreviewUri(screen, 'photo 1.jpg'));
    assert.equal(uri.pathname, '/attachment/photo%201.jpg');
    assert.equal(uri.searchParams.get('threadId'), draftSessionId);
  }
});
