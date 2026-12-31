#!/usr/bin/env python3
"""Manifest authorization regression tests; Android enforcement still needs a device."""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[3]
ANDROID = '{http://schemas.android.com/apk/res/android}'
PERMISSION = 'org.agentos.audio.USE_AUDIO'


def manifest(path):
    return ET.parse(ROOT / path).getroot()


class EntryPointSecurityTest(unittest.TestCase):
    def setUp(self):
        self.engine = manifest('system/audio-engine/AndroidManifest.xml')

    def component(self, kind, name):
        return next(node for node in self.engine.findall('application/' + kind)
                    if node.get(ANDROID + 'name') == name)

    def test_engine_start_bind_and_stop_require_signature_permission(self):
        # An action check or onStartCommand token is too late to protect the
        # framework's started-service / FGS timeout state. Gate the component.
        service = self.component('service', '.AudioEngineService')
        self.assertEqual(service.get(ANDROID + 'exported'), 'true')
        self.assertEqual(service.get(ANDROID + 'permission'), PERMISSION)
        permission = next(p for p in self.engine.findall('permission')
                          if p.get(ANDROID + 'name') == PERMISSION)
        self.assertEqual(permission.get(ANDROID + 'protectionLevel'), 'signature')

    def test_both_external_native_clients_request_access(self):
        # Signing alone is insufficient: permission must also be requested.
        for path in ('system/assistant/AndroidManifest.xml',
                     'system/agent-app/modules/taku-home/android/src/main/AndroidManifest.xml'):
            with self.subTest(path=path):
                requested = {p.get(ANDROID + 'name') for p in manifest(path).findall('uses-permission')}
                self.assertIn(PERMISSION, requested)

    def test_settings_pages_forward_to_taku_agent_and_there_is_no_launcher(self):
        # Settings › Voice in Taku Agent holds these settings (TAKU-581); the old pages only forward.
        categories = {c.get(ANDROID + 'name') for c in self.engine.iter('category')}
        self.assertNotIn('android.intent.category.LAUNCHER', categories)
        link = (ROOT / 'system/audio-engine/src/org/agentos/audio/TakuSettingsLink.kt').read_text()
        for name in ('AudioHomeActivity', 'DictationSettingsActivity', 'AudioSettingsActivity', 'AudioStatusActivity', 'MediaTranslationActivity'):
            self.assertIn(f'class {name} : SettingsRedirectActivity()', link)
            self.assertEqual(self.component('activity', '.' + name).get(ANDROID + 'theme'), '@android:style/Theme.NoDisplay')
        self.assertIn('"org.agentos.action.AI_SETTINGS"', link)
        self.assertIn('setPackage("org.agentos.agent")', link)
        # The permission prompt Settings asks for runs only for signature callers.
        prompt = self.component('activity', '.AudioPermissionActivity')
        self.assertEqual(prompt.get(ANDROID + 'permission'), PERMISSION)
        # requestPermissions needs the activity alive for its result (no noHistory); it stays out of
        # Recents and finishes itself once the result is recorded.
        self.assertIsNone(prompt.get(ANDROID + 'noHistory'))
        self.assertEqual(prompt.get(ANDROID + 'excludeFromRecents'), 'true')
        self.assertIn('edit.apply()\n        finish()', link)

    def test_shell_keeps_its_separate_protected_bootstrap(self):
        receiver = self.component('receiver', '.AudioBridgeReceiver')
        self.assertEqual(receiver.get(ANDROID + 'exported'), 'true')
        self.assertEqual(receiver.get(ANDROID + 'permission'), 'android.permission.DUMP')

    def test_engine_never_starts_at_boot(self):
        # Nothing in the engine starts by itself: "Hey Taku" resumes only through Taku Agent's
        # ENSURE_WAKE (a visible app, so Android grants the microphone), never a boot receiver, and
        # the listener holds no app wake lock (AudioFlinger keeps the CPU up while it records).
        requested = {p.get(ANDROID + 'name') for p in self.engine.findall('uses-permission')}
        self.assertNotIn('android.permission.RECEIVE_BOOT_COMPLETED', requested)
        self.assertNotIn('android.permission.WAKE_LOCK', requested)
        actions = {a.get(ANDROID + 'name') for a in self.engine.iter('action')}
        self.assertNotIn('android.intent.action.BOOT_COMPLETED', actions)

    def test_wake_is_armed_only_by_ensure_and_its_notification_targets_the_engine(self):
        source = (ROOT / 'system/audio-engine/src/org/agentos/audio/AudioEngineService.kt').read_text()
        on_create = source.split('override fun onCreate()', 1)[1].split('\n    }', 1)[0]
        # Creating the service (a bind, a promotion) never re-arms listening over a user's force stop.
        for forbidden in ('ensureWake', 'WakeController(', '.arm()'):
            self.assertNotIn(forbidden, on_create)
        self.assertEqual(source.count('WakeController(this'), 1)
        self.assertIn('WakeRuntime.ACTION_ENSURE -> ensureWake()', source)
        notification = source.split('private fun wakeNotification', 1)[1].split('\n    }\n', 1)[0]
        self.assertIn('Intent(this,AudioEngineService::class.java)', notification)
        self.assertIn('Intent(this,AudioHomeActivity::class.java)', notification)
        self.assertEqual(notification.count('PendingIntent.FLAG_IMMUTABLE'), 2)
        self.assertNotIn('FLAG_MUTABLE', notification)
        # Taku Agent learns about a hit only through its signature-gated provider, never an activity's extras.
        wake = (ROOT / 'system/audio-engine/src/org/agentos/audio/WakeRuntime.kt').read_text()
        self.assertIn('"assistant/live-wake"', wake)
        self.assertNotIn('startActivity', wake)
        self.assertNotIn('REARM', wake + source)
        self.assertNotIn('allow-in-power-save', (ROOT / 'system/audio-engine/Android.bp').read_text() + ''.join(
            path.read_text() for path in (ROOT / 'system/audio-engine/permissions').glob('*.xml')))

    def test_wake_rechecks_setup_at_async_boundaries(self):
        # WakePolicyTest covers the state matrix. Keep each Android entry point wired to it,
        # including the two workers that can run after the controller has made its decision.
        src = ROOT / 'system/audio-engine/src/org/agentos/audio'
        service = (src / 'AudioEngineService.kt').read_text().split('private fun ensureWake()', 1)[1]
        self.assertLess(service.index('WakePolicy.arm(WakeRuntime.initialConditions('), service.index('WakeController('))
        listener = (src / 'WakeListener.kt').read_text().split('ready.await(', 1)[1]
        self.assertLess(listener.index('!WakeRuntime.setupReady(context)'), listener.index('record.startRecording()'))
        runtime = (src / 'WakeRuntime.kt').read_text()
        hit = runtime.split('private fun hit(', 1)[1]
        self.assertLess(hit.index('!WakePolicy.capture(c)'), hit.index('StartCue.play('))
        dispatch = hit.split('Thread({', 1)[1]
        self.assertLess(dispatch.index('!WakeRuntime.setupReady(context)'), dispatch.index('contentResolver.call('))

    def test_engine_has_no_camera_entry(self):
        # Live video is screen sharing only.
        requested = {p.get(ANDROID + 'name') for p in self.engine.findall('uses-permission')}
        self.assertNotIn('android.permission.CAMERA', requested)
        self.assertNotIn('camera', self.component('service', '.AudioEngineService').get(ANDROID + 'foregroundServiceType'))

    def test_privileges_match_screen_sharing_and_audio_requirements(self):
        # Live Talk settings live in the broker's audio settings; the engine writes no secure settings.
        # REAL_GET_TASKS: a Live screen share masks protected apps, so the engine reads the app in front.
        requested = {p.get(ANDROID + 'name') for p in self.engine.findall('uses-permission')}
        self.assertNotIn('android.permission.WRITE_SECURE_SETTINGS', requested)
        policy = ET.parse(ROOT / 'system/audio-engine/permissions/org.agentos.audio.xml').getroot()
        privileged = {p.get('name') for p in policy.iter('permission')}
        self.assertEqual(len(privileged), 8)
        self.assertIn('android.permission.REAL_GET_TASKS', privileged)
        self.assertLessEqual(privileged, requested)
        # Screen-share masking follows the keyguard at once, including on builds where this permission is privileged.
        self.assertIn('android.permission.SUBSCRIBE_TO_KEYGUARD_LOCKED_STATE', requested)
        self.assertIn('android.permission.SUBSCRIBE_TO_KEYGUARD_LOCKED_STATE', privileged)

    def test_capture_bridges_are_not_an_unprotected_promotion_entry(self):
        self.assertEqual(self.component('activity', '.LiveProjectionActivity').get(ANDROID + 'exported'), 'false')

    def test_plain_http_never_leaves_the_phone(self):
        application = self.engine.find('application')
        self.assertIsNone(application.get(ANDROID + 'usesCleartextTraffic'))
        self.assertEqual(application.get(ANDROID + 'networkSecurityConfig'), '@xml/network_security_config')
        config = manifest('system/audio-engine/res/xml/network_security_config.xml')
        self.assertEqual(config.find('base-config').get('cleartextTrafficPermitted'), 'false')
        hosts = [domain for rule in config.findall('domain-config') if rule.get('cleartextTrafficPermitted') != 'false' for domain in rule.iter('domain')]
        self.assertEqual({host.text for host in hosts}, {'localhost', '127.0.0.1'})
        self.assertEqual({host.get('includeSubdomains') for host in hosts}, {'false'})

    def test_no_client_follows_a_redirect(self):
        built = 0
        for path in (ROOT / 'system/audio-engine/src').rglob('*.kt'):
            for client in re.findall(r'OkHttpClient\.Builder\(\).*?\.build\(\)', path.read_text(), re.DOTALL):
                built += 1
                with self.subTest(path=path.name):
                    self.assertIn('followRedirects(false)', client)
                    self.assertIn('followSslRedirects(false)', client)
        self.assertGreaterEqual(built, 6)


if __name__ == '__main__':
    unittest.main()
