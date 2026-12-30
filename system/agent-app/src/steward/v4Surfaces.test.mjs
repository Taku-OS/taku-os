// My projects v4 surfaces read from source: Approve once never submits a desktop-only approval, and every
// text can be read on its ground in the system's light and dark.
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

test('text can be read on its ground in light and in dark', () => {
  // A line's number stands on the tile, on an added and on a removed line.
  assert.match(code('SessionSheets.tsx'), /ink\.muted, 1\.6\), diff\.number/);
  const pairs = Object.fromEntries([...read('palette.ts').matchAll(/(\w+): \['([^']+)', '([^']+)'\]/g)].map(([, role, ...pair]) => [role, pair]));
  const rgba = color => color.startsWith('#') ? [1, 3, 5].map(at => parseInt(color.slice(at, at + 2), 16)).concat(1) : color.match(/[\d.]+/g).map(Number);
  const over = (color, ground) => { const [r, g, b, a] = rgba(color); return [r, g, b].map((part, i) => part * a + ground[i] * (1 - a)); };
  const luminance = color => color.map(part => part / 255).map(part => part <= 0.03928 ? part / 12.92 : ((part + 0.055) / 1.055) ** 2.4)
    .reduce((sum, part, i) => sum + part * [0.2126, 0.7152, 0.0722][i], 0);
  const contrast = (ink, ground) => { const [a, b] = [luminance(over(ink, ground)), luminance(ground)].sort((x, y) => y - x); return (a + 0.05) / (b + 0.05); };
  const read4 = {tile: ['primary', 'secondary', 'muted', 'orangeInk', 'okInk', 'del', 'codeText'], sheet: ['primary', 'secondary', 'muted'], canvas: ['primary', 'secondary', 'sectionInk', 'sectionCount'],
    code: ['codeText', 'excerpt'], askFill: ['askText', 'orangeInk'], errorFill: ['errorText', 'muted'], inverse: ['onInverse'], addFill: ['addText', 'muted'], glass: ['primary', 'secondary', 'muted'], glassHigh: ['primary']};
  for (const scheme of [0, 1]) {
    const canvas = rgba(pairs.canvas[scheme]).slice(0, 3);
    for (const [ground, inks] of Object.entries(read4)) for (const ink of inks) {
      const ratio = contrast(pairs[ink][scheme], over(pairs[ground][scheme], canvas));
      assert.ok(ratio >= 4.5, `${ink} on ${ground} in ${scheme ? 'dark' : 'light'} has ${ratio.toFixed(2)}`);
    }
  }
});
