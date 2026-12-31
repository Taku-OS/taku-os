import test from 'node:test';
import assert from 'node:assert/strict';
import {
  followsBottom,
  formatCallDuration,
  liveCallPrompt,
  liveFix,
  liveProviderName,
  liveToastForError,
  liveToastMessage,
  liveVideoErrorToast,
  liveVideoLabel,
  liveFullscreen,
  liveHandoffStep,
  liveTranscriptView,
  liveVideoSupported,
  nextVideoSource,
} from './liveVideo.ts';

test('video button toggles screen sharing on and off', () => {
  assert.equal(nextVideoSource('none'), 'screen');
  assert.equal(nextVideoSource('screen'), 'none');
});

const sharing = {source: 'screen', active: true, masked: false, reason: null, phase: 'active'};

test('the video button follows the published capability, whoever the provider is', () => {
  for (const provider of ['moss-live', 'skydive', 'qwen-omni', 'future-live']) {
    const call = {provider, lifecycle: 'active', capabilities: {screenShare: true}};
    assert.equal(liveVideoSupported(call), true);
    // Spec B 2.1: call-style mute keeps connection & screen sharing capability alive.
    assert.equal(liveVideoSupported({...call, muted: true}), true);
    assert.equal(liveVideoSupported({...call, lifecycle: 'connecting'}), false);
    assert.equal(liveVideoSupported({...call, lifecycle: 'connecting', video: sharing}), true);
    assert.equal(liveVideoSupported({...call, capabilities: {screenShare: false}}), false);
    assert.equal(liveVideoSupported({...call, capabilities: undefined}), false);
  }
});

test('the video button says what the next press does and who would see the screen', () => {
  const call = {provider: 'qwen-omni', lifecycle: 'active', capabilities: {screenShare: true}};
  assert.equal(liveVideoLabel(call, 'en'), 'Share screen with Qwen Omni');
  assert.equal(liveVideoLabel({...call, provider: 'moss-live'}, 'zh'), '向 MOSS-Live 共享屏幕');
  assert.equal(liveVideoLabel({...call, video: sharing}, 'en'), 'Stop video');
  assert.equal(liveVideoLabel({...call, capabilities: {screenShare: false}}, 'en'), 'Video sharing unavailable');
});

test('call duration formats m:ss, mm:ss and h:mm:ss', () => {
  assert.equal(formatCallDuration(0), '0:00');
  assert.equal(formatCallDuration(5), '0:05');
  assert.equal(formatCallDuration(178), '2:58');
  assert.equal(formatCallDuration(178, true), '02:58');
  assert.equal(formatCallDuration(3661), '1:01:01');
  assert.equal(formatCallDuration(-10), '0:00');
});

const fix = (kind, target = null) => ({kind, target});

test('a refused start or share is explained and fixed without a call to report it', () => {
  // The refusal of a start and the failure of a call name the microphone and offer the permission itself (ONB-005).
  assert.deepEqual(liveToastForError('PERMISSION_DENIED'), {key: 'liveErrPermission', remediation: fix('permission', 'microphone')});
  assert.deepEqual(liveToastForError('PERMISSION_DENIED', fix('permission', 'microphone')), liveToastForError('PERMISSION_DENIED'));
  assert.deepEqual(liveToastForError('SCREENSHOTS_OFF'), {key: 'liveScreenShareDisabled', remediation: fix('screen-consent', 'assist-screenshot')});
  for (const [code, key] of [['FOREGROUND_REQUIRED', 'liveErrForeground'], ['RESOURCE_BUSY', 'liveErrBusy'], ['NETWORK_FAILED', 'liveErrNetwork'], ['NEW_CODE', 'liveFailed']])
    assert.deepEqual(liveToastForError(code), {key, remediation: null});
  assert.equal(liveToastForError(null), null);
  assert.deepEqual(liveFix(liveToastForError('PERMISSION_DENIED')), {label: 'allowMicrophone', page: null});
  assert.deepEqual(liveFix(liveToastForError('SCREENSHOTS_OFF')), {label: 'liveOpenScreenshotSettings', page: '/system-ai'});
});

test('each failure of a call opens the page that the call names, in a link Settings accepts', async () => {
  const {redirectSystemPath} = await import('../native/assistantRoute.ts');
  const {settingsStack} = await import('../settings/model.ts');
  const voice = key => ({name: 'account', params: {from: 'voice', key}});
  const cases = [
    ['PROVIDER_NOT_CONFIGURED', fix('account', 'chatgpt'), 'liveErrSignIn', 'liveSignIn', {name: 'runtime', params: {id: 'codex'}}],
    ['PROVIDER_AUTH_FAILED', fix('account', 'chatgpt'), 'liveErrSignInAgain', 'liveSignIn', {name: 'runtime', params: {id: 'codex'}}],
    ...['qwen', 'moss', 'gemini', 'fal'].flatMap(key => [
      ['PROVIDER_NOT_CONFIGURED', fix('voice-key', key), 'liveErrNotConfigured', 'liveAddKey', voice(key)],
      ['PROVIDER_REMOVED', fix('voice-key', key), 'liveErrNotConfigured', 'liveAddKey', voice(key)],
      ['PROVIDER_AUTH_FAILED', fix('voice-key', key), 'liveErrAuth', 'liveManageKey', voice(key)]]),
    ['PROVIDER_NOT_CONFIGURED', fix('local-endpoint', 'local'), 'liveErrNoServer', 'liveSetServer', voice('local')],
    ['PROVIDER_REMOVED', fix('local-endpoint', 'local'), 'liveErrNoServer', 'liveSetServer', voice('local')],
    ['PROVIDER_AUTH_FAILED', fix('local-endpoint', 'local'), 'liveErrServerAuth', 'liveSetServer', voice('local')],
    ['PROVIDER_NOT_CONFIGURED', fix('provider'), 'liveErrUnsupported', 'liveOpenAudioSettings', {name: 'voice', params: {picker: 'live'}}],
    ['UNSUPPORTED_PROFILE', fix('provider'), 'liveErrUnsupported', 'liveOpenAudioSettings', {name: 'voice', params: {picker: 'live'}}],
    ['PROVIDER_QUOTA_EXHAUSTED', fix('provider'), 'liveErrQuota', 'liveOpenAudioSettings', {name: 'voice', params: {picker: 'live'}}],
    ['PROVIDER_BILLING', fix('provider'), 'liveErrBilling', 'liveOpenAudioSettings', {name: 'voice', params: {picker: 'live'}}],
  ];
  for (const [error, remediation, key, label, page] of cases) {
    const info = liveToastForError(error, remediation), button = liveFix(info);
    assert.equal(info.key, key, `${error} ${remediation.kind}`);
    assert.equal(button.label, label);
    assert.equal(redirectSystemPath({path: `taku-agent://${button.page}`, initial: false}), button.page);
    const query = new URLSearchParams(button.page.split('?')[1]);
    assert.deepEqual(settingsStack(query.get('section') ?? undefined, query.get('from') ?? undefined).at(-1), page);
  }
  for (const code of ['PROVIDER_RATE_LIMITED', 'CONNECT_TIMEOUT', 'PROVIDER_CHANGED'])
    assert.deepEqual(liveFix(liveToastForError(code, fix('retry', 'call'))), {label: 'retry', page: null, retry: 'call'});
});

test('a problem with the provider names the one that failed', () => {
  const info = liveToastForError('PROVIDER_NOT_CONFIGURED', fix('account', 'chatgpt'));
  assert.equal(liveToastMessage(info, 'skydive', 'en'), 'Skydive · Sign in to ChatGPT first.');
  assert.equal(liveToastMessage(info, null, 'zh'), '请先登录 ChatGPT。');
  assert.equal(liveToastMessage(liveToastForError('NETWORK_FAILED', fix('retry', 'call')), 'skydive', 'en').includes('Skydive'), false);
  // Deleting the optional key of a model server ends the call, but there is no server to add.
  const changed = liveToastForError('PROVIDER_CHANGED', fix('retry', 'call'));
  assert.equal(liveToastMessage(changed, 'local', 'en'), 'Local model · Settings changed. Start the call again.');
  assert.equal(liveToastMessage(changed, 'local', 'zh'), '本地模型 · 设置已更改，请重新开始通话。');
  assert.equal(liveProviderName('future-live', 'en'), 'future-live');
});

test('a failed screen share is surfaced with its own fix, a protected or shared screen is not', () => {
  const failed = (reason, remediation) => liveVideoErrorToast({video: {source: 'none', active: false, masked: false, reason, phase: 'error'}, remediation});
  assert.equal(liveVideoErrorToast(null), null);
  assert.equal(liveVideoErrorToast({video: sharing}), null);
  assert.equal(liveVideoErrorToast({video: {source: 'screen', active: false, masked: true, reason: 'FLAG_SECURE', phase: 'masked'}}), null);
  assert.deepEqual(failed('PERMISSION_DENIED', null), {key: 'liveVideoPermissionDenied', remediation: null});
  assert.deepEqual(failed('SCREENSHOTS_OFF', fix('screen-consent', 'assist-screenshot')),
    {key: 'liveScreenShareDisabled', remediation: fix('screen-consent', 'assist-screenshot')});
  assert.equal(failed('CAPTURE_FAILED', fix('retry', 'screen')).key, 'liveVideoFailed');
});

test('an open call asks for an approval first, then offers to retry its screen share', () => {
  const failed = {source: 'none', active: false, masked: false, reason: 'CAPTURE_FAILED', phase: 'error'};
  const confirmation = {id: 'c1', action: 'submit', text: 'Book a table', taskId: null};
  const call = {lifecycle: 'active', video: failed, remediation: fix('retry', 'screen')};
  assert.deepEqual(liveCallPrompt(call), {kind: 'retry', message: 'liveVideoFailed'});
  assert.deepEqual(liveCallPrompt({...call, pendingConfirmation: confirmation}), {kind: 'confirm', confirmation});
  assert.equal(liveCallPrompt({...call, lifecycle: 'closed', pendingConfirmation: confirmation}), null);
  assert.equal(liveCallPrompt({...call, remediation: fix('screen-consent', 'assist-screenshot')}), null);
  // Snapshots of a phone that knows neither field ask nothing.
  assert.equal(liveCallPrompt({lifecycle: 'active', video: sharing}), null);
});

/** One render of useLiveTalk's handoff rules: the next handoff, and whether the call is fullscreen. */
function render(handoff, view) {
  const step = handoff ? liveHandoffStep(handoff.threadId !== null, handoff.threadId === view.threadId,
    handoff.conversation === view.conversation, handoff.loaded, view.loading) : 'end';
  const next = step === 'end' ? null : step === 'loaded' ? {...handoff, loaded: true} : handoff;
  const entering = step !== 'end' && view.open && view.loading && handoff?.sessionId === view.sessionId;
  const fullscreen = liveFullscreen(view.active, entering, false);
  return {handoff: next, fullscreen, floating: view.open && !fullscreen};
}

test('the Keep Talking handoff covers only the first load of its own thread', () => {
  // A cold Keep Talking launch for thread A; A's call stays open throughout.
  let handoff = {sessionId: 's-a', threadId: 'A', conversation: 'A', loaded: false};
  const step = (conversation, loading) => {
    const result = render(handoff, {conversation, threadId: conversation, loading, open: true, sessionId: 's-a', active: conversation === 'A'});
    handoff = result.handoff;
    return {fullscreen: result.fullscreen, floating: result.floating};
  };
  // A loading: the call is fullscreen before its state subscription arrives.
  assert.deepEqual(step('A', true), {fullscreen: true, floating: false});
  // A ready: the call is A's own, and the handoff is spent.
  assert.deepEqual(step('A', false), {fullscreen: true, floating: false});
  assert.equal(handoff, null);
  // B loading and B ready: A's call floats throughout B's load.
  assert.deepEqual(step('B', true), {fullscreen: false, floating: true});
  assert.deepEqual(step('B', false), {fullscreen: false, floating: true});
});

test('selecting another thread during the first load ends the handoff at once', () => {
  const handoff = {sessionId: 's-a', threadId: 'A', conversation: 'A', loaded: true};
  const b = render(handoff, {conversation: 'B', threadId: 'B', loading: true, open: true, sessionId: 's-a', active: false});
  assert.equal(b.handoff, null);
  assert.equal(b.floating, true);
  // Mounted before its load begins: kept for that load. A call without a thread matches the chat it opened in.
  assert.equal(liveHandoffStep(true, true, true, false, false), 'keep');
  assert.equal(liveHandoffStep(false, false, true, false, true), 'loaded');
  assert.equal(liveHandoffStep(false, false, false, false, true), 'end');
  assert.equal(liveFullscreen(true, false, true), false);
});

test('a caption finalized in place with unchanged text moves the list and the follow signal', () => {
  const earlier = Array.from({length: 30}, (_, i) => ({id: `m${i}`, role: i % 2 ? 'assistant' : 'user', text: `message ${i}`, final: true, at: i}));
  const caption = {id: 'm30', role: 'user', text: 'open the settings', final: false, at: 30};
  const before = liveTranscriptView([...earlier, caption]);
  assert.equal(before.history.length, 30);
  assert.equal(before.partial, caption);
  // Finalized in place: same length, ID and text, so no other event follows.
  const after = liveTranscriptView([...earlier, {...caption, final: true}]);
  assert.equal(after.history.length, 31);
  assert.equal(after.partial, null);
  assert.notEqual(after.follow, before.follow);
  // An unchanged transcript keeps the same signal (no spurious scrolls).
  assert.equal(liveTranscriptView([...earlier, {...caption, final: true}]).follow, after.follow);
});

test('the list follows only a reader at the bottom of a long history', () => {
  // 31 messages, 2,400 dp of content in a 600 dp viewport.
  assert.equal(followsBottom(2400, 1800, 600), true);
  assert.equal(followsBottom(2400, 1760, 600), true);
  // Reading older messages: the place is kept when a caption is finalized.
  assert.equal(followsBottom(2400, 900, 600), false);
});
