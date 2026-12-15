// The session opens in its own light window, never MainActivity or the router's `/` (the dark
// Taku chat), and is not exported to other apps.
import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

const read = path => readFileSync(new URL(`../../${path}`, import.meta.url), 'utf8');
const home = 'modules/taku-home/android/src/main';
const kotlin = `${home}/java/org/agentos/agent/home/steward`;

test('the session window is its own light activity with the TakuStewardSession root', () => {
  const manifest = read(`${home}/AndroidManifest.xml`);
  const entry = /<activity android:name="org\.agentos\.agent\.home\.steward\.StewardSessionActivity"[^>]*\/>/.exec(manifest)?.[0] ?? '';
  assert.match(entry, /android:exported="false"/);
  assert.match(entry, /android:theme="@style\/Theme\.TakuStewardSession"/);
  const theme = read(`${home}/res/values/taku_home_theme.xml`);
  assert.match(theme, /<color name="taku_steward_canvas">#FFC6D3E8<\/color>/);
  const style = /<style name="Theme\.TakuStewardSession"[\s\S]*?<\/style>/.exec(theme)?.[0] ?? '';
  assert.match(style, /windowBackground">@color\/taku_steward_canvas/);
  assert.match(style, /windowLightStatusBar">true/);
  const activity = read(`${kotlin}/StewardSessionActivity.kt`);
  assert.match(activity, /const val COMPONENT = "TakuStewardSession"/);
  assert.match(activity, /onBackPressedDispatcher\.addCallback/);
  assert.doesNotMatch(activity, /MainActivity::class|"org\.agentos\.agent\.MainActivity"/);
  assert.match(read('index.ts'), /registerComponent\('TakuStewardSession', \(\) => SessionRoot\)/);
});
