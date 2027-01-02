import test from 'node:test';
import assert from 'node:assert/strict';
import {settingsTextFor} from '../i18n/settings.ts';
import {acceptsUpdateQuote, runtimeUpdateInFlight, runtimeUpdateView, updateScheduleNote} from './runtimeUpdates.ts';

const en = settingsTextFor('en');
const zh = settingsTextFor('zh');
const runtime = (state, fields = {}) => ({
  id: 'codex', installed: true, version: '0.161.0',
  update: {state, quote: 'b'.repeat(64), version: '0.170.0', totalBytes: 20_000_000, ...fields},
});

test('only the broker can offer updates for installed runtimes', () => {
  const available = runtime('available');
  assert.equal(runtimeUpdateView({id: 'codex', installed: true}, en), null, 'no update support on this ROM');
  assert.equal(runtimeUpdateView({...available, builtIn: false}, en), null, 'external ACP bridge');
  const missing = runtimeUpdateView({...available, id: 'claude', installed: false}, en);
  assert.equal(missing.note, en('runtimeNotInstalled'));
  assert.equal(missing.action, undefined);
  assert.equal(runtimeUpdateView(runtime('available', {version: ''}), en).action, undefined);
  const view = runtimeUpdateView(available, en);
  assert.equal(view.note, '0.161.0 · 0.170.0 available · 20 MB');
  assert.equal(view.action, en('rtUpdateInstall'));
  assert.equal(runtimeUpdateView({...available, version: ''}, zh).note, '版本未知 · 可更新至 0.170.0 · 20 MB');
});

test('the confirmation repeats the quoted transfer cost and refuses an invalid amount', () => {
  for (const t of [en, zh]) {
    const offer = runtime('available', {totalBytes: 20_000_001});
    const expected = t('rtCost', {size: '21 MB'}) + '\n' + t('rtUpdateNote');
    assert.equal(runtimeUpdateView(offer, t).confirmation, expected);
    const retry = runtime('failed', {totalBytes: 20_000_001, error: 'RUNTIME_DOWNLOAD_FAILED'});
    assert.equal(runtimeUpdateView(retry, t).confirmation, expected);
    for (const totalBytes of [undefined, -1, 0, 1.5, NaN, Infinity]) {
      const invalid = runtime('available', {totalBytes});
      assert.equal(runtimeUpdateView(invalid, t).action, undefined);
      assert.equal(acceptsUpdateQuote(invalid, invalid), false);
    }
  }
});

test('pending activation and byte progress never count as an updated runtime', () => {
  for (const state of ['checking', 'queued', 'downloading', 'pending']) {
    assert.equal(runtimeUpdateInFlight(runtime(state)), true);
    assert.equal(runtimeUpdateView(runtime(state), en).action, undefined);
  }
  for (const state of ['idle', 'available', 'current', 'failed', 'updated', 'rolled_back', 'incompatible']) {
    assert.equal(runtimeUpdateInFlight(runtime(state)), false);
  }
  const download = downloadedBytes => runtimeUpdateView(runtime('downloading', {downloadedBytes}), en).note;
  assert.match(download(5_000_000), /5 MB \/ 20 MB/);
  assert.match(download(20_000_000), /Verifying/);
  assert.match(runtimeUpdateView(runtime('pending'), zh).note, /0\.161\.0 → 0\.170\.0 · 等待任务结束/);
  assert.equal(runtimeUpdateView({...runtime('updated'), version: '0.170.0'}, en).note, '0.170.0 · Updated');
  assert.equal(runtimeUpdateView(runtime('current'), zh).note, '0.161.0 · 已是最新版本');
});

test('retry transfer failures but never reinstall quarantined, untrusted or incompatible releases', () => {
  for (const t of [en, zh]) {
    for (const [error, key] of Object.entries({
      RUNTIME_DOWNLOAD_FAILED: 'rtInterrupted', RUNTIME_STORAGE_ERROR: 'rtSpace', RUNTIME_INTEGRITY_FAILED: 'rtIntegrity',
      RUNTIME_ADDRESS_REFUSED: 'rtAddress',
    })) {
      const view = runtimeUpdateView(runtime('failed', {error}), t);
      assert.equal(view.action, t('retry'));
      assert.equal(view.error, true);
      assert.ok(view.note.includes(t(key)));
      assert.equal(runtimeUpdateView(runtime('failed', {error, version: ''}), t).action, undefined);
    }
    for (const [error, key] of Object.entries({
      RUNTIME_UPDATE_UNAVAILABLE: 'rtUpdateUnavailable', RUNTIME_UPDATE_SIGNATURE: 'rtUpdateSignature',
      RUNTIME_UPDATE_COMPATIBILITY: 'rtUpdateCompatibility', RUNTIME_UPDATE_HEALTH: 'rtUpdateHealth',
      RUNTIME_UPDATE_ROLLED_BACK: 'rtUpdateRolledBack', OTHER_ERROR: 'updateFailed',
    })) {
      const view = runtimeUpdateView(runtime('failed', {error}), t);
      assert.equal(view.action, undefined);
      assert.ok(view.note.includes(t(key)));
    }
    const restored = runtimeUpdateView(runtime('rolled_back'), t);
    assert.equal(restored.action, undefined);
    assert.equal(restored.note, '0.161.0 · ' + t('rtUpdateRolledBack'));
    const incompatible = runtimeUpdateView(runtime('incompatible', {requiredRom: '1.8'}), t);
    assert.equal(incompatible.action, undefined);
    assert.ok(incompatible.note.includes(t('rtUpdateRequires', {version: '1.8'})));
  }
});

test('only complete offers can be confirmed, including replacements with identical version and size', () => {
  const original = runtime('available');
  const replacement = runtime('available', {quote: 'c'.repeat(64)});
  assert.equal(acceptsUpdateQuote(original, replacement), false);
  assert.equal(acceptsUpdateQuote(replacement, replacement), true);
  for (const quote of [undefined, null, '', 42, 'B'.repeat(64), 'x'.repeat(64), 'b'.repeat(63), 'b'.repeat(65)]) {
    for (const state of ['available', 'failed']) {
      const bad = runtime(state, {quote, error: 'RUNTIME_STORAGE_ERROR'});
      assert.equal(runtimeUpdateView(bad, en).action, undefined);
      assert.equal(acceptsUpdateQuote(bad, bad), false);
    }
  }
});

test('version, size, target or state changing while the confirmation is open invalidates it', () => {
  const quoted = runtime('available');
  assert.equal(acceptsUpdateQuote(quoted, runtime('available')), true);
  const retry = runtime('failed', {error: 'RUNTIME_DOWNLOAD_FAILED'});
  assert.equal(acceptsUpdateQuote(retry, retry), true);
  for (const changed of [
    runtime('available', {version: '0.171.0'}), runtime('available', {totalBytes: 50_000_000}),
    {...quoted, id: 'dsh'}, {...quoted, installed: false}, runtime('pending'), runtime('rolled_back'),
  ]) assert.equal(acceptsUpdateQuote(quoted, changed), false);
});

test('a hosted OpenCode update uses the same confirmation and quote checks', () => {
  const offer = {
    ...runtime('available', {version: '2.6.7', totalBytes: 260_054_120}),
    id: 'opencode', builtIn: true, version: '2.6.6',
  };
  const view = runtimeUpdateView(offer, en);
  assert.equal(view.note, '2.6.6 · 2.6.7 available · 261 MB');
  assert.equal(view.action, en('rtUpdateInstall'));
  assert.match(runtimeUpdateView(offer, zh).confirmation, /261 MB/);
  assert.ok(acceptsUpdateQuote(offer, offer));
  for (const change of [
    {id: 'claude'}, {builtIn: false}, {installed: false},
    {update: {...offer.update, state: 'downloading'}},
    {update: {...offer.update, quote: 'c'.repeat(64)}},
  ]) assert.equal(acceptsUpdateQuote(offer, {...offer, ...change}), false);
});

test('a required ROM can be a full release label or a bare version in both languages', () => {
  for (const t of [en, zh]) {
    for (const requiredRom of ['1.5', 'Taku OS 1.5', '  Taku OS  1.5  ']) {
      const view = runtimeUpdateView(runtime('incompatible', {requiredRom}), t);
      assert.equal(view.note, '0.161.0 → 0.170.0 · ' + t('rtUpdateRequires', {version: '1.5'}));
      assert.equal(view.note.match(/Taku OS/g).length, 1);
      assert.equal(view.action, undefined);
    }
  }
});

test('show confirmed check times only, in the Settings language, independent of manual updates', () => {
  const now = Date.UTC(2026, 11, 28, 8);
  const list = {autoUpdate: true, lastUpdateCheckAt: now - 10, nextAutoUpdateCheckAt: now + 100};
  const text = updateScheduleNote(list, en, 'en', now);
  assert.match(text, /^Last checked .+\nNext check .+$/u);
  assert.match(updateScheduleNote(list, zh, 'zh', now), /^上次检查 .+\n下次检查 .+$/u);
  assert.match(updateScheduleNote({...list, autoUpdate: false}, en, 'en', now), /^Last checked .+$/u);
  assert.match(updateScheduleNote(list, en, 'en', now + 150), /Automatic check due$/u);
  assert.equal(updateScheduleNote({}, zh, 'zh'), undefined);
  for (const invalid of [0, -1, NaN, Infinity, 9e15, 'test']) {
    assert.equal(updateScheduleNote({autoUpdate: true, lastUpdateCheckAt: invalid, nextAutoUpdateCheckAt: invalid}, en, 'en'), undefined);
  }
});
