#!/usr/bin/env python3
"""Manifest authorization regression tests; Android enforcement still needs a device."""
from pathlib import Path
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
        self.assertIn('android.permission.WAKE_LOCK', requested)
        sources = ROOT / 'system/audio-engine/src/org/agentos/audio'
        self.assertEqual([p.name for p in sources.glob('*.kt') if 'newWakeLock(' in p.read_text()],
                         ['RecordingCapture.kt'])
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
        self.assertEqual(len(privileged), 9)
        self.assertIn("android.permission.CAPTURE_VOICE_COMMUNICATION_OUTPUT", privileged)
        self.assertIn('android.permission.REAL_GET_TASKS', privileged)
        self.assertLessEqual(privileged, requested)
        # Screen-share masking follows the keyguard at once, including on builds where this permission is privileged.
        self.assertIn('android.permission.SUBSCRIBE_TO_KEYGUARD_LOCKED_STATE', requested)
        self.assertIn('android.permission.SUBSCRIBE_TO_KEYGUARD_LOCKED_STATE', privileged)

    def test_recording_requires_local_service_and_confirmation(self):
        service = self.component('service', '.RecordingService')
        self.assertEqual(service.get(ANDROID + 'exported'), 'false')
        self.assertEqual(service.get(ANDROID + 'foregroundServiceType'), 'microphone')
        self.assertEqual(self.component('activity', '.RecordingActivity').get(ANDROID + 'exported'), 'false')
        self.assertEqual(self.component("activity", ".RecordingVisualiserActivity").get(ANDROID + "exported"), "false")

    def test_timeline_has_a_dedicated_task(self):
        timeline = self.component("activity", ".RecordingVisualiserActivity")
        self.assertEqual(timeline.get(ANDROID + "launchMode"), "singleTask")
        self.assertEqual(timeline.get(ANDROID + "taskAffinity"), "org.agentos.audio.timeline")
        self.assertEqual(timeline.get(ANDROID + "excludeFromRecents"), "true")

    def test_recording_foreground_promotion_precedes_cancelled_consent_guard(self):
        source = (ROOT / 'system/audio-engine/src/org/agentos/audio/RecordingCapture.kt').read_text()
        start = source.split('override fun onStartCommand', 1)[1].split('private fun action(', 1)[0]
        # No action is the startForegroundService path, unlike the notification's ordinary service actions.
        fgs = start.split('if (started) return START_NOT_STICKY', 1)[1]
        promotion = fgs.index('startForeground(ID, notification()')
        self.assertLess(promotion, fgs.index('if (!RecordingCapture.isCurrent(token)'))
        self.assertLess(promotion, fgs.index('stopSelf()'))
        self.assertLess(fgs.index('if (!RecordingCapture.isCurrent(token)'), fgs.index('RecordingCapture.run('))

    def test_capture_bridges_are_not_an_unprotected_promotion_entry(self):
        self.assertEqual(self.component('activity', '.LiveProjectionActivity').get(ANDROID + 'exported'), 'false')


if __name__ == '__main__':
    unittest.main()
