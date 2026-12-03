#!/usr/bin/env python3
"""Static contract checks for enforcing Taku SELinux policies (Android 17 / API 37)."""
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SEPOLICY_DIR = ROOT / 'image/sepolicy'


class SepolicyContractTests(unittest.TestCase):
    def read_te(self, name):
        return (SEPOLICY_DIR / name).read_text(encoding='utf-8')

    def test_no_permissive_or_su_domains_in_sepolicy_or_init_rc(self):
        for path in sorted(SEPOLICY_DIR.glob('*.te')):
            text = path.read_text(encoding='utf-8')
            self.assertNotRegex(text, r'(?m)^\s*permissive\b', path.name)
            self.assertNotIn('u:r:su:s0', text, path.name)
        for rc in (ROOT / 'image/runtime/taku-runtime.rc', ROOT / 'adapters/magpie-runtime/taku-magpie.rc'):
            text = rc.read_text(encoding='utf-8')
            self.assertNotIn('u:r:su:s0', text, rc.name)

    def test_android17_platform_apps_use_platform_app_all(self):
        """Android 17 splits targetSdk<=36 platform-signed apps into platform_app_36."""
        bare_platform_app = re.compile(r'\bplatform_app\b')
        for path in sorted(SEPOLICY_DIR.glob('*.te')):
            lines = [line.split('#', 1)[0] for line in path.read_text(encoding='utf-8').splitlines()]
            for index, line in enumerate(lines, 1):
                self.assertIsNone(
                    bare_platform_app.search(line),
                    f'{path.name}:{index} uses bare platform_app instead of platform_app_all (misses platform_app_36)',
                )
        self.assertIn('allow platform_app_all taku_broker:unix_stream_socket connectto;', self.read_te('platform_app.te'))
        broker = self.read_te('taku_broker.te')
        self.assertIn('platform_app_all', broker)
        self.assertIn('mlstrustedsubject', broker)
        display = self.read_te('taku_display.te')
        self.assertIn('platform_app_all', display)
        self.assertIn('mlstrustedsubject', display)
        self.assertIn('mlstrustedobject', self.read_te('file.te'))

    def test_filesystem_socket_and_netguard_rules_present(self):
        self.assertIn('sock_file', self.read_te('taku_broker.te'))
        self.assertIn('sock_file', self.read_te('taku_display.te'))
        self.assertIn('sock_file', self.read_te('taku_system_app.te'))
        broker = self.read_te('taku_broker.te')
        self.assertIn('allow taku_broker taku_system_app:unix_stream_socket connectto;', broker)
        self.assertIn('allow taku_broker self:unix_stream_socket { create_stream_socket_perms connectto };', broker)
        netguard = self.read_te('taku_netguard.te')
        self.assertIn('allow taku_netguard taku_data_file:dir search;', netguard)
        self.assertIn('allow taku_netguard taku_data_file:file getattr;', netguard)
        runtime_rc = (ROOT / 'image/runtime/taku-runtime.rc').read_text(encoding='utf-8')
        self.assertRegex(runtime_rc, r'service taku_netguard\b[\s\S]*?\bgroup root system\b')

    def test_generic_system_app_and_untrusted_app_have_no_broker_or_data_access(self):
        """C2 (P1-5b) & C3 (P1-6): scope system_app to taku_system_app and block untrusted_app_all."""
        self.assertFalse((SEPOLICY_DIR / 'system_app.te').exists(), 'generic system_app.te must be removed')
        seapp = (SEPOLICY_DIR / 'seapp_contexts').read_text(encoding='utf-8')
        self.assertRegex(
            seapp,
            r'user=system\s+seinfo=platform\s+isPrivApp=true\s+name=org\.agentos\.assistant\s+domain=taku_system_app\s+type=system_app_data_file',
        )
        bare_system_app = re.compile(r'\bsystem_app\b')
        untrusted_rx = re.compile(r'\buntrusted_app(?:_all)?\b')
        for path in sorted(SEPOLICY_DIR.glob('*.te')):
            lines = [line.split('#', 1)[0] for line in path.read_text(encoding='utf-8').splitlines()]
            for index, line in enumerate(lines, 1):
                if line.lstrip().startswith('neverallow'):
                    continue
                self.assertIsNone(
                    bare_system_app.search(line),
                    f'{path.name}:{index} grants rules to generic system_app instead of taku_system_app',
                )
                self.assertIsNone(
                    untrusted_rx.search(line),
                    f'{path.name}:{index} must not grant direct broker/data rules to untrusted_app',
                )


if __name__ == '__main__':
    unittest.main()
