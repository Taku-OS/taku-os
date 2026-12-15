#!/usr/bin/env python3
"""Pinned bash patch, idempotence and wrong-source rejection; no device needed."""
import hashlib
import importlib.util
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('bash_patch', ROOT / 'image/apply-bash-getcwd-patch.py')
module = importlib.util.module_from_spec(spec); spec.loader.exec_module(module)
class BashGetcwdPatchTest(unittest.TestCase):
    def test_pinned_buffer_fix(self):
        manifest = json.loads((module.ROOT / 'manifest.json').read_text())
        self.assertEqual(manifest['upstreamCommit'], module.UPSTREAM)
        self.assertEqual(module.digest(module.ROOT / 'bash-getcwd.patch'), manifest['patchSha256'])
        body = (module.ROOT / 'bash-getcwd.patch').read_text()
        self.assertIn('-      the_current_working_directory = getcwd (d, sizeof(d));', body)
        self.assertIn('+      the_current_working_directory = getcwd (d, PATH_MAX);', body)
        self.assertEqual([e['path'] for e in manifest['files']], ['builtins/common.c'])
        self.assertIn("'apply-bash-getcwd-patch.py'", (ROOT / 'image/core/integrate.py').read_text())

    def test_apply_verify_and_preserve_drift(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp); repo = root / module.REPOSITORY; repo.mkdir(parents=True)
            subprocess.run(['git', '-C', str(repo), 'init', '-q'], check=True)
            # Reconstruct the real patch's exact context, using synthetic surrounding lines.
            lines = (module.ROOT / 'bash-getcwd.patch').read_text().splitlines()
            start = next(i for i,v in enumerate(lines) if v.startswith('@@'))
            before = '\n'.join(v[1:] for v in lines[start+1:] if v.startswith((' ', '-'))) + '\n'
            after = before.replace('getcwd (d, sizeof(d))', 'getcwd (d, PATH_MAX)')
            target = repo / 'builtins/common.c'; target.parent.mkdir(); target.write_text(before)
            contract = root / 'contract'; contract.mkdir()
            (contract / 'bash-getcwd.patch').write_text((module.ROOT / 'bash-getcwd.patch').read_text())
            manifest = json.loads((module.ROOT / 'manifest.json').read_text())
            manifest['files'][0]['beforeSha256'] = hashlib.sha256(before.encode()).hexdigest()
            manifest['files'][0]['afterSha256'] = hashlib.sha256(after.encode()).hexdigest()
            (contract / 'manifest.json').write_text(json.dumps(manifest))
            original = subprocess.check_output
            def revision(command, **kwargs):
                return module.UPSTREAM + '\n' if command[-2:] == ['rev-parse', 'HEAD'] else original(command, **kwargs)
            with patch.object(module, 'ROOT', contract), patch.object(module.subprocess, 'check_output', side_effect=revision):
                with self.assertRaisesRegex(ValueError, 'not applied'): module.apply(root,root/'result',True)
                module.apply(root,root/'result'); module.apply(root,root/'result'); module.apply(root,root/'result',True)
                self.assertEqual(target.read_text(),after)
                target.write_text(after+'/* local edit */')
                with self.assertRaisesRegex(ValueError,'Unexpected source bytes'): module.apply(root,root/'result')
                self.assertTrue(target.read_text().endswith('/* local edit */'))
if __name__ == '__main__': unittest.main()
