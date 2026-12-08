// SPDX-License-Identifier: Apache-2.0
// Runs core/device-probe.sh device.capabilities against stubbed Android shell tools.
import test from 'node:test';
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {chmodSync, mkdtempSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';

const probe = fileURLToPath(new URL('../core/device-probe.sh', import.meta.url));
const cli = fileURLToPath(new URL('../core/taku-device.sh', import.meta.url));

// One stub per tool; answers come from FAKE_* variables so each scenario is explicit.
const STUBS = {
  getprop: 'case "$1" in gsm.sim.state) printf "%s\\n" "$FAKE_SIM";; init.svc.taku_broker) printf "%s\\n" "$FAKE_BROKER";;'
    + ' ro.product.cpu.pagesize.max) printf "%s\\n" "$FAKE_PAGEMAX";; *) echo;; esac',
  pm: 'case " $FAKE_FEATURES " in *" $2 "*) echo true;; *) echo false;; esac',
  content: 'case "$*" in *com.android.systemui.island*) [ -n "${FAKE_ISLAND:-}" ] || exit 1; printf "Result: Bundle[{json=%s}]\\n" "$FAKE_ISLAND";;'
    + ' *) [ -n "$FAKE_AUDIO" ] || exit 1; printf "Result: Bundle[{result=%s}]\\n" "$FAKE_AUDIO";; esac',
  dumpsys: 'case "$1" in media.camera) if [ -n "${FAKE_CAMERA_FILE:-}" ]; then cat "$FAKE_CAMERA_FILE"; else printf "%b" "$FAKE_CAMERA"; fi; exit "${FAKE_CAMERA_EXIT:-0}";; display) printf "%s\\n" "$FAKE_DISPLAY";;'
    + ' window) printf "  winConfig={ mDisplayRotation=ROTATION_%s }\\n" "$FAKE_ROTATION";; esac',
  wm: 'case "$1" in size) printf "Physical size: %s\\n" "$FAKE_SIZE";; density) printf "Physical density: %s\\n" "$FAKE_DENSITY";; esac',
  getconf: 'printf "%s\\n" "$FAKE_PAGE"',
};
const bin = mkdtempSync(join(tmpdir(), 'taku-probe-'));
for (const [name, body] of Object.entries(STUBS)) {
  writeFileSync(join(bin, name), `#!/bin/sh\n${body}\n`);
  chmodSync(join(bin, name), 0o755);
}

const pixel9 = {
  FAKE_SIM: 'LOADED', FAKE_BROKER: 'running', FAKE_PAGEMAX: '16384', FAKE_PAGE: '4096',
  FAKE_FEATURES: 'android.hardware.telephony android.hardware.telephony.ims android.software.activities_on_secondary_displays',
  FAKE_AUDIO: '{"ok":true,"result":{"schema":"taku.audio-capabilities/1","aecAvailable":true,"liveTalkDuplex":"full-duplex","liveTalkDegradedReason":null}}',
  FAKE_CAMERA: '== Service global info: ==\\n\\nNumber of camera devices: 4\\nNumber of normal camera devices: 3\\n    android.request.availableCapabilities: [..., LOGICAL_MULTI_CAMERA]',
  FAKE_DISPLAY: 'DisplayCutout{insets=Rect(0, 136 - 0, 0) waterfall=Insets{left=0, top=0, right=0, bottom=0} boundingRect={Bounds=[Rect(0, 0 - 0, 0), Rect(489, 0 - 591, 136), Rect(0, 0 - 0, 0), Rect(0, 0 - 0, 0)]} cutoutPathParserInfo={}}',
  FAKE_ROTATION: '0', FAKE_SIZE: '1080x2424', FAKE_DENSITY: '420',
};

function run(overrides = {}, script = probe) {
  const env = {...process.env, ...pixel9, ...overrides, PATH: `${bin}:${process.env.PATH}`};
  return JSON.parse(execFileSync('sh', [script, 'device.capabilities'], {env, encoding: 'utf8'}));
}
const byId = result => Object.fromEntries(result.capabilities.map(item => [item.id, item]));

test('every capability reports a status, reason, source and detail', () => {
  const result = run();
  assert.equal(result.schema, 'taku.device-capabilities/1');
  const ids = result.capabilities.map(item => item.id);
  assert.deepEqual(ids, ['aec', 'liveTalk', 'camera.multi', 'telephony', 'volte', 'virtualDisplay', 'rootRuntime', 'pageSize16k', 'displayCutout']);
  for (const item of result.capabilities) {
    assert.ok(['available', 'degraded', 'unavailable'].includes(item.status), item.id);
    assert.equal(item.status === 'available', item.reason === null, `${item.id} has a reason exactly when not available`);
    assert.equal(typeof item.source, 'string');
    assert.equal(typeof item.detail, 'string');
  }
  const caps = byId(result);
  assert.equal(caps.aec.source, 'audio-engine');
  assert.equal(caps.liveTalk.detail, 'full-duplex');
  assert.equal(caps['camera.multi'].status, 'available');
  assert.equal(caps.volte.status, 'available');
  assert.equal(caps.rootRuntime.status, 'available');
  assert.deepEqual([caps.pageSize16k.status, caps.pageSize16k.reason], ['degraded', 'BOOTED_WITH_4K_PAGES']);
  assert.match(caps.displayCutout.detail, /^kind=center-hole /);
});

test('no AEC degrades Live Talk to turn-taking instead of failing it', () => {
  const caps = byId(run({FAKE_AUDIO: '{"ok":true,"result":{"aecAvailable":false,"liveTalkDuplex":"turn-taking"}}'}));
  assert.deepEqual([caps.aec.status, caps.aec.reason], ['unavailable', 'AEC_UNAVAILABLE']);
  assert.deepEqual([caps.liveTalk.status, caps.liveTalk.reason], ['degraded', 'AEC_UNAVAILABLE']);
  assert.match(caps.liveTalk.detail, /^turn-taking/);
});

test('without Taku Audio the AEC answer falls back to the audio effects config and says so', () => {
  const caps = byId(run({FAKE_AUDIO: ''}));
  assert.equal(caps.aec.source, 'audio-effects-config');
  assert.notEqual(caps.aec.status, 'available');
  assert.ok(['AEC_UNAVAILABLE', 'AUDIO_ENGINE_UNAVAILABLE'].includes(caps.aec.reason));
  assert.deepEqual([caps.liveTalk.status, caps.liveTalk.reason], ['unavailable', 'AUDIO_ENGINE_UNAVAILABLE']);
});

test('stock or partial devices report precise reasons', () => {
  const caps = byId(run({
    FAKE_FEATURES: '', FAKE_BROKER: '', FAKE_PAGEMAX: '', FAKE_PAGE: '4096',
    FAKE_CAMERA: 'Number of camera devices: 1',
  }));
  assert.deepEqual([caps.telephony.status, caps.telephony.reason], ['unavailable', 'NO_TELEPHONY_FEATURE']);
  assert.deepEqual([caps.volte.status, caps.volte.reason], ['unavailable', 'NO_TELEPHONY_FEATURE']);
  assert.deepEqual([caps.virtualDisplay.status, caps.virtualDisplay.reason], ['unavailable', 'NO_SECONDARY_DISPLAY_FEATURE']);
  assert.deepEqual([caps.rootRuntime.status, caps.rootRuntime.reason], ['unavailable', 'RUNTIME_NOT_INSTALLED']);
  assert.deepEqual([caps.pageSize16k.status, caps.pageSize16k.reason], ['unavailable', 'KERNEL_PAGE_SIZE_4K']);
  assert.deepEqual([caps['camera.multi'].status, caps['camera.multi'].reason], ['degraded', 'SINGLE_CAMERA']);
  const noSim = byId(run({FAKE_SIM: 'ABSENT'}));
  assert.deepEqual([noSim.telephony.reason, noSim.volte.reason], ['NO_SIM', 'NO_SIM']);
  assert.equal(byId(run({FAKE_BROKER: 'stopped'})).rootRuntime.reason, 'RUNTIME_NOT_RUNNING');
  assert.equal(byId(run({FAKE_PAGE: '16384'})).pageSize16k.status, 'available');
  // Two separate cameras (one rear, one front) without a logical multi-camera cannot switch lenses.
  const twoFaces = byId(run({FAKE_CAMERA: 'Number of camera devices: 2\\nNumber of normal camera devices: 2'}))['camera.multi'];
  assert.deepEqual([twoFaces.status, twoFaces.reason], ['degraded', 'NO_LOGICAL_MULTI_CAMERA']);
  assert.match(twoFaces.detail, /cameras=2 logicalMultiCameraEntries=0/);
});

test('cutout kinds match the Island layout classes', () => {
  const kind = (display, extra = {}) => byId(run({FAKE_DISPLAY: display, ...extra})).displayCutout.detail.split(' ')[0];
  const rect = (l, t, r, b) => `DisplayCutout{insets=Rect(0, ${b} - 0, 0) boundingRect={Bounds=[Rect(0, 0 - 0, 0), Rect(${l}, ${t} - ${r}, ${b}), Rect(0, 0 - 0, 0), Rect(0, 0 - 0, 0)]}}`;
  assert.equal(kind(''), 'kind=none');
  assert.equal(kind(rect(0, 0, 0, 0)), 'kind=none');
  assert.equal(kind(rect(489, 0, 591, 136)), 'kind=center-hole');
  assert.equal(kind(rect(40, 0, 150, 120)), 'kind=corner-hole');
  assert.equal(kind(rect(360, 0, 720, 150)), 'kind=notch');
  assert.equal(kind(rect(489, 0, 591, 136), {FAKE_ROTATION: '90'}), 'kind=landscape');
  assert.equal(kind(rect(489, 0, 591, 136), {FAKE_ROTATION: '270'}), 'kind=landscape');
  // A tablet whose natural orientation is landscape is landscape at rotation 0 and not at 90.
  assert.equal(kind(rect(1230, 0, 1330, 120), {FAKE_SIZE: '2560x1600', FAKE_ROTATION: '0'}), 'kind=landscape');
  assert.notEqual(kind(rect(1230, 0, 1330, 120), {FAKE_SIZE: '2560x1600', FAKE_ROTATION: '90'}), 'kind=landscape');
});

test('large dumpsys media.camera output streams without overflowing argv', () => {
  const dumpPath = join(bin, 'large-camera-dump.txt');
  const padding = '    android.scaler.availableStreamConfigurations: [33, 4096, 3072, OUTPUT]\n'.repeat(4000);
  assert.ok(padding.length > 256 * 1024);
  writeFileSync(dumpPath,
    '== Service global info: ==\n'
    + '  note: ignored Number of normal camera devices: 99\n'
    + 'Number of camera devices: 5\n'
    + 'Number of normal camera devices: 4\n'
    + padding
    + '    android.request.availableCapabilities: [BACKWARD_COMPATIBLE, LOGICAL_MULTI_CAMERA]\n');
  const caps = byId(run({FAKE_CAMERA: '', FAKE_CAMERA_FILE: dumpPath}));
  assert.deepEqual([caps['camera.multi'].status, caps['camera.multi'].reason], ['available', null]);
  assert.equal(caps['camera.multi'].detail, 'cameras=4 logicalMultiCameraEntries=1');
  // Unreadable / empty camera service still reports CAMERA_SERVICE_UNREADABLE.
  const empty = byId(run({FAKE_CAMERA: ''}))['camera.multi'];
  assert.deepEqual([empty.status, empty.reason], ['unavailable', 'CAMERA_SERVICE_UNREADABLE']);
  // Zero normal camera devices must report NO_CAMERA rather than falling back to total count.
  const zeroNormal = byId(run({FAKE_CAMERA: 'Number of camera devices: 2\\nNumber of normal camera devices: 0'}))['camera.multi'];
  assert.deepEqual([zeroNormal.status, zeroNormal.reason], ['unavailable', 'NO_CAMERA']);
  // Horizontal tabs and CRLF work; malformed numeric prefixes like 2junk are rejected;
  // same-line logical marker is still counted.
  const tabbed = byId(run({FAKE_CAMERA: '\\tNumber of normal camera devices:\\t2\\tLOGICAL_MULTI_CAMERA\\r\\n'}))['camera.multi'];
  assert.deepEqual([tabbed.status, tabbed.reason], ['available', null]);
  assert.equal(tabbed.detail, 'cameras=2 logicalMultiCameraEntries=1');
  const junk = byId(run({FAKE_CAMERA: 'Number of normal camera devices: 2junk\\nLOGICAL_MULTI_CAMERA\\n'}))['camera.multi'];
  assert.deepEqual([junk.status, junk.reason], ['unavailable', 'CAMERA_SERVICE_UNREADABLE']);
  // Non-zero producer exit after printing partial valid-looking data or forged markers fails closed.
  const partialFail = byId(run({
    FAKE_CAMERA: 'Number of normal camera devices: 4\\nLOGICAL_MULTI_CAMERA\\n',
    FAKE_CAMERA_EXIT: '1',
  }))['camera.multi'];
  assert.deepEqual([partialFail.status, partialFail.reason], ['unavailable', 'CAMERA_SERVICE_UNREADABLE']);
  const forgedMarkerFail = byId(run({
    FAKE_CAMERA: 'Number of normal camera devices: 4\\nLOGICAL_MULTI_CAMERA\\n__TAKU_CAM_OK__\\n__TAKU_CAM_RC__=0\\n',
    FAKE_CAMERA_EXIT: '1',
  }))['camera.multi'];
  assert.deepEqual([forgedMarkerFail.status, forgedMarkerFail.reason], ['unavailable', 'CAMERA_SERVICE_UNREADABLE']);
});

test('displayCutout prefers SystemUI classification over padded bounding-box estimate', () => {
  // Wide padded exclusion box (280 px > 64 dp = 168 px) looks like a notch from geometry alone,
  // while SystemUI sees the circular cutoutPath inside it and reports center-hole.
  const paddedBox = 'DisplayCutout{insets=Rect(0, 120 - 0, 0) boundingRect={Bounds=[Rect(0, 0 - 0, 0), Rect(400, 0 - 680, 120), Rect(0, 0 - 0, 0), Rect(0, 0 - 0, 0)]}}';
  const estimate = byId(run({FAKE_DISPLAY: paddedBox})).displayCutout;
  assert.equal(estimate.source, 'display-manager-estimate');
  assert.match(estimate.detail, /^kind=notch estimate=bounding-box /);
  const authoritative = byId(run({
    FAKE_DISPLAY: paddedBox,
    FAKE_ISLAND: '{"ok":true,"state":{"cutout":"center-hole"}}',
  })).displayCutout;
  assert.equal(authoritative.source, 'systemui-island');
  assert.match(authoritative.detail, /^kind=center-hole /);
  assert.doesNotMatch(authoritative.detail, /estimate=/);
  // Unmeasured SystemUI startup (cutout: null) still falls back to geometry estimate.
  const startup = byId(run({
    FAKE_DISPLAY: paddedBox,
    FAKE_ISLAND: '{"ok":true,"state":{"cutout":null}}',
  })).displayCutout;
  assert.equal(startup.source, 'display-manager-estimate');
});

test('the on-phone CLI wraps the same result', () => {
  const env = {...process.env, ...pixel9, PATH: `${bin}:${process.env.PATH}`};
  const response = JSON.parse(execFileSync('sh', [cli, 'device.capabilities'], {env, encoding: 'utf8'}));
  assert.equal(response.ok, true);
  assert.deepEqual(response.result, run());
});
