import test from 'node:test';
import assert from 'node:assert/strict';
import {applyChatAppearance, chatBlur, chatColors, colorArgb, themed, themedStyles} from './chatTheme.ts';

test('every chat surface follows a switch to Light and back', () => {
  let builds = 0;
  const styles = themedStyles(() => { builds++; return {page: {backgroundColor: chatColors.backdropFallback}}; });
  const colors = themed(() => ({ink: chatColors.textPrimary}));
  assert.equal(styles.page.backgroundColor, '#121212');
  applyChatAppearance('light');
  try {
    assert.equal(chatColors.backdropTintArgb, '#3DFFFFFF', 'the earlier light chat: Surface/400 under the blur');
    assert.equal(chatColors.backdropFallback, '#E3E3E3');
    assert.equal(chatColors.textPrimary, 'rgba(0,0,0,0.92)');
    assert.equal(chatBlur.backdropSigma, 64);
    assert.equal(styles.page.backgroundColor, '#E3E3E3');
    assert.equal(colors.ink, 'rgba(0,0,0,0.92)');
    assert.deepEqual({...colors}, {ink: 'rgba(0,0,0,0.92)'}, 'a live value spreads like a plain object');
  } finally { applyChatAppearance('dark'); }
  assert.equal(styles.page.backgroundColor, '#121212');
  void styles.page;
  assert.equal(builds, 2, 'each appearance builds its sheet once');
});

/** WCAG contrast of two opaque #RRGGBB colours. */
function contrast(a, b) {
  const luminance = hex => [1, 3, 5].map(at => parseInt(hex.slice(at, at + 2), 16) / 255)
    .map(channel => channel <= 0.03928 ? channel / 12.92 : ((channel + 0.055) / 1.055) ** 2.4)
    .reduce((sum, channel, index) => sum + channel * [0.2126, 0.7152, 0.0722][index], 0);
  const [light, dark] = [luminance(a), luminance(b)].sort((x, y) => y - x);
  return (light + 0.05) / (dark + 0.05);
}

test('the two Task status hues are the wireframe’s on Dark and stay readable on both canvases', () => {
  assert.equal(chatColors.statusAttention, '#F4C275', 'amber: the Task waits for the user');
  assert.equal(chatColors.statusProgress, '#B5D0EE', 'blue-grey: the Task is at work');
  const read = () => [chatColors.statusAttention, chatColors.statusProgress].map(hue => contrast(hue, chatColors.backdropFallback));
  for (const ratio of read()) assert.ok(ratio >= 4.5, `Dark: ${ratio.toFixed(2)}:1`);
  applyChatAppearance('light');
  try {
    for (const ratio of read()) assert.ok(ratio >= 4.5, `Light: ${ratio.toFixed(2)}:1`);
  } finally { applyChatAppearance('dark'); }
});

test('a color goes to a native view as the number Android reads', () => {
  assert.equal(colorArgb('rgba(255,255,255,0.48)') >>> 0, 0x7AFFFFFF);
  assert.equal(colorArgb('rgba(0,0,0,0.06)') >>> 0, 0x0F000000);
  assert.equal(colorArgb('rgba(32, 32, 32, 0.64)') >>> 0, 0xA3202020);
  assert.equal(colorArgb('#262626') >>> 0, 0xFF262626);
  assert.ok(colorArgb('#262626') < 0, 'signed, as an Android color is');
  assert.equal(colorArgb('transparent'), 0);
});
