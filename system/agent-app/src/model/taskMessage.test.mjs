import assert from 'node:assert/strict';
import test from 'node:test';
import {taskMessage} from './taskMessage.ts';

test('a message without a known code is shown as written', () => {
  assert.equal(taskMessage('zh', '', 'The order was placed.'), 'The order was placed.');
  assert.equal(taskMessage('zh', 'SOMETHING_NEW', 'Newer broker text'), 'Newer broker text');
  assert.equal(taskMessage('zh', undefined, '已完成'), '已完成');
});

test('a runtime that cannot start is explained instead of reported as a background failure', () => {
  assert.equal(taskMessage('zh', 'RUNTIME_NOT_INSTALLED', 'x'), '此对话使用的运行时未安装。请前往设置安装，或用已安装的默认运行时新建任务。');
  assert.match(taskMessage('en', 'RUNTIME_NOT_INSTALLED', 'x'), /not installed\. Install it in Settings, or start a new task/);
  assert.match(taskMessage('zh', 'RUNTIME_NOT_FOUND', 'x'), /运行时已移除/);
  assert.match(taskMessage('zh', 'RUNTIME_UNAVAILABLE', 'x'), /运行时暂不可用/);
  assert.equal(taskMessage('zh', 'BACKGROUND_FAILED', 'x'), '后台执行失败，请先检查结果再重试。');
});

test('appended notes are localized with their message, in order', () => {
  assert.equal(taskMessage('zh', 'TURN_ENDED', 'x', ['HISTORY_UNSYNCED']), '本轮已结束，实际结果请查看回复。会话记录尚未完全同步，请重新打开会话以刷新。');
  assert.equal(taskMessage('en', 'TURN_ENDED', 'x', ['HISTORY_UNSYNCED']), 'This turn has ended. See the reply for the actual results. History has not fully synchronized. Reopen the conversation to refresh.');
  assert.match(taskMessage('zh', 'TURN_ENDED', 'x', ['HISTORY_UNSYNCED', 'HARNESS_INCOMPLETE']), /同步.*Harness 回执/);
  assert.equal(taskMessage('zh', 'TURN_ENDED', 'English from a newer broker', ['NEWER_NOTE']), 'English from a newer broker');
});
