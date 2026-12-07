// My projects over Taku Relay only: which screen the account lands on (A computers, B first setup,
// C signed out), D the in-place approval, E the device-code review, F disconnect vs unlink, and the
// wiring that keeps every control real.
import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync, readdirSync} from 'node:fs';
import {BridgeError} from './client.ts';
import {
  accountLabel, approvePrompt, arrivalCandidate, bindRetry, computerRows, deferred, deviceCodeInput, deviceCodeReady, hubScreen,
  isRejectedPairingCode, machineName, manageActions, newPairingCode, osLabel, quotaLine, rowAction, rowStatus, setupPrompt,
  setupPromptParts, setupStep, spacedCode, DISCONNECT_UNDO_MS, RESTART_COMMAND,
} from './relayFlow.ts';

const read = name => readFileSync(new URL(`./${name}`, import.meta.url), 'utf8');
/** Source without comment lines, so a remark never satisfies or breaks a check. */
const code = name => read(name).split('\n').filter(line => !/^\s*(\/\/|\*|\/\*\*|\{\/\*)/.test(line)).join('\n');

const NOW = Date.UTC(2026, 11, 7, 9, 0);
const machine = (id, extra = {}) => ({id, displayName: '', hostname: `${id}.local`, status: 'active', online: true, preview: false, ...extra});
const quota = {used: 3, limit: 10, effectivePlan: 'standard', overLimit: false, upgradeRequired: false};

test('the account picks the screen: C signed out, B with no computer or when adding, A otherwise', () => {
  assert.equal(hubScreen({signedIn: null, machines: null, adding: false}), 'loading');
  assert.equal(hubScreen({signedIn: false, machines: null, adding: false}), 'signedOut');
  assert.equal(hubScreen({signedIn: false, machines: [machine('a')], adding: true}), 'signedOut');
  assert.equal(hubScreen({signedIn: true, machines: null, adding: false}), 'loading');
  assert.equal(hubScreen({signedIn: true, machines: [], adding: false}), 'setup');
  assert.equal(hubScreen({signedIn: true, machines: [machine('gone', {status: 'revoked'})], adding: false}), 'setup');
  assert.equal(hubScreen({signedIn: true, machines: [machine('a')], adding: false}), 'computers');
  assert.equal(hubScreen({signedIn: true, machines: [machine('a')], adding: true}), 'setup');
  // The hub reads status and machines, and keeps showing setup while a copied prompt is pending.
  const hub = code('RelayHub.tsx');
  assert.match(hub, /hubScreen\(\{signedIn: relay\.signedIn, machines: relay\.machines, adding: adding \|\| copied\}\)/);
  const account = code('useRelayAccount.ts');
  assert.match(account, /const status = await relayPair\.status\(\);[\s\S]*?relayPair\.machines\(\)/);
  // My projects lands on the hub when nothing is connected on this phone.
  assert.match(code('MyProjectsPanel.tsx'), /unpaired && view\.kind === 'list' \? \{kind: 'computers', adding: false, pairMachine: null, closeTo: null\}/);
});

test('C: one Sign in with Taku button opens the real account sign-in; Taku Credits is gone', () => {
  const hub = code('RelayHub.tsx');
  assert.match(hub, /<PillButton label="Sign in with Taku" icon="spark" size="lg"[\s\S]*?relayPair\.signIn\(\)/);
  assert.match(hub, /Follow your agents from your phone\./);
  assert.match(code('native.ts'), /signIn: \(\) => required\(\)\.openRelayAccount\(\)/);
  for (const file of readdirSync(new URL('./', import.meta.url)).filter(name => /\.tsx?$/.test(name))) {
    assert.doesNotMatch(code(file), /Open Taku Credits|Taku Credits/, file);
  }
});

test('B: the setup prompt carries the phone code, the browser sign-in, the device fallback and the bridge exposure', () => {
  const value = newPairingCode(() => 0.4829);
  assert.match(value, /^\d{6}$/);
  assert.equal(newPairingCode(() => 0.999999), '999999');
  const prompt = setupPrompt('482913');
  for (const part of ['Taku Relay', '482 913', 'taku-relay login so I can sign in to my Taku account in the browser',
    'taku-relay login --device', '127.0.0.1:47928', 'taku-relay expose steward 127.0.0.1:47928', 'taku-relay service install',
    'which project folders to share']) assert.ok(prompt.includes(part), part);
  assert.deepEqual(setupPromptParts('482913').filter(part => part.strong).map(part => part.text), ['Taku Relay', '482 913', 'Taku account']);
  assert.equal(spacedCode('482913'), '482 913');
  assert.match(approvePrompt('105277'), /open the bridge's pairing with code 105 277/);
  assert.doesNotMatch(prompt, /Melo/);
});

test('B: after copying, the phone binds the computer that shows up with the same code, then opens its folders', () => {
  const known = new Set(['old']);
  const machines = [machine('old'), machine('bound', {computerId: 'c1'}), machine('off', {online: false}),
    machine('gone', {status: 'revoked'}), machine('new')];
  assert.equal(arrivalCandidate(machines, known, new Set()).id, 'new');
  assert.equal(arrivalCandidate(machines, known, new Set(['new'])).id, 'old');
  assert.equal(arrivalCandidate(machines, known, new Set(['new', 'old'])), null);
  assert.equal(arrivalCandidate([machine('s', {status: 'suspended'})], new Set(), new Set()), null);
  // Not ready yet (bridge not exposed or not pairing): keep polling. Refused: stop for that computer.
  for (const code of ['PAIRING_INACTIVE', 'TARGET_NOT_FOUND', 'MACHINE_OFFLINE', 'UNREACHABLE', 'TIMEOUT', 'HTTP_502']) {
    assert.equal(bindRetry(new BridgeError('x', code)), 'retry', code);
  }
  assert.equal(bindRetry(new BridgeError('x', 'INVALID_CODE')), 'rejected');
  assert.equal(bindRetry(new BridgeError('x', 'HTTP_401', 401)), 'rejected');
  assert.equal(bindRetry(new BridgeError('x', 'STEWARD_PAIR_REQUIRED')), 'needsCode');
  assert.equal(bindRetry(new BridgeError('x', 'MACHINE_REVOKED')), 'failed');
  assert.equal(bindRetry(new Error('boom')), 'failed');
  assert.equal(isRejectedPairingCode(new BridgeError('Code expired', 'UNAUTHORIZED', 401)), true);
  assert.deepEqual([
    setupStep({copied: false, arriving: null, bound: false}), setupStep({copied: true, arriving: null, bound: false}),
    setupStep({copied: true, arriving: 'm', bound: false}), setupStep({copied: true, arriving: 'm', bound: true}),
  ], [0, 1, 2, 3]);
  const hub = code('RelayHub.tsx');
  assert.match(hub, /const candidate = arrivalCandidate\(machines, known\.current, refused\);/);
  assert.match(hub, /const computer = await relayPair\.bind\(candidate\.id, code\.value\);\s*if \(!stopped\) await bound\(computer\.computerId, true\);/);
  assert.match(hub, /setInterval\(\(\) => \{ void tick\(\); \}, ARRIVAL_POLL_MS\)/);
  // The baseline is the account as it was when the prompt was copied.
  assert.match(hub, /if \(!copied\) known\.current = new Set\(\(relay\.machines \?\? \[\]\)\.map\(machine => machine\.id\)\);/);
  // A fresh pairing goes straight to the real Shared folders flow.
  const panel = code('MyProjectsPanel.tsx');
  assert.match(panel, /if \(fresh\) setView\(\{kind: 'folders', computerId, closeTo: LIST\}\);/);
  assert.match(panel, /<SharedFolders key=\{effective\.computerId\} computerId=\{effective\.computerId\}/);
  assert.match(code('SharedFolders.tsx'), /steward\.setProjectShared\(computerId, project\.id, shared\)/);
});

test('A: one tray of computers, the action at the end of each row', () => {
  const rows = computerRows([
    machine('mbp', {displayName: 'MacBook Pro', os: 'darwin', computerId: 'c-mbp'}),
    machine('mini', {displayName: 'Mac mini', os: 'darwin'}),
    machine('build', {displayName: 'build-server', online: false, lastSeenAt: new Date(NOW - 2 * 3_600_000).toISOString()}),
    machine('held', {status: 'suspended'}),
    machine('gone', {status: 'revoked'}),
  ], [{computerId: 'c-mbp', name: 'MacBook Pro', os: 'macOS', relay: true}, {computerId: 'lan', name: 'Studio', os: 'macOS', relay: false}],
  id => id !== 'lan');
  assert.deepEqual(rows.map(row => [row.name, row.state, rowAction(row)]), [
    ['MacBook Pro', 'connected', 'open'], ['Mac mini', 'online', 'connect'], ['build-server', 'offline', 'restart'],
    ['held.local', 'suspended', null], ['Studio', 'offline', null],
  ]);
  assert.deepEqual(rows.slice(0, 3).map(row => rowStatus(row, NOW, 'list')), [
    {text: 'Connected · macOS', tone: 'ok'}, {text: 'Online · macOS', tone: 'ok'}, {text: 'Offline · seen 2 h ago', tone: 'idle'},
  ]);
  // A binding this phone no longer holds reads as not connected.
  assert.equal(computerRows([machine('mbp', {computerId: 'c-mbp'})], [], () => true)[0].state, 'online');
  assert.equal(quotaLine(quota), '3 of 10 · Standard');
  assert.equal(quotaLine({...quota, used: 11, effectivePlan: 'free', overLimit: true}), '11 of 10 · Free · Over limit');
  assert.equal(osLabel('linux'), 'Linux');
  assert.equal(machineName({displayName: '', hostname: ''}), 'Computer');
  assert.equal(RESTART_COMMAND, 'taku-relay service start');
  const hub = code('RelayHub.tsx');
  assert.match(hub, /<SectionHead title="Computers" count=\{rows\.length\} right=\{relay\.quota \? quotaLine\(relay\.quota\) : undefined\}/);
  assert.match(hub, /<GlassDrawer icon="plus" title="Add another computer" onPress=\{onAdd\}/);
  assert.match(hub, /<PillButton label="Connect" size="sm" minWidth=\{92\}/);
  assert.match(hub, /<PillButton label="Open" size="sm" minWidth=\{92\} onPress=\{\(\) => onOpen\(row\.computerId!\)\}/);
  assert.match(hub, /Clipboard\.setStringAsync\(RESTART_COMMAND\)/);
});

test('the account chip shows the signed-in account, masked, or just Taku account; nothing is hard-coded', () => {
  assert.deepEqual(accountLabel('melo.mei@example.com'), {initial: 'M', label: 'me•••@example.com'});
  assert.deepEqual(accountLabel('ab@example.com'), {initial: 'A', label: 'a•••@example.com'});
  assert.equal(accountLabel(''), null);
  assert.equal(accountLabel(null), null);
  assert.equal(accountLabel('broken@'), null);
  const kit = code('ComputerKit.tsx');
  assert.match(kit, /\{account \? <View style=\{kit\.avatar\}>[\s\S]*?: <ProjectsMark size=\{22\}\/>\}/);
  assert.match(kit, />Taku account<\/Text>/);
  assert.match(code('useRelayAccount.ts'), /callAgent<\{email\?: string \| null\}>\('takuAccountRead'\)\.catch\(\(\) => null\)/);
  assert.match(code('useRelayAccount.ts'), /setAccount\(accountLabel\(state\?\.email\)\)/);
  for (const file of readdirSync(new URL('./', import.meta.url)).filter(name => /\.tsx?$/.test(name))) {
    assert.doesNotMatch(code(file), /\bMelo\b/, file);
  }
});

test('D: STEWARD_PAIR_REQUIRED opens the approval inside that computer\'s tile, polls, and can take the computer\'s code', () => {
  const hub = code('RelayHub.tsx');
  assert.match(hub, /if \(bindRetry\(failure\) !== 'needsCode'\) throw failure;\s*startApproval\(machine\);/);
  assert.match(hub, /<Opening open=\{!!approval\}>/);
  assert.match(hub, /approval \? \{text: 'Waiting for approval', tone: 'wait' as const\}/);
  // Copy → the phone tries its own code every 3 s until the computer's bridge takes it.
  assert.match(hub, /Clipboard\.setStringAsync\(approvePrompt\(current\.code\)\)/);
  assert.match(hub, /const computer = await relayPair\.bind\(machineId, value\);/);
  assert.match(hub, /Waiting for \$\{name\} to approve…/);
  // Or the code the computer shows.
  assert.match(hub, /\{label: 'Enter a code instead', onPress: \(\) => onChange\(\{mode: 'enter'/);
  assert.match(hub, /const computer = await relayPair\.bind\(current\.machineId, current\.pin\);/);
  assert.match(hub, /<PillButton label="Confirm" minWidth=\{104\}/);
  // Manage computers hands a computer that needs approval to the list.
  assert.match(code('ManageComputers.tsx'), /if \(bindRetry\(failure\) !== 'needsCode'\) throw failure;\s*onApprove\(machine\.id\);/);
});

test('E: no browser, a device code or a taku-relay QR, always reviewed by name, fingerprint and quota before approval', () => {
  assert.equal(deviceCodeInput('abcd efgh'), 'ABCD-EFGH');
  assert.equal(deviceCodeInput('ab-c'), 'ABC');
  assert.equal(deviceCodeInput('abcd-efgh-ij'), 'ABCD-EFGH');
  assert.equal(deviceCodeReady('ABCD-EFGH'), true);
  assert.equal(deviceCodeReady('ABCD-EFG'), false);
  const hub = code('RelayHub.tsx');
  assert.match(hub, /<GlassDrawer icon="terminal" title="No browser on that computer\?" open=\{deviceOpen\}/);
  assert.match(hub, /<CommandBox command=\{DEVICE_LOGIN_COMMAND\}/);
  assert.match(hub, /setInspection\(await relayPair\.inspect\(input\)\);/);
  assert.match(hub, /\{inspection \? <Review inspection=\{inspection\}/);
  const review = hub.slice(hub.indexOf('function Review('), hub.indexOf('function Scanner('));
  assert.match(review, /\{inspection\.keyThumbprint\}/);
  assert.match(review, /\[inspection\.hostname, inspection\.os, inspection\.arch\]/);
  assert.match(review, /quotaLine\(quota\)/);
  assert.match(review, /<PillButton label="Approve" busy=\{busy === 'decide'\} disabled=\{full \|\| !!busy\}/);
  assert.match(hub, /await relayPair\.decide\(current\.inspection, approve\);/);
  const scanner = hub.slice(hub.indexOf('function Scanner('));
  assert.match(scanner, /if \(!data\.startsWith\('taku-relay:'\) \|\| !relayPair\.scan\(data\)\)/);
  assert.match(scanner, /useCameraPermissions\(\)/);
  // An opened or scanned link waits natively and is reviewed the same way.
  assert.match(hub, /void inspect\(pending\.code\);/);
});

test('F: disconnect waits 5 s for Undo; unlink asks first in a dialog about every device', async t => {
  t.mock.timers.enable({apis: ['setTimeout']});
  const done = [];
  const undone = deferred(() => done.push('undone'), DISCONNECT_UNDO_MS);
  assert.equal(undone.cancel(), true);
  t.mock.timers.tick(DISCONNECT_UNDO_MS);
  deferred(() => done.push('committed'), DISCONNECT_UNDO_MS);
  t.mock.timers.tick(DISCONNECT_UNDO_MS - 1);
  assert.deepEqual(done, []);
  t.mock.timers.tick(1);
  const flushed = deferred(() => done.push('flushed'), DISCONNECT_UNDO_MS);
  flushed.flush();
  assert.equal(flushed.cancel(), false);
  t.mock.timers.tick(DISCONNECT_UNDO_MS);
  assert.deepEqual(done, ['committed', 'flushed']);

  const [bound, unbound, local] = computerRows([machine('m', {computerId: 'c', preview: true}), machine('n')],
    [{computerId: 'c', name: 'C', os: '', relay: true}, {computerId: 'lan', name: 'L', os: '', relay: false}], () => true);
  assert.deepEqual(manageActions(bound), ['folders', 'rename', 'preview', 'disconnect', 'unlink']);
  assert.deepEqual(manageActions(unbound), ['rename', 'unlink']);
  assert.deepEqual(manageActions(local), ['folders', 'disconnect']);
  assert.deepEqual([bound, unbound].map(row => rowStatus(row, NOW, 'manage').text), ['Connected on this phone', 'Online · not on this phone']);

  const manage = code('ManageComputers.tsx');
  assert.match(manage, /const pending = deferred\(\(\) => \{[\s\S]*?steward\.removeComputer\(computerId\)[\s\S]*?\}, DISCONNECT_UNDO_MS\);/);
  assert.match(manage, /<UndoBar message=\{undo\}/);
  assert.match(manage, /for \(const pending of disconnects\.current\.values\(\)\) pending\.flush\(\);/);
  assert.match(manage, /const result = await relayPair\.unlink\(machine\.id\);/);
  const dialog = manage.slice(manage.indexOf('function UnlinkDialog('));
  assert.match(dialog, /<Modal visible=\{!!row\}/);
  assert.match(dialog, /From your Taku account, on every device/);
  assert.match(dialog, /Every phone, preview and service that reaches it through Relay disconnects now\./);
  assert.match(dialog, /<PillButton label="Unlink" variant="danger" busy=\{busy\}/);
  // Rename, Preview and Shared folders reach the real calls.
  assert.match(manage, /await relayPair\.rename\(target\.id, name\);/);
  assert.match(manage, /await relayPair\.preview\(id\);/);
  assert.match(manage, /if \(action === 'folders' && row\.computerId\) onFolders\(row\.computerId\);/);
  // Native disconnect drops the Relay binding too, and nothing on the account.
  const bridge = readFileSync(new URL('../../modules/taku-home/android/src/main/java/org/agentos/agent/home/steward/StewardBridge.kt', import.meta.url), 'utf8');
  const remove = bridge.slice(bridge.indexOf('  fun remove(id: String)'), bridge.indexOf('  fun approvalVersion('));
  assert.match(remove, /StewardComputers\.removeRelayComputer\(context, id\)/);
  assert.doesNotMatch(remove, /relay\.control|machines\/revoke|relay\.revoke/);
});

test('the four-way choice and every LAN pairing entry are gone', () => {
  const dir = new URL('./', import.meta.url);
  const sources = readdirSync(dir).filter(name => /\.tsx?$/.test(name)).map(name => [name, code(name)]);
  for (const [file, source] of sources) {
    for (const gone of ['Use Taku Relay away from home', 'Enter the environment’s address', 'Pair with a QR code', 'discoverComputer',
      'pairComputer', 'watchPairingDiscovery', 'DEFAULT_BRIDGE_URL', 'parsePairingQr', 'normalizeBaseUrl', 'taku-bridge://']) {
      assert.ok(!source.includes(gone), `${file}: ${gone}`);
    }
  }
  assert.ok(!readdirSync(dir).includes('Onboarding.tsx'));
  assert.ok(!readdirSync(dir).includes('RelayPanel.tsx'));
});

test('inner boxes take the 8 dp radius; motion uses AutoHeight and honours Remove animations', () => {
  const kit = code('ComputerKit.tsx');
  for (const name of ['cmd', 'excerpt', 'codeBar', 'field', 'fingerprint']) {
    assert.match(kit, new RegExp(`\\b${name}: \\{[^}]*borderRadius: 8`), name);
  }
  assert.match(kit, /tile: \{padding: 8, borderRadius: TILE\.radius/);
  assert.match(kit, /tray: \{padding: TILE\.inset, gap: TILE\.gap, borderRadius: TILE\.trayRadius/);
  assert.match(code('RelayHub.tsx'), /camera: \{[^}]*borderRadius: 8/);
  assert.match(code('SessionCards.tsx'), /field: \{[^}]*borderRadius: 8/);
  for (const file of ['RelayHub.tsx', 'ManageComputers.tsx', 'ComputerKit.tsx', 'MyProjectsPanel.tsx']) {
    assert.doesNotMatch(code(file), /LayoutAnimation/, file);
  }
  assert.match(kit, /<AutoHeight appear=\{open\} leaving=\{!open\} onLeft=\{\(\) => setMounted\(false\)\}>/);
  assert.match(kit, /<Chevron open=\{!!open\} color=\{kitInk\.drawer\}\/>/);
  const motion = code('Motion.tsx');
  assert.match(motion, /AccessibilityInfo\.isReduceMotionEnabled\(\)/);
  assert.match(motion, /const duration = live\.current\.reduced \? 0 : planned;/);
  assert.match(code('MyProjectsPanel.tsx'), /<Chevron open=\{open\} color="#5B677A"\/>/);
  assert.match(code('ui.tsx'), /minHeight: height, minWidth, paddingHorizontal: inset/);
});
