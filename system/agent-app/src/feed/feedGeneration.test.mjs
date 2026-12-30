import test from 'node:test';
import assert from 'node:assert/strict';
import {compiledProject, FeedGenerationError, NSH_FEED_CATALOG, prepareFeedGeneration} from './feedGeneration.ts';

const context = {id: 'agent-generated:12345678-1234-4234-8234-123456789abc', createdAt: 1793836800000};
const model = 'configured-model/actual-release';

function nshContent() {
  return {
    summary: 'Review the supplied checklist with Taku',
    ui: {
      catalog: NSH_FEED_CATALOG,
      project: {
        presentationRef: `feed:${context.id}`,
        projectId: 'proj-checklist',
        projectRevision: 1,
        artifactKey: 'art-checklist-001',
        buildId: 'bld-checklist-001',
        params: {title: 'Before leaving'},
      },
    },
    actions: {review: {label: 'Review', intent: {type: 'ask-taku', prompt: 'Review the checklist choices I selected.'}}},
  };
}

function rejectWith(code) {
  return (error) => {
    assert.ok(error instanceof FeedGenerationError);
    assert.equal(error.code, code);
    return true;
  };
}

test('NSH feed generation compiles TSX source on-device and builds host-owned taku-nsh-1 envelope', async () => {
  const sourceReply = {
    summary: 'Review the supplied checklist with Taku',
    project: {
      entry: 'App.tsx',
      purpose: 'Before leaving checklist',
      files: {'App.tsx': 'import { mount, Text } from "nsh"; function App() { return <Text>Hi</Text>; } mount(App);'},
      params: {title: 'Before leaving'},
    },
    actions: {review: {label: 'Review', intent: {type: 'ask-taku', prompt: 'Review the checklist choices I selected.'}}},
  };
  let compiledCalls = 0;
  const prepared = await prepareFeedGeneration(
    {kind: 'prompt', prompt: 'Create a checklist card'},
    context,
    async (args) => {
      assert.equal(args.catalogVersion, 'taku-nsh-1');
      return {text: JSON.stringify(sourceReply), model};
    },
    {
      compileProject: async (req) => {
        compiledCalls += 1;
        assert.equal(req.presentationRef, `feed:${context.id}`);
        assert.equal(req.entry, 'App.tsx');
        return {
          presentationRef: req.presentationRef,
          projectId: 'proj-checklist',
          projectRevision: 1,
          artifactKey: 'art-checklist-001',
          buildId: 'bld-checklist-001',
        };
      },
    },
  );
  assert.equal(compiledCalls, 1);
  assert.equal(prepared.model, model);
  assert.equal(prepared.card.id, context.id);
  assert.equal(prepared.card.pinned, false);
  assert.equal(prepared.card.summary, sourceReply.summary);
  assert.deepEqual(prepared.card.ui, nshContent().ui);
  assert.deepEqual(prepared.card.actions, sourceReply.actions);
});

test('the assets of a project reach the compiler as the model named them', async () => {
  const generate = (assets) => {
    const compiled = [];
    const project = {files: {'App.tsx': 'mount(App);'}, assets};
    return prepareFeedGeneration(
      {kind: 'prompt', prompt: 'Make card'},
      context,
      async () => ({text: JSON.stringify({summary: 'Hotel', project}), model}),
      {compileProject: async (request) => { compiled.push(request); return nshContent().ui.project; }},
    ).then(() => compiled[0]);
  };
  const assets = {'assets/cover.jpg': {imageRef: `taku-media://cache/${'a'.repeat(64)}`}, 'assets/dot.png': 'aWNvbg=='};
  assert.deepEqual((await generate(assets)).assets, assets);
  assert.equal('assets' in (await generate(undefined)), false);
  for (const bad of ['x', {'a.png': 7}, {'a.png': {url: 'https://example.com/a.png'}}]) {
    await assert.rejects(generate(bad), rejectWith('INVALID_MODEL_OUTPUT'));
  }
});

test('unverified fabricated artifactKey in model output is rejected', async () => {
  const body = nshContent();
  await assert.rejects(
    prepareFeedGeneration(
      {kind: 'prompt', prompt: 'Make card'},
      context,
      async () => ({text: JSON.stringify(body), model}),
      {verifyProject: async () => false},
    ),
    rejectWith('ARTIFACT_NOT_FOUND'),
  );
});

test('legacy taku-feed-1 publication is rejected with LEGACY_FORMAT_RETIRED', async () => {
  const legacyCard = {
    schema: 'taku.feed-card/1',
    id: 'legacy-card-1',
    summary: 'Legacy card',
    ui: {catalog: 'taku-feed-1', spec: {root: 'card', elements: {}}, state: {}},
  };
  await assert.rejects(
    prepareFeedGeneration({kind: 'card', card: legacyCard}, context, async () => assert.fail('must not call model')),
    rejectWith('LEGACY_FORMAT_RETIRED'),
  );
});

test('missing project fields in taku-nsh-1 are rejected', async () => {
  const bad = {summary: 'Missing artifact', ui: {catalog: 'taku-nsh-1', project: {projectId: 'p1', projectRevision: 1}}};
  await assert.rejects(
    prepareFeedGeneration({kind: 'prompt', prompt: 'Make card'}, context, async () => ({text: JSON.stringify(bad), model})),
    rejectWith('INVALID_MODEL_OUTPUT'),
  );
});

test('parsed taku-nsh-1 card passes through without invoking model', async () => {
  const card = {
    schema: 'taku.feed-card/1',
    id: 'nsh-card-1',
    summary: 'Scoreboard',
    ui: nshContent().ui,
  };
  const prepared = await prepareFeedGeneration({kind: 'card', card}, context, async () => assert.fail('must not call model'));
  assert.equal(prepared.card, card);
});

const built = {state: 'compiled', presentationRef: 'feed:a', projectId: 'proj-a', projectRevision: 1, artifactKey: 'art-a', buildId: 'bld-a'};
const refused = (code) => ({state: 'failed', diagnostics: {code, message: code}});

test('a busy compiler is asked again for the same build', async () => {
  const answers = [refused('COMPILER_BUSY'), refused('COMPILER_BUSY'), built];
  const waits = [];
  const project = await compiledProject(async () => answers.shift(), async (ms) => { waits.push(ms); });
  assert.deepEqual(project, {presentationRef: 'feed:a', projectId: 'proj-a', projectRevision: 1, artifactKey: 'art-a', buildId: 'bld-a'});
  assert.deepEqual(waits, [1500, 3000]);
});

test('a build that gives no project fails with the reason the compiler gave', async () => {
  for (const [answer, code, calls] of [
    [refused('COMPILER_BUSY'), 'COMPILER_BUSY', 3],
    [refused('COMPILE_FAILED'), 'COMPILE_FAILED', 1],
    [refused('OUTPUT_TOO_LARGE'), 'OUTPUT_TOO_LARGE', 1],
    [refused('not a code'), 'COMPILE_FAILED', 1],
    [{...built, artifactKey: ''}, 'COMPILE_FAILED', 1],
    [{...built, buildId: ''}, 'COMPILE_FAILED', 1],
    [null, 'COMPILE_FAILED', 1],
  ]) {
    let asked = 0;
    await assert.rejects(compiledProject(async () => { asked += 1; return answer; }, async () => {}), rejectWith(code));
    assert.equal(asked, calls, code);
  }
});
