import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {parseMainReply} from './genui.ts';
import {projectSession} from './session.ts';

// Replies exactly as the phone saved them while the chat still drew presets and JSON Render layouts.
const saved = JSON.parse(readFileSync(new URL('./savedReplies.json', import.meta.url), 'utf8'));
const project = reply => projectSession({thread: {id: reply.provenance.threadId, turns: [{
  id: reply.provenance.turnId, status: 'completed', mainReplies: {[reply.id]: reply},
  items: [{id: 'answer', type: 'agentMessage', text: reply.readableText, replyId: reply.id}],
}]}}).blocks.at(-1);

test('every reply saved with a retired layout still opens as its card and its full text', () => {
  assert.ok(saved.some(reply => reply.card.request.blocks.some(block => block.kind === 'preset')), 'preset data');
  assert.ok(saved.some(reply => reply.card.view), 'a JSON Render layout');
  for (const reply of saved) {
    assert.equal(parseMainReply(reply, reply.provenance.threadId, reply.provenance.turnId), reply, reply.key);
    const block = project(reply);
    assert.equal(block.text, reply.readableText);
    assert.ok(block.text.trim() && !block.text.includes('@taku.reply'), reply.key);
    assert.equal(block.parts.length, 1);
    assert.equal(block.parts[0].card.reply, reply);
  }
});

test('a saved reply no longer needs its layout, whatever that layout was', () => {
  for (const reply of saved) for (const card of [{request: reply.card.request},
    {request: reply.card.request, view: {catalogVersion: 'taku-ui-11-v3', spec: null}, assembly: 'unknown'}]) {
    const other = {...reply, card};
    assert.equal(parseMainReply(other, reply.provenance.threadId, reply.provenance.turnId), other, reply.key);
  }
});

test('a saved reply whose data cannot be read keeps its text', () => {
  for (const reply of saved) {
    const block = project({...reply, card: {...reply.card, request: {...reply.card.request, version: 1}}});
    assert.equal(block.text, reply.readableText);
    assert.equal(block.parts[0].card, undefined);
  }
});

test('plain Markdown answers and retired state cards stay readable in history', () => {
  const text = '## Weather\n\n- **Guangzhou** 24°C';
  const view = projectSession({thread: {id: 'thread', turns: [{id: 'turn', status: 'completed', items: [
    {id: 'answer', type: 'agentMessage', text},
    {id: 'card', type: 'dynamicToolCall', tool: 'taku_phone__with_state_card', namespace: 'taku_phone', status: 'completed', success: true,
      arguments: saved[0].card.request},
  ]}]}});
  assert.equal(view.blocks.at(-1).parts[0].text, text);
  assert.deepEqual(view.blocks.at(-1).parts[1].card.request, saved[0].card.request);
});
