import test from 'node:test';
import assert from 'node:assert/strict';
import {formatLiveTemplate, liveConnectionBanner, liveRobotStatus, liveRobotStopShown, liveStandbyHint, liveVideoChips, liveVideoLabel, liveVideoSources, liveVideoStatus, liveVideoSupported, liveViewfinderActive,
  liveViewfinderNote, liveViewfinderShown, liveViewfinderSize, nextVideoSource, toggleVideoSource} from './liveVideo.ts';
import {chatText} from './chatText.ts';

test('video button toggles screen sharing and never opens the camera', () => {
  assert.equal(nextVideoSource('none'), 'screen');
  // Stopping screen sharing stops video: it must not open the camera or ask for its permission.
  assert.equal(nextVideoSource('screen'), 'none');
  assert.equal(nextVideoSource('camera'), 'none');
});

test('source chips: a plain conversation only gains Camera, robot mode offers both', () => {
  assert.deepEqual(liveVideoChips(false), ['camera']);
  assert.deepEqual(liveVideoChips(undefined), ['camera']);
  assert.deepEqual(liveVideoChips(true), ['screen', 'camera']);
});

test('a source chip turns its source on, and off again only when it is the one running', () => {
  const video = (source, phase) => ({source, active: phase === 'active', masked: false, reason: null, phase});
  for (const chip of ['screen', 'camera']) {
    const other = chip === 'screen' ? 'camera' : 'screen';
    assert.equal(toggleVideoSource(chip, undefined), chip);
    assert.equal(toggleVideoSource(chip, video('none', 'off')), chip);
    assert.equal(toggleVideoSource(chip, video(other, 'active')), chip);
    assert.equal(toggleVideoSource(chip, video(chip, 'active')), 'none');
    assert.equal(toggleVideoSource(chip, video(chip, 'switching')), 'none');
    assert.equal(toggleVideoSource(chip, video(chip, 'masked')), 'none');
    // A source that failed is asked for again rather than switched off.
    assert.equal(toggleVideoSource(chip, video(chip, 'error')), chip);
  }
});

const liveState = (provider, videoSources, lifecycle = 'active', muted = false) => ({provider, lifecycle, muted, ...(videoSources ? {videoSources} : {})});

test('video is offered only on an active, unmuted connection of a provider with a video source', () => {
  // MOSS-Live: the same with the capability table and with a snapshot from before it.
  for (const sources of [['screen', 'camera'], undefined]) {
    assert.equal(liveVideoSupported(liveState('moss-live', sources)), true);
    assert.equal(liveVideoSupported(liveState('moss-live', sources, 'active', true)), false);
    assert.equal(liveVideoSupported(liveState('moss-live', sources, 'connecting')), false);
  }
  // Another provider has video exactly when the table says so.
  assert.equal(liveVideoSupported(liveState('gemini-live', ['screen', 'camera'])), true);
  assert.equal(liveVideoSupported(liveState('gemini-live', ['camera'])), true);
  assert.equal(liveVideoSupported(liveState('gemini-live', ['camera'], 'active', true)), false);
  assert.equal(liveVideoSupported(liveState('gemini-live', ['camera'], 'disconnected')), false);
  assert.equal(liveVideoSupported(liveState('gemini-live', [])), false);
  assert.equal(liveVideoSupported(liveState('fal-grok', [])), false);
  // The table wins over the provider's name, also for MOSS-Live.
  assert.equal(liveVideoSupported(liveState('moss-live', [])), false);
  // Without the field: the rule from before the table.
  assert.equal(liveVideoSupported(liveState('gemini-live')), false);
  assert.equal(liveVideoSupported(liveState('fal-grok')), false);
  assert.equal(liveVideoSupported(liveState(null)), false);
  assert.equal(liveVideoSupported(null), false);
  assert.equal(liveVideoSupported(undefined), false);
});

test('video sources come from the snapshot, in offer order, and fall back to the rule before the table', () => {
  assert.deepEqual(liveVideoSources(liveState('gemini-live', ['camera', 'screen'])), ['screen', 'camera']);
  assert.deepEqual(liveVideoSources(liveState('gemini-live', ['camera'])), ['camera']);
  assert.deepEqual(liveVideoSources(liveState('gemini-live', ['screen', 'hologram'])), ['screen']);
  assert.deepEqual(liveVideoSources(liveState('fal-grok', [])), []);
  assert.deepEqual(liveVideoSources(liveState('moss-live')), ['screen', 'camera']);
  assert.deepEqual(liveVideoSources(liveState('gemini-live')), []);
  // A malformed field is no table.
  assert.deepEqual(liveVideoSources({provider: 'moss-live', videoSources: 'camera'}), ['screen', 'camera']);
  assert.deepEqual(liveVideoSources({provider: 'gemini-live', videoSources: null}), []);
  assert.deepEqual(liveVideoSources(null), []);
});

test('a provider with one video source: the button toggles it, robot mode offers its chip', () => {
  // Camera only: the button opens the camera and no chip repeats it; robot mode shows the Camera chip.
  assert.equal(nextVideoSource('none', ['camera']), 'camera');
  assert.equal(nextVideoSource('camera', ['camera']), 'none');
  assert.deepEqual(liveVideoChips(false, ['camera']), []);
  assert.deepEqual(liveVideoChips(true, ['camera']), ['camera']);
  assert.equal(liveVideoLabel('none', true, ['camera']), 'liveVideoShareCamera');
  assert.equal(liveVideoLabel('camera', true, ['camera']), 'liveVideoStop');
  // Screen only: no Camera chip is offered.
  assert.equal(nextVideoSource('none', ['screen']), 'screen');
  assert.deepEqual(liveVideoChips(false, ['screen']), []);
  assert.deepEqual(liveVideoChips(true, ['screen']), ['screen']);
  assert.equal(liveVideoLabel('none', true, ['screen']), 'liveVideoShareScreen');
  // Both (MOSS-Live, Gemini Live with the table): as without the argument.
  assert.equal(nextVideoSource('none', ['screen', 'camera']), 'screen');
  assert.equal(nextVideoSource('camera', ['screen', 'camera']), 'none');
  assert.deepEqual(liveVideoChips(false, ['screen', 'camera']), ['camera']);
  assert.deepEqual(liveVideoChips(true, ['screen', 'camera']), ['screen', 'camera']);
  assert.equal(liveVideoLabel('none', true, ['screen', 'camera']), 'liveVideoShareScreen');
  // No source: nothing to turn on, nothing offered.
  assert.equal(nextVideoSource('none', []), 'none');
  assert.deepEqual(liveVideoChips(true, []), []);
  assert.equal(liveVideoLabel('none', false, []), 'liveVideoUnavailable');
  for (const language of ['en', 'zh']) assert.ok(chatText(language)('liveVideoShareCamera'));
});

test('labels describe the next action', () => {
  assert.equal(liveVideoLabel('none', false), 'liveVideoUnavailable');
  assert.equal(liveVideoLabel('none', true), 'liveVideoShareScreen');
  assert.equal(liveVideoLabel('screen', true), 'liveVideoStop');
  assert.equal(liveVideoLabel('camera', true), 'liveVideoStop');
  assert.equal(liveVideoLabel('camera', false), 'liveVideoUnavailable');
});

test('camera status: opening, on, masked, unavailable and permission, never described as screen sharing', () => {
  const video = (phase, extra = {}) => ({source: 'camera', active: phase === 'active', masked: phase === 'masked', reason: null, phase, ...extra});
  assert.deepEqual(liveVideoStatus(video('switching')), {key: 'liveVideoSwitchingCamera', tone: 'normal'});
  assert.deepEqual(liveVideoStatus(video('active')), {key: 'liveVideoSharingCamera', tone: 'normal'});
  assert.deepEqual(liveVideoStatus(video('masked')), {key: 'liveVideoMasked', tone: 'normal'});
  assert.deepEqual(liveVideoStatus(video('masked', {reason: 'STANDBY'})), {key: 'liveVideoMaskedStandby', tone: 'normal'});
  assert.deepEqual(liveVideoStatus(video('paused', {reason: 'NETWORK_THROTTLED'})), {key: 'liveVideoThrottled', tone: 'warn'});
  assert.deepEqual(liveVideoStatus(video('error', {reason: 'CAMERA_UNAVAILABLE'})), {key: 'liveVideoCameraUnavailable', tone: 'error'});
  assert.deepEqual(liveVideoStatus(video('error', {reason: 'PERMISSION_DENIED'})), {key: 'liveVideoCameraPermission', tone: 'error'});
  // A refused request comes back with source none; the source that was asked for names the failure.
  const refused = reason => ({source: 'none', active: false, masked: false, reason, phase: 'error'});
  assert.deepEqual(liveVideoStatus(refused('CAMERA_UNAVAILABLE')), {key: 'liveVideoCameraUnavailable', tone: 'error'});
  assert.deepEqual(liveVideoStatus(refused('PERMISSION_DENIED'), 'camera'), {key: 'liveVideoCameraPermission', tone: 'error'});
  assert.deepEqual(liveVideoStatus(refused('PERMISSION_DENIED'), 'screen'), {key: 'liveVideoPermissionDenied', tone: 'error'});
  assert.deepEqual(liveVideoStatus(refused('PERMISSION_DENIED')), {key: 'liveVideoPermissionDenied', tone: 'error'});
  assert.deepEqual(liveVideoStatus(refused('VIDEO_UNSUPPORTED'), 'camera'), {key: 'liveVideoFailed', tone: 'error'});
  for (const language of ['en', 'zh']) {
    for (const key of ['liveVideoSharingCamera', 'liveVideoSwitchingCamera', 'liveVideoCameraUnavailable', 'liveVideoCameraPermission',
      'liveVideoScreenChip', 'liveVideoCameraChip']) assert.ok(chatText(language)(key), `${language} ${key}`);
  }
  assert.equal(chatText('en')('liveVideoSharingCamera'), 'Camera on');
  assert.equal(chatText('zh')('liveVideoSwitchingCamera'), '正在打开相机…');
});

test('E-Stop is on screen for the whole robot-mode conversation, not only while a link is reported', () => {
  const robot = {state: 'moving', reason: '', motion: 'robot_execute_motion'};
  assert.equal(liveRobotStopShown(null), false);
  assert.equal(liveRobotStopShown(undefined), false);
  assert.equal(liveRobotStopShown({}), false);
  assert.equal(liveRobotStopShown({robotMode: false, robot: null}), false);
  // Connecting, reconnecting, disconnected and failed have no link report: the button stays.
  assert.equal(liveRobotStopShown({robotMode: true, robot: null}), true);
  assert.equal(liveRobotStopShown({robotMode: true}), true);
  assert.equal(liveRobotStopShown({robotMode: true, robot}), true);
  // A link report alone (the settings read failed) shows it too.
  assert.equal(liveRobotStopShown({robotMode: false, robot}), true);
  // The capsule still says nothing before the engine reports a state.
  assert.equal(liveRobotStatus(null), null);
});

test('robot capsule shows only what the engine reported, with a tone', () => {
  const robot = (state, reason = '', motion = '') => ({state, reason, motion});
  // Nothing is shown before the engine reports a robot, or for a state this app does not know.
  assert.equal(liveRobotStatus(null), null);
  assert.equal(liveRobotStatus(undefined), null);
  assert.equal(liveRobotStatus(robot('calibrating')), null);
  assert.deepEqual(liveRobotStatus(robot('connecting')), {key: 'liveRobotConnecting', tone: 'normal'});
  assert.deepEqual(liveRobotStatus(robot('ready')), {key: 'liveRobotReady', tone: 'normal'});
  assert.deepEqual(liveRobotStatus(robot('moving', '', 'robot_execute_motion')), {key: 'liveRobotMoving', tone: 'normal'});
  assert.deepEqual(liveRobotStatus(robot('moving', '', 'robot_play_motion')), {key: 'liveRobotMoving', tone: 'normal'});
  assert.deepEqual(liveRobotStatus(robot('moving', '', 'robot_recover')), {key: 'liveRobotRecovering', tone: 'normal'});
  assert.deepEqual(liveRobotStatus(robot('fallen')), {key: 'liveRobotFallen', tone: 'error'});
  assert.deepEqual(liveRobotStatus(robot('stopped')), {key: 'liveRobotStopped', tone: 'warn'});
  assert.deepEqual(liveRobotStatus(robot('unreachable')), {key: 'liveRobotUnreachable', tone: 'error'});
  assert.deepEqual(liveRobotStatus(robot('unauthorized')), {key: 'liveRobotUnauthorized', tone: 'error'});
  // Every phone-side error code has its own copy.
  const reasons = {
    ROBOT_DISABLED: ['liveRobotDisabled', 'warn'], ROBOT_NOT_CONFIGURED: ['liveRobotNotConfigured', 'warn'],
    ROBOT_UNREACHABLE: ['liveRobotUnreachable', 'error'], ROBOT_UNAUTHORIZED: ['liveRobotUnauthorized', 'error'],
    ROBOT_STOPPED: ['liveRobotStopped', 'warn'], ROBOT_NOT_READY: ['liveRobotNotReady', 'warn'],
    ROBOT_REJECTED: ['liveRobotRejected', 'warn'], CAMERA_UNAVAILABLE: ['liveRobotCamera', 'error'],
  };
  for (const [reason, [key, tone]] of Object.entries(reasons)) {
    for (const state of ['connecting', 'ready', 'moving', 'stopped', 'calibrating']) {
      assert.deepEqual(liveRobotStatus(robot(state, reason)), {key, tone}, `${state} ${reason}`);
    }
  }
  // A stop that did not get through is never hidden behind "moving".
  assert.deepEqual(liveRobotStatus(robot('moving', 'ROBOT_UNREACHABLE', 'robot_execute_motion')), {key: 'liveRobotUnreachable', tone: 'error'});
  // A fallen or lost robot is the whole story, whatever reason came with it.
  assert.deepEqual(liveRobotStatus(robot('fallen', 'ROBOT_NOT_READY')), {key: 'liveRobotFallen', tone: 'error'});
  assert.deepEqual(liveRobotStatus(robot('unreachable', 'ROBOT_STOPPED')), {key: 'liveRobotUnreachable', tone: 'error'});
  assert.deepEqual(liveRobotStatus(robot('unauthorized', 'ROBOT_UNREACHABLE')), {key: 'liveRobotUnauthorized', tone: 'error'});
  // An unknown reason code falls back to the state.
  assert.deepEqual(liveRobotStatus(robot('ready', 'SOMETHING_NEW')), {key: 'liveRobotReady', tone: 'normal'});
  // An emergency stop that did not get through is an error whatever the link says, and without a link report.
  const failed = {key: 'liveRobotStopFailed', tone: 'error'};
  for (const code of ['ROBOT_UNREACHABLE', 'ENGINE_UNAVAILABLE', 'INPUT_CLOSED', 'SOMETHING_NEW']) {
    assert.deepEqual(liveRobotStatus(robot('moving', '', 'robot_execute_motion'), code), failed, code);
    assert.deepEqual(liveRobotStatus(robot('ready'), code), failed, code);
    assert.deepEqual(liveRobotStatus(null, code), failed, code);
  }
  assert.deepEqual(liveRobotStatus(robot('moving'), null), {key: 'liveRobotMoving', tone: 'normal'});
  assert.equal(liveRobotStatus(null, null), null);
  assert.equal(liveRobotStatus(undefined, ''), null);
  const keys = ['liveRobotConnecting', 'liveRobotReady', 'liveRobotMoving', 'liveRobotRecovering', 'liveRobotFallen', 'liveRobotStopped', 'liveRobotUnreachable',
    'liveRobotUnauthorized', 'liveRobotDisabled', 'liveRobotNotConfigured', 'liveRobotNotReady', 'liveRobotRejected', 'liveRobotCamera', 'liveRobotStop', 'liveRobotStopShort', 'liveRobotStopFailed'];
  for (const key of keys) {
    assert.ok(chatText('en')(key) && chatText('zh')(key), key);
    assert.ok(chatText('en')(key).length <= 28 && chatText('zh')(key).length <= 14, `${key} stays short`);
  }
  assert.equal(chatText('en')('liveRobotStop'), 'Emergency stop');
  assert.equal(chatText('zh')('liveRobotStop'), '紧急停止');
  assert.equal(chatText('zh')('liveRobotUnreachable'), '机器人 · 无法连接');
});

test('viewfinder: shown for the camera source, lent only while the camera runs, and never a picture after a refusal', () => {
  const video = (source, phase, extra = {}) => ({source, active: phase === 'active', masked: phase === 'masked', reason: null, phase, ...extra});
  for (const value of [null, undefined, video('none', 'off'), video('screen', 'active'), video('none', 'error', {reason: 'CAMERA_UNAVAILABLE'})]) {
    assert.equal(liveViewfinderShown(value), false);
    assert.equal(liveViewfinderActive(value), false);
    assert.equal(liveViewfinderNote(value, {state: 'attached', code: ''}), null);
  }
  const attached = {state: 'attached', code: ''};
  assert.equal(liveViewfinderShown(video('camera', 'switching')), true);
  assert.equal(liveViewfinderActive(video('camera', 'switching')), false);
  assert.deepEqual(liveViewfinderNote(video('camera', 'switching'), attached), {key: 'liveVideoSwitchingCamera', tone: 'normal', retry: false});
  assert.equal(liveViewfinderActive(video('camera', 'masked')), false);
  assert.deepEqual(liveViewfinderNote(video('camera', 'masked'), attached), {key: 'liveViewfinderPaused', tone: 'normal', retry: false});
  const running = video('camera', 'active');
  assert.equal(liveViewfinderActive(running), true);
  // No optimistic picture: the note stays until the engine accepted the surface.
  assert.deepEqual(liveViewfinderNote(running, null), {key: 'liveVideoSwitchingCamera', tone: 'normal', retry: false});
  assert.deepEqual(liveViewfinderNote(running, {state: 'idle', code: ''}), {key: 'liveVideoSwitchingCamera', tone: 'normal', retry: false});
  assert.equal(liveViewfinderNote(running, attached), null);
  assert.deepEqual(liveViewfinderNote(running, {state: 'error', code: 'CAMERA_UNAVAILABLE'}), {key: 'liveVideoCameraUnavailable', tone: 'error', retry: true});
  assert.deepEqual(liveViewfinderNote(running, {state: 'error', code: 'PERMISSION_DENIED'}), {key: 'liveVideoCameraPermission', tone: 'error', retry: true});
  assert.deepEqual(liveViewfinderNote(running, {state: 'error', code: ''}), {key: 'liveViewfinderFailed', tone: 'error', retry: true});
  for (const key of ['liveViewfinder', 'liveViewfinderPaused', 'liveViewfinderFailed']) assert.ok(chatText('en')(key) && chatText('zh')(key), key);
});

test('viewfinder card keeps the upright frame shape: 9:16 upright, 16:9 on its side', () => {
  for (const window of [{width: 412, height: 915}, {width: 360, height: 640}, {width: 600, height: 1400}]) {
    const size = liveViewfinderSize(window);
    assert.ok(Math.abs(size.width / size.height - 9 / 16) < 0.01, JSON.stringify(size));
    assert.ok(size.height >= 180 && size.height <= 340 && size.height <= window.height * 0.5 && size.width < window.width - 32, JSON.stringify(size));
  }
  for (const window of [{width: 915, height: 412}, {width: 640, height: 360}, {width: 1400, height: 600}]) {
    const size = liveViewfinderSize(window);
    assert.ok(Math.abs(size.width / size.height - 16 / 9) < 0.01, JSON.stringify(size));
    assert.ok(size.height >= 120 && size.height <= 220 && size.width < window.width - 32, JSON.stringify(size));
  }
  assert.deepEqual(liveViewfinderSize({width: 412, height: 915}), {width: 175, height: 311});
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
  assert.deepEqual(liveVideoStatus({source: 'none', active: false, masked: false, reason: 'PERMISSION_DENIED', phase: 'error'}),
    {key: 'liveVideoPermissionDenied', tone: 'error'});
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
  assert.deepEqual(liveConnectionBanner({...base, lifecycle: 'failed', error: 'STANDBY_LIMIT'}),
    {key: 'liveErrStandbyLimit', tone: 'warn', action: 'reconnect'});
  assert.equal(formatLiveTemplate('Reconnecting ({attempt}/{max})…', {attempt: 1, max: 3}), 'Reconnecting (1/3)…');
});

test('cold standby never shows "Connected"; the hint follows the wake mode', () => {
  const connected = {phase: 'connected', attempt: 0, maxAttempts: 0, rttMs: 35, quality: 'good', uploadQueueBytes: 0};
  const live = {
    sessionId: 's1', sequence: 1, generation: 1, threadId: 't1', lifecycle: 'active', provider: 'moss-live',
    muted: false, capturing: false, speech: false, playback: {state: 'stopped', responseId: null},
    input: null, output: null, levels: [], task: null, error: null, setup: null, connection: connected,
  };
  assert.equal(liveConnectionBanner({...live, standbyState: 'cold_standby', wakeMode: 'keyword', wakeWord: 'Hey Taku'}), null);
  assert.deepEqual(liveConnectionBanner({...live, standbyState: 'hot_standby'}), {key: 'liveSignalGood', params: {rtt: 35}, tone: 'normal', action: null});
  assert.equal(liveStandbyHint({...live, standbyState: 'active'}), null);
  assert.equal(liveStandbyHint({...live, standbyState: 'cold_standby', lifecycle: 'closed'}), null);
  assert.deepEqual(liveStandbyHint({...live, standbyState: 'hot_standby'}), {key: 'liveStandbyHot'});
  assert.deepEqual(liveStandbyHint({...live, standbyState: 'cold_standby', wakeMode: 'keyword', wakeWord: '嘿 Taku'}),
    {key: 'liveStandbyColdKeyword', params: {word: '嘿 Taku'}});
  // Keyword is the default: a session that has not reported its mode names the default wake word.
  assert.deepEqual(liveStandbyHint({...live, standbyState: 'cold_standby'}), {key: 'liveStandbyColdKeyword', params: {word: 'Hey Taku'}});
  assert.deepEqual(liveStandbyHint({...live, standbyState: 'cold_standby', wakeMode: 'speech', wakeWord: null}), {key: 'liveStandbyColdSpeech'});
  const keyword = liveStandbyHint({...live, standbyState: 'cold_standby', wakeMode: 'keyword', wakeWord: 'Hey Taku'});
  assert.equal(formatLiveTemplate(chatText('zh')(keyword.key), keyword.params), '本机待机中 · 说「Hey Taku」或点击重新连接');
  assert.equal(formatLiveTemplate(chatText('en')(keyword.key), keyword.params), 'Local standby · Say "Hey Taku" or tap to reconnect');
  assert.equal(chatText('zh')('liveStandbyColdSpeech'), '本机待机中 · 开口即可重新连接');
  assert.equal(chatText('en')('liveStandbyColdSpeech'), 'Local standby · Speak or tap to reconnect');
});
