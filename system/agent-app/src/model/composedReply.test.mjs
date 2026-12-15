import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {parseMainReply, rejectReason} from './genuiCompose.ts';
import {GENERIC_KINDS, templateSpec} from './genui.ts';
import {isTextReplySpec} from './chatReplySurface.ts';
import {cardImageUri, setGalleryImageBase} from './cardImage.ts';

// Written by the broker's MainReplyHostTest from composed records without element records; both sides check it.
const replies = JSON.parse(readFileSync(new URL('./composedReplyFixture.json', import.meta.url), 'utf8'));
const fixture = replies[0], request = fixture.card.request;

test('the broker lays every composed reply out exactly as the app does', () => {
  for (const reply of replies) assert.deepEqual(templateSpec(reply.card.request), reply.card.view.spec, reply.card.request.title);
});

test('the fixture exercises every block kind and widget, so neither layout can drift unseen', () => {
  const blocks = replies.flatMap(reply => reply.card.request.blocks);
  const kinds = new Set(blocks.map(block => block.kind));
  for (const kind of GENERIC_KINDS) assert.ok(kinds.has(kind), kind);
  const widgets = new Set(replies.flatMap(reply => Object.values(reply.card.view.spec.elements).map(element => element.type)));
  for (const type of ['Metric', 'TimeDisplay', 'Collection', 'ChoiceGroup', 'Field', 'RouteView', 'MediaSurface', 'Progress', 'Overlay', 'Column', 'Text', 'Row', 'Button']) assert.ok(widgets.has(type), type);
  for (const type of ['instant', 'duration']) assert.ok(blocks.some(block => block.kind === 'metric' && block.value.type === type), type);
  assert.ok(blocks.some(block => block.kind === 'text' && block.config.group), 'prose inside a metric group');
});

test('the automatically laid out replies are admitted as primary cards', () => {
  for (const reply of replies) {
    assert.ok(parseMainReply(reply, reply.provenance.threadId, reply.provenance.turnId));
    assert.equal(rejectReason(reply.card.view.spec, reply.card.request), '');
    assert.equal(isTextReplySpec(reply.card.view.spec), false);
  }
});

test('a composed card carries no colour of its own', () => {
  for (const scene of ['sky', '#ff0000']) {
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
  for (const ref of ['http://example.com/a.jpg', 'asset:feed/../secret', 'asset:feed/a//b', 'asset:feed/x/', 'https://example.com/' + 'a'.repeat(490), 'taku-media://map/' + 'c'.repeat(64), 'taku-media://crop/short', 'javascript:alert(1)', 'content://evil/x', '', undefined, 3]) {
    assert.equal(cardImageUri(ref), '', String(ref));
  }
});

test('resolving a resolved image keeps it (presets hand PresetImage what mediaSource gave)', () => {
  for (const ref of ['taku-media://crop/' + 'e'.repeat(64), 'taku-media://attachment/0f8fad5b-d9cb', 'taku-media://app-icon/com.example.market']) {
    const once = cardImageUri(ref);
    assert.ok(once.startsWith('content://org.agentos.assistant.agent-gateway/'), ref);
    assert.equal(cardImageUri(once), once, ref);
  }
  assert.equal(cardImageUri('content://org.agentos.assistant.agent-gateway/media/crop/../x'), '');
});

test('only the web gallery may show its own http samples', () => {
  const sample = 'http://localhost:8081/gallery/landscape.svg';
  assert.equal(cardImageUri(sample), '');
  setGalleryImageBase('http://localhost:8081/gallery/');
  try {
    assert.equal(cardImageUri(sample), sample);
    assert.equal(cardImageUri('http://localhost:8081/other.svg'), '');
  } finally { setGalleryImageBase(null); }
});
