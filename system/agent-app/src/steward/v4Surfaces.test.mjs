// My projects v4 surfaces read from source: the Panel's zones, the session page's header, menu and
// composer, the two-layer sheets, and the earlier fixes that must not slip back.
import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync, readdirSync} from 'node:fs';

const read = name => readFileSync(new URL(`./${name}`, import.meta.url), 'utf8');
/** Source without comments, so a remark never satisfies or breaks a check. */
const code = name => read(name).split('\n').filter(line => !/^\s*(\/\/|\*|\/\*\*|\{\/\*)/.test(line)).join('\n');

test('the Panel has only Needs you, Recent and Settled, each scrolling inside its own card', () => {
  const panel = code('MyProjectsPanel.tsx');
  for (const title of ['Needs you', 'Recent']) assert.match(panel, new RegExp(`<Section title="${title}"`));
  assert.match(panel, /<SettledDrawer /);
  for (const gone of ['In progress', 'Ready to review', 'Didn’t finish', 'groups.running', 'groups.review']) assert.ok(!panel.includes(gone), gone);
  // Settled follows Recent directly; it is not pushed to the page bottom.
  assert.ok(panel.indexOf('<Section title="Recent"') < panel.indexOf('<SettledDrawer '));
  assert.doesNotMatch(panel, /marginTop: 'auto'/);
  const cards = code('SessionCards.tsx');
  // The tray's height limit tweens on the JS driver (no LayoutAnimation, which snaps on Android).
  assert.match(cards, /<Animated\.ScrollView[^>]*nestedScrollEnabled[^>]*style=\{\{maxHeight: limit\}\}/);
  assert.match(cards, /Animated\.timing\(limit, \{\s*toValue: maxHeight, duration: MOTION\.move/);
  assert.match(cards, /showBottomFade\(metrics\.content, metrics\.view, y, swiping\)/);
  assert.match(panel, /swiping=\{swipe\?\.zone === 'needs'\}/);
  assert.match(panel, /swiping=\{swipe\?\.zone === 'recent'\}/);
});

test('every zone is a glass tray of separate rounded session tiles, with no dividers', () => {
  const cards = code('SessionCards.tsx');
  assert.doesNotMatch(cards, /\bdivider:|cards\.divider|first=\{/);
  // Each tile clips its own Settle / Restore layer, so a swipe moves only that tile.
  assert.match(cards, /tile: \{borderRadius: TILE\.radius, overflow: 'hidden', backgroundColor: '#FFFFFF'/);
  assert.match(cards, /<View style=\{\[cards\.tile, open && cards\.tileOpen\]\}/);
  assert.match(cards, /list: \{padding: TILE\.inset, gap: TILE\.gap\}/);
  assert.match(cards, /tray: 'rgba\(255,255,255,0\.48\)', trayEdge: 'rgba\(255,255,255,0\.65\)'/);
  // The scroll hint is a mist in the tray's tone, not a white bar over the glass.
  assert.doesNotMatch(cards, /stopColor="#FFFFFF"/);
  assert.match(cards, /stopColor=\{v4\.mist\}/);
  const panel = code('MyProjectsPanel.tsx');
  assert.doesNotMatch(panel, /first=\{index === 0\}|settledList|borderColor: '#FFFFFF'/);
  assert.match(panel, /settledOpen: \{borderRadius: TILE\.trayRadius, backgroundColor: 'rgba\(255,255,255,0\.48\)'/);
});

test('rows: one accordion open at a time, left swipe to Settle with Undo, long-press menu with Rename', () => {
  const panel = code('MyProjectsPanel.tsx');
  assert.match(panel, /const next = openNeeds === key \? null : key;/);
  // A session leaving Needs you keeps the card it had open while it folds away.
  assert.match(panel, /open=\{\(leaving \? openKey : openNeeds\) === key\}/);
  assert.match(panel, /setUndo\(\{id: Date\.now\(\), title: scoped\.session\.title, undo: back\}\)/);
  for (const label of ['Rename', 'Mark as unread', 'Mark as read', 'Settle', 'Restore']) assert.match(panel, new RegExp(`label: '${label}'`));
  const cards = code('SessionCards.tsx');
  assert.match(cards, /delayLongPress=\{480\}/);
  assert.match(cards, /PanResponder\.create\(rowPanHandlers\(/);
  assert.match(cards, /duration: 3000/);
  assert.match(cards, /steward\.rename\(target\.computerId, target\.session\.id, title\)/);
});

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

test('session header: one ··· button, a two-line title that opens the full name, Changes in the menu', () => {
  const screen = code('SessionScreen.tsx');
  assert.doesNotMatch(screen, /icon="folder" label="Folder"|onFolder/);
  assert.match(screen, /<Text numberOfLines=\{2\} style=\{type\(15\.75, 'medium', ink\.primary, 1\.22\)\}>\{title\}<\/Text>/);
  assert.match(screen, /<TitleCard open=\{menu === 'title' \|\| menu === 'rename'\} startEditing=\{menu === 'rename'\}/);
  assert.match(screen, /label=\{copied \? 'Copied' : 'Copy'\}/);
  assert.match(screen, /<MenuItem icon="diff" label="Changes"/);
  for (const label of ['Copy path', 'Rename', 'Refresh', 'Copy branch name', 'Stop the run']) assert.ok(screen.includes(`label="${label}"`), label);
  assert.match(screen, /label=\{settled \? 'Restore from Settled' : 'Settle'\}/);
  // No diff chip on top and no Changes strip over the composer; the reply's files card still opens it.
  assert.doesNotMatch(screen, /accessibilityLabel="Review changes"/);
  assert.match(screen, /onReviewDiff=\{\(\) => setDiffOpen\(true\)\}/);
  const dock = screen.slice(screen.indexOf('<View style={styles.dock}>'), screen.indexOf('</View>\n    <UndoBar'));
  assert.doesNotMatch(dock, /Changes/);
  assert.match(dock, /placeholder=""/);
  assert.match(screen, /const title = mark\?\.customTitle \|\| session\.title;/);
});

test('sheets fade the scrim in place and slide only the white body, closing before unmounting', () => {
  const sheets = code('SessionSheets.tsx');
  assert.doesNotMatch(sheets, /animationType="slide"/);
  assert.match(sheets, /<Modal visible transparent animationType="none"/);
  assert.match(sheets, /<Animated\.View style=\{\[sheet\.scrim, \{opacity: scrim\}\]\}>/);
  assert.match(sheets, /transform: \[\{translateY: lift\}\]/);
  assert.doesNotMatch(sheets, /sheet\.scrim[^\n]*translateY/);
  assert.match(sheets, /\.start\(\(\{finished\}\) => \{ if \(finished && !visible\) setMounted\(false\); \}\)/);
  assert.match(sheets, /scrim\.setValue\(Math\.max\(0, 1 - Math\.max\(0, dy\) \/ bodyHeight\.current\)\)/);
  assert.match(sheets, /onRequestClose=\{onClose\}/);
});

test('the Feed card still counts environments and skips settled sessions; no stand-in copy anywhere', () => {
  const feed = read('FeedEntryCard.tsx');
  assert.match(feed, /plural\(state\.computers\.length, 'environment'\)/);
  assert.match(feed, /groupSessions\(sessions\.filter\(s => !isSettled\(s\)\)\)/);
  assert.match(feed, /const rows = feedRows\(groups\)/);
  assert.match(feed, /attentionAction\(session\)/);
  const dir = new URL('./', import.meta.url);
  for (const file of readdirSync(dir).filter(name => /\.tsx?$/.test(name))) {
    assert.doesNotMatch(read(file), /\b(Demo|Mock|Placeholder)\b/, file);
  }
});

test('the UI speaks for itself: no explanatory sub-lines; Fast carries a bolt', async () => {
  const sheets = code('SessionSheets.tsx');
  const model = sheets.slice(sheets.indexOf('export function ModelSheet'), sheets.indexOf('// ---- Decline with a reason'));
  assert.match(model, /<SheetTitle title="Model" onClose=\{onClose\}\/>/);
  assert.match(sheets, /export const speedIcon = \(id: string\): IconName \| undefined => id\.toLowerCase\(\) === 'fast' \? 'bolt' : undefined;/);
  assert.match(model, /icon: speedIcon\(item\.id\)/);
  assert.doesNotMatch(sheets, /item\.detail \? <Text/, 'segments render one line only');
  const {parseCapabilities, PHONE_MODES} = await import('./contract.ts');
  assert.deepEqual(PHONE_MODES.map(m => [m.label, m.detail]), [['Approval', ''], ['Auto', '']]);
  assert.deepEqual(parseCapabilities({permissionModes: ['on-request', 'never', 'plan']}).permissionModes.map(m => m.detail), ['', '', '']);
  const gone = [
    'Applies from your next message', 'Applies to this session only', 'approves eligible requests', 'Approve commands and file changes',
    'Quicker, uses more', 'Ask first', 'Approve requests', 'so it can try another way', 'Reason for the agent',
    'is carrying on', 'won’t ask again', 'told ${', 'Showing what it last reported', 'Showing the last update',
    'shows up here', 'Follow Codex and Claude Code', 'as soon as the Taku bridge answers', 'Wake it, then try again',
    'Share one from Manage environments', 'takes it into this run', 'send when', 'Check it’s awake', 'Pair it again',
    // Onboarding and environment management: no intro paragraph, no footnotes, no sub-lines under rows.
    'A small background service', 'Nothing else changes', 'Paste this prompt', 'Tap to enter its 6-digit code',
    'pairing command in Terminal', 'Type the address and 6-digit code', 'Your code stays on your environment', 'Taku relays',
    'starts with your environment', 'now show up in My projects', 'same network', 'over USB', 'like macbook-pro.local',
    'Check the environment is awake', 'Its sessions leave this phone', 'keeps running there', 'moving on its own', 'moving on their own',
  ];
  const dir = new URL('./', import.meta.url);
  for (const file of readdirSync(dir).filter(name => /\.tsx?$/.test(name))) {
    const source = code(file);
    for (const line of gone) assert.ok(!source.includes(line), `${file}: ${line}`);
  }
  const onboarding = code('Onboarding.tsx');
  // Pairing choices are one line each: icon, title, chevron.
  assert.match(onboarding, /function AltRow\(\{icon, title, onPress\}: \{icon: 'qr' \| 'link'; title: string; onPress: \(\) => void\}\)/);
  assert.doesNotMatch(onboarding, /<AltRow [^>]*detail=/);
  // Check rows only show a second line when it carries state (agent sign-in, project path).
  assert.match(onboarding, /\{detail \? <Text style=\{type\(12\.5, 'regular', ink\.tertiary, 1\.35\)\}>\{detail\}<\/Text> : null\}/);
  assert.match(onboarding, /<CheckRow title="Taku bridge installed"\/>/);
  assert.doesNotMatch(onboarding, /Icon name="lock"/, 'no privacy footnote');
  assert.match(code('MyProjectsPanel.tsx'), /Alert\.alert\(`Remove \$\{name\}\?`, undefined,/);
});
