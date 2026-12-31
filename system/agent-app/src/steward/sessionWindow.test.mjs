// The session opens in its own window, never MainActivity or the router's `/` (the dark
// Taku chat), and is not exported to other apps.
import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

const read = path => readFileSync(new URL(`../../${path}`, import.meta.url), 'utf8');
const home = 'modules/taku-home/android/src/main';
const kotlin = `${home}/java/org/agentos/agent/home/steward`;

test('the session window is its own activity in the system appearance with the TakuStewardSession root', () => {
  const manifest = read(`${home}/AndroidManifest.xml`);
  const entry = /<activity android:name="org\.agentos\.agent\.home\.steward\.StewardSessionActivity"[^>]*\/>/.exec(manifest)?.[0] ?? '';
  assert.match(entry, /android:exported="false"/);
  assert.match(entry, /android:theme="@style\/Theme\.TakuStewardSession"/);
  const theme = read(`${home}/res/values/taku_home_theme.xml`);
  assert.match(theme, /<color name="taku_steward_canvas">#FFC6D3E8<\/color>/);
  const style = /<style name="Theme\.TakuStewardSession"[\s\S]*?<\/style>/.exec(theme)?.[0] ?? '';
  assert.match(style, /windowBackground">@color\/taku_steward_canvas/);
  assert.match(style, /windowLightStatusBar">@bool\/taku_steward_dark_bar_icons/);
  // The window and the page drawn on it are the same color from the first frame, in light and dark.
  const [, light, dark] = /canvas: \['#(\w{6})', '#(\w{6})'\]/.exec(read('src/steward/palette.ts')) ?? [];
  assert.match(theme, new RegExp(`taku_steward_canvas">#FF${light}<`));
  assert.match(theme, /taku_steward_dark_bar_icons">true/);
  const night = read(`${home}/res/values-night/taku_home_theme.xml`);
  assert.match(night, new RegExp(`taku_steward_canvas">#FF${dark}<`));
  assert.match(night, /taku_steward_dark_bar_icons">false/);
  const activity = read(`${kotlin}/StewardSessionActivity.kt`);
  assert.match(activity, /const val COMPONENT = "TakuStewardSession"/);
  assert.match(activity, /onBackPressedDispatcher\.addCallback/);
  assert.doesNotMatch(activity, /MainActivity::class|"org\.agentos\.agent\.MainActivity"/);
  assert.match(read('index.ts'), /registerComponent\('TakuStewardSession', \(\) => SessionRoot\)/);
});
