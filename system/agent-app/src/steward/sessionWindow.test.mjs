// The session opens in its own light window, never MainActivity or the router's `/` (the dark
// Taku chat), and the My projects surfaces speak of environments rather than computers.
import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync, readdirSync} from 'node:fs';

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

test('My projects and lock-screen cards open the session window, not the chat deep link', () => {
  const module = read(`${kotlin}/TakuStewardModule.kt`);
  assert.match(module, /StewardSessionActivity\.intent\(/);
  const notifications = read(`${kotlin}/StewardNotifications.kt`);
  assert.match(notifications, /StewardSessionActivity\.intent\(context, computerId, sessionId, openDiff, fromActivity = false\)/);
  const openSession = module.slice(module.indexOf('Function("openSession")'), module.indexOf('Function("closeSession")'));
  assert.doesNotMatch(notifications + openSession, /taku-agent:|steward-session/);
  const root = read('src/steward/SessionRoot.tsx');
  assert.doesNotMatch(root, /expo-router/);
  assert.doesNotMatch(read('src/steward/SessionScreen.tsx'), /expo-router|Reply to |Ask for changes/);
});

test('session sheets stay in the Activity window, consume hardware Back and clean up on unmount', () => {
  const screen = read('src/steward/SessionScreen.tsx');
  const sheets = read('src/steward/SessionSheets.tsx');
  const activity = read(`${kotlin}/StewardSessionActivity.kt`);
  assert.match(screen, /<InWindowSheets\.Provider value=\{true\}>[\s\S]*<Session /);
  assert.match(sheets, /if \(inWindow\) return content;\s*return <Modal/);
  assert.match(sheets, /BackHandler\.addEventListener\('hardwareBackPress', \(\) => \{\s*closing\.current\(\);\s*return true;/);
  assert.match(sheets, /return \(\) => back\.remove\(\)/);
  assert.match(sheets, /return \(\) => motion\.stop\(\)/);
  assert.match(activity, /if \(host\?\.onBackPressed\(\) != true\) finish\(\)/);
  assert.match(read('src/steward/SessionRoot.tsx'), /BackHandler\.addEventListener\('hardwareBackPress', closeSessionWindow\)/);
});

test('the model pill fits its text and the Model sheet keeps the v4 list before all three control groups', () => {
  const screen = read('src/steward/SessionScreen.tsx');
  const sheets = read('src/steward/SessionSheets.tsx');
  const model = sheets.slice(sheets.indexOf('export function ModelSheet'), sheets.indexOf('// ---- Decline with a reason'));
  assert.match(screen, /numberOfLines=\{1\} adjustsFontSizeToFit minimumFontScale=\{0\.8\}[\s\S]*?\{modelLabel\}/);
  assert.match(model, /modelChoices\(session\.provider, caps\.models, session\.model, choice\.model\)/);
  assert.match(model, /style=\{model\.group\}[\s\S]*?<ProviderTile provider=\{session\.provider\}[\s\S]*?fullModelName\([\s\S]*?providerName\(session\.provider\)\} · \$\{computerName\}[\s\S]*?<Icon name="check" size=\{20\}\/>[\s\S]*?>Reasoning<\/Text>[\s\S]*?>Speed<\/Text>[\s\S]*?>Permissions<\/Text>/);
  assert.doesNotMatch(sheets, /model\.grid|modelChip/);
});

test('My projects shows every Recent session; sessions say environment, the Taku Relay screens say computer', () => {
  assert.doesNotMatch(read('src/steward/MyProjectsPanel.tsx'), /RECENT_LIMIT|groups\.idle\.slice/);
  const dir = new URL('./', import.meta.url);
  // The Taku Relay hub, Manage computers and Shared folders follow the approved computer wording;
  // the Panel shell is both (its menu leads into them).
  const relayScreens = ['RelayHub.tsx', 'ManageComputers.tsx', 'SharedFolders.tsx', 'ComputerKit.tsx', 'relayFlow.ts', 'useRelayAccount.ts'];
  const visibleText = file => {
    const source = readFileSync(new URL(file, dir), 'utf8').split('\n')
      .filter(line => !/^\s*(\/\/|\*|\/\*\*)/.test(line)).join('\n');
    // Quoted strings and JSX text only; identifiers such as computerId stay as the bridge names them.
    return [...source.matchAll(/'([^'\n]*)'|`([^`]*)`|"([^"\n]*)"|>([^<>{}\n]+)</g)]
      .map(m => (m[1] ?? m[2] ?? m[3] ?? m[4]).replace(/\$\{[^}]*\}/g, '')).filter(text => / /.test(text) || /^[A-Z]/.test(text));
  };
  for (const file of readdirSync(dir).filter(name => /\.tsx?$/.test(name) && name !== 'MyProjectsPanel.tsx' && !relayScreens.includes(name))) {
    for (const text of visibleText(file)) assert.doesNotMatch(text, /\bcomputers?\b/i, `${file}: ${text}`);
  }
  for (const file of relayScreens) {
    for (const text of visibleText(file)) assert.doesNotMatch(text, /\benvironments?\b/i, `${file}: ${text}`);
  }
});
