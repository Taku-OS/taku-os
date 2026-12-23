// SPDX-License-Identifier: Apache-2.0
// The React Native side of the design system: generated tokens and icons, and the menu divider rule.
import test from 'node:test';
import assert from 'node:assert/strict';
import {colors, glass, text, fontFaces} from '../system/design-system/generated/tokens.ts';
import {iconGlyphs} from '../system/design-system/generated/icons.ts';
import {menuDividerBefore} from '../system/agent-app/src/design-system/menuRules.ts';

const shape = (value) => typeof value === 'string' ? 'color' : Object.fromEntries(Object.entries(value).map(([k, v]) => [k, shape(v)]));
const leaves = (value) => typeof value === 'string' ? [value] : Object.values(value).flatMap(leaves);

test('light and dark define the same semantic roles with valid colors', () => {
  assert.deepEqual(shape(colors.dark), shape(colors.light));
  assert.deepEqual(shape(glass.dark), shape(glass.light));
  for (const value of [...leaves(colors.light), ...leaves(colors.dark)])
    assert.match(value, /^(#[0-9A-F]{6}|rgba\(\d{1,3}, \d{1,3}, \d{1,3}, (0|1|0\.\d+)\))$/);
  assert.equal(colors.light.labels.primary, 'rgba(0, 0, 0, 0.92)');
  assert.equal(colors.dark.labels.primary, 'rgba(255, 255, 255, 0.92)');
  assert.equal(colors.dark.actions.destructive.foreground, '#1B1B1B');
});

test('every text style names a bundled font face', () => {
  for (const group of Object.values(text))
    for (const style of Object.values(group)) assert.ok(style.fontFamily in fontFaces, style.fontFamily);
  assert.equal(text.emphasis['48'].letterSpacing, -2, 'Emphasis tracking is in px');
  assert.equal(text.label['16-tall'].letterSpacing, -0.16, 'Compact and Tall tracking is a percentage of the size');
  assert.equal(text.title['24'].textTransform, 'capitalize');
  assert.equal(text.title['18'].textTransform, undefined);
});

test('icons are monochrome path glyphs', () => {
  assert.ok(Object.keys(iconGlyphs).length >= 59);
  for (const [name, glyph] of Object.entries(iconGlyphs)) {
    assert.ok(glyph.paths.length > 0, name);
    for (const path of glyph.paths) assert.match(path.d, /^M/, name);
  }
});

test('menus follow the Menu Divider Rules', () => {
  assert.equal(menuDividerBefore([false, true]), -1, 'two items use no divider, even with Delete');
  assert.equal(menuDividerBefore([false, false, true]), 2, 'one divider before Delete');
  assert.equal(menuDividerBefore([false, false, false, false]), -1, 'ordinary items get no divider');
  assert.equal(menuDividerBefore([false, false, true, true]), 2, 'one divider before the destructive group');
  assert.equal(menuDividerBefore([]), -1);
});
