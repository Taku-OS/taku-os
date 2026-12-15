import test from 'node:test';
import assert from 'node:assert/strict';
import {formatLiveTemplate, liveConnectionBanner, liveVideoLabel, liveVideoStatus, liveVideoSupported, nextVideoSource} from './liveVideo.ts';

test('video button toggles screen sharing on and off', () => {
  assert.equal(nextVideoSource('none'), 'screen');
  assert.equal(nextVideoSource('screen'), 'none');
});

test('starting video requires an active connection and stopping remains available during reconnect', () => {
  assert.equal(liveVideoSupported('moss-live', 'active', false), true);
  assert.equal(liveVideoSupported('moss-live', 'active', true), false);
  assert.equal(liveVideoSupported('moss-live', 'connecting', false), false);
  assert.equal(liveVideoSupported('moss-live', 'connecting', false, 'screen'), true);
  assert.equal(liveVideoSupported('moss-live', 'active', true, 'screen'), true);
  assert.equal(liveVideoSupported('gemini-live', 'active', false), false);
  assert.equal(liveVideoSupported(null, 'active', false), false);
});

test('labels describe the next action', () => {
  assert.equal(liveVideoLabel('none', false), 'liveVideoUnavailable');
  assert.equal(liveVideoLabel('none', true), 'liveVideoShareScreen');
  assert.equal(liveVideoLabel('screen', true), 'liveVideoStop');
});

test('video status reflects switching, active, throttle, FLAG_SECURE mask and permission errors', () => {
  assert.equal(liveVideoStatus({source: 'none', active: false, masked: false, reason: null, phase: 'off'}), null);
  assert.deepEqual(liveVideoStatus({source: 'screen', active: false, masked: false, reason: null, phase: 'switching'}),
    {key: 'liveVideoSwitchingScreen', tone: 'normal'});
  assert.deepEqual(liveVideoStatus({source: 'screen', active: true, masked: false, reason: null, phase: 'active'}),
    {key: 'liveVideoSharingScreen', tone: 'normal'});
  assert.deepEqual(liveVideoStatus({source: 'screen', active: false, masked: false, reason: 'NETWORK_THROTTLED', phase: 'paused'}),
    {key: 'liveVideoThrottled', tone: 'warn'});
  assert.deepEqual(liveVideoStatus({source: 'screen', active: false, masked: true, reason: 'FLAG_SECURE', phase: 'masked'}),
    {key: 'liveVideoMaskedSecure', tone: 'warn'});
  assert.deepEqual(liveVideoStatus({source: 'screen', active: false, masked: true, reason: 'SENSITIVE_APP', phase: 'masked'}),
    {key: 'liveVideoMaskedSensitive', tone: 'warn'});
  assert.deepEqual(liveVideoStatus({source: 'none', active: false, masked: false, reason: 'PERMISSION_DENIED', phase: 'error'}),
    {key: 'liveVideoPermissionDenied', tone: 'error'});
  assert.deepEqual(liveVideoStatus({source: 'none', active: false, masked: false, reason: 'SCREENSHOTS_OFF', phase: 'error'}),
    {key: 'liveVideoScreenshotsOff', tone: 'warn', action: 'screenshotSettings'});
  assert.deepEqual(liveVideoStatus({source: 'none', active: false, masked: false, reason: 'SCREENSHOT_UNAVAILABLE', phase: 'error'}),
    {key: 'liveVideoFailed', tone: 'error'});
});

test('connection banner maps connecting, reconnecting, signal quality and distinct error codes', () => {
  const base = {
    sessionId: 's1', sequence: 1, generation: 1, threadId: 't1', lifecycle: 'connecting', provider: 'moss-live',
    muted: false, capturing: false, speech: false, playback: {state: 'stopped', responseId: null},
    input: null, output: null, levels: [], task: null, error: null, setup: null,
  };
  assert.deepEqual(liveConnectionBanner(base), {key: 'liveConnecting', tone: 'normal', action: null});
  assert.deepEqual(liveConnectionBanner({...base, connection: {phase: 'reconnecting', attempt: 2, maxAttempts: 3, rttMs: null, quality: 'unknown', uploadQueueBytes: 0}}),
    {key: 'liveReconnecting', params: {attempt: 2, max: 3}, tone: 'warn', action: null});
  assert.deepEqual(liveConnectionBanner({...base, lifecycle: 'failed', error: 'PROVIDER_BILLING'}),
    {key: 'liveErrBilling', tone: 'error', action: 'audioSettings'});
  assert.deepEqual(liveConnectionBanner({...base, lifecycle: 'failed', error: 'PROVIDER_AUTH_FAILED'}),
    {key: 'liveErrAuth', tone: 'error', action: 'audioSettings'});
  assert.deepEqual(liveConnectionBanner({...base, lifecycle: 'failed', error: 'PROVIDER_REJECTED'}),
    {key: 'liveErrRejected', tone: 'error', action: 'audioSettings'});
  assert.deepEqual(liveConnectionBanner({...base, lifecycle: 'disconnected', error: 'CONNECT_TIMEOUT'}),
    {key: 'liveErrTimeout', tone: 'error', action: 'reconnect'});
  assert.deepEqual(liveConnectionBanner({...base, lifecycle: 'active', connection: {phase: 'connected', attempt: 0, maxAttempts: 0, rttMs: 32, quality: 'good', uploadQueueBytes: 0}}),
    {key: 'liveSignalGood', params: {rtt: 32}, tone: 'normal', action: null});
  assert.deepEqual(liveConnectionBanner({...base, lifecycle: 'active', connection: {phase: 'connected', attempt: 0, maxAttempts: 0, rttMs: 480, quality: 'poor', uploadQueueBytes: 0}}),
    {key: 'liveSignalWeak', params: {rtt: 480}, tone: 'warn', action: null});
  // CON-477: MOSS-Live reconnects in the engine while the session stays active; stale RTT is not shown.
  assert.deepEqual(liveConnectionBanner({...base, lifecycle: 'active', connection: {phase: 'reconnecting', attempt: 0, maxAttempts: 0, rttMs: 32, quality: 'good', uploadQueueBytes: 0}}),
    {key: 'liveReconnectingEngine', tone: 'warn', action: null});
  // R1-m1: the whole reconnecting -> handshaking sequence keeps saying so; only connected shows the RTT.
  for (const phase of ['reconnecting', 'connecting', 'handshaking']) {
    assert.deepEqual(liveConnectionBanner({...base, lifecycle: 'active', connection: {phase, attempt: 0, maxAttempts: 0, rttMs: 32, quality: 'good', uploadQueueBytes: 0}}),
      {key: 'liveReconnectingEngine', tone: 'warn', action: null}, phase);
  }
  assert.deepEqual(liveConnectionBanner({...base, lifecycle: 'active', connection: {phase: 'connected', attempt: 0, maxAttempts: 0, rttMs: 32, quality: 'good', uploadQueueBytes: 0}}),
    {key: 'liveSignalGood', params: {rtt: 32}, tone: 'normal', action: null});
  // A reconnect budget that ran out ends the call with NETWORK_FAILED, offered as a reconnect.
  assert.deepEqual(liveConnectionBanner({...base, lifecycle: 'failed', error: 'NETWORK_FAILED'}),
    {key: 'liveErrNetwork', tone: 'error', action: 'reconnect'});
  assert.equal(formatLiveTemplate('Reconnecting ({attempt}/{max})…', {attempt: 1, max: 3}), 'Reconnecting (1/3)…');
});

test('the Live disclosures name the shared screen and where it goes', async () => {
  const {chatText} = await import('./chatText.ts');
  const en = chatText('en'), zh = chatText('zh');
  assert.match(en('liveDisclosureMoss'), /screen/);
  assert.match(en('liveDisclosureMoss'), /MOSI/);
  assert.match(en('liveDisclosure'), /screen/);
  assert.match(zh('liveDisclosureMoss'), /屏幕/);
  assert.match(zh('liveDisclosure'), /屏幕/);
  assert.match(en('liveVideoShareScreen'), /MOSI/);
  assert.match(zh('liveVideoShareScreen'), /MOSI/);
});
