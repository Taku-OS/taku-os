import test from 'node:test';
import assert from 'node:assert/strict';
import {replaceModules} from '../testing/replaceModules.mjs';
import {chatType} from './chatTheme.ts';
import {appendHomeDrafts} from './homeDraft.ts';
import {insertDictation} from './dictationText.ts';

await replaceModules(import.meta.url, [['react-native', 'data:text/javascript,' + encodeURIComponent(`
  export const View = 'View', Text = 'Text', TextInput = 'TextInput';
  export const StyleSheet = {create: styles => styles, absoluteFill: {position: 'absolute', top: 0, bottom: 0, left: 0, right: 0}};
`)]]);
const {ComposerInput} = await import('./ComposerInput.tsx');
const flatten = style => Object.assign({}, ...style.flat(Infinity));

function render(value, stacked = false, availableHeight = 800) {
  const box = ComposerInput({value, stacked, availableHeight, style: chatType.bodyLg(true)});
  const [measure, input] = box.props.children;
  return {bounds: flatten(box.props.style), measure: measure.props, input: input.props};
}

test('initial and later Chinese drafts drive layout without focus or a content-size event', () => {
  const home = appendHomeDrafts('第一段', ['请整理这周的行程\n再发给我']);
  const voice = insertDictation('', {start: 0, end: 0}, '明天出发前请提醒我带上护照和登机牌'.repeat(6)).text;
  for (const draft of ['', home, voice, '最后一行\n', '']) {
    const {bounds, measure, input} = render(draft);
    assert.equal(input.value, draft);
    assert.equal(measure.children.replace(/\u200b$/, ''), draft);
    if (draft.endsWith('\n')) assert.ok(measure.children.endsWith('\n\u200b'));
    assert.equal(measure['aria-hidden'], true);
    assert.equal(flatten(measure.style).position, undefined, 'the measuring text participates in layout');
    assert.equal(bounds.height, undefined, 'the previous draft cannot fix the next height');
    assert.equal(flatten(input.style).position, 'absolute');
    assert.equal(input.multiline, true);
    assert.notEqual(input.scrollEnabled, false);
  }
});

test('measurement uses the editing width and font in both layouts, with the original keyboard limits', () => {
  for (const stacked of [false, true]) {
    for (const [available, maximum] of [[499, 96], [500, 144]]) {
      const {bounds, measure, input} = render('多行草稿\n'.repeat(30), stacked, available);
      assert.deepEqual([bounds.minHeight, bounds.maxHeight], [40, maximum]);
      const measured = flatten(measure.style), edited = flatten(input.style);
      assert.equal(edited.paddingHorizontal, stacked ? 8 : 0);
      for (const key of ['paddingHorizontal', 'paddingVertical', 'fontFamily', 'fontSize', 'lineHeight', 'letterSpacing'])
        assert.equal(measured[key], edited[key]);
      assert.equal(measure.textBreakStrategy, input.textBreakStrategy);
    }
  }
});
