#!/usr/bin/env python3
"""Upgrades without a data wipe: root-owned runtime files are handed to system before Taku starts."""
import os
import pathlib
import re
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SCRIPT = (ROOT / 'image/runtime/taku-data-owner').read_text(encoding='utf-8')
RC = (ROOT / 'image/runtime/taku-runtime.rc').read_text(encoding='utf-8')
POLICY = (ROOT / 'image/sepolicy/taku_data_owner.te').read_text(encoding='utf-8')


class DataOwnerRepairTests(unittest.TestCase):
    def run_repair(self, tree, outside):
        """Run the script against `tree`, treating the test user as root; chown/chgrp only log."""
        base = tree.parent
        bin_dir = base / 'bin'
        bin_dir.mkdir()
        calls = base / 'calls.log'
        for name in ('chown', 'chgrp', 'log'):
            stub = bin_dir / name
            stub.write_text('#!/bin/sh\nprintf "%s\\n" "' + name + ' $*" >> "$CALLS"\n', encoding='utf-8')
            stub.chmod(0o755)
        script = (SCRIPT.replace('/data/local/agentos', str(tree))
                  .replace('-user 0', '-user %d' % os.getuid())
                  .replace('-group 0', '-group %d' % os.getgid()))
        path = base / 'taku-data-owner'
        path.write_text(script, encoding='utf-8')
        env = dict(os.environ, PATH='%s:%s' % (bin_dir, os.environ['PATH']), CALLS=str(calls))
        result = subprocess.run(['sh', str(path)], env=env, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        return calls.read_text(encoding='utf-8').splitlines() if calls.exists() else []

    def test_repairs_tree_without_following_symlinks_or_leaving_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = pathlib.Path(tmp)
            tree = base / 'agentos'
            outside = base / 'outside'
            (tree / 'home/.codex').mkdir(parents=True)
            (tree / 'home/.codex/auth.json').write_text('{}', encoding='utf-8')
            outside.mkdir()
            (outside / 'secret').write_text('x', encoding='utf-8')
            (tree / 'link-to-outside').symlink_to(outside)
            (tree / 'link-to-file').symlink_to(outside / 'secret')
            calls = self.run_repair(tree, outside)
            chowns = [c for c in calls if c.startswith('chown ')]
            chgrps = [c for c in calls if c.startswith('chgrp ')]
            self.assertTrue(chowns and chgrps, calls)
            for call in chowns + chgrps:
                self.assertRegex(call, r'^ch(own|grp) -h 1000 ')
            touched = ' '.join(chowns)
            self.assertIn(str(tree / 'home/.codex/auth.json'), touched)
            self.assertIn(str(tree / 'link-to-outside'), touched)
            self.assertNotIn(str(outside / 'secret'), touched)
            self.assertNotIn(str(outside) + '/', touched)
            self.assertTrue(any(c.startswith('log -t TakuDataOwner') for c in calls), calls)

    def test_missing_or_symlinked_root_is_left_alone(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = pathlib.Path(tmp)
            outside = base / 'outside'
            outside.mkdir()
            (outside / 'file').write_text('x', encoding='utf-8')
            tree = base / 'agentos'
            tree.symlink_to(outside)
            self.assertEqual(self.run_repair(tree, outside), [])

    def test_script_only_changes_root_owner_and_group(self):
        self.assertIn('-xdev', SCRIPT)
        self.assertNotRegex(SCRIPT, r'find\s+-L|-follow|chown\s+-R|chgrp\s+-R|chmod|rm\s')
        self.assertIn('-user 0 -exec chown -h 1000 {} +', SCRIPT)
        self.assertIn('-group 0 -exec chgrp -h 1000 {} +', SCRIPT)

    def test_runs_after_relabel_and_before_any_taku_service(self):
        post_fs = RC.split('on post-fs-data', 1)[1].split('\non ', 1)[0]
        self.assertLess(post_fs.index('restorecon_recursive /data/local/agentos'), post_fs.index('exec_start taku_data_owner'))
        service = RC.split('service taku_data_owner ', 1)[1].split('\n\n', 1)[0]
        self.assertIn('capabilities CHOWN DAC_READ_SEARCH', service)
        self.assertIn('seclabel u:r:taku_data_owner:s0', service)
        self.assertIn('oneshot', service)
        self.assertIn('disabled', service)
        # Every Taku daemon starts after boot completes, long after post-fs-data.
        for name in ('taku_broker', 'taku_display', 'taku_resolver', 'taku_netguard'):
            for trigger in re.findall(r'(?m)^on (.+)\n(?:    .*\n)*?    start ' + name + r'$', RC):
                self.assertNotIn('post-fs-data', trigger)
        magpie = (ROOT / 'adapters/magpie-runtime/taku-magpie.rc').read_text(encoding='utf-8')
        self.assertIn('on property:sys.taku.netguard_done=1\n    start taku_magpie', magpie)

    def test_policy_cannot_read_or_write_contents(self):
        self.assertIn('allow taku_data_owner self:capability { chown dac_read_search };', POLICY)
        self.assertNotRegex(POLICY, r'dac_override|fowner|fsetid|sys_admin')
        for line in POLICY.splitlines():
            if line.startswith('allow taku_data_owner { taku_data_file taku_secret_file }'):
                self.assertNotRegex(line, r'\b(write|create|unlink|rename|append|add_name|remove_name|rw_file_perms|r_file_perms)\b')
                if ':dir' not in line:
                    self.assertNotRegex(line, r'\b(read|open)\b')
        contexts = (ROOT / 'image/sepolicy/file_contexts').read_text(encoding='utf-8')
        self.assertRegex(contexts, r'/bin/taku-data-owner\s+u:object_r:taku_data_owner_exec:s0')
        self.assertIn('taku-data-owner', (ROOT / 'image/taku-core.mk').read_text(encoding='utf-8'))
        self.assertIn('name: "taku-data-owner"', (ROOT / 'Android.bp').read_text(encoding='utf-8'))


if __name__ == '__main__':
    unittest.main()
