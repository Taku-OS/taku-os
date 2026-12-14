import test from 'node:test';
import assert from 'node:assert/strict';
import {languageFor} from './index.ts';
import {accountTextFor} from './accounts.ts';
import {approvalTitle, connectionError, connectionTextFor} from './connections.ts';
import {systemAiTextFor, metricLabel} from './systemAi.ts';
import {accountsSummary, connectionChoices, connectionWarnings} from '../model/assistantConnection.ts';
import {acpLine} from '../model/agyGemini.ts';
import {projectSession} from '../model/session.ts';
import {turnError} from '../model/turnError.ts';
import {taskMessage} from '../model/taskMessage.ts';

const en = connectionTextFor('en'), zh = connectionTextFor('zh');
const cn = /[\u4e00-\u9fff]/;
test('settings use Chinese for both Chinese scripts and English for other locales', () => {
  for (const tag of ['zh-Hans-CN', 'zh-TW', 'zh-Hant-HK']) assert.equal(languageFor(tag), 'zh');
  for (const tag of ['en-GB', 'en-US', 'ja-JP', null]) assert.equal(languageFor(tag), 'en');
  for (const key of ['officialAccount','officialKey','customApi','codexTitle','chatEngines','newChats','thisChat','usageTitle','accountServices','baseHint','discoverHint','fetchModels']) {
    assert.match(zh(key), cn);
    assert.doesNotMatch(en(key), cn);
  }
});

test('model and task names are substituted literally and exactly once', () => {
  const name = 'Desk $& {name} · 東京';
  assert.equal(zh('onlyFor',{name}), '仅用于「' + name + '」');
  assert.equal(en('onlyFor',{name}), 'Only for “' + name + '”');
  assert.equal(zh('differentEngines',{current:'Codex', name:'Claude Code'}),'当前 Codex · 默认 Claude Code');
  assert.equal(zh('switchCodexBody',{label:name}).includes(name),true);
});

test('advanced connection descriptions and warnings are translated without changing routing', () => {
  const service = {mode:'magpie',model:'missing',models:[], agy: {installed:true,state:'needs_login'}};
  assert.equal(connectionWarnings(service,zh).length, 2);
  assert.ok(connectionWarnings(service,zh).every(value => cn.test(value)));
  assert.ok(connectionWarnings(service,en).every(value => !cn.test(value)));
  const rows = connectionChoices(service,zh);
  assert.deepEqual(rows.map(row => row.select),connectionChoices(service,en).map(row => row.select));
  assert.ok(rows.every(row => cn.test(row.sub)));
  assert.match(accountsSummary('agy_acp',false,zh),cn);
  assert.match(accountsSummary('claude_acp',false,zh),cn);
  const state = {protocolVersion:1,agentVersion:'1.5.30',loadSession:true};
  assert.equal(acpLine(state,accountTextFor('en')), 'ACP v1 · agent 1.5.30 · session resume');
  assert.equal(acpLine(state,accountTextFor('zh')), 'ACP v1 · 引擎版本 1.5.30 · 支持恢复会话');
  assert.match(accountTextFor('zh')('agyUsed'),/已有对话不受影响/);
});

test('runtime and key setup errors never fall through to raw service diagnostics', () => {
  for (const code of ['RUNTIME_BUSY','RUNTIME_CHANGED','CLAUDE_SIGN_IN_REQUIRED','CODEX_SIGN_IN_REQUIRED','AGY_SIGN_IN_REQUIRED',
    'MODEL_DISCOVERY_FAILED','INVALID_BASE_URL','INVALID_MODEL_ID','SECRET_EMPTY','AGY_STOP_UNCONFIRMED','SETTINGS_CHANGED',
    'CLAUDE_UNKNOWN','constructor','__proto__','Tasks are still running or queued.']) {
    const error=Object.assign(new Error('private diagnostic'),{code});
    assert.match(connectionError(error,zh),cn);
    assert.doesNotMatch(connectionError(error,en),cn);
    assert.ok(!connectionError(error,en).includes(error.message));
    assert.notEqual(connectionError(new Error(code),zh),code);
  }
  assert.match(connectionError(new Error('Tasks are still running or queued.'),zh),/排队/);
  assert.match(turnError('AGY_SIGN_IN_REQUIRED',true).summary,/登录/);
  assert.match(turnError('CLAUDE_SIGN_IN_REQUIRED',false).summary,/not signed in/);
  assert.match(taskMessage('zh','AGY_STOP_UNCONFIRMED','message'), /停止/);
  assert.equal(taskMessage('zh','AGY_FUTURE','raw response'), 'raw response');
});

test('approval prompts retain source engine, target and user text', () => {
  const tool = 'Edit foo.ts', reason = 'Allow Claude Code to run Edit foo.ts?';
  const input = {thread:{id:'t',turns:[]},native:{ready:true,requests:[{key:'k',method:'phone/action/requestApproval',
    runtime:'claude_acp',params:{threadId:'t',tool,reason}}]}};
  const question = projectSession(input).questions[0];
  assert.equal(question.runtime,'claude_acp');
  assert.equal(approvalTitle('zh',question.runtime,tool,reason),'允许 Claude Code 执行「Edit foo.ts」吗？');
  assert.equal(approvalTitle('en',question.runtime,tool,reason),reason);
  assert.equal(approvalTitle('zh',undefined,tool,reason),reason);
  assert.equal(approvalTitle('zh','agy_acp',tool,'A user message'),'A user message');
});

test('usage metrics translate fields, leaving provider identifiers intact', () => {
  const field = 'rateLimitsByLimitId.gpt-5.primary.usedPercent';
  assert.equal(metricLabel(field,systemAiTextFor('zh')), '额度组 · gpt-5 · 短周期 · 已用比例');
  assert.equal(metricLabel(field,systemAiTextFor('en')), 'Limit groups · gpt-5 · Short window · Usage');
});

test('a fourth adapter uses the broker approval name only with matching request details', () => {
  const reason = 'Allow Sample to run Edit notes?';
  assert.equal(approvalTitle('zh','sample_acp','Edit notes',reason,'Sample'),'允许 Sample 执行「Edit notes」吗？');
  assert.equal(approvalTitle('zh','sample_acp','Edit notes',reason,'Other'),reason);
  assert.equal(approvalTitle('zh','codex','Edit notes',reason,'Sample'),reason);
});
