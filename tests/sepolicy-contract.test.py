#!/usr/bin/env python3
"""Static contract checks for enforcing Taku SELinux policies (Android 17 / API 37)."""
import contextlib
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
# Unmodified AOSP macros and access vectors; source.json pins the commit.
PLATFORM_DIR = ROOT / 'tests/fixtures/sepolicy-macros'
# Every file name the platform build compiles, in its order: se_build_files in system/sepolicy/Android.bp.
POLICY_FILES = (
    'security_classes', 'initial_sids', 'access_vectors', 'global_macros', 'neverallow_macros', 'mls_macros',
    'mls_decl', 'mls', 'policy_capabilities', 'te_macros', 'attributes', 'ioctl_defines', 'ioctl_macros',
    'nlmsg_defines', 'nlmsg_macros', '*.te', 'roles_decl', 'roles', 'users', 'initial_sid_contexts', 'fs_use',
    'genfs_contexts', 'port_contexts',
)
# The m4 definitions of system/sepolicy/build/soong/policy.go. An undefined one silently drops its ifelse branch.
M4_DEFINITIONS = {
    'mls_num_sens': '1',
    'mls_num_cats': '1024',
    'target_with_asan': 'false',
    'target_with_dexpreopt': 'true',
    'target_with_native_coverage': 'false',
    'target_full_treble': 'true',
    'target_compatible_property': 'true',
    'target_treble_sysprop_neverallow': 'true',
    'target_enforce_sysprop_owner': 'true',
    'target_exclude_build_test': 'false',
    'target_requires_insecure_execmem_for_swiftshader': 'false',
    'target_enforce_debugfs_restriction': 'true',
    'target_recovery': 'false',
    'target_restricts_ashmem_usage': 'false',
}
# Phones are arm64; image/emulator also builds x86_64.
TARGET_ARCHES = ('arm64', 'x86_64')
BUILD_VARIANTS = ('user', 'userdebug')
HARD_LINK_GRANTS = {'taku_data_file': {'taku_broker'}, 'taku_secret_file': set()}
BROKER_GRANT = 'allow taku_broker taku_data_file:file link;'
# The SELinux lexer accepts upper-case keywords and needs no space before `{`, `~` or `*`.
ALLOW_RULE = re.compile(r'\b(?i:allow)\b([^;]*);')


def policy_source(*directories):
    return '\n'.join(
        path.read_text(encoding='utf-8')
        for name in POLICY_FILES for directory in directories for path in sorted(directory.glob(name)))


def strip_comments(policy):
    return re.sub(r'#[^\n]*', '', policy)


def macro_call_end(source, position):
    """Return the end of an m4 call whose arguments start at position."""
    quotes, parentheses = 0, 1
    while parentheses:
        token = re.compile(r"[`'()]|#[^\n]*" if not quotes else r"[`']").search(source, position)
        if token is None:
            raise ValueError('unterminated m4 definition')
        position = token.end()
        quotes += {'`': 1, "'": -1 if quotes else 0}.get(token[0], 0)
        parentheses += {'(': 1, ')': -1}.get(token[0], 0)
    return position


def literal_policy(source):
    """Return the rules as written. A macro body has only placeholders until m4 expands a call to it."""
    kept, position = [], 0
    while token := re.compile(r'#[^\n]*|\bdefine\(').search(source, position):
        kept.append(source[position:token.start()])
        position = token.end() if token[0].startswith('#') else macro_call_end(source, token.end())
    return ''.join(kept) + source[position:]


def expand_policy(directories, arch, variant):
    """Expand macros with m4, as the platform build does before it compiles the policy."""
    definitions = {**M4_DEFINITIONS, 'target_arch': arch, 'target_build_variant': variant}
    expanded = strip_comments(subprocess.run(
        ['m4', *(f'-D{name}={value}' for name, value in definitions.items()), '-'],
        input=policy_source(PLATFORM_DIR, *directories), text=True, capture_output=True, check=True,
    ).stdout)
    # An unknown macro could hide a grant, so it must not pass as plain text: neither as a call nor
    # as a bare name where only a class or permission of the platform can stand.
    access_names = set(re.findall(r'\w+', strip_comments((PLATFORM_DIR / 'access_vectors').read_text(encoding='utf-8'))))
    unresolved = set(re.findall(r'\b\w+\s*\(', expanded))
    for rule in ALLOW_RULE.findall(expanded):
        unresolved.update(set(re.findall(r'\w+', rule.partition(':')[2])) - access_names)
    if unresolved:
        raise ValueError(f'unresolved policy macros: {sorted(unresolved)}')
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


def set_names(policy_set):
    """List the names a set grants to. A complement has no finite list, so it stays marked with `~`."""
    if isinstance(policy_set, str):
        return {policy_set}
    if isinstance(policy_set, tuple):
        return {'~' + ' '.join(sorted(set_names(policy_set[1])))}
    removed = [set_names(member[1]) for member in policy_set if member[0] == '-']
    included = [set_names(member) for member in policy_set if member[0] != '-']
    return set().union(*included).difference(*removed)


def hard_link_grants(policy):
    """Map each protected type to the domains of every allow rule that grants file:link on it."""
    # A rule may also reach a type through one of its attributes or aliases.
    labels = {
        name: {name}.union(*(
            re.findall(r'\w+', names)
            for names in re.findall(rf'\b(?i:type|typeattribute|typealias)\s+{name}\b([^;]*);', policy)
        ))
        for name in HARD_LINK_GRANTS
    }
    grants = {name: set() for name in HARD_LINK_GRANTS}
    for rule in ALLOW_RULE.findall(policy):
        tokens = re.findall(r'[\w.$]+|\S', rule)
        source, target = read_set(tokens), read_set(tokens)
        separator = tokens.pop(0)
        classes, permissions = read_set(tokens), read_set(tokens)
        if separator != ':' or tokens:
            raise ValueError(f'unsupported allow rule: {rule}')
        if set_contains(classes, {'file'}) and set_contains(permissions, {'link'}):
            for name in grants:
                if set_contains(target, labels[name]):
                    grants[name] |= set_names(source)
    return grants


def unexpected_literal_grants(directories):
    """Find excess grants in every m4 branch, whatever the build flags are.

    A required grant may come from a macro, so only the expanded policy can show that one is missing.
    """
    grants = hard_link_grants(literal_policy(policy_source(*directories)))
    return {name: domains - HARD_LINK_GRANTS[name] for name, domains in grants.items() if domains - HARD_LINK_GRANTS[name]}


class SepolicyContractTests(unittest.TestCase):
    def test_broker_can_report_enforcement_without_changing_it(self):
        broker = self.read_te('taku_broker.te')
        self.assertIn('allow taku_broker selinuxfs:file r_file_perms;', broker)
        self.assertNotRegex(broker, r'allow taku_broker\s+\S+:security[^;]*(?:setenforce|load_policy)')
        self.assertNotRegex(broker, r'allow taku_broker selinuxfs:file[^;]*(?:write|w_file_perms)')

    def test_pixel_broker_relay_rules_survive_debug_macro_expansion(self):
        policy = ROOT / 'system/camera-pipeline/pixel/policy/taku_camera_effect.te'
        # Exercise the Android build variant macro's quote handling with no
        # AOSP checkout or networking requirement for this host test.
        macro = (
            "define(`userdebug_or_eng', `ifelse(target_build_variant, "
            "`userdebug', `$1', target_build_variant, `eng', `$1')')dnl\n"
        )
        broker_rules = (
            'allow taku_broker cameraserver_service:service_manager find;',
            'allow taku_broker cameraserver:binder { call transfer };',
            'allow taku_broker selinuxfs:file { open read };',
            'set_prop(taku_broker, taku_camera_ai_prop)',
            'get_prop(taku_broker, taku_camera_bridge_prop)',
        )
        for variant in ('user', 'userdebug', 'eng'):
            with self.subTest(variant=variant):
                expanded = subprocess.run(
                    ['m4', f'-Dtarget_build_variant={variant}', '-', str(policy)],
                    input=macro, text=True, capture_output=True, check=True,
                ).stdout
                for rule in broker_rules:
                    self.assertEqual(rule in expanded, variant != 'user', rule)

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
        self.assert_hard_link_contract(POLICY_DIRS)

    def assert_hard_link_contract(self, directories):
        self.assertEqual(unexpected_literal_grants(directories), {})
        for arch in TARGET_ARCHES:
            for variant in BUILD_VARIANTS:
                with self.subTest(arch=arch, variant=variant):
                    self.assertEqual(hard_link_grants(expand_policy(directories, arch, variant)), HARD_LINK_GRANTS)

    def test_hard_link_contract_ignores_unrelated_grants(self):
        for extra in (
            'type other_file, file_type; allow taku_agent_worker other_file:file link;',
            "define(`allow_link_macro', `allow $1 $2:file link;') allow_link_macro(taku_magpie, other_file)",
            'allow taku_magpie taku_secret_file:dir link;',
            'allow taku_magpie { file_type -taku_data_file -taku_secret_file }:file link;',
            'allow taku_magpie taku_secret_file:file ~{ link relabelto };',
            'neverallow taku_magpie taku_secret_file:file link;',
            "ifelse(target_arch, `mips', `allow shell taku_data_file:file link;')",
        ):
            with self.subTest(extra=extra):
                self.assertEqual(self.expanded_grants({'extra.te': extra}), HARD_LINK_GRANTS)

    def test_hard_link_contract_accepts_every_spelling_of_the_broker_grant(self):
        publish = "define(`publish_access', `allow $1 taku_data_file:file link; # (broker only)\n')\n"
        for files in (
            {'extra.te': BROKER_GRANT},
            {'extra.te': 'allow { taku_broker } taku_data_file:file link;'},
            {'extra.te': 'allow { taku_broker shell -shell } taku_data_file:file link;'},
            {'extra.te': publish + 'publish_access(taku_broker)'},
            {'te_macros': publish, 'extra.te': 'publish_access({ taku_broker })'},
        ):
            # Each spelling must pass next to the literal grant and as its only replacement.
            for broker_grant in (BROKER_GRANT, ''):
                with self.subTest(files=files, broker_grant=broker_grant):
                    with self.policy_with(files, broker_grant) as directories:
                        self.assert_hard_link_contract(directories)

    def test_hard_link_contract_catches_a_missing_broker_grant(self):
        unused_macro = "define(`publish_access', `allow $1 taku_data_file:file link;')"
        for files in ({}, {'extra.te': unused_macro}):
            with self.subTest(files=files):
                self.assertEqual(self.expanded_grants(files, broker_grant=''), {**HARD_LINK_GRANTS, 'taku_data_file': set()})

    def test_hard_link_contract_catches_literal_grants(self):
        for extra, name, sources in (
            ('ALLOW shell taku_data_file:file link;', 'taku_data_file', {'shell'}),
            ('allow{ taku_broker shell } taku_data_file:file link;', 'taku_data_file', {'taku_broker', 'shell'}),
            ('allow { taku_broker shell } taku_data_file:file link;', 'taku_data_file', {'taku_broker', 'shell'}),
            ('allow { domain -shell } taku_data_file:file link;', 'taku_data_file', {'domain'}),
            ('allow ~{ taku_broker shell } taku_data_file:file link;', 'taku_data_file', {'~shell taku_broker'}),
            ('allow taku_magpie { file_type -taku_data_file }:file link;', 'taku_secret_file', {'taku_magpie'}),
            ('allow taku_magpie taku_secret_file:file ~{ relabelto };', 'taku_secret_file', {'taku_magpie'}),
            ('TYPEATTRIBUTE taku_secret_file linkable; allow taku_magpie linkable:file link;', 'taku_secret_file', {'taku_magpie'}),
            ("userdebug_or_eng(`allow shell taku_data_file:file link;')", 'taku_data_file', {'shell'}),
            ("ifelse(target_arch, `arm64', `allow shell taku_data_file:file link;')", 'taku_data_file', {'shell'}),
            ("define(`unused', `(') allow shell taku_data_file:file link;", 'taku_data_file', {'shell'}),
        ):
            with self.subTest(extra=extra):
                with self.policy_with({'extra.te': extra}) as directories:
                    self.assertEqual(unexpected_literal_grants(directories), {name: sources - HARD_LINK_GRANTS[name]})
                self.assertEqual(
                    self.expanded_grants({'extra.te': extra}),
                    {**HARD_LINK_GRANTS, name: HARD_LINK_GRANTS[name] | sources})

    def test_hard_link_contract_catches_macro_grants(self):
        link_macro = "define(`publish_access', `allow $1 $2:file link;')\n"
        perms_macro = "define(`publish_access', `{ create_file_perms link }')\n"
        arch_macro = "define(`publish_access', ifelse(target_arch, `arm64', `{ create_file_perms link }', `r_file_perms'))\n"
        for macro, rule, name, source in (
            (link_macro, 'publish_access(taku_broker, taku_secret_file)', 'taku_secret_file', 'taku_broker'),
            (link_macro, 'publish_access(taku_magpie, taku_secret_file)', 'taku_secret_file', 'taku_magpie'),
            (link_macro, 'publish_access(shell, taku_data_file)', 'taku_data_file', 'shell'),
            (perms_macro, 'allow taku_broker taku_secret_file:file publish_access;', 'taku_secret_file', 'taku_broker'),
            (perms_macro, 'allow taku_agent_worker taku_data_file:notdevfile_class_set publish_access;',
             'taku_data_file', 'taku_agent_worker'),
            (arch_macro, 'allow shell taku_data_file:file publish_access;', 'taku_data_file', 'shell'),
        ):
            for files in ({'extra.te': macro + rule}, {'te_macros': macro, 'extra.te': rule}):
                with self.subTest(files=files):
                    self.assertEqual(
                        self.expanded_grants(files), {**HARD_LINK_GRANTS, name: HARD_LINK_GRANTS[name] | {source}})

    def test_hard_link_contract_rejects_unknown_macros(self):
        for files in (
            {'extra.te': 'publish_access(shell, taku_data_file)'},
            {'extra.te': 'allow shell taku_data_file:file publish_access;'},
            {'extra.te': 'allow shell taku_data_file:publish_access link;'},
            # The platform build does not load a file with this name.
            {'taku_macros': "define(`publish_access', `{ link }')", 'extra.te': 'allow shell taku_data_file:file publish_access;'},
        ):
            with self.subTest(files=files), self.assertRaisesRegex(ValueError, 'unresolved policy macros.*publish_access'):
                self.expanded_grants(files)

    def expanded_grants(self, files, broker_grant=BROKER_GRANT):
        with self.policy_with(files, broker_grant) as directories:
            return hard_link_grants(expand_policy(directories, 'arm64', 'userdebug'))

    @contextlib.contextmanager
    def policy_with(self, files, broker_grant=BROKER_GRANT):
        """Build a minimal policy of its own, so that these cases do not depend on how the Taku policy is written."""
        base = f'type taku_data_file, file_type;\ntype taku_secret_file, file_type;\n{broker_grant}'
        with tempfile.TemporaryDirectory() as directory:
            for name, text in {'base.te': base, **files}.items():
                (pathlib.Path(directory) / name).write_text(text + '\n', encoding='utf-8')
            yield (pathlib.Path(directory),)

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
        self.assertIn('allow taku_system_app radio_service:service_manager find;', self.read_te('taku_system_app.te'))
        self.assertNotIn('radio_service', self.read_te('taku_agent_worker.te'))
        self.assertIn('allow taku_system_app cameraserver_service:service_manager find;', self.read_te('taku_system_app.te'))
        self.assertNotIn('cameraserver_service', self.read_te('taku_agent_worker.te'))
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
