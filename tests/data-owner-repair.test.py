#!/usr/bin/env python3
"""Upgrades without a data wipe: root-owned runtime files are handed to system before Taku starts."""
import os
import pathlib
import re
import shutil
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
            (tree / 'home/.codex/session.json').write_text('{}', encoding='utf-8')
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
            self.assertTrue(any(str(tree / 'home/.codex/auth.json') in c
                                and str(tree / 'home/.codex/session.json') in c
                                for c in chowns), chowns)
            touched = ' '.join(chowns)
            self.assertIn(str(tree / 'home/.codex/auth.json'), touched)
            self.assertIn(str(tree / 'link-to-outside'), touched)
            self.assertNotIn(str(outside / 'secret'), touched)
            self.assertNotIn(str(outside) + '/', touched)
            self.assertTrue(any(c.startswith('log -t TakuDataOwner') for c in calls), calls)

    def test_system_user_with_only_chown_repairs_a_root_0700_tree(self):
        """Real ownership in a user namespace: uid 0 and 1000 are distinct, the script has no DAC capability."""
        if not (shutil.which('unshare') and shutil.which('setpriv')):
            self.skipTest('unshare/setpriv unavailable')
        # Ubuntu 24.04 AppArmor (unprivileged_userns) allows `unshare ... true` to exit 0
        # while still denying CAP_CHOWN / setpriv inside the namespace. Probe what the test needs.
        with tempfile.TemporaryDirectory() as probe_tmp:
            pathlib.Path(probe_tmp).chmod(0o755)
            probe_cmd = (
                'set -e; trap \'rm -f "$1"\' EXIT; : > "$1"; chown 1000:2000 "$1"; '
                'setpriv --reuid=1000 --regid=1000 --clear-groups '
                '--inh-caps=-all,+chown --ambient-caps=-all,+chown --bounding-set=-all,+chown true'
            )
            probe = subprocess.run(
                ['unshare', '--user', '--map-root-user', '--map-auto', 'sh', '-c', probe_cmd, 'x',
                 str(pathlib.Path(probe_tmp) / 'probe')],
                capture_output=True, text=True,
            )
        if probe.returncode != 0:
            self.skipTest('user namespaces with CAP_CHOWN and subordinate ids 1000:2000 unavailable')
        with tempfile.TemporaryDirectory() as tmp:
            base = pathlib.Path(tmp)
            base.chmod(0o755)  # the script runs as uid 1000 inside the namespace
            (base / 'bin').mkdir()
            (base / 'bin/log').write_text('#!/bin/sh\necho "LOG=$*"\n', encoding='utf-8')
            (base / 'bin/log').chmod(0o755)
            tree = base / 'agentos'
            script = base / 'taku-data-owner'
            # Relative to a working directory the namespace root enters, so uid 1000 needs no
            # search permission on the host's temporary directory ancestors.
            script.write_text(SCRIPT.replace('/data/local/agentos', 'agentos'), encoding='utf-8')
            scenario = r'''
set -e
T="$1"; O="$2"
trap 'rm -rf "$T" "$O"' EXIT   # files owned by namespace ids cannot be removed from outside
umask 077
mkdir -p "$T/home/.codex/sessions/2026" "$T/magpie/config" "$T/runtime/sockets" "$O"
echo secret > "$T/home/.codex/sessions/2026/log.jsonl"
echo cfg > "$T/magpie/config/providers.json"
echo keep > "$O/outside"
chmod 755 "$O"; chmod 644 "$O/outside"
ln -s "$O" "$T/home/escape"
ln -s "$O/outside" "$T/magpie/escape-file"
chown -R 0:0 "$T"
chown 1000:2000 "$T/runtime" "$T/runtime/sockets"   # system:shell stays system:shell
chmod 0750 "$T"; chown 0:0 "$T"
chown 0:0 "$O" "$O/outside"
(cd "$(dirname "$T")" && setpriv --reuid=1000 --regid=1000 --clear-groups --inh-caps=-all,+chown \
        --ambient-caps=-all,+chown --bounding-set=-all,+chown sh < "$3")
echo ROOT_LEFT=$(find "$T" \( -user 0 -o -group 0 \) | wc -l)
echo OUTSIDE=$(stat -c %u:%g "$O" "$O/outside" | tr '\n' ' ')
echo RUNTIME=$(stat -c %u:%g "$T/runtime" "$T/runtime/sockets" | tr '\n' ' ')
echo DEEP=$(stat -c %u:%g:%a "$T/home/.codex/sessions/2026/log.jsonl")
echo LINK=$(stat -c %u "$T/home/escape")
'''
            # Relative: uid 1000 resolves the log stub from the working directory.
            env = dict(os.environ, PATH='bin:%s' % os.environ['PATH'])
            result = subprocess.run(['unshare', '--user', '--map-root-user', '--map-auto', 'sh', '-c', scenario, 'x',
                                     str(tree), str(base / 'outside'), str(script)],
                                    env=env, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            facts = dict(line.split('=', 1) for line in result.stdout.split('\n') if '=' in line)
            self.assertEqual(facts['ROOT_LEFT'].strip(), '0', result.stdout)
            self.assertEqual(facts['OUTSIDE'].split(), ['0:0', '0:0'], 'a symlink target outside the tree was changed')
            self.assertEqual(facts['RUNTIME'].split(), ['1000:2000', '1000:2000'], 'non-root groups are kept')
            self.assertEqual(facts['DEEP'].strip(), '1000:1000:600', 'deep file reached through root 0700 directories')
            self.assertEqual(facts['LINK'].strip(), '1000', 'the symlink itself is repaired')
            self.assertIn('left=0', facts['LOG'])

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
        self.assertNotRegex(SCRIPT, r'find\s+-L|-follow|chown\s+-R|chgrp\s+-R|chmod|\brm\s')
        # Per entry, so a directory is handed to system before find reads it.
        self.assertIn('-type d -user 0 -exec chown -h 1000 {} \\;', SCRIPT)
        self.assertIn('-user 0 -exec chown -h 1000 {} +', SCRIPT)
        self.assertIn('-group 0 -exec chgrp -h 1000 {} +', SCRIPT)

    def test_runs_after_relabel_and_before_any_taku_service(self):
        post_fs = RC.split('on post-fs-data', 1)[1].split('\non ', 1)[0]
        self.assertLess(post_fs.index('restorecon_recursive /data/local/agentos'), post_fs.index('exec_start taku_data_owner'))
        self.assertLess(post_fs.index('exec_start taku_data_owner'), post_fs.index('taku-display-migrate'))
        service = RC.split('service taku_data_owner ', 1)[1].split('\n\n', 1)[0]
        self.assertIn('user system', service)
        self.assertIn('capabilities CHOWN\n', service + '\n')
        self.assertNotIn('DAC_', service)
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
        self.assertIn('allow taku_data_owner self:capability chown;', POLICY)
        rules = '\n'.join(line.split('#', 1)[0] for line in POLICY.splitlines())
        # Platform policy reserves dac_override/dac_read_search (domain.te neverallow).
        self.assertNotRegex(rules, r'dac_override|dac_read_search|fowner|fsetid|sys_admin')
        for line in POLICY.splitlines():
            if line.startswith('allow taku_data_owner { taku_data_file taku_secret_file }'):
                self.assertNotRegex(line, r'\b(write|create|unlink|rename|append|add_name|remove_name|rw_file_perms|r_file_perms)\b')
                if ':dir' not in line:
                    self.assertNotRegex(line, r'\b(read|open)\b')
        contexts = (ROOT / 'image/sepolicy/file_contexts').read_text(encoding='utf-8')
        self.assertRegex(contexts, r'/bin/taku-data-owner\s+u:object_r:taku_data_owner_exec:s0')
        self.assertIn('vendor/taku/image/core/taku-core.mk', (ROOT / 'image/taku-core.mk').read_text(encoding='utf-8'))
        self.assertIn('taku-data-owner', (ROOT / 'image/core/taku-core.mk').read_text(encoding='utf-8'))
        self.assertIn('name: "taku-data-owner"', (ROOT / 'Android.bp').read_text(encoding='utf-8'))


if __name__ == '__main__':
    unittest.main()
