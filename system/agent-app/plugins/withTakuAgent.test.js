const { test } = require('node:test');
const assert = require('node:assert/strict');
const { configureTranslucentThemes, configureConversationActivity } = require('./withTakuAgent')._test;

test('makes the manifest launch theme translucent while preserving the native splash handoff', () => {
  const styles = { resources: { style: [
    { $: { name: 'AppTheme', parent: 'Theme.AppCompat.DayNight.NoActionBar' }, item: [] },
    { $: { name: 'Theme.App.SplashScreen', parent: 'Theme.SplashScreen' }, item: [
      { $: { name: 'android:windowIsTranslucent' }, _: 'false' },
      { $: { name: 'postSplashScreenTheme' }, _: '@style/AppTheme' },
      { $: { name: 'windowSplashScreenAnimatedIcon' }, _: '@drawable/splashscreen_logo' },
    ] },
  ] } };
  configureTranslucentThemes(styles);
  for (const theme of styles.resources.style) {
    assert.equal(theme.item.find((item) => item.$.name === 'android:windowIsTranslucent')._, 'true');
  }
  const splash = styles.resources.style[1];
  assert.equal(splash.$.parent, 'Theme.SplashScreen');
  assert.equal(splash.item.find((item) => item.$.name === 'postSplashScreenTheme')._, '@style/AppTheme');
  assert.equal(splash.item.find((item) => item.$.name === 'windowSplashScreenAnimatedIcon')._, '@drawable/splashscreen_logo');
  const once = JSON.stringify(styles);
  configureTranslucentThemes(styles);
  assert.equal(JSON.stringify(styles), once);
});

test('requires explicit review when Expo changes the launch theme contract', () => {
  assert.throws(() => configureTranslucentThemes({ resources: { style: [] } }), /expected Android theme/);
});

const activityTemplate = `import android.os.Bundle
class MainActivity : ReactActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(null)
  }
}`;

test('uses a translucent surface from the first frame and on activity regeneration', () => {
  const once = configureConversationActivity(activityTemplate);
  const twice = configureConversationActivity(once);
  const format = 'window.setFormat(android.graphics.PixelFormat.TRANSLUCENT)';
  assert.equal(twice.split(format).length, 2);
  assert.ok(twice.indexOf(format) < twice.indexOf('super.onCreate(null)'));
});

test('captures drafts and route identity before Expo and restores the saved current intent', () => {
  const result = configureConversationActivity(activityTemplate);
  const onCreate = result.slice(result.indexOf('  override fun onCreate'));
  assert.ok(onCreate.indexOf('PanelLaunchIntents.restore(this, savedInstanceState)') < onCreate.indexOf('ConversationDrafts.offer('));
  assert.ok(onCreate.indexOf('ConversationDrafts.offer(') < onCreate.indexOf('super.onCreate(null)'));
  const onNew = result.slice(result.indexOf('  override fun onNewIntent'), result.indexOf('  override fun onSaveInstanceState'));
  assert.ok(onNew.indexOf('ConversationDrafts.offer(') < onNew.indexOf('super.onNewIntent(intent)'));
  assert.match(onNew, /if \(!intent.getStringExtra\(TakuAgentModule.EXTRA_THREAD_ID\).isNullOrBlank\(\)\) \{\s+PanelLaunchIntents.prepare\(intent\)/);
  assert.match(onNew, /\} else if \(intent\.data != null \|\| getIntent\(\)\?\.data != null\) \{\s+setIntent\(intent\)/);
  assert.ok(onNew.indexOf('setIntent(intent)') < onNew.indexOf('super.onNewIntent(intent)'));
  assert.match(result, /PanelLaunchIntents.save\(this, outState\)\s+super.onSaveInstanceState\(outState\)/);
  assert.equal(configureConversationActivity(result), result);
});

test('preserves external picker results while leaving React fragment restoration disabled', () => {
  const result = configureConversationActivity(activityTemplate);
  assert.match(result, /ComposerPickerState.restore\(this, savedInstanceState\)\s+super.onCreate\(null\)/);
  assert.match(result, /onSaveInstanceState\(outState: Bundle\) \{\s+ComposerPickerState.save\(this, outState\)/);
  const previous = result.replace('import org.agentos.agent.bridge.ComposerPickerState\n', '')
    .replace('    ComposerPickerState.restore(this, savedInstanceState)\n', '')
    .replace('    ComposerPickerState.save(this, outState)\n', '');
  assert.equal(configureConversationActivity(previous), result);
});

test('upgrades the previously generated activity hooks without duplicating draft delivery', () => {
  const capture = '    ConversationDrafts.offer(intent.getStringExtra(ConversationDrafts.EXTRA_DRAFT))\n' +
    '    intent.removeExtra(ConversationDrafts.EXTRA_DRAFT)';
  const previous = activityTemplate.replace('import android.os.Bundle',
    'import android.os.Bundle\nimport android.content.Intent\nimport org.agentos.agent.bridge.ConversationDrafts\nimport org.agentos.agent.bridge.TakuAgentModule')
    .replace('class MainActivity : ReactActivity() {', 'class MainActivity : ReactActivity() {\n' +
      `  override fun onNewIntent(intent: Intent) {\n${capture}\n` +
      '    if (!intent.getStringExtra(TakuAgentModule.EXTRA_THREAD_ID).isNullOrBlank()) setIntent(intent)\n' +
      '    super.onNewIntent(intent)\n  }\n')
    .replace('  override fun onCreate(savedInstanceState: Bundle?) {', `  override fun onCreate(savedInstanceState: Bundle?) {\n${capture}`);
  const upgraded = configureConversationActivity(previous);
  assert.equal(upgraded.match(/ConversationDrafts.offer\(/g).length, 2);
  assert.equal(upgraded.match(/override fun onNewIntent\(/g).length, 1);
  assert.equal(upgraded.match(/override fun onSaveInstanceState\(/g).length, 1);
  assert.ok(upgraded.includes('PanelLaunchIntents.restore(this, savedInstanceState)'));
});

test('release allows loopback and mDNS while debug Metro can reach LAN IPs', async () => {
  const {readFile} = require('node:fs/promises');
  const {join} = require('node:path');
  const {XML} = require('@expo/config-plugins');
  const config = async variant => {
    const xml = await readFile(join(__dirname, '../modules/taku-agent/android/src', variant, 'res/xml/taku_network_security.xml'), 'utf8');
    return (await XML.parseXMLAsync(xml))['network-security-config'];
  };
  const release = await config('main');
  assert.equal(release['base-config'][0].$.cleartextTrafficPermitted, 'false');
  assert.equal(release['domain-config'].length, 1);
  const allowed = release['domain-config'][0];
  assert.equal(allowed.$.cleartextTrafficPermitted, 'true');
  assert.deepEqual(allowed.domain.map(d => [d._, d.$.includeSubdomains]), [['127.0.0.1', 'false'], ['localhost', 'false'], ['local', 'true']]);
  const debug = await config('debug');
  assert.equal(debug['base-config'][0].$.cleartextTrafficPermitted, 'true');
  assert.equal(debug['domain-config'], undefined);
});
