"""Source boundary tests supplement the executable policy and filesystem tests."""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
A = '{http://schemas.android.com/apk/res/android}'
SRC = ROOT / 'src/org/agentos/recording'


class RecordingBoundary(unittest.TestCase):
    def test_no_cloud_backup_or_call_capture(self):
        m = ET.parse(ROOT / 'AndroidManifest.xml')
        self.assertEqual('false', m.find('application').get(A + 'allowBackup'))
        permissions = {p.get(A + 'name').split('.')[-1] for p in m.findall('uses-permission')}
        self.assertEqual(permissions, {'RECORD_AUDIO', 'FOREGROUND_SERVICE', 'FOREGROUND_SERVICE_MICROPHONE',
                                      'POST_NOTIFICATIONS', 'READ_PHONE_STATE',
                                      'BYPASS_CONCURRENT_RECORD_AUDIO_RESTRICTION'})

        self.assertIsNone(m.getroot().get(A + 'sharedUserId'))
        self.assertIn('certificate: "platform"', (ROOT / 'Android.bp').read_text())
        code = '\n'.join(f.read_text() for f in SRC.glob('*.java'))
        self.assertEqual(['MediaRecorder.AudioSource.MIC'], re.findall(r'setAudioSource\((.*?)\)', code))
        self.assertNotRegex(code, r'setMode\(|setPreferredDevice|setCommunicationDevice|AudioPlaybackCapture|requestAudioFocus')

    def test_no_live_recall_text_or_logging(self):
        sources = list(SRC.glob('*.java'))
        self.assertTrue(sources)
        for source in sources:
            self.assertIsNone(re.search(r'\b(Log|Logger|Timber|SessionLog|Skydive|TakuLiveRecall)\b|'
                                        r'printStackTrace|System\.(out|err)|user_text|java\.net\.|'
                                        r'openOutputStream|sendBroadcast|ACTION_SEND|putExtra\(',
                                        source.read_text()), source.name)

    def test_only_control_provider(self):
        app = ET.parse(ROOT / 'AndroidManifest.xml').find('application')
        self.assertEqual(['.RecordingActivity', '.RecordingProvider'],
                         sorted(n.get(A + 'name') for n in app if n.get(A + 'exported') != 'false'))
        provider, = app.findall('provider')
        self.assertEqual('org.agentos.recording.control', provider.get(A + 'authorities'))
        self.assertEqual('microphone', app.find('service').get(A + 'foregroundServiceType'))
        self.assertNotIn('BOOT_COMPLETED', (ROOT / 'AndroidManifest.xml').read_text())

    def test_no_recall_bridge_in_live(self):
        system = ROOT.parent
        for folder in ('audio-engine/src', 'taku-live/src', 'agent-app/modules/taku-home/android/src'):
            for path in (system / folder).rglob('*'):
                if path.suffix in {'.kt', '.java'}:
                    self.assertIsNone(re.search(r'TakuLiveRecall|RecordingRecall|recording/recall|'
                                                r'org\.agentos\.recording', path.read_text()), path.name)

    def test_island_engine_wires_control(self):
        folder = ROOT.parent / 'island/src/com/android/systemui/taku/island'
        engine = (folder / 'IslandEngine.kt').read_text()
        start = engine.split('    fun start() {', 1)[1].split('\n    }', 1)[0]
        self.assertEqual(1, start.count('recordingIndicator.bind(pipeline, users)'))

        lock = ROOT.parent / 'lockscreen/src/com/android/systemui/taku/lockscreen/TakuLockStatusSection.kt'
        self.assertIn('recording.keyguardHost(slot, shown)', lock.read_text())
        self.assertIn('recording.keyguardHost(it, false)', lock.read_text())
        self.assertIn('connect(recordingId, ConstraintSet.TOP, viewId, ConstraintSet.BOTTOM)', lock.read_text())
        self.assertNotIn('FalsingManager', (folder / 'RecordingIndicator.kt').read_text())
        self.assertNotIn('falseTap', (folder / 'RecordingIndicator.kt').read_text())

    def test_rom(self):
        self.assertIn('TakuLocalRecording', (ROOT.parents[1] / 'image/core/taku-core.mk').read_text())


if __name__ == '__main__':
    unittest.main()
