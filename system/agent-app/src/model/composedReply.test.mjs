import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {parseMainReply, rejectReason} from './genuiCompose.ts';
import {templateSpec} from './genui.ts';
import {isTextReplySpec} from './chatReplySurface.ts';
import {cardImageUri} from './cardImage.ts';

// Written by the broker's MainReplyHostTest from composed records without element records; both sides check it.
const fixture = JSON.parse(readFileSync(new URL('./composedReplyFixture.json', import.meta.url), 'utf8'));
const request = fixture.card.request, spec = fixture.card.view.spec;

test('the broker lays a composed reply out exactly as the app does', () => {
  assert.deepEqual(templateSpec(request, spec.elements.root.props.scene), spec);
});

test('the automatically laid out reply is admitted as a primary card', () => {
  assert.ok(parseMainReply(fixture, fixture.provenance.threadId, fixture.provenance.turnId));
  assert.equal(rejectReason(spec, request), '');
  assert.equal(isTextReplySpec(spec), false);
});

test('a composed card names a scene, never a colour', () => {
  for (const scene of ['crimson', '#ff0000']) {
    const forged = structuredClone(fixture);
    forged.card.view.spec.elements.root.props.scene = scene;
    assert.equal(parseMainReply(forged, fixture.provenance.threadId), null, scene);
  }
});

test('composed images use the same handles as presets', () => {
  const images = request.blocks.flatMap(block => [block.image, ...block.items.map(item => item.image)]).filter(Boolean);
  assert.deepEqual(images.map(cardImageUri), [
    `content://org.agentos.assistant.agent-gateway/media/cache/${'d'.repeat(64)}`,
    'content://org.agentos.assistant.agent-gateway/app-icon/com.example.market',
    'content://org.agentos.assistant.agent-gateway/sent/0f8fad5b-d9cb-469f-a165-70867728950e',
  ]);
});

test('card images resolve only what the broker admits', () => {
  assert.equal(cardImageUri('https://example.com/a.jpg'), 'https://example.com/a.jpg');
  assert.equal(cardImageUri('asset:feed/presets/sample-hotel.jpg'), 'asset:feed/presets/sample-hotel.jpg');
  for (const ref of ['http://example.com/a.jpg', 'asset:feed/../secret', 'taku-media://map/' + 'c'.repeat(64), 'taku-media://crop/short', 'javascript:alert(1)', 'content://evil/x', '', undefined, 3]) {
    assert.equal(cardImageUri(ref), '', String(ref));
  }
});
