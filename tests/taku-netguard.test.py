#!/usr/bin/env python3
"""Host tests for image/runtime/taku-netguard rules and AOSP netutils_wrapper compliance."""
import os
import pathlib
import re
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SOURCE = (ROOT / 'image/runtime/taku-netguard').read_text(encoding='utf-8')
RUNTIME_RC = (ROOT / 'image/runtime/taku-runtime.rc').read_text(encoding='utf-8')
BROKER = ROOT / 'system/assistant/broker/org/agentos/lab'
TOOLS = ('/system/bin/iptables', '/system/bin/ip6tables')
LOOKUP = 'cmd package list packages -s -U'
DONE = 'setprop sys.taku.netguard_done 1'
RETRY = 'setprop sys.taku.netguard_retry 1'
# Subset of AOSP system/netd/netutils_wrappers/NetUtilsWrapper-1.0.cpp EXPECTED_REGEXPS for iptables.
WRAPPER_ALLOWED = (
    re.compile(r'^/system/bin/ip6?tables -w.* (-A|-C|-D|-F|-I|-N|-X) (oem_.*|nm_.*|qcom_.*)'),
    re.compile(r'^/system/bin/ip6?tables -w .* -j (oem_.*|nm_.*|qcom_.*)'),
)


def default_port(source):
    return int(re.search(r'\bDEFAULT_PORT = (\d+)', (BROKER / source).read_text(encoding='utf-8')).group(1))


def allows(lines, tool, match, uid):
    """Apply the emitted commands in order, then walk the resulting rules as the kernel would
    for a loopback TCP packet sent by `uid`."""
    chains = {'OUTPUT': []}
    for line in lines:
        if not line.startswith(f'{tool} -w 2 '):
            continue
        operation, chain, *rule = line[len(f'{tool} -w 2 '):].split(' ', 2)
        if operation in ('-N', '-F'):
            chains[chain] = []
        elif operation == '-X':
            chains.pop(chain, None)
        elif operation == '-A':
            chains[chain].append(rule[0])
        elif operation == '-I':
            chains[chain].insert(0, rule[0])
        elif operation == '-D':
            chains[chain] = [existing for existing in chains[chain] if existing != rule[0]]
    jump = f'-o lo -p tcp {match} -j '
    for target in [rule[len(jump):] for rule in chains['OUTPUT'] if rule.startswith(jump)]:
        for rule in chains[target]:
            owner = re.search(r'--uid-owner (\d+)(?:-(\d+))?', rule)
            if owner and not int(owner[1]) <= uid <= int(owner[2] or owner[1]):
                continue
            if '--gid-owner' in rule:  # Magpie's own group, which no caller modeled here runs in.
                continue
            if '-j REJECT' in rule:
                return False
            break
    return True


class TakuNetguardTests(unittest.TestCase):
    def run_netguard(
        self,
        packages_stdout='',
        auto_proxy=False,
        network_proxy=None,
        network_proxy_mode=0o640,
        network_proxy_symlink=False,
        ip6_missing=False,
        ip6_fail=False,
        expect_rc=0,
        failed_lookups=0,
        failed_lookup_rc=20,
        starts=1,
        proxy_removed_after_first_start=False,
    ):
        """Run the script `starts` times on one device state and return the commands it issued."""
        with tempfile.TemporaryDirectory() as tmp:
            base = pathlib.Path(tmp)
            bin_dir = base / 'bin'
            agentos_dir = base / 'agentos'
            bin_dir.mkdir()
            agentos_dir.mkdir()
            props_dir = base / 'props'
            props_dir.mkdir()
            log_file = base / 'commands.log'
            if auto_proxy:
                (agentos_dir / 'network-proxy.auto').write_text('', encoding='utf-8')
            if network_proxy_symlink:
                (agentos_dir / 'network-proxy').symlink_to(agentos_dir / 'missing-target')
            elif network_proxy is not None:
                proxy_path = agentos_dir / 'network-proxy'
                proxy_path.write_text(network_proxy, encoding='utf-8')
                proxy_path.chmod(network_proxy_mode)

            cmd_stub = bin_dir / 'cmd'
            cmd_stub.write_text(
                '#!/bin/sh\n'
                f'printf "cmd %s\\n" "$*" >> "{log_file}"\n'
                f'if [ "$(grep -c "^cmd " "{log_file}")" -le {failed_lookups} ]; then exit {failed_lookup_rc}; fi\n'
                'if [ "$*" = "package list packages -s -U" ]; then\n'
                '  printf "%s\\n" "$FAKE_PACKAGES"\n'
                '  exit 0\n'
                'fi\n'
                'exit 1\n',
                encoding='utf-8',
            )
            cmd_stub.chmod(0o755)

            for wrapper, real_name in (('iptables-wrapper-1.0', 'iptables'), ('ip6tables-wrapper-1.0', 'ip6tables')):
                if wrapper == 'ip6tables-wrapper-1.0' and ip6_missing:
                    continue
                stub = bin_dir / wrapper
                if wrapper == 'ip6tables-wrapper-1.0' and ip6_fail:
                    stub.write_text('#!/bin/sh\nexit 1\n', encoding='utf-8')
                else:
                    stub.write_text(
                        '#!/bin/sh\n'
                        f'printf "/system/bin/{real_name} %s\\n" "$*" >> "{log_file}"\n'
                        'case " $* " in\n'
                        '  *" -C "*|*" -D "*) exit 1 ;;\n'
                        'esac\n'
                        'exit 0\n',
                        encoding='utf-8',
                    )
                stub.chmod(0o755)

            log_stub = bin_dir / 'log'
            log_stub.write_text('#!/bin/sh\nexit 0\n', encoding='utf-8')
            log_stub.chmod(0o755)

            setprop_stub = bin_dir / 'setprop'
            setprop_stub.write_text(
                f'#!/bin/sh\nprintf "setprop %s\\n" "$*" >> "{log_file}"\nprintf "%s" "$2" > "{props_dir}/$1"\n',
                encoding='utf-8',
            )
            setprop_stub.chmod(0o755)

            getprop_stub = bin_dir / 'getprop'
            getprop_stub.write_text(f'#!/bin/sh\ncat "{props_dir}/$1" 2>/dev/null || true\n', encoding='utf-8')
            getprop_stub.chmod(0o755)

            script = base / 'taku-netguard'
            rewritten = (
                SOURCE.replace('#!/system/bin/sh', '#!/bin/sh', 1)
                .replace('/system/bin/', str(bin_dir) + '/')
                .replace('/data/local/agentos', str(agentos_dir))
                .replace('log -t ', str(log_stub) + ' -t ')
            )
            script.write_text(rewritten, encoding='utf-8')
            script.chmod(0o755)

            for start in range(starts):
                if start == 1 and proxy_removed_after_first_start:
                    for name in ('network-proxy', 'network-proxy.auto'):
                        (agentos_dir / name).unlink(missing_ok=True)
                result = subprocess.run(
                    ['sh', str(script)],
                    env={**os.environ, 'FAKE_PACKAGES': packages_stdout, 'TAKU_NETGUARD_RETRY_DELAYS': '0 0'},
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(result.returncode, expect_rc, result.stderr)
            lines = log_file.read_text(encoding='utf-8').splitlines() if log_file.exists() else []
            for line in lines:
                if line.startswith('/system/bin/ip'):
                    self.assertTrue(
                        any(rx.search(line) for rx in WRAPPER_ALLOWED),
                        f'Command rejected by AOSP NetUtilsWrapper-1.0: {line}',
                    )
            return lines

    def test_preinstalled_flclash_guards_port_7890_to_exact_system_uid(self):
        lines = self.run_netguard(
            packages_stdout=(
                'package:org.agentos.agent.evil uid:10999\n'
                'package:org.agentos.agent uid:10120\n'
                'package:com.follow.clash.evil uid:10888\n'
                'package:com.follow.clash uid:10145,110145\n'
            ),
            auto_proxy=True,
        )
        self.assertIn('/system/bin/iptables -w 2 -I oem_taku_ai_web -m owner --uid-owner 10120 -j RETURN', lines)
        self.assertNotIn('/system/bin/iptables -w 2 -I oem_taku_ai_web -m owner --uid-owner 10999 -j RETURN', lines)
        self.assertIn('/system/bin/iptables -w 2 -A oem_taku_proxy -m owner --uid-owner 0 -j RETURN', lines)
        self.assertIn('/system/bin/iptables -w 2 -A oem_taku_proxy -m owner --uid-owner 1000 -j RETURN', lines)
        self.assertIn('/system/bin/iptables -w 2 -I oem_taku_proxy -m owner --uid-owner 10145 -j RETURN', lines)
        self.assertNotIn('/system/bin/iptables -w 2 -I oem_taku_proxy -m owner --uid-owner 10888 -j RETURN', lines)
        self.assertIn(
            '/system/bin/iptables -w 2 -A oem_taku_proxy -p tcp -m owner --uid-owner 1-4294967294 -j REJECT --reject-with tcp-reset',
            lines,
        )
        self.assertFalse(any('--socket-exists' in l for l in lines))
        self.assertIn('/system/bin/iptables -w 2 -I OUTPUT -o lo -p tcp --sport 7890 -j oem_taku_proxy', lines)
        self.assertIn('/system/bin/ip6tables -w 2 -I OUTPUT -o lo -p tcp --sport 7890 -j oem_taku_proxy', lines)
        self.assertIn('setprop sys.taku.netguard_done 1', lines)

    def test_auto_proxy_marker_without_system_flclash_locks_7890_to_root_and_system(self):
        lines = self.run_netguard(packages_stdout='package:org.agentos.agent uid:10120\n', auto_proxy=True)
        self.assertIn('/system/bin/iptables -w 2 -I OUTPUT -o lo -p tcp --sport 7890 -j oem_taku_proxy', lines)
        proxy_uid_rules = [l for l in lines if 'oem_taku_proxy' in l and '-j RETURN' in l]
        self.assertEqual(
            proxy_uid_rules,
            [
                '/system/bin/iptables -w 2 -A oem_taku_proxy -m owner --uid-owner 0 -j RETURN',
                '/system/bin/iptables -w 2 -A oem_taku_proxy -m owner --uid-owner 1000 -j RETURN',
                '/system/bin/ip6tables -w 2 -A oem_taku_proxy -m owner --uid-owner 0 -j RETURN',
                '/system/bin/ip6tables -w 2 -A oem_taku_proxy -m owner --uid-owner 1000 -j RETURN',
            ],
        )

    def test_non_proxy_build_does_not_block_port_7890_and_removes_the_temporary_chain(self):
        lines = self.run_netguard(packages_stdout='package:org.agentos.agent uid:10120\n', auto_proxy=False)
        for tool in TOOLS:
            self.assertTrue(allows(lines, tool, '--sport 7890', 10999))
            self.assertIn(f'{tool} -w 2 -D OUTPUT -o lo -p tcp --sport 7890 -j oem_taku_flclash', lines)
            self.assertIn(f'{tool} -w 2 -X oem_taku_flclash', lines)

    def test_magpie_internal_port_3427_locked_to_magpie_primary_gid(self):
        lines = self.run_netguard(packages_stdout='package:org.agentos.agent uid:10120\n', auto_proxy=False)
        for tool in ('/system/bin/iptables', '/system/bin/ip6tables'):
            self.assertIn(f'{tool} -w 2 -A oem_taku_ai_internal -m owner --uid-owner 0 -j RETURN', lines)
            self.assertIn(
                f'{tool} -w 2 -A oem_taku_ai_internal -m owner --uid-owner 1000 --gid-owner 2950 -j RETURN',
                lines,
            )
            self.assertIn(f'{tool} -w 2 -A oem_taku_ai_internal -p tcp -j REJECT --reject-with tcp-reset', lines)
            self.assertIn(f'{tool} -w 2 -I OUTPUT -o lo -p tcp --dport 3427 -j oem_taku_ai_internal', lines)

    def test_ipv6_guard_failure_or_absence_fails_closed(self):
        lines_missing = self.run_netguard(ip6_missing=True, expect_rc=1)
        self.assertNotIn('setprop sys.taku.netguard_done 1', lines_missing)
        lines_failed = self.run_netguard(ip6_fail=True, expect_rc=1)
        self.assertNotIn('setprop sys.taku.netguard_done 1', lines_failed)

    def test_manual_loopback_proxy_is_guarded_without_preinstalled_flclash(self):
        for spec, expected_port in (
            ('http://127.0.0.1:8888\n', 8888),
            ('socks5://user:pass@[::1]:1080/path\r\n', 1080),
            ('HTTP://LOCALHOST:9090\n', 9090),
        ):
            with self.subTest(spec=spec.strip()):
                lines = self.run_netguard(packages_stdout='package:org.agentos.agent uid:10120\n', network_proxy=spec)
                for tool in ('/system/bin/iptables', '/system/bin/ip6tables'):
                    self.assertIn(
                        f'{tool} -w 2 -I OUTPUT -o lo -p tcp --sport {expected_port} -j oem_taku_proxy',
                        lines,
                    )
                    self.assertIn(f'{tool} -w 2 -A oem_taku_proxy -m owner --uid-owner 0 -j RETURN', lines)
                    self.assertIn(f'{tool} -w 2 -A oem_taku_proxy -m owner --uid-owner 1000 -j RETURN', lines)

    def test_unreadable_or_ambiguous_network_proxy_fails_closed_to_7890(self):
        for kwargs in (
            {'network_proxy': 'http://127.0.0.1:8888\n', 'network_proxy_mode': 0o000},
            {'network_proxy_symlink': True},
            {'network_proxy': 'http://127.0.0.1:badport\n'},
            {'network_proxy': 'not-a-port\n'},
        ):
            with self.subTest(kwargs=kwargs):
                lines = self.run_netguard(packages_stdout='package:org.agentos.agent uid:10120\n', **kwargs)
                self.assertIn('/system/bin/iptables -w 2 -I OUTPUT -o lo -p tcp --sport 7890 -j oem_taku_proxy', lines)

    def test_remote_manual_proxy_does_not_enable_loopback_proxy_guard(self):
        for spec in ('http://10.0.0.2:8080\n', 'http://proxy.example.com:3128\n', ''):
            with self.subTest(spec=spec):
                lines = self.run_netguard(packages_stdout='package:org.agentos.agent uid:10120\n', network_proxy=spec)
                for port in (8080, 7890):
                    self.assertTrue(allows(lines, TOOLS[0], f'--sport {port}', 10999))

    def test_loopback_service_listener_identity_and_worker_relay_ports(self):
        lines = self.run_netguard(packages_stdout='package:org.agentos.agent uid:10120\n')
        for tool in ('/system/bin/iptables', '/system/bin/ip6tables'):
            self.assertIn(f'{tool} -w 2 -I OUTPUT -o lo -p tcp --dport 3428 -j oem_taku_ai', lines)
            self.assertIn(
                f'{tool} -w 2 -A oem_taku_magpie_srv -m owner --uid-owner 1000 --gid-owner 2950 -j RETURN',
                lines,
            )
            self.assertIn(
                f'{tool} -w 2 -A oem_taku_magpie_srv -p tcp -m owner --uid-owner 1-4294967294 -j REJECT --reject-with tcp-reset',
                lines,
            )
            for port in (3425, 3427, 3430):
                self.assertIn(f'{tool} -w 2 -I OUTPUT -o lo -p tcp --sport {port} -j oem_taku_magpie_srv', lines)
            self.assertIn(f'{tool} -w 2 -A oem_taku_broker_srv -m owner --uid-owner 1000 -j RETURN', lines)
            for port in (3426, 3428, 3429, 3431):
                self.assertIn(f'{tool} -w 2 -I OUTPUT -o lo -p tcp --sport {port} -j oem_taku_broker_srv', lines)

    def test_mcp_bridge_and_worker_relay_ports_admit_only_their_callers(self):
        agent, host, other = 10120, 10155, 10999
        relay, mcp = default_port('MagpieWorkerRelay.java'), default_port('TakuMcpBridge.kt')
        self.assertNotEqual(relay, mcp)
        packages = (
            'package:org.agentos.agent uid:10120\n'
            f'package:org.taku.acphost.evil uid:{other}\n'
        )
        callers = (0, 1000, 2000, agent, host, other)
        for installed in (True, False):
            lines = self.run_netguard(
                packages_stdout=packages + (f'package:org.taku.acphost uid:{host}\n' if installed else ''))
            for tool in ('/system/bin/iptables', '/system/bin/ip6tables'):
                with self.subTest(tool=tool, host_installed=installed):
                    def admitted(match):
                        return {uid for uid in callers if allows(lines, tool, match, uid)}

                    self.assertEqual(admitted(f'--dport {mcp}'), {0, 1000, host} if installed else {0, 1000})
                    self.assertEqual(admitted(f'--dport {relay}'), {0, 1000})
                    self.assertEqual(admitted('--dport 3431'), {0, 1000, host} if installed else {0, 1000})
                    # Neither the Magpie listeners nor the worker relay are exposed.
                    for port in (3425, 3426, 3427, 3430):
                        self.assertNotIn(host, admitted(f'--dport {port}'))
                    # Only the broker may answer on these ports, the runtime host included.
                    for port in (relay, mcp, 3431):
                        self.assertEqual(admitted(f'--sport {port}'), {0, 1000})

    def assert_app_access(self, lines, mcp_uids, agent_web_uids, flclash_port_uids):
        callers = (10120, 10145, 10155, 10999)
        for tool in TOOLS:
            for match, expected in (
                (f"--dport {default_port('TakuMcpBridge.kt')}", mcp_uids),
                ('--dport 3430', agent_web_uids),
                ('--sport 7890', flclash_port_uids),
            ):
                with self.subTest(tool=tool, match=match):
                    self.assertEqual({uid for uid in callers if allows(lines, tool, match, uid)}, expected)
                    self.assertTrue(allows(lines, tool, match, 1000))

    PACKAGES = (
        'package:org.agentos.agent uid:10120\n'
        'package:com.follow.clash uid:10145\n'
        'package:org.taku.acphost uid:10155\n'
    )

    def test_failed_package_lookup_is_retried_behind_default_deny_guards(self):
        # `cmd` exits non-zero while the package service is missing; an empty listing is no answer either.
        for failed_lookup_rc in (20, 0):
            with self.subTest(failed_lookup_rc=failed_lookup_rc):
                lines = self.run_netguard(self.PACKAGES, failed_lookups=1, failed_lookup_rc=failed_lookup_rc)
                self.assertEqual(lines.count(LOOKUP), 2)
                before_first_lookup = lines[:lines.index(LOOKUP)]
                self.assertIn(DONE, before_first_lookup)
                self.assert_app_access(before_first_lookup, set(), set(), set())
                self.assert_app_access(lines, {10155}, {10120}, {10145})
                self.assertNotIn(RETRY, lines)

    def test_exhausted_lookups_stay_denied_and_init_runs_another_attempt(self):
        lines = self.run_netguard(self.PACKAGES, failed_lookups=3)
        self.assertEqual(lines.count(LOOKUP), 3)
        self.assert_app_access(lines, set(), set(), set())
        self.assertEqual(lines.count(DONE), 1)
        self.assertEqual(lines[-1], RETRY)
        self.assertIn(
            'on property:sys.taku.netguard_retry=1 && property:init.svc.taku_netguard=stopped\n'
            '    start taku_netguard\n',
            RUNTIME_RC,
        )

        restarted = self.run_netguard(self.PACKAGES, failed_lookups=3, starts=2)
        self.assertEqual(restarted[:len(lines)], lines)
        self.assert_app_access(restarted, {10155}, {10120}, {10145})
        # The services behind the guards are running by now: keep the guards up and start nothing twice.
        second_run = restarted[len(lines):]
        self.assertFalse([line for line in second_run if ' -F ' in line or line in (DONE, RETRY)])
        self.assertIn('setprop sys.taku.netguard_retry 0', second_run)

    def test_proxy_cleanup_between_runs_keeps_the_ports_magpie_may_have_read(self):
        # The broker removes the automatic FlClash proxy after an OTA drops FlClash, while Magpie,
        # released by the first run, still sends its traffic to the port it read at startup.
        for url, auto_proxy, port in (
            ('http://127.0.0.1:7890\n', True, 7890),
            ('http://127.0.0.1:8888\n', False, 8888),
        ):
            lines = self.run_netguard(
                'package:org.agentos.agent uid:10120\n',
                auto_proxy=auto_proxy,
                network_proxy=url,
                failed_lookups=3,
                starts=2,
                proxy_removed_after_first_start=True,
            )
            self.assertEqual(lines.count(LOOKUP), 4)
            for tool in TOOLS:
                with self.subTest(tool=tool, port=port):
                    callers = (0, 1000, 2000, 10120, 10145, 10999)
                    self.assertEqual(
                        {uid for uid in callers if allows(lines, tool, f'--sport {port}', uid)}, {0, 1000})

    def test_unconfigured_flclash_port_is_released_by_the_run_that_finds_it_absent(self):
        packages = 'package:org.agentos.agent uid:10120\n'
        exhausted = self.run_netguard(packages, failed_lookups=3)
        restarted = self.run_netguard(packages, failed_lookups=3, starts=2)
        for tool in TOOLS:
            with self.subTest(tool=tool):
                self.assertFalse(allows(exhausted, tool, '--sport 7890', 10999))
                self.assertTrue(allows(restarted, tool, '--sport 7890', 10999))

    def test_absent_packages_are_denied_without_retrying(self):
        lines = self.run_netguard('package:android uid:1000\npackage:org.taku.acphost.evil uid:10999\n')
        self.assertEqual(lines.count(LOOKUP), 1)
        self.assert_app_access(lines, set(), set(), {10120, 10145, 10155, 10999})
        self.assertIn(DONE, lines)
        self.assertNotIn(RETRY, lines)


if __name__ == '__main__':
    unittest.main()
