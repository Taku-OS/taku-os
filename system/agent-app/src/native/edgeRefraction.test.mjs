import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

const shader = (path) => {
  const source = readFileSync(new URL(path, import.meta.url), 'utf8');
  const body = /EDGE_REFRACTION = """([\s\S]*?)"""/.exec(source)?.[1];
  assert.ok(body, `EDGE_REFRACTION in ${path}`);
  return body.split('\n').map(line => line.trim()).filter(Boolean).join('\n');
};

test('the chat’s pinned Task row uses the Home feed’s edge lens, word for word', () => {
  assert.equal(
    shader('../../modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/EdgeBlurView.kt'),
    shader('../../modules/taku-home/android/src/main/java/org/agentos/agent/home/ui/effects/Shaders.kt'));
});

test('both apply it with the Figma "Taku · Edge Refraction" settings', () => {
  for (const path of ['../../modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/EdgeBlurView.kt',
    '../../modules/taku-home/android/src/main/java/org/agentos/agent/home/ui/effects/Shaders.kt']) {
    const source = readFileSync(new URL(path, import.meta.url), 'utf8');
    for (const uniform of ['"edge", 12f', '"blurZone", 28f', '"maxSigma", 6f', '"flare", 0.25f', '"dispersion", 0.4f'])
      assert.ok(source.includes(`setFloatUniform(${uniform}`), `${path}: ${uniform}`);
  }
});
