#!/usr/bin/env python3
"""Static contract checks for enforcing Taku SELinux policies (Android 17 / API 37)."""
import os
import pathlib
import re
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SEPOLICY_DIR = ROOT / 'image/sepolicy'
# Both SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS of image/core/taku-core.mk.
POLICY_DIRS = (ROOT / 'image/home/sepolicy', SEPOLICY_DIR)
# Unmodified AOSP macros (source.json pins the commit), in the order the platform build loads them.
MACRO_FILES = [
    ROOT / 'tests/fixtures/sepolicy-macros' / name for name in ('global_macros', 'neverallow_macros', 'te_macros')
]
BUILD_VARIANTS = ('user', 'userdebug')
HARD_LINK_GRANTS = {'taku_data_file': {'taku_broker'}, 'taku_secret_file': set()}


def policy_source():
    return '\n'.join(path.read_text(encoding='utf-8') for root in POLICY_DIRS for path in sorted(root.glob('*.te')))


def strip_comments(policy):
    return re.sub(r'#[^\n]*', '', policy)


def expand_policy(source, variant):
    """Expand macros with m4, as the platform build does before it compiles the policy."""
    flags = {
        'target_build_variant': variant,
        'target_full_treble': 'true',
        'target_compatible_property': 'true',
        'target_with_dexpreopt': 'true',
    }
    expanded = strip_comments(subprocess.run(
        ['m4', *(f'-D{name}={value}' for name, value in flags.items()), *map(str, MACRO_FILES), '-'],
        input=source, text=True, capture_output=True, check=True,
    ).stdout)
    # An unknown macro could hide a grant, so it must not pass as plain text.
    unresolved = re.findall(r'\b\w+\s*\(|\b\w+_(?:perms|class_set)\b', expanded)
    if unresolved:
        raise ValueError(f'unresolved policy macros: {sorted(set(unresolved))}')
    return expanded


def read_set(tokens):
    """Consume one policy set: a name, `*`, `~set`, or `{ ... -name }`."""
    token = tokens.pop(0)
    if token in ('~', '-'):
        return token, read_set(tokens)
    if token != '{':
        return token
    members = []
    while tokens[0] != '}':
        members.append(read_set(tokens))
    tokens.pop(0)
    return members


def set_contains(policy_set, labels):
    if isinstance(policy_set, str):
        return policy_set == '*' or policy_set in labels
    if isinstance(policy_set, tuple):
        return not set_contains(policy_set[1], labels)
    removed = [member[1] for member in policy_set if member[0] == '-']
    included = [member for member in policy_set if member[0] != '-']
    return any(set_contains(member, labels) for member in included) and not any(
        set_contains(member, labels) for member in removed)


def hard_link_grants(policy):
    """Map each protected type to the sources of every allow rule that grants file:link on it."""
    policy = strip_comments(policy)
    # A rule may also reach a type through one of its attributes or aliases.
    labels = {
        name: {name}.union(*(
            re.findall(r'\w+', names) for names in re.findall(rf'\b(?:type|typeattribute|typealias)\s+{name}\b([^;]*);', policy)
        ))
        for name in HARD_LINK_GRANTS
    }
    grants = {name: set() for name in HARD_LINK_GRANTS}
    for rule in re.findall(r'\ballow\s([^;]*);', policy):
        tokens = re.findall(r'[\w.$]+|\S', rule)
        remaining = list(tokens)
        read_set(remaining)
        source = ' '.join(tokens[:len(tokens) - len(remaining)])
        target = read_set(remaining)
        separator = remaining.pop(0)
        classes, permissions = read_set(remaining), read_set(remaining)
        if separator != ':' or remaining:
            raise ValueError(f'unsupported allow rule: {rule}')
        if set_contains(classes, {'file'}) and set_contains(permissions, {'link'}):
            for name in grants:
                if set_contains(target, labels[name]):
                    grants[name].add(source)
    return grants


class SepolicyContractTests(unittest.TestCase):
    def test_broker_can_report_enforcement_without_changing_it(self):
        broker = self.read_te('taku_broker.te')
        self.assertIn('allow taku_broker selinuxfs:file r_file_perms;', broker)
        self.assertNotRegex(broker, r'allow taku_broker\s+\S+:security[^;]*(?:setenforce|load_policy)')
        self.assertNotRegex(broker, r'allow taku_broker selinuxfs:file[^;]*(?:write|w_file_perms)')

    def test_broker_and_magpie_enforcing_probes_are_read_only(self):
        broker = self.read_te('taku_broker.te')
        self.assertIn('activity_task_service', broker)
        self.assertIn('thermal_service', broker)
        self.assertIn('get_prop(taku_broker, { custom_version_prop build_attestation_prop })', broker)
        self.assertNotRegex(broker, r'set_prop\(taku_broker,[^)]*(?:custom_version_prop|build_attestation_prop)')
        self.assertIn('r_dir_file(taku_broker, keychain_data_file)', broker)
        self.assertNotRegex(broker, r'allow taku_broker keychain_data_file:[^;]*(?:write|create|w_file_perms)')
        magpie = self.read_te('taku_magpie.te')
        self.assertIn('allow taku_magpie taku_codex_exec:file getattr;', magpie)
        self.assertNotRegex(magpie, r'allow taku_magpie[^;]*taku_codex_exec:file[^;]*(?:execute|rx_file_perms)')

    def read_te(self, name):
        return (SEPOLICY_DIR / name).read_text(encoding='utf-8')

    def test_display_can_use_thermal_service_and_surfaceflinger_vsync_channel(self):
        display = self.read_te('taku_display.te')
        self.assertIn('thermal_service', display)
        self.assertIn('allow taku_display surfaceflinger:unix_stream_socket { read write };', display)
        self.assertNotRegex(display, r'allow taku_display surfaceflinger:unix_stream_socket[^;]*(?:connectto|create)')

    def test_only_broker_can_hard_link_runtime_data(self):
        """DSH publishes a new session log with link(2); create_file_perms does not include it."""
        source = policy_source()
        # The unexpanded source names a literal grant even when m4 is missing or a macro is unknown.
        self.assertEqual(hard_link_grants(source), HARD_LINK_GRANTS)
        for variant in BUILD_VARIANTS:
            with self.subTest(variant=variant):
                self.assertEqual(hard_link_grants(expand_policy(source, variant)), HARD_LINK_GRANTS)

    def test_hard_link_contract_ignores_unrelated_grants(self):
        for extra in (
            'type other_file, file_type; allow taku_agent_worker other_file:file link;',
            "define(`allow_link_macro', `allow $1 $2:file link;') allow_link_macro(taku_magpie, other_file)",
            'allow taku_magpie taku_secret_file:dir link;',
            'allow taku_magpie { file_type -taku_data_file -taku_secret_file }:file link;',
            'allow taku_magpie taku_secret_file:file ~{ link relabelto };',
            'neverallow taku_magpie taku_secret_file:file link;',
        ):
            with self.subTest(extra=extra):
                self.assertEqual(self.expanded_grants(extra), HARD_LINK_GRANTS)

    def test_hard_link_contract_catches_macro_and_indirect_grants(self):
        link_macro = "define(`allow_link_macro', `allow $1 $2:file link;')\n"
        perms_macro = "define(`publish_file_perms', `{ create_file_perms link }')\n"
        for extra, name, source in (
            (link_macro + 'allow_link_macro(taku_broker, taku_secret_file)', 'taku_secret_file', 'taku_broker'),
            (link_macro + 'allow_link_macro(taku_magpie, taku_secret_file)', 'taku_secret_file', 'taku_magpie'),
            (link_macro + 'allow_link_macro(shell, taku_data_file)', 'taku_data_file', 'shell'),
            (perms_macro + 'allow taku_broker taku_secret_file:file publish_file_perms;', 'taku_secret_file', 'taku_broker'),
            (perms_macro + 'allow taku_agent_worker taku_data_file:notdevfile_class_set publish_file_perms;',
             'taku_data_file', 'taku_agent_worker'),
            ("userdebug_or_eng(`allow shell taku_data_file:file link;')", 'taku_data_file', 'shell'),
            ('allow { taku_broker shell } taku_data_file:file link;', 'taku_data_file', '{ taku_broker shell }'),
            ('allow taku_magpie { file_type -taku_data_file }:file link;', 'taku_secret_file', 'taku_magpie'),
            ('allow taku_magpie taku_secret_file:file ~{ relabelto };', 'taku_secret_file', 'taku_magpie'),
            ('typeattribute taku_secret_file linkable; allow taku_magpie linkable:file link;', 'taku_secret_file', 'taku_magpie'),
        ):
            with self.subTest(extra=extra):
                self.assertEqual(
                    self.expanded_grants(extra), {**HARD_LINK_GRANTS, name: HARD_LINK_GRANTS[name] | {source}})
        for unknown in ('undefined_link_macro(shell, taku_data_file)', 'allow shell taku_data_file:file undefined_file_perms;'):
            with self.subTest(unknown=unknown), self.assertRaisesRegex(ValueError, 'unresolved policy macros'):
                self.expanded_grants(unknown)

    def expanded_grants(self, extra):
        return hard_link_grants(expand_policy(policy_source() + '\n' + extra + '\n', 'userdebug'))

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
        self.assertIn('allow taku_netguard taku_data_file:file { getattr open read };', netguard)
        runtime_rc = (ROOT / 'image/runtime/taku-runtime.rc').read_text(encoding='utf-8')
        self.assertRegex(runtime_rc, r'service taku_netguard\b[\s\S]*?\bgroup root system shell\b')
        self.assertRegex(runtime_rc, r'service taku_broker\b[\s\S]*?\bgroup system shell inet input graphics\b')
        self.assertRegex(runtime_rc, r'service taku_display\b[\s\S]*?\bgroup system shell inet input graphics\b')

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
                # The one exception is the helper's accessibility result callback.
                if path.name == 'taku_web_input.te' and line.strip() == 'allow untrusted_app_all taku_web_input:binder call;':
                    continue
                self.assertIsNone(
                    bare_system_app.search(line),
                    f'{path.name}:{index} grants rules to generic system_app instead of taku_system_app',
                )
                self.assertIsNone(
                    untrusted_rx.search(line),
                    f'{path.name}:{index} must not grant direct broker/data rules to untrusted_app',
                )

    def test_worker_shared_storage_access_stays_behind_photo_provider(self):
        """The worker calls the Assistant and receives its snapshot over Binder."""
        worker = r'\btaku_agent_worker\b'
        shared_storage = r'\b(?:fuse|mnt_user_file|storage_file|media_rw_data_file)\b'
        media_provider = r'\bmediaprovider_app\b'
        assistant = r'\btaku_system_app\b'
        selector = r'(?:\{[^}]*\}|\w+)'
        calls_assistant = False
        for path in sorted(SEPOLICY_DIR.glob('*.te')):
            rules = re.sub(r'#[^\n]*', '', path.read_text(encoding='utf-8'))
            # Keep the direct permission set empty for all shared storage classes.
            for source, target in re.findall(rf'\b(?:allow|allowxperm)\s+({selector})\s+({selector})\s*:', rules):
                if re.search(worker, source):
                    self.assertNotRegex(target, shared_storage, path.name)
                    self.assertNotRegex(target, media_provider, path.name)
            for source, target in re.findall(r'\b\w+_dir_file\s*\(([^,]+),([^)]+)\)', rules):
                if re.search(worker, source):
                    self.assertNotRegex(target, shared_storage, path.name)
                    self.assertNotRegex(target, media_provider, path.name)
            for source, target in re.findall(r'\bbinder_call\s*\(([^,]+),([^)]+)\)', rules):
                if re.search(worker, source):
                    self.assertNotRegex(target, media_provider, path.name)
                    calls_assistant |= bool(re.search(assistant, target))
                if re.search(worker, target):
                    self.assertNotRegex(source, media_provider, path.name)
        self.assertTrue(calls_assistant, 'The worker needs the existing Binder path to the scoped photo provider')

    def test_bundled_photo_skills_use_the_scoped_provider(self):
        skills = ROOT / 'system/assistant/assets/skills'
        for name in ('taku-libtv/SKILL.md', 'taku-higgsfield/SKILL.md', 'taku-higgsfield/photo.sh'):
            text = (skills / name).read_text(encoding='utf-8')
            self.assertIn('content://org.agentos.assistant.photos/images', text, name)
            self.assertNotIn('content://media/external/images/media', text, name)

    def test_accessibility_callback_and_photo_boundary(self):
        broker = self.read_te('taku_broker.te')
        self.assertIn('neverallow untrusted_app_all taku_broker:binder call;', broker)
        isolated = self.read_te('taku_web_input.te')
        self.assertIn('domain_auto_trans(taku_broker, taku_web_input_exec, taku_web_input)', isolated)
        self.assertIn('allow untrusted_app_all taku_web_input:binder call;', isolated)
        self.assertIn('neverallow taku_web_input { taku_secret_file taku_data_file }:', isolated)
        self.assertIn('neverallow taku_web_input { taku_broker taku_system_app }:unix_stream_socket connectto;', isolated)
        self.assertNotIn('net_domain(taku_web_input)', isolated)
        self.assertIn('taku-web-input', (ROOT / 'image/core/taku-core.mk').read_text())
        worker = self.read_te('taku_agent_worker.te')
        self.assertNotRegex(worker, r'(?m)^\s*(?:allow|binder_call)[^\n]*(?:mediaprovider|fuse|sdcard|media_rw)')
        self.assertIn('neverallow { taku_agent_worker taku_system_app } taku_secret_file:', worker)
        self.assertIn('neverallow taku_agent_worker taku_system_app:unix_stream_socket connectto;', worker)
        manifest = (ROOT / 'system/assistant/AndroidManifest.xml').read_text()
        self.assertIn('android.permission.READ_CLIPBOARD_IN_BACKGROUND', manifest)
        startup = (ROOT / 'image/runtime/start').read_text()
        self.assertIn('pm grant org.agentos.assistant android.permission.READ_CLIPBOARD_IN_BACKGROUND', startup)
        helper = (ROOT / 'system/assistant/broker/org/agentos/lab/PhoneTextInput.java').read_text()
        self.assertIn('new ProcessBuilder("/system_ext/bin/taku-web-input")', helper)
        self.assertIn('case Process.SYSTEM_UID -> "org.agentos.assistant";', helper)

    def test_runtime_secret_isolation_and_agent_worker_domain(self):
        """C1 (P1-5a): isolate plaintext secrets in taku_secret_file and Codex in taku_agent_worker."""
        file_te = self.read_te('file.te')
        self.assertRegex(file_te, r'(?m)^type taku_secret_file\b')
        self.assertNotIn('mlstrustedobject', [l for l in file_te.splitlines() if 'taku_secret_file' in l][0])
        self.assertRegex(file_te, r'(?m)^type taku_codex_exec\b')

        fc = (SEPOLICY_DIR / 'file_contexts').read_text(encoding='utf-8')
        for secret_dir in (
            r'/data/local/agentos/magpie(/.*)?',
            r'/data/local/agentos/ai/credentials(/.*)?',
            r'/data/local/agentos/private(/.*)?',
        ):
            self.assertRegex(fc, re.escape(secret_dir) + r'\s+u:object_r:taku_secret_file:s0')
        for codex_bin in ('codex', 'codex-aarch64-unknown-linux-musl', 'codex-code-mode-host'):
            self.assertRegex(
                fc,
                r'/\(system_ext\|system/system_ext\)/bin/' + re.escape(codex_bin) + r'\s+u:object_r:taku_codex_exec:s0',
            )

        worker = self.read_te('taku_agent_worker.te')
        self.assertIn('domain_auto_trans(taku_broker, taku_codex_exec, taku_agent_worker)', worker)
        self.assertIn('neverallow { taku_agent_worker taku_system_app } taku_secret_file:', worker)
        self.assertIn('neverallow taku_agent_worker taku_system_app:unix_stream_socket connectto;', worker)
        # No allow rule in any non-broker/magpie policy may reference taku_secret_file. The one
        # exception is the boot owner repair, which may list directories and change owners but
        # never open a file.
        for index, raw in enumerate(self.read_te('taku_data_owner.te').splitlines(), 1):
            line = raw.split('#', 1)[0].strip()
            if 'taku_secret_file' not in line:
                continue
            self.assertTrue(line.startswith('allow taku_data_owner '), f'taku_data_owner.te:{index}')
            self.assertNotRegex(line, r'\b(write|create|unlink|rename|append|add_name|remove_name|execute|ioctl|map|r_file_perms|rw_file_perms)\b')
            if ':dir' not in line:
                self.assertNotRegex(line, r'\b(read|open)\b', f'taku_data_owner.te:{index} must not open secret files')
        for path in sorted(SEPOLICY_DIR.glob('*.te')):
            if path.name in ('file.te', 'taku_broker.te', 'taku_magpie.te', 'taku_data_owner.te'):
                continue
            for index, raw in enumerate(path.read_text(encoding='utf-8').splitlines(), 1):
                line = raw.split('#', 1)[0].strip()
                if line.startswith('neverallow'):
                    continue
                self.assertNotIn(
                    'taku_secret_file',
                    line,
                    f'{path.name}:{index} must not allow taku_secret_file outside taku_broker/taku_magpie',
                )
        # Broker must transition (not execute_no_trans) Codex binaries.
        broker = self.read_te('taku_broker.te')
        self.assertNotIn('taku_codex_exec', broker)
        self.assertIn('r_dir_file(taku_broker, taku_agent_worker)', broker)
        self.assertIn('allow taku_broker taku_agent_worker:process', broker)
        self.assertIn('allow taku_broker taku_secret_file:dir create_dir_perms;', broker)
        self.assertIn('allow taku_magpie taku_secret_file:dir create_dir_perms;', self.read_te('taku_magpie.te'))

        runtime_rc = (ROOT / 'image/runtime/taku-runtime.rc').read_text(encoding='utf-8')
        restore_idx = runtime_rc.index('restorecon_recursive /data/local/agentos')
        for d in ('/data/local/agentos/magpie', '/data/local/agentos/ai/credentials', '/data/local/agentos/private'):
            self.assertIn(f'mkdir {d} 0700 system system', runtime_rc[:restore_idx])

        self.assertRegex(
            fc,
            r'/\(system_ext\|system/system_ext\)/bin/taku-magpie-gate\s+u:object_r:taku_magpie_exec:s0',
        )
        magpie_rc = (ROOT / 'adapters/magpie-runtime/taku-magpie.rc').read_text(encoding='utf-8')
        self.assertRegex(magpie_rc, r'service taku_magpie\b[\s\S]*?\bgroup 2950 system inet\b')
        self.assertIn('rm /data/local/agentos/magpie/gateway.key', magpie_rc)
        self.assertIn('allow taku_magpie proc_net_tcp_udp:file r_file_perms;', self.read_te('taku_magpie.te'))

        # P1-4: ADB shell direct display access while locked out of secrets and token socket.
        display = self.read_te('taku_display.te')
        self.assertIn('allow shell taku_data_file:dir create_dir_perms;', display)
        self.assertIn('allow shell taku_data_file:{ file lnk_file sock_file } create_file_perms;', display)
        self.assertIn('allow { taku_broker taku_agent_worker taku_system_app } shell:unix_stream_socket connectto;', display)
        self.assertIn('neverallow shell taku_secret_file:', worker)
        self.assertIn('neverallow shell taku_system_app:unix_stream_socket connectto;', worker)
        for line in (
            'mkdir /data/local/agentos 0750 system shell',
            'mkdir /data/local/agentos/virtual-display 0770 system shell',
            'mkdir /data/local/agentos/runtime 0750 system shell',
            'mkdir /data/local/agentos/runtime/sockets 0770 system shell',
            'chmod 3770 /data/local/agentos/runtime/sockets',
            'chmod 0640 /data/local/agentos/network-proxy',
        ):
            self.assertIn(line, runtime_rc[:restore_idx])
        display_host = (ROOT / 'system/display/src/org/agentos/lab/VirtualDisplayHost.java').read_text(encoding='utf-8')
        self.assertIn('exec - root shell -- /system_ext/bin/taku-display-migrate', runtime_rc[restore_idx:])
        self.assertNotRegex(runtime_rc, r'(?:chmod|chown)[^\n]*virtual-display/[^\n]*\.lock')
        migration = self.read_te('taku_display_migrate.te')
        self.assertNotIn('dac_override', migration)
        self.assertIn('shareWithShell(DIR, 03770, 03770, 0700);', display_host)
        self.assertIn('OsConstants.O_NOFOLLOW', display_host)
        self.assertIn('Os.fchmod(hostLock, 0660)', display_host)
        self.assertNotIn('OsConstants.O_TRUNC', display_host)
        self.assertNotIn('shareWithShell(DIR, 0770,', display_host)

        # P1-6: Broker strips TAKU_MAGPIE_KEY from Codex worker and routes via MagpieWorkerRelay.
        codex_server = (ROOT / 'system/assistant/broker/org/agentos/lab/CodexAppServer.java').read_text(encoding='utf-8')
        model_conn = (ROOT / 'system/assistant/broker/org/agentos/lab/ModelConnection.java').read_text(encoding='utf-8')
        self.assertIn('builder.environment().remove("TAKU_MAGPIE_KEY")', codex_server)
        self.assertIn('TAKU_MAGPIE_WORKER_TOKEN', codex_server)
        self.assertIn('MagpieWorkerRelay.shared()', codex_server)
        self.assertNotIn('MagpieGatewayAuth.waitForToken', codex_server)
        self.assertIn('MagpieWorkerRelay.BASE_URL', model_conn)
        self.assertIn('"TAKU_MAGPIE_WORKER_TOKEN"', model_conn)

    def test_runtime_tmpdir_and_no_mksh_heredocs_in_device_sh_binaries(self):
        """BUG-0076: non-root runtime services have writable TMPDIR and device sh_binary scripts avoid mksh heredocs."""
        runtime_rc = (ROOT / 'image/runtime/taku-runtime.rc').read_text(encoding='utf-8')
        restore_idx = runtime_rc.index('restorecon_recursive /data/local/agentos')
        self.assertIn('mkdir /data/local/agentos/tmp 0700 system system', runtime_rc[:restore_idx])
        services = dict(re.findall(r'^service (\w+)[^\n]*\n((?:[ \t]+[^\n]*\n|\n)*)', runtime_rc, re.M))
        for service in ('taku_broker', 'taku_display', 'taku_resolver'):
            self.assertIn('setenv TMPDIR /data/local/agentos/tmp', services[service])
            self.assertIn('user system', services[service])
            policy = self.read_te(service + '.te')
            if service == 'taku_resolver':
                # The resolver is a loopback DNS bridge, not a runtime file consumer.
                self.assertNotRegex(policy, r'allow\s+taku_resolver\s+[^:;]*\btaku_data_file\b')
                continue
            self.assertRegex(policy, rf'allow {service} taku_data_file:dir (?:create|rw)_dir_perms;')
            self.assertRegex(
                policy,
                rf'allow {service} taku_data_file:(?:file|\{{ file lnk_file sock_file \}}) create_file_perms;',
            )
        contexts = (SEPOLICY_DIR / 'file_contexts').read_text(encoding='utf-8')
        self.assertRegex(contexts, re.escape('/data/local/agentos(/.*)?') + r'\s+u:object_r:taku_data_file:s0')

        # Exercise all three exec paths, including the early broker/resolver returns,
        # with an unset or unwritable inherited TMPDIR and no init environment.
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            app_process = root / 'app_process'
            app_process.write_text('#!/bin/sh\nprintf "%s\\n" "$TMPDIR" "$2"\n', encoding='utf-8')
            app_process.chmod(0o755)
            am = root / 'am'
            am.write_text('#!/bin/sh\necho RUNNING_UNLOCKED\n', encoding='utf-8')
            am.chmod(0o755)
            launcher = root / 'start'
            launcher.write_text(
                (ROOT / 'image/runtime/start').read_text(encoding='utf-8')
                .replace('/system/bin/app_process', str(app_process))
                .replace('/system/bin/am', str(am))
                .replace('/data/local/agentos', str(root)),
                encoding='utf-8',
            )
            for role, java_class in (('broker', 'TaskBroker'), ('display', 'VirtualDisplayHost'), ('resolver', 'ResolverBridge')):
                for inherited in (None, '/nonexistent-ro-dir'):
                    env = dict(os.environ)
                    env.pop('TMPDIR', None)
                    if inherited is not None:
                        env['TMPDIR'] = inherited
                    result = subprocess.run(
                        ['/bin/sh', str(launcher), role],
                        env=env,
                        text=True,
                        capture_output=True,
                        timeout=5,
                        check=True,
                    )
                    self.assertEqual(result.stdout.splitlines(), [str(root / 'tmp'), 'org.agentos.lab.' + java_class])

        bp_text = (ROOT / 'Android.bp').read_text(encoding='utf-8')
        sh_srcs = re.findall(r'sh_binary\s*\{[^}]*?\bsrc:\s*"([^"]+)"', bp_text, re.DOTALL)
        self.assertIn('system/display/phone-display', sh_srcs)
        for rel in sh_srcs:
            script = ROOT / rel
            self.assertTrue(script.is_file(), f'missing sh_binary source: {rel}')
            for lineno, line in enumerate(script.read_text(encoding='utf-8').splitlines(), 1):
                code = line.split('#', 1)[0]
                self.assertNotIn(
                    '<<',
                    code,
                    f'{rel}:{lineno} uses heredoc/here-string, which fails in Android mksh when TMPDIR is unwritable',
                )

    def test_taku_vault_storage_isolation_and_neverallow(self):
        """Taku Agent Vault: isolate taku_vault_file inside taku_vault_app and block worker/shell/untrusted apps."""
        file_te = self.read_te('file.te')
        vault_lines = [l for l in file_te.splitlines() if 'taku_vault_file' in l]
        self.assertEqual(len(vault_lines), 1)
        self.assertNotIn('mlstrustedobject', vault_lines[0])
        seapp = (SEPOLICY_DIR / 'seapp_contexts').read_text(encoding='utf-8')
        self.assertRegex(
            seapp,
            r'user=_app\s+seinfo=platform\s+name=org\.taku\.vault\s+domain=taku_vault_app\s+type=taku_vault_file',
        )
        # installd, zygote and the clear-data paths label and mount /data/user*/<pkg> through
        # app_data_file_type, so the Vault's data type must carry it.
        self.assertRegex(vault_lines[0], r'\bapp_data_file_type\b')
        vault_te = self.read_te('taku_vault.te')
        # Content access only: base policy may grant getattr/search on app_data_file_type.
        self.assertIn(
            'neverallow { taku_agent_worker shell untrusted_app_all } taku_vault_file:dir ~{ getattr search };', vault_te)
        self.assertIn(
            'neverallow { taku_agent_worker shell untrusted_app_all } taku_vault_file:{ file lnk_file sock_file fifo_file } ~getattr;',
            vault_te)
        for path in sorted(SEPOLICY_DIR.glob('*.te')):
            if path.name in ('taku_vault.te', 'file.te'):
                continue
            for index, raw in enumerate(path.read_text(encoding='utf-8').splitlines(), 1):
                line = raw.split('#', 1)[0].strip()
                if not line or line.startswith('neverallow'):
                    continue
                self.assertNotIn('taku_vault_file', line, f'{path.name}:{index} must not allow taku_vault_file')

    def test_agent_worker_never_calls_the_vault_process(self):
        """The Vault trusts UID 0 with internal/* (grants and plaintext resolve) and the Agent's
        tools run as UID 0, so only taku_broker may call into taku_vault_app; the Agent uses the
        Assistant's `vault/*` forwarding, which never forwards internal/*."""
        vault_te = self.read_te('taku_vault.te')
        self.assertIn('neverallow taku_agent_worker taku_vault_app:binder call;', vault_te)
        self.assertIn('binder_call(shell, taku_vault_app)', vault_te)
        for path in sorted(SEPOLICY_DIR.glob('*.te')):
            text = re.sub(r'#[^\n]*', '', path.read_text(encoding='utf-8'))
            for match in re.finditer(r'binder_call\(\s*([^,]+),\s*([^)]+)\)', text):
                source, target = match.group(1), match.group(2)
                if 'taku_agent_worker' in source:
                    self.assertNotIn('taku_vault_app', target, f'{path.name}: the Agent must not call the Vault')
                if 'taku_vault_app' in target and source.strip() not in ('taku_vault_app',):
                    self.assertNotIn('taku_agent_worker', source, f'{path.name}: the Agent must not call the Vault')
            for line in text.splitlines():
                line = line.strip()
                if line.startswith('allow') and 'taku_agent_worker' in line.split()[1] and 'taku_vault_app' in line:
                    self.fail(f'{path.name}: {line} lets the Agent reach the Vault process')


if __name__ == '__main__':
    unittest.main()
