import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {createHash} from 'node:crypto';
import {createInterface} from 'node:readline';
import test from 'node:test';
import {fileURLToPath} from 'node:url';

// The protocol contract tooling/printer-sim keeps for the lan_printer host tests: each test starts its own
// simulator on a free loopback port and stops it, so tests run in any order and in parallel.
const simulator = fileURLToPath(new URL('../tooling/printer-sim/printer_sim.py', import.meta.url));
const GCODE = 'G28\nG1 X10 Y10 F1500\n';

async function printer(t, mode, ...options) {
  const child = spawn('python3', ['-B', simulator, '--mode', mode, '--port', '0', ...options], {stdio: ['ignore', 'pipe', 'inherit']});
  t.after(() => new Promise(resolve => {
    if (child.exitCode !== null) return resolve();
    child.once('exit', resolve);
    child.kill();
  }));
  const lines = createInterface({input: child.stdout});
  const first = await new Promise((resolve, reject) => {
    lines.once('line', resolve);
    child.once('exit', code => reject(new Error(`simulator exited ${code}`)));
  });
  lines.close();
  const port = Number(/^LISTENING (\d+)$/.exec(first)?.[1]);
  assert.ok(port > 0, first);
  const base = `http://127.0.0.1:${port}`;
  // raw: the body as text, for downloads and answers that are not JSON.
  const call = async (method, path, {json, form, headers = {}, raw = false} = {}) => {
    const response = await fetch(base + path, {
      method, redirect: 'manual', headers: json ? {'Content-Type': 'application/json', ...headers} : headers,
      body: json ? JSON.stringify(json) : form,
    });
    const text = await response.text();
    return {status: response.status, headers: response.headers, body: raw ? text : text ? JSON.parse(text) : null};
  };
  return {call, state: async () => (await call('GET', '/_sim/state')).body, control: json => call('POST', '/_sim/control', {json})};
}

function upload(name, text, fields = {}) {
  const form = new FormData();
  for (const [key, value] of Object.entries(fields)) form.append(key, value);
  form.append('file', new Blob([text]), name);
  return form;
}

const sha256 = text => createHash('sha256').update(text).digest('hex');
const sha1 = text => createHash('sha1').update(text).digest('hex');

test('Moonraker: info, checksum-verified upload, start, busy and cancel', async t => {
  const sim = await printer(t, 'moonraker');
  const info = await sim.call('GET', '/server/info');
  assert.equal(info.status, 200);
  assert.equal(info.body.result.klippy_state, 'ready');
  assert.equal((await sim.call('GET', '/printer/info')).body.result.state, 'ready');

  const wrong = await sim.call('POST', '/server/files/upload', {form: upload('a.gcode', GCODE, {root: 'gcodes', checksum: '0'.repeat(64)})});
  assert.equal(wrong.status, 422);
  assert.deepEqual(Object.keys((await sim.state()).files), []);
  const stl = await sim.call('POST', '/server/files/upload', {form: upload('a.stl', 'solid x', {root: 'gcodes'})});
  assert.equal(stl.status, 400);

  const stored = await sim.call('POST', '/server/files/upload', {form: upload('taku-a.gcode', GCODE, {root: 'gcodes', checksum: sha256(GCODE)})});
  assert.equal(stored.status, 201);
  assert.equal(stored.body.result.item.path, 'taku-a.gcode');
  assert.equal((await sim.state()).files['taku-a.gcode'].sha256, sha256(GCODE));

  assert.equal((await sim.call('POST', '/printer/print/start', {json: {filename: 'taku-a.gcode'}})).status, 200);
  const query = await sim.call('GET', '/printer/objects/query?print_stats&virtual_sdcard');
  assert.equal(query.body.result.status.print_stats.state, 'printing');
  assert.equal(query.body.result.status.print_stats.filename, 'taku-a.gcode');
  const history = (await sim.call('GET', '/server/history/list?limit=1&order=desc')).body.result.jobs[0];
  assert.equal(history.status, 'in_progress');
  assert.equal(history.job_id, '000001');
  assert.equal((await sim.call('POST', '/printer/print/start', {json: {filename: 'taku-a.gcode'}})).status, 409);

  assert.equal((await sim.call('POST', '/printer/print/cancel', {json: {}})).status, 200);
  assert.equal((await sim.call('GET', '/printer/objects/query?print_stats')).body.result.status.print_stats.state, 'cancelled');
  assert.equal((await sim.call('POST', '/printer/print/cancel', {json: {}})).status, 409);
  const state = await sim.state();
  assert.equal(state.starts, 1);
  assert.equal(state.cancels, 1);
});

test('Moonraker prints complete on their own', async t => {
  const sim = await printer(t, 'moonraker', '--print-seconds', '0.3');
  await sim.call('POST', '/server/files/upload', {form: upload('quick.gcode', GCODE, {root: 'gcodes'})});
  await sim.call('POST', '/printer/print/start', {json: {filename: 'quick.gcode'}});
  await new Promise(resolve => setTimeout(resolve, 500));
  assert.equal((await sim.call('GET', '/printer/objects/query?print_stats')).body.result.status.print_stats.state, 'complete');
  assert.equal((await sim.call('GET', '/server/history/list?limit=1')).body.result.jobs[0].status, 'completed');
});

test('OctoPrint: version, upload metadata with SHA-1, select and print, busy and cancel', async t => {
  const sim = await printer(t, 'octoprint');
  const version = await sim.call('GET', '/api/version');
  assert.equal(version.body.api, '0.1');
  assert.equal((await sim.call('GET', '/api/printer')).body.state.text, 'Operational');
  assert.equal((await sim.call('GET', '/api/job')).body.state, 'Operational');

  const stored = await sim.call('POST', '/api/files/local', {form: upload('taku-b.gcode', GCODE, {select: 'false', print: 'false'})});
  assert.equal(stored.status, 201);
  const metadata = await sim.call('GET', '/api/files/local/taku-b.gcode');
  assert.equal(metadata.body.size, GCODE.length);
  assert.equal(metadata.body.hash, sha1(GCODE));
  assert.equal((await sim.call('GET', '/api/files/local/missing.gcode')).status, 404);
  assert.equal((await sim.call('POST', '/api/files/local', {form: upload('model.stl', 'solid x\n facet')})).status, 201);
  assert.equal((await sim.call('POST', '/api/files/local/model.stl', {json: {command: 'select', print: true}})).status, 409);

  assert.equal((await sim.call('POST', '/api/files/local/taku-b.gcode', {json: {command: 'select', print: true}})).status, 204);
  const job = (await sim.call('GET', '/api/job')).body;
  assert.equal(job.state, 'Printing');
  assert.equal(job.job.file.path, 'taku-b.gcode');
  assert.equal(typeof job.progress.printTime, 'number');
  assert.equal((await sim.call('GET', '/api/printer')).body.state.flags.printing, true);
  assert.equal((await sim.call('POST', '/api/files/local/taku-b.gcode', {json: {command: 'select', print: true}})).status, 409);

  assert.equal((await sim.call('POST', '/api/job', {json: {command: 'cancel'}})).status, 204);
  assert.equal((await sim.call('GET', '/api/job')).body.state, 'Operational');
  assert.equal((await sim.call('POST', '/api/job', {json: {command: 'cancel'}})).status, 409);
  assert.equal((await sim.state()).starts, 1);
});

test('OctoPrint without a slicer refuses STL with 415; a disconnected printer answers 409', async t => {
  const sim = await printer(t, 'octoprint', '--no-slicer');
  assert.equal((await sim.call('POST', '/api/files/local', {form: upload('model.stl', 'solid x')})).status, 415);
  assert.equal((await sim.call('POST', '/api/files/local', {form: upload('part.gco', GCODE)})).status, 201);
  await sim.control({action: 'connected', value: false});
  assert.equal((await sim.call('GET', '/api/printer')).status, 409);
});

test('a corrupting printer stores different bytes: Moonraker 422, OctoPrint a different SHA-1', async t => {
  const moonraker = await printer(t, 'moonraker', '--corrupt-upload');
  const refused = await moonraker.call('POST', '/server/files/upload', {form: upload('c.gcode', GCODE, {root: 'gcodes', checksum: sha256(GCODE)})});
  assert.equal(refused.status, 422);
  const octoprint = await printer(t, 'octoprint', '--corrupt-upload');
  await octoprint.call('POST', '/api/files/local', {form: upload('c.gcode', GCODE)});
  assert.notEqual((await octoprint.call('GET', '/api/files/local/c.gcode')).body.hash, sha1(GCODE));
});

test('API keys: Moonraker answers 401 and OctoPrint 403 without the key', async t => {
  const moonraker = await printer(t, 'moonraker', '--api-key', 'k1');
  assert.equal((await moonraker.call('GET', '/server/info')).status, 401);
  assert.equal((await moonraker.call('GET', '/server/info', {headers: {'X-Api-Key': 'k1'}})).status, 200);
  const octoprint = await printer(t, 'octoprint', '--api-key', 'k2');
  assert.equal((await octoprint.call('GET', '/api/version')).status, 403);
  assert.equal((await octoprint.call('GET', '/api/version', {headers: {'X-Api-Key': 'wrong'}})).status, 403);
});

test('writes refused for a missing key or by a redirect still count as raw requests, never as applied', async t => {
  for (const [mode, store, start, cancel, refusal] of [
    ['moonraker', form => ['/server/files/upload', form], ['/printer/print/start', {filename: 'external.gcode'}],
      ['/printer/print/cancel', {}], 401],
    ['octoprint', form => ['/api/files/local', form], ['/api/files/local/external.gcode', {command: 'select', print: true}],
      ['/api/job', {command: 'cancel'}], 403],
  ]) {
    const locked = await printer(t, mode, '--api-key', 'k');
    await locked.control({action: 'start', file: 'external.gcode'});
    await locked.control({action: 'finish'});
    const [path, form] = store(upload('taku-k.gcode', GCODE, mode === 'moonraker' ? {root: 'gcodes'} : {}));
    assert.equal((await locked.call('POST', path, {form})).status, refusal);
    assert.equal((await locked.call('POST', start[0], {json: start[1]})).status, refusal);
    assert.equal((await locked.call('POST', cancel[0], {json: cancel[1]})).status, refusal);
    let state = await locked.state();
    assert.deepEqual([state.upload_requests, state.start_requests, state.cancel_requests], [1, 1, 1], mode);
    assert.deepEqual([state.uploads, state.starts, state.cancels], [0, 0, 0], mode);

    const redirected = await printer(t, mode, '--redirect-once');
    await redirected.control({action: 'start', file: 'external.gcode'});
    await redirected.control({action: 'finish'});
    assert.equal((await redirected.call('POST', start[0], {json: start[1]})).status, 302);
    state = await redirected.state();
    assert.equal(state.start_requests, 1, mode);
    assert.equal(state.starts, 0, mode);
  }
});

test('--redirect-once answers the first request with a 302 elsewhere, then serves normally', async t => {
  const sim = await printer(t, 'moonraker', '--redirect-once');
  const first = await sim.call('GET', '/server/info');
  assert.equal(first.status, 302);
  assert.match(first.headers.get('location'), /^http:\/\/198\.51\.100\.7\//);
  assert.equal((await sim.call('GET', '/server/info')).status, 200);
});

test('a print started at the printer is a new job, and not counted as an API start', async t => {
  const sim = await printer(t, 'moonraker');
  await sim.control({action: 'start', file: 'external.gcode'});
  await sim.control({action: 'finish'});
  await sim.control({action: 'start', file: 'external.gcode'});
  const jobs = (await sim.call('GET', '/server/history/list?limit=2')).body.result.jobs;
  assert.deepEqual(jobs.map(job => job.job_id), ['000002', '000001']);
  assert.equal((await sim.state()).starts, 0);
});

test('drop_write_reply applies the next start or cancel, then closes the connection without an answer', async t => {
  const sim = await printer(t, 'octoprint');
  await sim.call('POST', '/api/files/local', {form: upload('d.gcode', GCODE)});
  await sim.control({action: 'drop_write_reply'});
  await assert.rejects(sim.call('POST', '/api/files/local/d.gcode', {json: {command: 'select', print: true}}));
  assert.equal((await sim.state()).state, 'printing');
  await sim.control({action: 'drop_write_reply'});
  await assert.rejects(sim.call('POST', '/api/job', {json: {command: 'cancel'}}));
  const state = await sim.state();
  assert.equal(state.state, 'standby');
  assert.equal(state.starts, 1);
  assert.equal(state.cancels, 1);
});

test('stored files download as the real interfaces serve them, and raw request counters count every request', async t => {
  for (const [mode, store, download] of [
    ['moonraker', name => ['/server/files/upload', upload(name, GCODE, {root: 'gcodes'})], name => `/server/files/gcodes/${name}`],
    ['octoprint', name => ['/api/files/local', upload(name, GCODE)], name => `/downloads/files/local/${name}`],
  ]) {
    const sim = await printer(t, mode);
    const [path, form] = store('taku-r.gcode');
    assert.equal((await sim.call('POST', path, {form})).status, 201);
    const stored = await sim.call('GET', download('taku-r.gcode'), {raw: true});
    assert.equal(stored.status, 200);
    assert.equal(stored.body, GCODE);
    assert.equal((await sim.call('GET', download('missing.gcode'), {raw: true})).status, 404);
    const state = await sim.state();
    assert.equal(state.http_requests, 3);
    assert.equal(state.upload_requests, 1);
    assert.equal(state.uploads, 1);
  }
});

test('replace_on_next_state replaces the next uploaded file at the first state query after its upload', async t => {
  for (const grow of [false, true]) {
    const sim = await printer(t, 'octoprint');
    await sim.control({action: 'replace_on_next_state', grow});
    await sim.call('GET', '/api/printer');
    await sim.call('POST', '/api/files/local', {form: upload('taku-x.gcode', GCODE)});
    assert.equal((await sim.call('GET', '/api/files/local/taku-x.gcode')).body.hash, sha1(GCODE));
    assert.equal((await sim.state()).files['taku-x.gcode'].sha256, sha256(GCODE));
    await sim.call('GET', '/api/printer');
    const replaced = (await sim.call('GET', '/downloads/files/local/taku-x.gcode', {raw: true})).body;
    assert.notEqual(replaced, GCODE);
    // By default one visible byte changes, so only a hash tells the files apart; grow appends a line.
    if (grow) assert.ok(replaced.startsWith(GCODE) && replaced.length > GCODE.length);
    else assert.equal(replaced.length, GCODE.length);
    assert.equal((await sim.state()).files['taku-x.gcode'].sha256, sha256(replaced));
    assert.equal((await sim.state()).uploads, 1);
  }
});

test('stall_next_download holds the next download back once, before its headers or after its first half', async t => {
  for (const mode of ['moonraker', 'octoprint']) {
    const sim = await printer(t, mode);
    const [path, form, download] = mode === 'moonraker'
      ? ['/server/files/upload', upload('taku-s.gcode', GCODE, {root: 'gcodes'}), '/server/files/gcodes/taku-s.gcode']
      : ['/api/files/local', upload('taku-s.gcode', GCODE), '/downloads/files/local/taku-s.gcode'];
    await sim.call('POST', path, {form});
    for (const stall of [{phase: 'headers', seconds: 0.4}, {phase: 'body', lead: 0.2, seconds: 0.4}]) {
      await sim.control({action: 'stall_next_download', ...stall});
      const began = performance.now();
      const held = await sim.call('GET', download, {raw: true});
      assert.ok(performance.now() - began >= 350, `${mode} ${stall.phase}`);
      assert.equal(held.body, GCODE);
      const quick = performance.now();
      assert.equal((await sim.call('GET', download, {raw: true})).body, GCODE);
      assert.ok(performance.now() - quick < 350, `${mode}: only the next download is held back`);
    }
  }
});

test('write reply controls apply the next start or cancel, then answer 200 garbled, 200 oversized or 502', async t => {
  for (const mode of ['moonraker', 'octoprint']) {
    const sim = await printer(t, mode);
    const start = mode === 'moonraker'
      ? () => sim.call('POST', '/printer/print/start', {json: {filename: 'external.gcode'}, raw: true})
      : () => sim.call('POST', '/api/files/local/external.gcode', {json: {command: 'select', print: true}, raw: true});
    const cancel = mode === 'moonraker'
      ? () => sim.call('POST', '/printer/print/cancel', {json: {}, raw: true})
      : () => sim.call('POST', '/api/job', {json: {command: 'cancel'}, raw: true});
    await sim.control({action: 'start', file: 'external.gcode'});
    await sim.control({action: 'finish'});
    const replies = [];
    const actions = ['corrupt_write_reply', 'bare_value_write_reply', 'bare_key_write_reply', 'invalid_utf8_write_reply',
      'oversize_write_reply', 'http_5xx_write_reply'];
    for (const action of actions) {
      await sim.control({action});
      replies.push(await start());
      await sim.control({action});
      replies.push(await cancel());
    }
    assert.deepEqual(replies.map(reply => reply.status), [200, 200, 200, 200, 200, 200, 200, 200, 200, 200, 502, 502]);
    assert.throws(() => JSON.parse(replies[0].body));
    assert.equal(replies[2].body, '{"result":bad}');
    assert.equal(replies[4].body, '{result:ok}');
    // fetch decodes leniently: the byte 0xFF arrives as U+FFFD.
    assert.equal(replies[6].body, '{"result":"ok\uFFFD"}');
    assert.ok(replies[8].body.length > 256 * 1024);
    assert.match(replies[10].body, /<html>/);
    let state = await sim.state();
    assert.equal(state.starts, actions.length);
    assert.equal(state.cancels, actions.length);
    assert.equal(state.start_requests, actions.length);
    assert.equal(state.cancel_requests, actions.length);
    await sim.control({action: 'refuse_next_write', status: 409});
    const refused = await start();
    assert.equal(refused.status, 409);
    assert.equal(refused.body, 'Refused by the printer simulator');
    state = await sim.state();
    assert.equal(state.starts, actions.length);
    assert.equal(state.start_requests, actions.length + 1);
    assert.equal(state.state, mode === 'moonraker' ? 'cancelled' : 'standby');
    assert.equal((await start()).status, mode === 'moonraker' ? 200 : 204);
  }
});
