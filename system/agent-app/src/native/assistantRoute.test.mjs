import assert from 'node:assert/strict';
import test from 'node:test';
import {readFileSync} from 'node:fs';
import {redirectSystemPath} from './assistantRoute.ts';

const open = (path, initial = true) => redirectSystemPath({path, initial});

test('task links retain the original decimal string on cold and warm entry', () => {
  const id = '9223372036854775807';
  assert.equal(open(`taku-agent:///task-detail?taskId=${id}`), `/task-detail?taskId=${id}`);
  assert.equal(open('taku-agent:///task-detail?taskId=017', false), '/task-detail?taskId=017');
});

test('invalid task links land on the readable task error without an ID', () => {
  for (const query of ['', 'taskId=../17', 'taskId=4%ZZ', 'taskId=12&taskId=34', 'taskId=123456789012345678901', 'taskId=17%0a']) {
    assert.equal(open(`taku-agent:///task-detail?${query}`), '/task-detail');
  }
});

test('Google sign-in keeps its account destination on cold and warm starts', () => {
  for (const initial of [true, false]) {
    const route = '/system-ai?section=taku';
    const link = 'taku-agent://' + route;
    assert.equal(open(link, initial), route);
    assert.equal(open(link + '&from=connectors', initial), route + '&from=connectors');
    assert.equal(open(link + '&from=other', initial), route);
    assert.equal(open(link + '&from=connectors&from=other', initial), route);
    assert.equal(open(link + '&section=account', initial), '/system-ai');
  }
});

test('other assistant links keep their own destinations and validated parameters', () => {
  const threadId = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';
  const lease = `threadId=${threadId}&screenKey=task-1234567890abcdef1234&generation=bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb`;
  assert.equal(open('taku-agent:///'), '/');
  assert.equal(open('taku-agent:///system-ai?section=usage'), '/system-ai?section=usage');
  assert.equal(open('taku-agent:///system-ai?section=constructor'), '/system-ai');
  // Every section Settings opens, and the native caller's nonce, so a repeated link still rebuilds the pages.
  for (const section of ['app-access', 'workspaces', 'voice-input', 'audio-status']) {
    assert.equal(open(`taku-agent:///system-ai?section=${section}&open=1234`), `/system-ai?section=${section}&open=1234`);
  }
  assert.equal(open('taku-agent:///system-ai?open=99'), '/system-ai?open=99');
  assert.equal(open('taku-agent:///system-ai?section=voice&open=x1'), '/system-ai?section=voice');
  assert.equal(open('taku-agent:///system-ai?section=voice&open=1&open=2'), '/system-ai?section=voice');
  assert.equal(open(`taku-agent:///workspaces?${lease}`), `/workspaces?${lease}`);
  assert.equal(open('taku-agent://plugin-market'), '/plugin-market');
  assert.equal(open('taku-agent://proactive-events'), '/proactive-events');
  assert.equal(open('taku-agent:///proactive-events?source=calendar'), '/proactive-events?source=calendar');
  assert.equal(open('taku-agent:///proactive-events?source=../etc&source=calendar'), '/proactive-events');
  assert.equal(open('taku-agent:///proactive-events?source=Calendar%0a'), '/proactive-events');
  assert.equal(open(`taku-agent:///assistant-suggestion?captureId=${threadId}`), `/assistant-suggestion?captureId=${threadId}`);
  const management = `section=queue&threadId=${threadId}&taskId=42`;
  assert.equal(open(`taku-agent:///assistant-management?${management}`), `/assistant-management?${management}`);
  assert.equal(open('taku-agent:///assistant-management?threadId=invalid&taskId=1%2f2'), '/assistant-management');
});

test('the direct Audio entry and the Assistant launcher accept the same repeatable Settings links', () => {
  const entry = readFileSync(new URL('../../modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/SystemAiEntryActivity.kt', import.meta.url), 'utf8');
  const launcher = readFileSync(new URL('../../../assistant/src/org/agentos/assistant/AgentFrontendLauncher.kt', import.meta.url), 'utf8');
  const sections = source => [...source.match(/sections = setOf\(([^)]+)\)/i)[1].matchAll(/"([^"]+)"/g)].map(match => match[1]).sort();
  assert.deepEqual(sections(entry), sections(launcher));
  assert.match(entry, /appendQueryParameter\("open", [^)]*elapsedRealtime/);
  for (const section of sections(entry)) {
    for (const nonce of [1001, 1002]) {
      const path = `/system-ai?section=${section}&open=${nonce}`;
      assert.equal(open('taku-agent://' + path, false), path);
    }
  }
});

test('live settings links preserve the selected voice service and drop unrelated parameters', () => {
  for (const initial of [true, false]) {
    const base = 'taku-agent:///system-ai?section=';
    assert.equal(open(base + 'live-provider', initial), '/system-ai?section=live-provider');
    for (const provider of ['moss', 'fal', 'gemini', 'qwen', 'local']) {
      assert.equal(open(base + 'voice-keys&from=' + provider, initial), '/system-ai?section=voice-keys&from=' + provider);
    }
    assert.equal(open(base + 'chatgpt', initial), '/system-ai?section=chatgpt');
    assert.equal(open(base + 'chatgpt&from=local', initial), '/system-ai?section=chatgpt');
    assert.equal(open(base + 'voice-keys&from=other', initial), '/system-ai?section=voice-keys');
    assert.equal(open(base + 'voice-keys&from=fal&from=moss', initial), '/system-ai?section=voice-keys');
  }
});
