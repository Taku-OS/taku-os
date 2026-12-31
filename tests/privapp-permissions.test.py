#!/usr/bin/env python3
"""Packaging regressions for the observed privileged-permission boot failure."""
import copy
import io
from pathlib import Path
import runpy
import stat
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
        # Read the actual requests so a manifest-only change is checked before Nightly.
        manifest = ET.parse(ROOT / 'system/memory/AndroidManifest.xml').getroot()
        attr = '{http://schemas.android.com/apk/res/android}name'
        self.requests = sorted(node.attrib[attr] for node in manifest.findall('uses-permission'))
        memory = f"package: name='{manifest.attrib['package']}'\n" + ''.join(
            f"uses-permission: name='{name}'\n" for name in self.requests)
        self.badging = {b'memory-apk': memory,
                        b'assistant-apk': "package: name='org.agentos.assistant'\nuses-permission: name='android.permission.INTERNET'\n",
                        b'surfaces-apk': "package: name='org.agentos.surfaces'\n"}
        self.tree = ('E: permission (line=1)\n A: android:name(0x01010003)="android.permission.DUMP"\n'
                     ' A: android:protectionLevel(0x01010009)=0x00000032\n'
                     'E: permission (line=2)\n A: android:name(0x01010003)="android.permission.INTERNET"\n'
                     ' A: android:protectionLevel(0x01010009)=0x00001000\n')
        for i, (name, level) in enumerate([
                ('WATCH_APPOPS', 0x12), ('RECEIVE_BOOT_COMPLETED', 0x0), ('POST_NOTIFICATIONS', 0x1001),
                ('READ_MEDIA_IMAGES', 0x1), ('ACCESS_NETWORK_STATE', 0x1000)], 100):
            self.tree += (f'E: permission (line={i})\n A: android:name(0x01010003)="android.permission.{name}"\n'
                          f' A: android:protectionLevel(0x01010009)={level:#x}\n')

    def archive(self, extra=()):
        data = io.BytesIO()
        with warnings.catch_warnings(), zipfile.ZipFile(data, 'w') as z:
            warnings.simplefilter('ignore', UserWarning)
            for name, raw in [*self.contents.items(), *extra]:z.writestr(name, raw)
        return zipfile.ZipFile(data)

    def badge(self, z):
        return lambda name: self.badging[z.read(name)]

    def verify(self, extra=(), requested=None):
        with self.archive(extra) as z:
            return G['verify'](z, G['sha'](self.policy), requested if requested is not None else self.requests)

    def test_real_policy_grants_the_complete_current_privileged_request(self):
        proof = self.verify()
        expected = ['android.permission.DUMP', 'android.permission.WATCH_APPOPS']
        self.assertEqual(proof['grantedPermissions'], expected)
        definitions = G['permission_definitions'](self.tree)
        with self.archive() as z:
            report = G['audit'](z, definitions, self.badge(z))
            self.assertEqual(report['applications']['org.agentos.memory']['requiredPrivilegedPermissions'], expected)
            G['validate_audit'](z, report)
            broken = copy.deepcopy(report);broken['frameworkApkSha256'] = '0'*64
            with self.assertRaisesRegex(ValueError, 'closure differs'):G['validate_audit'](z, broken)
            broken = copy.deepcopy(report);broken['applications']['org.agentos.memory']['requestedPermissions'] = []
            with self.assertRaisesRegex(ValueError, 'closure differs'):G['validate_audit'](z, broken)

    def test_watch_appops_must_match_the_packaged_memory_version(self):
        with self.assertRaisesRegex(ValueError, 'reviewed APK permissions'):
            self.verify(requested=['android.permission.DUMP'])
        self.policy = (ROOT / 'image/legacy/taku-memory-privapp-v1.xml').read_bytes()
        self.contents[G['TARGET']] = self.policy
        self.assertEqual(self.verify(requested=['android.permission.DUMP'])['grantedPermissions'],
                         ['android.permission.DUMP'])
        with self.assertRaisesRegex(ValueError, 'reviewed APK permissions'):
            self.verify()
        with self.archive() as z, self.assertRaisesRegex(ValueError, r'org\.agentos\.memory .*WATCH_APPOPS'):
            G['audit'](z, G['permission_definitions'](self.tree), self.badge(z))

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
            G['audit'](z, G['permission_definitions'](self.tree), self.badge(z))

    def test_camera_runtime_and_foreground_permissions_need_no_privileged_allowlist(self):
        names = ('android.permission.CAMERA', 'android.permission.FOREGROUND_SERVICE_CAMERA')
        attr = '{http://schemas.android.com/apk/res/android}name'
        manifest = ET.parse(ROOT / 'system/assistant/AndroidManifest.xml').getroot()
        requested = {element.get(attr) for element in manifest.findall('uses-permission')}
        defaults = ET.parse(ROOT / 'system/assistant/default-permissions.xml').getroot()
        grants = defaults.find("exception[@package='org.agentos.assistant']")
        self.assertTrue(set(names) <= requested)
        self.assertEqual(grants.find("permission[@name='android.permission.CAMERA']").get('fixed'), 'false')
        policy = ET.parse(ROOT / 'system/assistant/privapp-permissions.xml').getroot()
        self.assertTrue(set(names).isdisjoint({element.get('name') for element in policy.iter('permission')}))
        # CAMERA is dangerous (0x1); FOREGROUND_SERVICE_CAMERA is normal/instant (0x1000).
        tree = self.tree
        for index, (name, level) in enumerate(zip(names, ('00000001', '00001000')), 3):
            tree += f'E: permission (line={index})\n A: android:name(0x01010003)="{name}"\n A: android:protectionLevel(0x01010009)=0x{level}\n'
            self.badging[b'assistant-apk'] += f"uses-permission: name='{name}'\n"
        with self.archive() as z:
            report = G['audit'](z, G['permission_definitions'](tree), self.badge(z))
            self.assertEqual(report['applications']['org.agentos.assistant']['requiredPrivilegedPermissions'], [])

    def test_setup_wizard_privileged_requests_need_the_system_ext_policy(self):
        wizard = ROOT / 'system/setup-wizard'
        manifest = ET.parse(wizard / 'AndroidManifest.xml').getroot()
        package = manifest.attrib['package']
        name = '{http://schemas.android.com/apk/res/android}name'
        requests = [node.attrib[name] for node in manifest.findall('uses-permission')]
        required = ['android.permission.' + key for key in (
            'CHANGE_COMPONENT_ENABLED_STATE', 'CHANGE_CONFIGURATION', 'CHANGE_OVERLAY_PACKAGES',
            'MODIFY_DAY_NIGHT_MODE', 'READ_PRIVILEGED_PHONE_STATE', 'SET_TIME', 'SET_TIME_ZONE', 'STATUS_BAR',
            'WRITE_EMBEDDED_SUBSCRIPTIONS',
            'WRITE_SECURE_SETTINGS')]
        other = ['com.stevesoltys.seedvault.RESTORE_BACKUP', 'lineageos.permission.WRITE_SECURE_SETTINGS']
        # ACCESS_KEYGUARD_SECURE_STORAGE is signature|setup and GET_INTENT_SENDER_INTENT signature (or
        # signature|role): the platform certificate grants them.
        ordinary = ['android.permission.' + key for key in (
            'ACCESS_KEYGUARD_SECURE_STORAGE', 'ACCESS_WIFI_STATE', 'BIND_EUICC_SERVICE', 'CHANGE_WIFI_STATE',
            'GET_INTENT_SENDER_INTENT',
            'NETWORK_SETTINGS', 'READ_BASIC_PHONE_STATE', 'USE_BIOMETRIC', 'USE_FINGERPRINT', 'WRITE_SETTINGS')]
        # The shared framework fixture already defines both network permissions.
        self.assertCountEqual(requests, required + ordinary + other +
                              ['lineageos.permission.WRITE_SETTINGS', 'android.permission.INTERNET',
                               'android.permission.ACCESS_NETWORK_STATE'])
        self.contents['SYSTEM_EXT/priv-app/TakuSetupWizard/TakuSetupWizard.apk'] = b'wizard-apk'
        self.badging[b'wizard-apk'] = (f"package: name='{package}'\n" +
                                      ''.join(f"uses-permission: name='{p}'\n" for p in requests))
        tree = self.tree + ''.join(
            f'E: permission (line={i})\n A: android:name(0x01010003)="{permission}"\n'
            ' A: android:protectionLevel(0x01010009)=0x00000012\n'
            for i, permission in enumerate(required, 3))
        tree += ''.join(
            f'E: permission (line={i})\n A: android:name(0x01010003)="{permission}"\n'
            ' A: android:protectionLevel(0x01010009)=0x00000002\n'
            for i, permission in enumerate(ordinary, 20))
        definitions = G['permission_definitions'](tree)
        policy = 'SYSTEM_EXT/etc/permissions/TakuSetupWizard.xml'
        self.contents[policy] = (wizard / 'privapp-permissions.xml').read_bytes()
        grants = ET.fromstring(self.contents[policy]).findall('privapp-permissions/permission')
        self.assertCountEqual([grant.attrib['name'] for grant in grants], required + other)
        with self.archive() as z:
            report = G['audit'](z, definitions, self.badge(z))
            self.assertEqual(report['applications'][package]['requiredPrivilegedPermissions'], required)
            G['validate_audit'](z, report)
        self.contents[policy.replace('SYSTEM_EXT/', 'SYSTEM/')] = self.contents.pop(policy)
        with self.archive() as z, self.assertRaisesRegex(ValueError, 'not fully allowed: ' + package):
            G['audit'](z, definitions, self.badge(z))

    def test_framework_privileged_permissions_with_non_android_prefix_are_audited(self):
        tree=self.tree+'E: permission (line=3)\n A: android:name(0x01010003)="com.android.permission.INSTALL_EXISTING_PACKAGES"\n A: android:protectionLevel(0x01010009)=0x04000012\n'
        self.badging[b'assistant-apk'] += "uses-permission: name='com.android.permission.INSTALL_EXISTING_PACKAGES'\n"
        with self.archive() as z, self.assertRaisesRegex(ValueError, 'not fully allowed: org.agentos.assistant'):
            G['audit'](z, G['permission_definitions'](tree), self.badge(z))

    def test_optional_surface_app_is_audited_only_when_actually_installed(self):
        self.contents.pop('SYSTEM_EXT/priv-app/TakuSurfaces/TakuSurfaces.apk')
        with self.archive() as z:
            report=G['audit'](z,G['permission_definitions'](self.tree),self.badge(z))
            self.assertEqual(set(report['applications']),{'org.agentos.assistant','org.agentos.memory'})


if __name__ == '__main__':unittest.main()
