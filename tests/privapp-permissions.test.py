#!/usr/bin/env python3
"""Packaging regressions for the observed privileged-permission boot failure."""
import copy
import io
import json
from pathlib import Path
import re
import runpy
import shlex
import stat
import subprocess
import sys
import tempfile
import unittest
import warnings
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
G = runpy.run_path(str(ROOT / 'image/privapp_permissions.py'))


class PrivilegedPermissions(unittest.TestCase):
    def setUp(self):
        self.policy = (ROOT / G['SOURCE']).read_bytes()
        self.contents = {G['TARGET']: self.policy, G['APK']: b'memory-apk',
                         G['FRAMEWORK']: b'framework-apk',
                         'SYSTEM_EXT/priv-app/TakuAssistant/TakuAssistant.apk': b'assistant-apk',
                         'SYSTEM_EXT/priv-app/TakuSurfaces/TakuSurfaces.apk': b'surfaces-apk',
                         'META/system_ext_filesystem_config.txt': b'system_ext/etc/permissions/TakuMemory.xml 0 0 0644\n'}
        self.assistant_policies = {
            'SYSTEM_EXT/etc/permissions/privapp-permissions-org.agentos.assistant.xml':
                ROOT / 'system/assistant/privapp-permissions.xml',
            'SYSTEM_EXT/etc/permissions/privapp-permissions-org.agentos.assistant.audio.xml':
                ROOT / 'system/audio-engine/permissions/org.agentos.assistant.audio.xml',
        }
        self.contents.update({target: source.read_bytes() for target, source in self.assistant_policies.items()})
        self.badging = {b'memory-apk': "package: name='org.agentos.memory'\nuses-permission: name='android.permission.DUMP'\n",
                        b'assistant-apk': "package: name='org.agentos.assistant'\nuses-permission: name='android.permission.INTERNET'\n"
                            "uses-permission: name='android.permission.SCHEDULE_EXACT_ALARM'\n"
                            "uses-permission: name='android.permission.MODIFY_AUDIO_ROUTING'\n",
                        b'surfaces-apk': "package: name='org.agentos.surfaces'\n"}
        self.tree = ('E: permission (line=1)\n A: android:name(0x01010003)="android.permission.DUMP"\n'
                     ' A: android:protectionLevel(0x01010009)=0x00000032\n'
                     'E: permission (line=2)\n A: android:name(0x01010003)="android.permission.INTERNET"\n'
                     ' A: android:protectionLevel(0x01010009)=0x00001000\n')
        # Synthetic aapt2 fixture: only the privileged flag matters to this gate.
        # Production extracts every definition from the built framework-res.apk.
        for name in ['SCHEDULE_EXACT_ALARM', 'MODIFY_AUDIO_ROUTING']:
            self.tree += ('E: permission (line=3)\n A: android:name(0x01010003)="android.permission.' + name + '"\n'
                          ' A: android:protectionLevel(0x01010009)=0x00000012\n')

    def archive(self, extra=()):
        data = io.BytesIO()
        with warnings.catch_warnings(), zipfile.ZipFile(data, 'w') as z:
            warnings.simplefilter('ignore', UserWarning)
            for name, raw in [*self.contents.items(), *extra]:z.writestr(name, raw)
        return zipfile.ZipFile(data)

    def verify(self, extra=(), requested=None):
        with self.archive(extra) as z:
            return G['verify'](z, G['sha'](self.policy), requested if requested is not None else [G['PERMISSION']])

    def test_real_policy_grants_the_complete_current_privileged_request(self):
        proof = self.verify()
        self.assertEqual(proof['grantedPermissions'], ['android.permission.DUMP'])
        definitions = G['permission_definitions'](self.tree)
        with self.archive() as z:
            report = G['audit'](z, definitions, self.badging.__getitem__)
            self.assertTrue(report['applications']['org.agentos.memory']['allRequestedPrivilegedPermissionsAllowed'])
            G['validate_audit'](z, report)
            broken = copy.deepcopy(report);broken['frameworkApkSha256'] = '0'*64
            with self.assertRaisesRegex(ValueError, 'closure differs'):G['validate_audit'](z, broken)
            broken = copy.deepcopy(report);broken['applications']['org.agentos.memory']['requestedPermissions'] = []
            with self.assertRaisesRegex(ValueError, 'closure differs'):G['validate_audit'](z, broken)

    def test_missing_wrong_partition_duplicate_and_linked_policy_fail(self):
        original = dict(self.contents)
        for target in [None, G['TARGET'].replace('SYSTEM_EXT/', 'SYSTEM/')]:
            self.contents = dict(original);self.contents.pop(G['TARGET'])
            if target:self.contents[target] = self.policy
            with self.subTest(target=target), self.assertRaises(ValueError):self.verify()
        self.contents = original
        with self.assertRaises(ValueError):self.verify([(G['TARGET'], self.policy)])
        self.contents.pop(G['TARGET'])
        info = zipfile.ZipInfo(G['TARGET']);info.create_system = 3;info.external_attr = (stat.S_IFLNK | 0o777) << 16
        with self.assertRaises(ValueError):self.verify([(info, b'elsewhere')])

    def test_wrong_package_deny_missing_and_malformed_xml_fail_even_when_rehashed(self):
        original = self.policy
        for raw in [original.replace(b'org.agentos.memory', b'org.agentos.other'),
                    original.replace(b'<permission ', b'<deny-permission '),
                    original.replace(b'android.permission.DUMP', b'android.permission.INTERNET'), b'<permissions>']:
            self.policy = raw;self.contents[G['TARGET']] = raw
            with self.subTest(raw=raw), self.assertRaises((ValueError, ET.ParseError)):self.verify()

    def test_source_hash_fs_mode_request_and_conflicting_policy_drift_fail(self):
        self.contents[G['TARGET']] += b'\n'
        with self.assertRaisesRegex(ValueError, 'frozen input'):self.verify()
        self.contents[G['TARGET']] = self.policy
        with self.assertRaisesRegex(ValueError, 'request differs'):self.verify(requested=[])
        self.contents['META/system_ext_filesystem_config.txt'] = b'system_ext/etc/permissions/TakuMemory.xml 0 0 0666\n'
        with self.assertRaisesRegex(ValueError, 'ownership/mode'):self.verify()
        self.contents['META/system_ext_filesystem_config.txt'] = b'system_ext/etc/permissions/TakuMemory.xml 0 0 0644\n'
        self.contents['SYSTEM_EXT/etc/permissions/extra.xml'] = self.policy
        with self.assertRaisesRegex(ValueError, 'additional'):self.verify()

    def test_other_taku_app_new_privileged_request_cannot_silently_boot(self):
        self.badging[b'assistant-apk'] += "uses-permission: name='android.permission.DUMP'\n"
        with self.archive() as z, self.assertRaisesRegex(ValueError, 'not fully allowed: org.agentos.assistant'):
            G['audit'](z, G['permission_definitions'](self.tree), self.badging.__getitem__)

    def test_framework_privileged_permissions_with_non_android_prefix_are_audited(self):
        tree=self.tree+'E: permission (line=3)\n A: android:name(0x01010003)="com.android.permission.INSTALL_EXISTING_PACKAGES"\n A: android:protectionLevel(0x01010009)=0x04000012\n'
        self.badging[b'assistant-apk'] += "uses-permission: name='com.android.permission.INSTALL_EXISTING_PACKAGES'\n"
        with self.archive() as z, self.assertRaisesRegex(ValueError, 'not fully allowed: org.agentos.assistant'):
            G['audit'](z, G['permission_definitions'](tree), self.badging.__getitem__)

    def test_optional_surface_app_is_audited_only_when_actually_installed(self):
        self.contents.pop('SYSTEM_EXT/priv-app/TakuSurfaces/TakuSurfaces.apk')
        with self.archive() as z:
            report=G['audit'](z,G['permission_definitions'](self.tree),self.badging.__getitem__)
            self.assertEqual(set(report['applications']),{'org.agentos.assistant','org.agentos.memory'})

    def test_assistant_owns_both_policies_without_the_arm64_audio_engine(self):
        # Check direct ownership, so no product needs TakuAudioEngine to pull in
        # the assistant's grants. The image audit below checks actual installation.
        modules = {}
        for bp in [ROOT / 'Android.bp', *sorted((ROOT / 'system').rglob('Android.bp'))]:
            text = re.sub(r'//[^\n]*', '', bp.read_text())
            for body in re.findall(r'^\w+\s*\{(.*?)^\}', text, re.M | re.S):
                name = re.search(r'\bname:\s*"([^"]+)"', body)
                if name:modules[name[1]] = (bp.parent, body)
        assistant = modules['TakuAssistant'][1]
        required = re.search(r'\brequired:\s*\[([^\]]*)\]', assistant)[1]
        policies = {}
        for name in re.findall(r'"([^"]+)"', required):
            folder, body = modules[name]
            if not re.search(r'\bsub_dir:\s*"permissions"', body):continue
            self.assertRegex(body, r'\bsystem_ext_specific:\s*true')
            filename = re.search(r'\bfilename:\s*"([^"]+)"', body)[1]
            source = re.search(r'\bsrc:\s*"([^"]+)"', body)[1]
            policies['SYSTEM_EXT/etc/permissions/' + filename] = (folder / source).read_bytes()
        for target, source in self.assistant_policies.items():
            self.assertEqual(policies.get(target), source.read_bytes(), target)
        # The actual source requests must remain represented in the regression.
        manifest = ET.parse(ROOT / 'system/assistant/AndroidManifest.xml')
        requests = {n.get('{http://schemas.android.com/apk/res/android}name')
                    for n in manifest.findall('uses-permission')}
        self.assertTrue({'android.permission.SCHEDULE_EXACT_ALARM',
                         'android.permission.MODIFY_AUDIO_ROUTING'} <= requests)

    def test_all_development_privapp_installers_push_both_policies(self):
        targets = {target.replace('SYSTEM_EXT/', '/system_ext/'): source
                   for target, source in self.assistant_policies.items()}
        installers = set()
        for script in sorted((ROOT / 'system/assistant').glob('*.sh')):
            text = script.read_text().replace('\\\n', '')
            if not re.search(r'\bpush\b[^\n]*/system_ext/priv-app/AgentOSAssistant/', text):
                continue
            commands = [shlex.split(line)[3:] for line in text.splitlines()
                        if line.lstrip().startswith('"$ADB" -s "$SERIAL" ')]
            installers.add(script.name)
            with self.subTest(script=script.name):
                self.assertIn('set -euo pipefail', text)
                self.assertIn(['shell', 'mkdir -p /system_ext/etc/permissions'], commands)
                mkdir = commands.index(['shell', 'mkdir -p /system_ext/etc/permissions'])
                pushes = {}
                for target, source in targets.items():
                    matches = [(index, command) for index, command in enumerate(commands)
                               if command[0] == 'push' and command[-1] == target]
                    self.assertEqual(len(matches), 1, target)
                    index, command = matches[0]
                    self.assertEqual((script.parent / command[1]).resolve(), source.resolve())
                    self.assertLess(mkdir, index)
                    pushes[target] = index
                # chmod must succeed before restorecon, and both must cover both files.
                policies = [(index, command[1]) for index, command in enumerate(commands)
                            if len(command) == 2 and command[0] == 'shell'
                            and command[1].startswith('chmod 644 /system_ext/etc/permissions/')]
                self.assertEqual(len(policies), 1)
                index, shell = policies[0]
                chmod, restorecon = shell.split(' && ')
                self.assertEqual(shlex.split(chmod)[:2], ['chmod', '644'])
                self.assertEqual(set(shlex.split(chmod)[2:]), set(targets))
                self.assertEqual(shlex.split(restorecon)[0], 'restorecon')
                self.assertEqual(set(shlex.split(restorecon)[1:]), set(targets))
                self.assertTrue(all(push < index for push in pushes.values()))
        self.assertTrue({'install.sh', 'install-desktop.sh'} <= installers)

    def test_build_entry_points_run_the_same_gate_before_export(self):
        emulator = (ROOT / 'image/emulator/build.sh').read_text()
        tokay = (ROOT / 'image/build.sh').read_text()
        self.assertIn('python3 /taku/image/privapp_permissions.py --product "$product"', emulator)
        self.assertLess(emulator.index('privapp_permissions.py'), emulator.index('mkdir -p /results/images'))
        self.assertIn('privapp-permissions.json)', emulator)
        verification = tokay.split('verify_artifacts() {', 1)[1].split('\n}', 1)[0]
        self.assertIn('python3 /taku/image/privapp_permissions.py --target-files out/target/product/tokay', verification)
        self.assertLess(verification.index('privapp_permissions.py'), verification.index("get('runtimeIntegration')"))

    def test_product_and_target_files_cli_reject_missing_or_denied_assistant_grants(self):
        with tempfile.TemporaryDirectory() as folder:
            base = Path(folder)
            products = base / 'products'
            products.mkdir()
            linked_parent = base / 'linked-products'
            linked_parent.symlink_to(products, target_is_directory=True)
            tool = base / 'aapt2'
            # Stand-in only for APK extraction; exercise the real CLI, XML merge,
            # framework-level classification, product collection and audit.
            payloads = {key.decode(): value for key, value in self.badging.items()}
            payloads['audio-apk'] = "package: name='org.agentos.audio'\nuses-permission: name='android.permission.MODIFY_AUDIO_ROUTING'\n"
            tool.write_text('#!' + sys.executable + '\nimport pathlib,sys\n'
                            'tree=' + repr(self.tree) + '\nbadging=' + repr(payloads) + '\n'
                            'raw=pathlib.Path(sys.argv[3]).read_text()\n'
                            'print(tree if sys.argv[2]=="xmltree" and raw=="framework-apk" else badging[raw])\n')
            tool.chmod(0o755)
            # x86_64 omits AudioEngine; arm64 has it. Both need assistant grants.
            for audio in (False, True):
                for mutation in ('valid', 'missing-exact', 'missing-audio', 'wrong-partition', 'deny'):
                    contents = dict(self.contents)
                    exact, routing = self.assistant_policies
                    if audio:
                        contents['SYSTEM_EXT/priv-app/TakuAudioEngine/TakuAudioEngine.apk'] = b'audio-apk'
                        contents['SYSTEM_EXT/etc/permissions/privapp-permissions-org.agentos.audio.xml'] = (
                            ROOT / 'system/audio-engine/permissions/org.agentos.audio.xml').read_bytes()
                    if mutation == 'missing-exact':contents.pop(exact)
                    if mutation == 'missing-audio':contents.pop(routing)
                    if mutation == 'wrong-partition':contents[exact.replace('SYSTEM_EXT/', 'SYSTEM/')] = contents.pop(exact)
                    if mutation == 'deny':contents[exact] = contents[exact].replace(b'<permission ', b'<deny-permission ')
                    for layout in ('product', 'linked-parent', 'linked-root', 'target-files'):
                        mode = '--target-files' if layout == 'target-files' else '--product'
                        with self.subTest(audio=audio, mutation=mutation, layout=layout), tempfile.TemporaryDirectory(dir=products) as case:
                            product = Path(case)
                            if layout == 'linked-parent':
                                product = linked_parent / product.name
                            elif layout == 'linked-root':
                                link = base / product.name
                                link.symlink_to(product, target_is_directory=True)
                                product = link
                            if mode == '--product':
                                for name, raw in contents.items():
                                    partition, relative = name.split('/', 1)
                                    path = product / partition.lower() / relative
                                    path.parent.mkdir(parents=True, exist_ok=True)
                                    path.write_bytes(raw)
                            else:
                                target = product / 'obj/PACKAGING/target_files_intermediates/target.zip'
                                target.parent.mkdir(parents=True)
                                with zipfile.ZipFile(target, 'w') as archive:
                                    for name, raw in contents.items():archive.writestr(name, raw)
                            output = product / 'audit.json'
                            result = subprocess.run([sys.executable, str(ROOT / 'image/privapp_permissions.py'),
                                mode, str(product), '--aapt2', str(tool), '--output', str(output)], capture_output=True, text=True)
                            if mutation == 'valid':
                                self.assertEqual(result.returncode, 0, result.stderr)
                                report = json.loads(output.read_text())
                                self.assertEqual(report['applications']['org.agentos.assistant']['requiredPrivilegedPermissions'],
                                    ['android.permission.MODIFY_AUDIO_ROUTING', 'android.permission.SCHEDULE_EXACT_ALARM'])
                            else:
                                self.assertNotEqual(result.returncode, 0)
                                self.assertIn('not fully allowed: org.agentos.assistant', result.stderr)
                                self.assertFalse(output.exists())

    def test_product_rejects_linked_inputs_below_its_root(self):
        # Linked host ancestors are valid, but installed files and directories
        # must still be real inputs, even when their targets are readable.
        inputs = ('system', 'system/framework', 'system/framework/framework-res.apk',
                  'system_ext', 'system_ext/etc', 'system_ext/etc/permissions',
                  'system_ext/etc/permissions/privapp-permissions-org.agentos.assistant.xml',
                  'system_ext/priv-app', 'system_ext/priv-app/TakuAssistant',
                  'system_ext/priv-app/TakuAssistant/TakuAssistant.apk')
        for linked_parent in (False, True):
            for relative in inputs:
                with self.subTest(linked_parent=linked_parent, path=relative), tempfile.TemporaryDirectory() as folder:
                    base = Path(folder)
                    product = base / 'products' / 'emulator'
                    for name, raw in self.contents.items():
                        partition, rest = name.split('/', 1)
                        path = product / partition.lower() / rest
                        path.parent.mkdir(parents=True, exist_ok=True)
                        path.write_bytes(raw)
                    path = product / relative
                    target = base / 'input'
                    path.rename(target)
                    path.symlink_to(target, target_is_directory=target.is_dir())
                    if linked_parent:
                        link = base / 'linked-products'
                        link.symlink_to(product.parent, target_is_directory=True)
                        product = link / product.name
                    # Rejection must happen before any external APK inspection.
                    with self.assertRaisesRegex(ValueError, 'Linked permission audit input:'):
                        G['audit_product'](product, base / 'unused-aapt2')


if __name__ == '__main__':unittest.main()
