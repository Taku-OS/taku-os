import test from 'node:test';
import assert from 'node:assert/strict';
import {accountTextFor} from '../i18n/accounts.ts';
import {settingsTextFor} from '../i18n/settings.ts';
import {
  TAKU_API_KEYS_URL, acceptsRuntimeQuote, activeRuntime, bindingView, callReason, callSections, chatGptChoices, choicePressable, compatible, createCreditsRefresh, directCredential, formatCreditsAmount, formatShortMonthDay, goAccountParams, groupName, initials, jevChoices, latestCredits, limitWindows, magpieAccountParams, modelName, move,
  officialPage, preferredName, readingLanguages, runtimeDownload, runtimeEntry, runtimeMagpieModels, runtimeName, runtimeSetupReminder, runtimeStatus, settingsScrollPosition, settingsStack, takuCreditsRows, tokenRows, validBridgeId, validGroupId, validSceneId, whisperDictationOffer, windowLabel,
} from './model.ts';

const t = settingsTextFor('en');
const zh = settingsTextFor('zh');

test('OpenCode switches between Go, key and Magpie without treating a saved login as the active route', () => {
  const id = 'opencode';
  const account = {openCode: true, configured: true, keyMasked: '***', baseUrl: 'https://example.org/v1',
    subscription: {connected: true, phase: 'connected', plan: 'OpenCode Go'}};
  const runtime = {id, installed: true, account: {...account, ...goAccountParams(id, 'kimi-k3')}};
  assert.equal(directCredential(runtime), 'subscription');
  assert.match(runtimeStatus(runtime, t).label, /OpenCode Go/);
  const key = {...runtime, account: {...runtime.account, authKind: 'api_key'}};
  assert.equal(directCredential(key), 'api_key');
  assert.equal(runtimeStatus(key, t).label, t('runtimeApiKey'));
  const magpie = magpieAccountParams(account, id, '');
  assert.equal(magpie.baseUrl, '');
  assert.equal(runtimeStatus({...runtime, account: {...account, ...magpie}}, t).label, t('runtimeViaMagpie'));
  const pending = {...runtime, account: {...account, subscription: {phase: 'pending'}}};
  assert.equal(runtimeEntry(pending, false, t).poll, true);
  assert.equal(runtimeEntry(pending, false, t).target, 'runtime');
  assert.equal(runtimeStatus({...runtime, account: {...account, ...magpie, configured: false}}, t).connected, false);
});

test('ChatGPT shows only catalog models and checks the effective choice, including a non-first default', () => {
  const models = [{model: 'one'}, {model: 'two', displayName: 'Second', isDefault: true}];
  assert.deepEqual(chatGptChoices({models, effective: {model: 'two'}}), [
    {key: 'one', label: 'one', selected: false, override: 'one', reselect: false},
    {key: 'two', label: 'Second', selected: true, override: '', reselect: false},
  ]);
  const manual = chatGptChoices({models, effective: {model: 'one'}});
  assert.deepEqual(manual.filter(row => row.selected).map(row => row.key), ['one']);
});

test('ChatGPT: the checked default clears a saved choice that pins it, and is inert without one', () => {
  // The saved model became the default (or a stale one fell back to it): one model, already checked.
  const pinned = chatGptChoices({options: {model: 'two'}, models: [{model: 'two', isDefault: true}], effective: {model: 'two'}});
  assert.equal(pinned[0].selected, true);
  assert.equal(choicePressable(pinned[0]), true);
  assert.equal(pinned[0].override, '', 'the tap saves an empty model: follow the default again');
  const following = chatGptChoices({options: {model: null}, models: [{model: 'two', isDefault: true}], effective: {model: 'two'}});
  assert.equal(choicePressable(following[0]), false);
  // A checked model that is not the default stays as chosen; other rows and sign-in rows always act.
  const chosen = chatGptChoices({options: {model: 'one'}, models: [{model: 'one'}, {model: 'two', isDefault: true}], effective: {model: 'one'}});
  assert.deepEqual(chosen.map(choicePressable), [false, true]);
  assert.equal(choicePressable({selected: false, signIn: true}), true);
});

test('Model choices wait for runtime/list to name the active runtime', () => {
  const codex = {id: 'codex', name: 'Codex'};
  assert.equal(activeRuntime(null), null, 'loading or a failed read offers no Codex writes');
  assert.equal(activeRuntime({active: 'claude', runtimes: [codex]}), null, 'an active runtime the list lacks');
  assert.equal(activeRuntime({active: 'codex', runtimes: [codex]}), codex);
});

test('ChatGPT does not invent a selection while loading or when the catalog has no matching model', () => {
  assert.deepEqual(chatGptChoices(null), []);
  assert.deepEqual(chatGptChoices({models: [], effective: {model: null}}), []);
  const models = [{model: 'one', isDefault: true}];
  assert.equal(chatGptChoices({models, effective: {model: 'gone'}})[0].selected, false);
});

test('Account displays the name set in Memory or onboarding and ignores the unset marker', () => {
  for (const value of [undefined, null, ' ', '我', ' 我 ']) assert.equal(preferredName(value), '');
  assert.equal(preferredName('  Alex  '), 'Alex');
  assert.equal(preferredName('小明'), '小明');
});

test('Credits: a restored session with no balance loads once across page changes and polls', async () => {
  const check = createCreditsRefresh();
  const empty = {authState: 'signed_in', relayGeneration: 'one', creditsBalance: null, creditsUpdatedAt: 0};
  let calls = 0;
  const load = async () => { calls++; };
  const request = check(empty, 1000, load);
  check(empty, 70_000, load);
  await request;
  check(empty, 4000, load);
  assert.equal(calls, 1);
  const zero = {...empty, creditsBalance: 0, creditsUpdatedAt: 5000};
  assert.equal(latestCredits(empty, zero).creditsBalance, 0);
  assert.equal(latestCredits(zero, empty).creditsBalance, 0);
  check(zero, 304_999, load);
  assert.equal(calls, 1);
  await check(zero, 305_000, load);
  assert.equal(calls, 2);
});

test('Credits: an offline retry is throttled per session, with no balance carried to another sign-in', async () => {
  const check = createCreditsRefresh();
  const first = {authState: 'signed_in', relayGeneration: 'one', creditsBalance: 42, creditsUpdatedAt: 1};
  const second = {authState: 'signed_in', relayGeneration: 'two', creditsBalance: null};
  let calls = 0;
  const load = async () => { calls++; };
  for (const authState of ['signed_out', 'expired', 'locked_boot', 'refreshing', 'oauth_pending']) {
    await check({...first, authState}, 500_000, load);
  }
  await assert.rejects(check(first, 500_000, async () => { throw new Error('offline'); }), /offline/);
  await check(first, 503_000, load);
  assert.equal(calls, 0);
  await check(first, 560_000, load);
  await check(second, 560_001, load);
  assert.equal(calls, 2);
  assert.equal(latestCredits(second, first).creditsBalance, null);
});

test('rate-limit windows are named by their length, never primary or secondary', () => {
  const windows = limitWindows([
    {key: 'usedPercent', label: 'rateLimits.secondary.usedPercent', value: 84},
    {key: 'windowDurationMins', label: 'rateLimits.secondary.windowDurationMins', value: 10080},
    {key: 'usedPercent', label: 'rateLimits.primary.usedPercent', value: 19},
    {key: 'windowDurationMins', label: 'rateLimits.primary.windowDurationMins', value: 300},
    {key: 'resetsAt', label: 'rateLimits.primary.resetsAt', value: 1_800_000_000},
    {key: 'windowDurationMins', label: 'rateLimits.other.windowDurationMins', value: 60},
  ]);
  // Shortest first; a window without a used figure is left out.
  assert.deepEqual(windows.map(window => window.id), ['rateLimits.primary', 'rateLimits.secondary']);
  assert.equal(windows[0].resetsAt, 1_800_000_000);
  assert.equal(windowLabel(windows[0], t), '5-hour limit');
  assert.equal(windowLabel(windows[1], t), 'Weekly limit');
  assert.equal(windowLabel({id: '', minutes: 1440, usedPercent: 1, resetsAt: null, name: ''}, t), 'Daily limit');
  assert.equal(windowLabel({id: '', minutes: 90, usedPercent: 1, resetsAt: null, name: ''}, t), '90-minute limit');
  assert.equal(windowLabel(windows[0], zh), '5 小时限额');
  assert.deepEqual(limitWindows(undefined), []);
});

test('token rows keep the figure and drop the gateway paths', () => {
  assert.deepEqual(tokenRows([
    {key: 'totalTokens', label: 'totals.totalTokens', value: 1200},
    {key: 'outputTokens', label: 'byModel.gpt-6.outputTokens', value: 30},
    {key: 'planType', label: 'planType', value: 'pro'},
  ]), [{label: 'Total tokens', value: (1200).toLocaleString()}, {label: 'Output tokens · byModel · gpt-6', value: '30'}]);
});

test('bundled OpenCode routes through Magpie without a base URL; a TCP profile keeps its direct key', () => {
  const account = {openCode: true, configured: true, connectionMode: 'magpie',
    keyMasked: '***', baseUrl: 'https://old.example', magpieModel: 'group/old'};
  const runtime = {id: 'opencode', name: 'OpenCode', builtIn: true, installed: true, account};
  // The bundled runtime never sends a base URL with a Magpie route.
  assert.deepEqual(magpieAccountParams(account, runtime.id, ''), {
    id: runtime.id, connectionMode: 'magpie', authKind: 'none', magpieModel: '', baseUrl: '',
  });
  const catalog = [{id: 'group/test'}, {id: 'invalid id'}, {id: 'a'.repeat(161)}];
  // Invalid catalog IDs are dropped; the saved route stays listed.
  assert.deepEqual(runtimeMagpieModels(account, catalog, t).map(m => m.id), ['', 'group/old', 'group/test']);
  const models = runtimeMagpieModels(account, [], t);
  assert.deepEqual(models.map(m => m.id), ['', 'group/old']);
  assert.equal(modelName('', models, t), 'Automatic (Magpie)');
  // An existing TCP profile can share the name and still use direct credentials.
  const tcp = {...account, openCode: false, connectionMode: 'direct'};
  const tcpRuntime = {id: 'acp:opencode', name: 'OpenCode', builtIn: false, installed: true, account: tcp};
  assert.equal(directCredential(tcpRuntime), 'api_key');
  assert.equal(runtimeMagpieModels(tcp, catalog, t), catalog);
  assert.equal(magpieAccountParams(tcp, tcpRuntime.id, 'model').baseUrl, tcp.baseUrl);
});

test('runtime status: sign-in first, then Magpie, subscription, key, and not connected', () => {
  const runtime = (account, extra = {}) => ({id: 'claude', name: 'Claude Code', installed: true, account, ...extra});
  assert.equal(runtimeStatus(runtime({subscription: {phase: 'pending'}}), t).signingIn, true);
  assert.equal(runtimeStatus(runtime({}, {installed: false}), t).label, 'Not installed');
  // Codex is part of the image even when its binary reports otherwise.
  assert.equal(runtimeStatus({...runtime({}, {installed: false}), id: 'codex'}, t).label, 'Not connected');
  assert.equal(runtimeStatus(runtime({connectionMode: 'magpie'}), t).label, 'Via Magpie');
  assert.deepEqual(runtimeStatus(runtime({subscription: {connected: true, plan: 'max'}}), t),
    {label: 'Max', tone: 'active', signingIn: false, connected: true});
  assert.equal(runtimeStatus(runtime({authKind: 'api_key', configured: true}), t).label, 'API key');
  assert.equal(runtimeStatus(runtime({}), t).tone, 'idle');
});

test('the direct option uses the saved key or the subscription, and is absent without either', () => {
  const runtime = account => ({id: 'claude', name: 'Claude Code', account});
  assert.equal(directCredential(runtime({keyMasked: 'sk-…1', authKind: 'api_key', subscription: {connected: true}})), 'api_key');
  assert.equal(directCredential(runtime({keyMasked: '', subscription: {connected: true}})), 'subscription');
  assert.equal(directCredential(runtime({keyMasked: 'sk-…1', authKind: 'subscription', subscription: {connected: true}})), 'subscription');
  assert.equal(directCredential(runtime({keyMasked: 'sk-…1'})), 'api_key');
  assert.equal(directCredential(runtime({})), null);
});

test('only https pages of the named hosts open', () => {
  const hosts = ['auth.openai.com'];
  assert.equal(officialPage('https://auth.openai.com/device?x=1', hosts), 'https://auth.openai.com/device?x=1');
  for (const url of ['http://auth.openai.com/', 'https://auth.openai.com.evil.test/', 'https://user@auth.openai.com/', 'https://evil.test/auth.openai.com', undefined])
    assert.equal(officialPage(url, hosts), null);
});

test('groups and models read as names, scenes as their binding', () => {
  const models = [{id: 'group/vision', name: 'Vision', imageInput: true, textInput: true}, {id: 'group/jev', name: 'Jev', kind: 'decision', textInput: true},
    {id: 'openai/gpt-6.1-terra', name: 'GPT-6.1 Terra'}];
  assert.equal(groupName({id: 'route-vision', name: 'route-vision', members: []}, t), 'Image model');
  assert.equal(groupName({id: 'mine', name: 'route/legacy', members: []}, t), 'Custom model group');
  assert.equal(groupName({id: 'mine', name: 'Work', members: []}, t), 'Work');
  assert.equal(modelName('openai/gpt-6.1-terra', models, t), 'GPT-6.1 Terra');
  assert.equal(modelName('deepseek/deep_seek-r2', models, t), 'Deep Seek R2');
  assert.equal(modelName('vendor/local', models, t), 'Unnamed model');
  assert.equal(compatible('screen', {id: 'vision', members: []}, models), true);
  assert.equal(compatible('jev', {id: 'vision', members: []}, models), false);
  assert.equal(compatible('jev', {id: 'jev', members: []}, models), true);
  assert.equal(compatible('memory.text', {id: 'missing', members: []}, models), false);
  const state = {bindings: {screen: 'group/vision', jev: 'group/gone'}, groups: [{id: 'vision', name: 'Eyes', members: []}]};
  assert.deepEqual(bindingView(state, 'screen', t), {value: 'Eyes', unavailable: false});
  assert.deepEqual(bindingView(state, 'jev', t), {value: 'Unavailable', unavailable: true});
  assert.deepEqual(bindingView(state, 'memory.text', t), {value: 'None selected', unavailable: false});
});

test('Jev choices list decision groups and the decision models that have no group of their own', () => {
  const credits = {id: 'taku-credits/jev-latest', name: 'jev-latest', kind: 'decision', textInput: true};
  const models = [credits, {id: 'group/text', name: 'Text', textInput: true}, {id: 'chat/model', name: 'Chat', textInput: true}];
  const groups = [{id: 'text', name: 'Text', members: ['chat/model']}];
  // Taku Credits on a new phone: a decision model and no group for it.
  assert.deepEqual(jevChoices({bindings: {}, groups, models}, t), [{key: credits.id, label: 'jev-latest', note: credits.id, selected: false,
    bind: {action: 'bindSystemAiModel', params: {scene: 'jev', model: credits.id}}}]);
  // Once chosen it has a route group, which Magpie lists a moment later. Either way it shows once, checked.
  const chosen = {bindings: {jev: 'group/route-jev'}, groups: [...groups, {id: 'route-jev', name: 'Jev route', members: [credits.id]}]};
  assert.deepEqual(jevChoices({...chosen, models}, t).map(choice => [choice.key, choice.selected]), [[credits.id, true]]);
  const listed = [...models, {id: 'group/route-jev', name: 'Jev route', kind: 'decision', textInput: true}];
  assert.deepEqual(jevChoices({...chosen, models: listed}, t), [{key: 'route-jev', label: 'Jev model', note: 'jev-latest', selected: true,
    bind: {action: 'bindSystemAi', params: {scene: 'jev', group: 'route-jev'}}}]);
});

test('calls split by the phone day and explain what did not complete', () => {
  const now = new Date(2026, 11, 21, 9, 0).getTime();
  const at = (hoursAgo) => now - hoursAgo * 3600_000;
  const usage = [{consumer: 'memory', model: 'm', at: at(10), elapsedMs: 1, status: 'completed'},
    {consumer: 'ime', model: 'm', at: at(1), elapsedMs: 1, status: 'failed', code: 'timeout'},
    {consumer: 'ime', model: 'm', at: at(2), elapsedMs: 1, status: 'canceled'}];
  const sections = callSections(usage, now);
  assert.deepEqual(sections.today.map(call => call.at), [at(1), at(2)]);
  assert.deepEqual(sections.earlier.map(call => call.at), [at(10)]);
  assert.equal(callReason(usage[0], t), null);
  assert.equal(callReason(usage[1], t), 'The model response timed out.');
  assert.equal(callReason(usage[2], t), null);
  assert.equal(callReason({...usage[1], code: 'unknown'}, t), 'The connection was temporarily unavailable.');
});

test('editor rules: IDs, moving models and the avatar letters', () => {
  assert.equal(validGroupId('my-group_1'), true);
  assert.equal(validGroupId('my group'), false);
  assert.equal(validSceneId('memory.text'), true);
  assert.equal(validSceneId(''), false);
  assert.equal(validBridgeId('acp:host-claude'), true);
  for (const id of ['acp:', 'acp:Host', 'host-claude', 'acp:-x']) assert.equal(validBridgeId(id), false);
  assert.deepEqual(move(['a', 'b', 'c'], 0, 1), ['b', 'a', 'c']);
  assert.deepEqual(move(['a', 'b', 'c'], 2, -1), ['a', 'c', 'b']);
  assert.deepEqual(move(['a', 'b'], 0, -1), ['a', 'b']);
  assert.equal(initials('alex.morgan@taku.ai'), 'AM');
  assert.equal(initials(''), 'T');
});

test('every Chinese settings string is present and placeholders match', () => {
  for (const key of ['windowLimit', 'deleteGroupTitle', 'bridgeTestPassed', 'signOutRuntimeBody']) {
    const placeholders = text => [...text.matchAll(/\{(\w+)\}/g)].map(match => match[1]).sort();
    assert.deepEqual(placeholders(zh(key)), placeholders(t(key)));
  }
});

test('a link to Settings opens its page over Home, Voice pages over Voice, and the Connectors account alone', () => {
  assert.deepEqual(settingsStack(undefined, undefined), [{name: 'home'}]);
  assert.deepEqual(settingsStack('constructor', undefined), [{name: 'home'}]);
  assert.deepEqual(settingsStack('workspaces', undefined), [{name: 'home'}, {name: 'workspaces'}]);
  assert.deepEqual(settingsStack('live-provider', undefined), [{name: 'home'}, {name: 'voice'}, {name: 'liveProvider'}]);
  for (const key of ['moss', 'gemini', 'fal', 'qwen', 'local']) {
    assert.deepEqual(settingsStack('voice-keys', key), [{name: 'home'}, {name: 'account', params: {from: 'voice', key}}]);
  }
  assert.equal(settingsStack('voice-keys', 'unknown')[1].params.key, '');
  assert.deepEqual(settingsStack('chatgpt', undefined), [{name: 'home'}, {name: 'runtime', params: {id: 'codex'}}]);
  assert.deepEqual(settingsStack('app-access', undefined), [{name: 'home'}, {name: 'appAccess'}]);
  assert.deepEqual(settingsStack('voice-input', undefined), [{name: 'home'}, {name: 'voice'}, {name: 'voiceInput'}]);
  assert.deepEqual(settingsStack('call-translation', undefined), [{name: 'home'}, {name: 'voice'}, {name: 'translation', params: {page: 'call'}}]);
  assert.deepEqual(settingsStack('taku', 'connectors'), [{name: 'account', params: {from: 'connectors'}}]);
  assert.deepEqual(settingsStack('taku', 'other'), [{name: 'home'}, {name: 'account'}]);
});

test('local reading lists every language the phone has voices for, with the engine default until one is saved', () => {
  const localVoices = [
    {id: 'zh-CN-local-3', language: 'zh-CN'}, {id: 'zh-CN-local-20', language: 'zh-CN'},
    {id: 'en-US-local-0', language: 'en-US'}, {id: 'en-US-local-1', language: 'en-US'},
  ];
  assert.deepEqual(readingLanguages({reading: {}, localVoices}), [
    {language: 'en-US', voiceId: 'en-US-local-0', speed: 1, saved: false},
    {language: 'zh-CN', voiceId: 'zh-CN-local-3', speed: 1, saved: false},
  ]);
  // A reset removes the saved choice: the language stays, back on its default.
  assert.deepEqual(readingLanguages({reading: {'zh-CN': {voiceId: 'zh-CN-local-20', speed: 1.25}}, localVoices}), [
    {language: 'en-US', voiceId: 'en-US-local-0', speed: 1, saved: false},
    {language: 'zh-CN', voiceId: 'zh-CN-local-20', speed: 1.25, saved: true},
  ]);
  assert.deepEqual(readingLanguages({reading: {}, localVoices: []}), []);
});

test('Settings preserves the bottom across a list reload, without snapping a partial scroll to the end', () => {
  assert.equal(settingsScrollPosition(0, 600, 800), 0);
  assert.equal(settingsScrollPosition(-10, 1200, 800), 0);
  assert.equal(settingsScrollPosition(225, 1200, 800), 225);
  assert.equal(settingsScrollPosition(399.7, 1200, 800), 'end');
});

test('Settings displays the same DeepSeek Harness label on older and newer images', () => {
  assert.equal(runtimeName({id: 'dsh'}), 'DeepSeek Harness');
  assert.equal(runtimeName({id: 'codex'}), 'Codex');
  assert.equal(runtimeName({id: 'dsh', name: 'DeepSeek Harness (DSH)'}), 'DeepSeek Harness');
  assert.equal(runtimeName({id: 'dsh', name: 'DeepSeek Harness'}), 'DeepSeek Harness');
  assert.equal(runtimeName({id: 'acp:custom', name: 'DeepSeek Harness (DSH)'}), 'DeepSeek Harness (DSH)');
});

test('setup follows only the selected runtime, independently of onboarding, Jev and fal', () => {
  const codex = {id: 'codex', installed: true, running: false, account: {configured: true,
    connectionMode: 'direct', subscription: {phase: 'connected', connected: true}}};
  const claude = {id: 'claude', installed: true, account: {configured: false, subscription: {phase: 'idle'}}};
  const runtimes = [codex, claude];
  assert.equal(runtimeSetupReminder({active: 'codex', runtimes}), null);
  assert.deepEqual(runtimeSetupReminder({active: 'claude', runtimes}), {state: 'disconnected', id: 'claude'});
  for (const account of [{configured: true, authKind: 'api_key'}, {configured: true, connectionMode: 'magpie'}]) {
    assert.equal(runtimeSetupReminder({active: 'claude', runtimes: [{...claude, account}]}), null);
  }
  const bridge = {...claude, builtIn: false, id: 'acp:custom'};
  assert.equal(runtimeSetupReminder({active: bridge.id, runtimes: [bridge]}), null);
  const local = {...bridge, account: {openCode: true, configured: false}};
  assert.equal(runtimeSetupReminder({active: local.id, runtimes: [local]}).id, local.id);
});

test('setup does not flash while reading or authorizing and returns after a confirmed sign-out', () => {
  const view = account => runtimeSetupReminder({active: 'codex', runtimes: [{id: 'codex', account}]});
  assert.equal(runtimeSetupReminder(null), null);
  assert.equal(runtimeSetupReminder({active: 'other', runtimes: [{id: 'codex', account: {configured: false}}]}), null);
  for (const account of [undefined, {}, {configured: false, subscription: {phase: 'unknown'}}]) {
    assert.equal(view(account), null);
  }
  for (const phase of ['loading', 'starting', 'pending', 'verifying']) {
    assert.deepEqual(view({configured: false, subscription: {phase}}), {state: 'checking'});
  }
  for (const phase of ['disconnected', 'failed', 'reauth_required']) {
    assert.deepEqual(view({configured: false, subscription: {phase}}), {state: 'disconnected', id: 'codex'});
  }
});

const downloadable = (state, extras = {}) => ({
  id: 'dsh', builtIn: true, installed: state === 'installed',
  download: {state, totalBytes: 4000000, downloadedBytes: 1000000, remainingBytes: 3000000,
    busy: false, costConfirmed: true, ...extras},
});

test('both entry points open setup before switching an unconfigured built-in, without blocking custom bridges', () => {
  const missing = {id: 'dsh', installed: false};
  const installed = {...missing, installed: true};
  assert.equal(runtimeEntry(missing, false, t).target, 'runtime');
  assert.equal(runtimeEntry(missing, false, zh).status.label, '暂不可用');
  assert.equal(runtimeEntry(missing, false, t).download, false);
  assert.equal(runtimeEntry(installed, false, t).note, 'Set up to use');
  assert.equal(runtimeEntry({...installed, id: 'claude'}, false, t).target, 'runtime');
  assert.equal(runtimeEntry({...installed, id: 'codex'}, false, t).target, 'select');
  assert.equal(runtimeEntry({...missing, builtIn: false}, false, t).target, 'bridge');
  assert.equal(runtimeEntry({...installed, builtIn: false}, false, t).target, 'select');
  for (const account of [{authKind: 'api_key', configured: true}, {subscription: {connected: true}}, {connectionMode: 'magpie'}]) {
    assert.equal(runtimeEntry({...installed, account}, false, t).target, 'select');
    assert.equal(runtimeEntry({...missing, account}, false, t).target, 'runtime');
  }
});

test('runtime picker and Account follow transfer, verification, recovery and unavailable states', () => {
  const entry = (state, extra) => runtimeEntry(downloadable(state, extra), false, t);
  assert.match(entry('available').note, /Download.*3 MB.*Wi-Fi/);
  assert.equal(entry('available').download, true);
  assert.equal(entry('downloading').status.label, '25%');
  assert.equal(entry('downloading', {remainingBytes: 0}).note, 'Verifying and installing…');
  assert.equal(entry('failed').status.tone, 'error');
  assert.equal(entry('paused').status.label, 'Resume');
  for (const state of ['checking', 'pausing', 'downloading', 'removing']) {
    assert.equal(entry(state).poll, true);
    assert.equal(entry(state).download, false);
    assert.equal(entry(state).target, 'runtime');
  }
  assert.equal(entry('unavailable').poll, false);
  assert.equal(entry('unavailable').download, false);
  assert.equal(entry('installed').target, 'runtime');
  assert.equal(runtimeDownload(downloadable('unavailable', {error: 'RUNTIME_UNAVAILABLE'}), false, t).summary, t('rtOffline'));
});

test('only a fresh, confirmed quote at or below the accepted size can start a transfer', () => {
  const old = downloadable('available');
  const ok = fresh => acceptsRuntimeQuote(old, fresh, t);
  assert.equal(ok(downloadable('available')), true);
  assert.equal(ok(downloadable('paused', {remainingBytes: 0})), true);
  for (const change of [{remainingBytes: 3000001}, {remainingBytes: -1}, {remainingBytes: undefined},
    {busy: true}, {costConfirmed: false}, {costConfirmed: undefined}]) {
    assert.equal(ok(downloadable('available', change)), false);
  }
  assert.equal(ok({...old, id: 'claude'}), false);
  assert.equal(ok({...old, download: undefined}), false);
  assert.equal(ok(downloadable('installed')), false);
  assert.equal(ok(downloadable('downloading')), false);
});

test('runtime downloads follow broker verification, transfer, pause and removal states', () => {
  const view = (state, extra = {}, active = false) => runtimeDownload({
    id: 'dsh', installed: state === 'installed',
    download: {state, busy: false, costConfirmed: true, remainingBytes: 1000001, ...extra},
  }, active, t);
  assert.equal(runtimeDownload({id: 'dsh'}, false, t), null);
  assert.equal(view('checking').install, null);
  assert.equal(view('available', {costConfirmed: false}).install, null);
  assert.equal(view('available', {busy: true}).install, null);
  assert.match(view('available').cost, /2 MB/);
  assert.equal(view('available', {remainingBytes: 0}).install, 'Install');
  assert.equal(view('downloading', {busy: true}).pause, true);
  assert.equal(view('downloading', {remainingBytes: 0}).pause, false);
  assert.equal(view('pausing').poll, true);
  assert.equal(view('paused', {error: 'RUNTIME_COST_CHANGED'}).install, 'Resume');
  assert.equal(view('failed').install, 'Try again');
  for (const state of ['failed', 'paused']) {
    assert.equal(view(state, {downloadedBytes: 0}).remove, false);
    assert.equal(view(state, {downloadedBytes: 2048}).remove, true);
    assert.equal(view(state, {downloadedBytes: 2048}, true).remove, false);
  }
  assert.equal(view('removing').remove, false);
  assert.equal(view('installed', {}, true).remove, false);
  assert.equal(view('installed').remove, true);
  assert.equal(view('unavailable', {}, true).fallback, true);
  assert.equal(view('unavailable').install, null);
});

test('a saved fal key offers fal Whisper dictation only for an unsaved scope, and only after confirmation', () => {
  const backends = [{profileId: 'zipformer', available: true}, {profileId: 'fal-whisper', available: true}];
  const snapshot = (isDefault, extra = {}) => ({fal: {configured: true}, dictation: {'assistant-entry': {isDefault, backends, ...extra}}});
  // An unsaved scope (the upgrade case too): the confirmed choice is an explicit cloud profile.
  assert.deepEqual(whisperDictationOffer(snapshot(true)), {action: 'configureDictation', scope: 'assistant-entry',
    primaryProfileId: 'fal-whisper', fallbackProfileId: null, language: 'system'});
  // A saved choice, local or cloud, is kept.
  assert.equal(whisperDictationOffer(snapshot(false)), null);
  // No readable key, a missing scope, or fal Whisper not usable here: nothing to offer.
  assert.equal(whisperDictationOffer({...snapshot(true), fal: {configured: false}}), null);
  assert.equal(whisperDictationOffer({fal: {configured: true}, dictation: {}}), null);
  assert.equal(whisperDictationOffer(snapshot(true, {backends: [{profileId: 'fal-whisper', available: false}]})), null);
  assert.equal(whisperDictationOffer(null), null);
});

test('the fal key note and the Whisper offer name fal as the destination in both languages', () => {
  for (const text of [t, zh]) {
    assert.match(text('falKeyNote'), /fal Whisper/);
    assert.match(text('whisperOfferBody'), /fal/);
    assert.notEqual(text('whisperOfferKeep'), text('cancel'));
  }
});

test('Taku Credits shows dual pools with reset & expiry notes and falls back cleanly without pools', () => {
  const enAcc = accountTextFor('en');
  const zhAcc = accountTextFor('zh');
  assert.equal(TAKU_API_KEYS_URL, 'https://taku.ai/console/api-keys');
  assert.equal(formatCreditsAmount(320), '320');
  assert.equal(formatCreditsAmount(328.5), '328.50');
  assert.equal(formatShortMonthDay('2027-01-01T00:00:00.000Z', 'en'), 'Jan 1');
  assert.equal(formatShortMonthDay('2027-06-15T00:00:00.000Z', 'zh'), '6月15日');
  assert.equal(formatShortMonthDay(null, 'en'), null);

  const dualAccount = {
    authState: 'signed_in',
    providerRegistered: true,
    creditsBalance: 648.5,
    creditsPools: {
      monthly: {remaining: 320, cap: 500, resetsAt: '2027-01-01T00:00:00.000Z'},
      extraUsage: {remaining: 328.5, nextExpiryAt: '2027-06-15T00:00:00.000Z'},
    },
  };
  assert.deepEqual(takuCreditsRows(dualAccount, false, 'en', enAcc), [
    {key: 'monthly', label: 'Monthly Credits', value: '320 / 500 Credits', note: 'Resets Jan 1', noteTone: 'secondary'},
    {key: 'extraUsage', label: 'Extra Usage', value: '328.50 Credits', note: 'Earliest expiry Jun 15', noteTone: 'secondary'},
  ]);
  assert.deepEqual(takuCreditsRows(dualAccount, false, 'zh', zhAcc), [
    {key: 'monthly', label: '本月订阅额度', value: '320 / 500 Credits', note: '1月1日 重置', noteTone: 'secondary'},
    {key: 'extraUsage', label: 'Extra Usage', value: '328.50 Credits', note: '最早 6月15日 到期', noteTone: 'secondary'},
  ]);

  // Zero extra usage hides expiry date; offline status surfaces with destructive tone.
  const offlineDual = {
    ...dualAccount,
    transientOffline: true,
    creditsPools: {
      monthly: {remaining: 0, cap: 0, resetsAt: null},
      extraUsage: {remaining: 0, nextExpiryAt: '2027-06-15T00:00:00.000Z'},
    },
  };
  const offlineRows = takuCreditsRows(offlineDual, false, 'en', enAcc);
  assert.equal(offlineRows[0].value, '0 Credits');
  assert.equal(offlineRows[0].note, undefined);
  assert.equal(offlineRows[1].note, enAcc('takuOffline'));
  assert.equal(offlineRows[1].noteTone, 'destructive');

  // Legacy response without pools falls back to single Taku Credits row.
  assert.deepEqual(takuCreditsRows({authState: 'signed_in', providerRegistered: true, creditsBalance: 42.5}, false, 'en', enAcc), [
    {key: 'total', label: 'Taku Credits', value: '42.50 Credits', note: undefined, noteTone: 'secondary'},
  ]);
});
