#!/usr/bin/env python3
"""Offline patch application/dirty-state contract; does not claim an Android framework build."""
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
from unittest.mock import patch

ROOT=Path(__file__).resolve().parents[1]
spec=importlib.util.spec_from_file_location('foreground_patch',ROOT/'image/apply-foreground-patch.py')
module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
manifest=json.loads((module.ROOT/'manifest.json').read_text())
patch_file=module.ROOT/'foreground.patch'

class ForegroundPatchTest(unittest.TestCase):
    def test_patch_integrity(self):
        self.assertEqual(module.digest(patch_file),manifest['patchSha256'])
        self.assertEqual(module.digest(module.ROOT/'TakuForeground.java'),manifest['files'][-1]['afterSha256'])
        targets={line[6:] for line in patch_file.read_text().splitlines() if line.startswith(('--- a/','+++ b/'))}
        self.assertEqual(targets,{entry['path'] for entry in manifest['files']})
        # The physical-key hook must not change the already-patched HOME policy source.
        self.assertNotIn('services/core/java/com/android/server/policy/PhoneWindowManager.java',targets)

    def test_apply_reapply_verify_dirty_and_partial(self):
        with tempfile.TemporaryDirectory() as temporary:
            root=Path(temporary);repo=root/'frameworks/base';repo.mkdir(parents=True)
            subprocess.run(['git','init','-q',str(repo)],check=True)
            before={}
            # Reconstruct just the real hunk contexts; production hashes remain checked separately.
            for section in patch_file.read_text().split('diff --git ')[1:]:
                name=section.splitlines()[0].split(' b/',1)[1]
                if '--- /dev/null' in section:before[name]=None;continue
                lines=[];position=0
                for line in section.splitlines()[1:]:
                    if line.startswith('@@ '):
                        start=int(re.search(r'@@ -(\d+)',line)[1])-1
                        while len(lines)<start:lines.append('// offline fixture')
                        position=start
                    elif line.startswith((' ','-')) and not line.startswith('--- '):
                        if len(lines)==position:lines.append(line[1:])
                        else:self.assertEqual(lines[position],line[1:])
                        position+=1
                data=('\n'.join(lines)+'\n').encode();before[name]=data
                target=repo/name;target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(data)
            subprocess.run(['git','-C',str(repo),'apply',str(patch_file)],check=True)
            after={name:(repo/name).read_bytes() for name in before}
            subprocess.run(['git','-C',str(repo),'apply','--reverse',str(patch_file)],check=True)
            contract=dict(manifest,files=[dict(path=name,beforeSha256=hashlib.sha256(raw).hexdigest() if raw is not None else None,
                afterSha256=hashlib.sha256(after[name]).hexdigest()) for name,raw in before.items()])
            actual_read=Path.read_text
            def read(path,*args,**kwargs):
                if path==module.ROOT/'manifest.json':return json.dumps(contract)
                return actual_read(path,*args,**kwargs)
            with patch.object(Path,'read_text',read),patch.object(module.subprocess,'check_output',return_value=module.UPSTREAM+'\n'):
                with self.assertRaises(ValueError):module.apply(root,root/'results',verify_only=True)
                result=module.apply(root,root/'results');self.assertTrue(result['sourcePatchVerified']);self.assertFalse(result['frameworkBuiltVerified'])
                module.apply(root,root/'results');module.apply(root,root/'results',verify_only=True)
                target=repo/next(iter(before));target.write_bytes(target.read_bytes()+b'// dirty\n')
                with self.assertRaises(ValueError):module.apply(root,root/'results')
                target.write_bytes(before[next(iter(before))])
                with self.assertRaises(ValueError):module.apply(root,root/'results')

if __name__=='__main__':unittest.main()
