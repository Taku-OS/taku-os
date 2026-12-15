#!/usr/bin/env python3
import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('island_artifacts', ROOT / 'image/verify-island-artifacts.py')
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)


class IslandArtifactChecks(unittest.TestCase):
    def test_manifest_and_implementation_both_required(self):
        with tempfile.TemporaryDirectory() as folder:
            apk = Path(folder) / 'fixture.apk'
            with zipfile.ZipFile(apk, 'w') as archive:
                archive.writestr('classes.dex', b'Lorg/example/Service;')
            with patch.object(gate.subprocess, 'check_output', return_value='org.example.Service permission'):
                self.assertIn('sha256', gate.verify_apk(apk, 'unused', ('org.example.Service',), ('permission',)))
                with self.assertRaisesRegex(ValueError, 'manifest'):
                    gate.verify_apk(apk, 'unused', ('org.example.Missing',), ())
            with patch.object(gate.subprocess, 'check_output', return_value='org.example.Missing'):
                with self.assertRaisesRegex(ValueError, 'implementation'):
                    gate.verify_apk(apk, 'unused', ('org.example.Missing',), ())

    def test_agent_components_match_taku_home_manifest(self):
        manifest = (ROOT / 'system/agent-app/modules/taku-home/android/src/main/AndroidManifest.xml').read_text()
        for component in gate.AGENT_COMPONENTS:
            self.assertIn(component, manifest)
        self.assertIn('com.android.systemui.island', manifest)
        self.assertNotIn('IslandContentService', manifest)


if __name__ == '__main__':
    unittest.main()
