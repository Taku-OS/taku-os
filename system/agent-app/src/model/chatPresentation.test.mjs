import test from 'node:test';
import assert from 'node:assert/strict';
import {chatPresentation, createChatPresentation} from './chatPresentation.ts';
import {beginOptimisticSubmission, reconcileOptimisticSubmission} from './optimisticChat.ts';
import {projectSession} from './session.ts';
import {retainSessionBlocks} from './sessionStream.ts';

const request = {id: 'turn/u', turnId: 'turn', role: 'user', text: 'Check Clock', attachments: ['image'], activity: [], status: 'stopped', active: false};
const reply = {id: 'turn/after/u', turnId: 'turn', role: 'assistant', text: '', attachments: [], activity: [], status: 'stopped', active: false};

test('an empty native interruption stays with its request; task history remains intact', () => {
  const session = projectSession({thread: {id: 'clock', turns: [{id: 'turn', status: 'interrupted', items: [
    {id: 'u', type: 'userMessage', content: [{type: 'text', text: 'Check Clock'}]},
  ]}]}, native: {}, historyComplete: true});
  const nativeSnapshot = structuredClone(session.blocks);
  const chat = chatPresentation(session.blocks);
  assert.equal(chat.length, 1);
  assert.equal(chat[0].requestStopped, true);
  assert.equal(chat[0].text, 'Check Clock');
  assert.equal(chat[0].id, session.blocks[0].id);
  assert.deepEqual(session.blocks, nativeSnapshot);
  assert.equal(session.blocks.length, 2);
});

test('partial answers, tool history and attachments are never folded away', () => {
  for (const payload of [{text: 'Found Clock'}, {activity: [{id: 'tool'}]}, {attachments: ['image']},
    {parts: [{id: 'turn/reply', text: '', active: false, replyState: {phase: 'interrupted', code: 'TURN_INTERRUPTED'}}]}]) {
    const blocks = [request, {...reply, ...payload}];
    assert.deepEqual(chatPresentation(blocks), blocks);
  }
});

test('missing, unrelated or intervening requests retain a visible interruption', () => {
  for (const blocks of [[reply], [{...request, turnId: 'other'}, reply], [request, {...reply, id: 'partial', text: 'Checking'}, reply]]) {
    assert.deepEqual(chatPresentation(blocks), blocks);
  }
});

test('active, failed, completed and inconsistent states are not treated as empty interruptions', () => {
  for (const patch of [{active: true}, {status: 'failed'}, {status: 'completed'}, {status: 'running'}, {status: 'waiting'}]) {
    const blocks = [request, {...reply, ...patch}];
    assert.deepEqual(chatPresentation(blocks), blocks);
  }
  const mismatched = [{...request, status: 'completed'}, reply];
  assert.deepEqual(chatPresentation(mismatched), mismatched);
});

test('a reply stopped while thinking keeps what it thought instead of folding into its request', () => {
  const session = projectSession({thread: {id: 'clock', turns: [{id: 'turn', status: 'interrupted', items: [
    {id: 'u', type: 'userMessage', content: [{type: 'text', text: 'Check Clock'}]},
    {id: 'r', type: 'reasoning', summary: ['Looking for the Clock app'], content: []},
  ]}]}, native: {}, historyComplete: true});
  const chat = chatPresentation(session.blocks);
  assert.equal(chat.length, 2);
  assert.equal(chat[0].requestStopped, undefined);
  assert.equal(chat[1].status, 'stopped');
  assert.equal(chat[1].thinking.text, 'Looking for the Clock app');
});

const turnOf = (id, status, prompt, answer) => ({id, status, items: [
  {id: `${id}-u`, type: 'userMessage', content: [{type: 'text', text: prompt}]},
  ...(answer ? [{id: `${id}-a`, type: 'agentMessage', text: answer}] : []),
]});
const threadOf = turns => projectSession({thread: {id: 'chat', turns}, native: {}, historyComplete: true});
const send = (view, requestId, text) => beginOptimisticSubmission({threadId: 'chat', requestId, text, action: 'sendMessage'}, view, 100);

test('streaming the second turn keeps every row of the finished first turn', () => {
  const present = createChatPresentation();
  const done = turnOf('one', 'completed', 'First', 'First answer');
  let session = threadOf([done]);
  const first = reconcileOptimisticSubmission(send(threadOf([]), 'r1', 'First'), session, 200);
  assert.equal(first.state, 'settled');
  let second = send(session, 'r2', 'Second');
  const history = present(session.blocks, [first, second]).slice(0, 2);
  assert.deepEqual(history.map(block => block.id), ['optimistic/r1/user', 'optimistic/r1/assistant']);

  let streamed;
  for (const answer of ['', 'S', 'Sec', 'Second answer']) {
    session = retainSessionBlocks(threadOf([done, turnOf('two', 'inProgress', 'Second', answer)]), session);
    second = reconcileOptimisticSubmission(second, session, 300);
    const rows = present(session.blocks, [first, second]);
    assert.equal(rows.length, 4);
    assert.ok(rows[0] === history[0] && rows[1] === history[1], `the first turn was rebuilt at ${JSON.stringify(answer)}`);
    assert.equal(rows[3].id, 'optimistic/r2/assistant');
    assert.equal(rows[3].text, answer);
    assert.notEqual(rows[3], streamed);
    streamed = rows[3];
  }
  assert.deepEqual(present(session.blocks, [first, second]), chatPresentation(session.blocks, [first, second]));
});

test('a waiting local row keeps its identity until its send state changes', () => {
  const present = createChatPresentation();
  const request = send(null, 'r', 'Hello');
  const waiting = present([], [request]);
  assert.equal(present([], [{...request}]), waiting);
  const failed = present([], [{...request, state: 'failed', error: 'offline'}]);
  assert.equal(failed[0], waiting[0]);
  assert.notEqual(failed[1], waiting[1]);
  assert.equal(failed[1].responseError, 'offline');
  assert.deepEqual(present([], []), []);
});

/** A repeatable pseudo-random source, so a failing step can be run again. */
function randomFrom(seed) {
  let state = seed;
  const next = () => { state = (state * 1664525 + 1013904223) >>> 0; return state / 2 ** 32; };
  return {chance: share => next() < share, below: count => Math.floor(next() * count), pick: list => list[Math.floor(next() * list.length)]};
}

const sameFields = (a, b) => Object.keys(a).length === Object.keys(b).length && Object.keys(a).every(key => Object.hasOwn(b, key) && a[key] === b[key]);

test('any sequence of changes shows what a projection from scratch shows, and keeps the rows it left alone', () => {
  const states = ['sending', 'accepted', 'failed', 'timedOut', 'settled', 'settled', 'settled', 'stopped'];
  for (let seed = 1; seed <= 150; seed++) {
    const random = randomFrom(seed), present = createChatPresentation();
    let serial = 0, blocks = [], requests = [], shown = [];
    const blockOf = (role, turnId) => ({id: `${turnId}/${role}${++serial}`, turnId, role, text: role === 'user' ? `ask ${serial}` : random.pick(['', 'answer']),
      parts: [], attachments: [], activity: [], status: random.pick(['completed', 'completed', 'stopped', 'running']), active: false});
    const requestOf = refs => ({threadId: 'chat', requestId: `r${++serial}`, text: 'ask', action: 'sendMessage', startedAt: 0,
      baselineBlockIds: [], baselineTurnIds: [], state: random.pick(states), ...refs});
    const turn = () => {
      const turnId = `t${++serial}`, user = blockOf('user', turnId), reply = blockOf('assistant', turnId);
      return {blocks: random.chance(0.1) ? [user] : random.chance(0.1) ? [reply] : [user, reply],
        request: requestOf({turnId, userBlockId: random.chance(0.9) ? user.id : undefined, assistantBlockId: random.chance(0.9) ? reply.id : undefined})};
    };
    const append = () => { const added = turn(); blocks = [...blocks, ...added.blocks]; if (random.chance(0.8)) requests = [...requests, added.request]; };
    const replaceAt = (list, index, value) => list.map((item, at) => at === index ? value : item);
    const changes = [append, append, append,
      // The tail streams.
      () => { if (blocks.length) blocks = replaceAt(blocks, blocks.length - 1, {...blocks.at(-1), text: `${blocks.at(-1).text}+`}); },
      // A reaction, an attachment, an interruption or a retraction reaches any earlier message.
      () => { const at = random.below(blocks.length); if (blocks.length) blocks = replaceAt(blocks, at, {...blocks[at],
        ...random.pick([{reaction: '👍'}, {attachments: ['image']}, {status: 'stopped', text: ''}, {text: ''}, {role: 'user'}])}); },
      () => { const at = random.below(blocks.length); blocks = blocks.filter((_, index) => index !== at); },
      // Earlier history arrives, or a snapshot replaces, repeats or leaves out part of it.
      () => { blocks = [...turn().blocks, ...blocks]; },
      () => { const at = random.below(blocks.length + 1); blocks = [...blocks.slice(0, at), blockOf(random.pick(['user', 'assistant']), 'steer'), ...blocks.slice(at)]; },
      () => { if (blocks.length) blocks = [...blocks, {...random.pick(blocks)}]; },
      () => { const kept = blocks; blocks = blocks.slice(random.below(blocks.length + 1)); if (random.chance(0.5)) { check(); blocks = kept; } },
      // A local attempt changes state, is dropped, or claims a block, its own or another's.
      () => { requests = [...requests, requestOf({})]; },
      () => { const at = random.below(requests.length); if (requests.length) requests = replaceAt(requests, at, {...requests[at], state: random.pick(states)}); },
      () => { const at = random.below(requests.length); requests = requests.filter((_, index) => index !== at); },
      () => { const at = random.below(requests.length); if (requests.length && blocks.length) requests = replaceAt(requests, at,
        {...requests[at], [random.pick(['userBlockId', 'assistantBlockId'])]: random.pick(blocks).id}); },
    ];
    function check() {
      const expected = chatPresentation(blocks, requests), rows = present(blocks, requests);
      assert.deepEqual(rows, expected, `seed ${seed}`);
      const before = new Map(shown.map(row => [row.id, row]));
      // Rows are told apart by id, so only a list without repeated ids can keep each one.
      if (new Set(rows.map(row => row.id)).size === rows.length) {
        if (before.size === shown.length) for (const row of rows) {
          const previous = before.get(row.id);
          if (previous && sameFields(previous, row)) assert.equal(row, previous, `seed ${seed}: ${row.id} was rebuilt`);
        }
        assert.equal(present(blocks, requests), rows, `seed ${seed}: nothing changed`);
      }
      shown = rows;
    }
    for (let step = 0; step < 60; step++) { random.pick(changes)(); check(); }
  }
});

/** [turns] finished turns sent from this phone, then one whose reply is streaming. */
function longChat(turns) {
  const blocks = [], requests = [];
  for (let index = 0; index <= turns; index++) {
    const turnId = `turn-${index}`, streaming = index === turns, shared = {turnId, attachments: [], activity: [], status: streaming ? 'running' : 'completed'};
    blocks.push({...shared, id: `${turnId}/u`, role: 'user', text: `Question ${index}`, parts: [], active: false},
      {...shared, id: `${turnId}/a`, role: 'assistant', text: streaming ? '' : `Answer ${index}`, parts: [], active: streaming});
    requests.push({threadId: 'chat', requestId: `r${index}`, text: `Question ${index}`, action: 'sendMessage', startedAt: 0, baselineBlockIds: [], baselineTurnIds: [],
      state: 'settled', turnId, userBlockId: `${turnId}/u`, assistantBlockId: `${turnId}/a`});
  }
  return {blocks, requests};
}
const streamed = (blocks, delta) => [...blocks.slice(0, -1), {...blocks.at(-1), text: 'word '.repeat(delta + 1)}];

test('a streamed delta neither searches nor projects the finished turns of a long chat', () => {
  const {blocks, requests} = longChat(200), present = createChatPresentation();
  let reads = 0;
  const watched = blocks.map((block, index) => index >= blocks.length - 2 ? block
    : Object.defineProperty({...block}, 'id', {enumerable: true, get() { reads++; return block.id; }}));
  present(watched, requests);
  assert.ok(reads > 0);
  reads = 0;
  for (let delta = 0; delta < 200; delta++) assert.equal(present(streamed(watched, delta), requests).at(-1).text, 'word '.repeat(delta + 1));
  assert.equal(reads, 0);
});

// Run manually from system/agent-app with TAKU_CHAT_BENCHMARK=1 bun test ./src/model/chatPresentation.test.mjs
if (process.env.TAKU_CHAT_BENCHMARK === '1') test('200 streamed deltas after 200 finished turns cost less than projecting the chat for each', () => {
  const {blocks, requests} = longChat(200), deltas = Array.from({length: 200}, (_, delta) => streamed(blocks, delta));
  const measure = present => {
    present(blocks, requests);
    return deltas.map(next => { const start = performance.now(); present(next, requests); return performance.now() - start; }).sort((a, b) => a - b);
  };
  measure(chatPresentation); measure(createChatPresentation()); // compiled before they are timed
  const whole = measure(chatPresentation), incremental = measure(createChatPresentation());
  const report = times => `p50 ${times[100].toFixed(4)} ms, p99 ${times[198].toFixed(4)} ms, total ${times.reduce((sum, time) => sum + time, 0).toFixed(1)} ms`;
  console.info(`chatPresentation, 200 turns + 200 deltas: whole ${report(whole)}; incremental ${report(incremental)}`);
  assert.ok(incremental[100] < whole[100] / 2, 'the median delta is at least twice as fast');
});
