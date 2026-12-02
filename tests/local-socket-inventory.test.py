#!/usr/bin/env python3
"""Fail closed when a Java/Kotlin LocalServerSocket site lacks an audited test entry."""
import re
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
# Counts are construction sites, not endpoints: Display also serves per-slot names.
# Every entry must name the executable regression and appear in the audit document.
REGISTRY = {
    "system/display/src/org/agentos/lab/VirtualDisplayHost.java": "tests/local-socket-policy.test.py",
    "system/audio-engine/src/org/agentos/audio/AudioSocket.kt": "tests/local-socket-policy.test.py",
    "system/plugins/android/org/taku/plugins/host/AndroidServer.java": "tests/local-socket-policy.test.py",
    "system/assistant/broker/org/agentos/lab/NativeBridge.java": "system/assistant/tests/native-routing/org/agentos/lab/NativeBridgeSocketTest.java",
    "system/assistant/broker/org/agentos/lab/AccountBridge.java": "system/assistant/tests/local-sockets/org/agentos/lab/AccountBridgeSocketTest.java",
    "system/assistant/broker/org/agentos/lab/AudioConfigBridge.java": "system/assistant/tests/local-sockets/org/agentos/lab/AudioConfigBridgeSocketTest.java",
    "system/assistant/src/org/agentos/assistant/TakuAccountTokenServer.java": "system/assistant/tests/local-sockets/org/agentos/assistant/AccountTokenSocketTest.java",
}
# This exact test double defines the type, but never binds a real socket. Do not
# exclude test directories wholesale: new servers there still need review.
STUB = "system/assistant/tests/local-sockets/android/net/LocalServerSocket.java"
LISTENER_TEST = "system/assistant/tests/local-sockets/org/agentos/lab/AccountBridgeSocketTest.java"


def code_only(source):
    # Keep token separation/newlines while removing comments, ordinary strings,
    # Java text blocks and Kotlin raw strings (which can contain example code).
    return re.sub(r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/',
                  lambda m: re.sub(r"[^\n]", " ", m[0]), source)


def socket_sites(source):
    code = code_only(source)
    aliases = re.findall(r"\bimport\s+android\s*\.\s*net\s*\.\s*LocalServerSocket\s+as\s+(\w+)", code)
    names = "|".join(map(re.escape, ["LocalServerSocket", *aliases]))
    # Also catch Kotlin constructor references and factory/type references, so a
    # newly introduced wrapper cannot silently evade registration.
    references = bool(re.search(rf"\b(?:{names})\b", code))
    constructors = len(re.findall(rf"\b(?:{names})\s*\(", code))
    return references, constructors


def inventory(sources):
    found = {}
    for path, source in sources.items():
        if path == STUB:
            continue
        referenced, count = socket_sites(source)
        if referenced:
            found[path] = count
    return found


class LocalSocketInventoryTest(unittest.TestCase):
    def test_repository_matches_audit_and_tests(self):
        paths = subprocess.check_output(
            ["git", "ls-files", "--cached", "--others", "--exclude-standard", "-z"], cwd=ROOT
        ).decode().split("\0")
        sources = {path: (ROOT / path).read_text() for path in set(paths)
                   if path.endswith((".java", ".kt")) and (ROOT / path).is_file()}
        self.assertEqual(inventory(sources), {**dict.fromkeys(REGISTRY, 1), LISTENER_TEST: 0},
                         "LocalServerSocket inventory changed: audit each site, add allow/deny tests, "
                         "then update REGISTRY and docs/local-socket-security.md")
        audit = (ROOT / "docs/local-socket-security.md").read_text()
        for source, test in REGISTRY.items():
            with self.subTest(source=source):
                self.assertIn(f"`{source}`", audit)
                self.assertIn(f"`{test}`", audit)
                self.assertTrue((ROOT / test).is_file(), f"Missing regression: {test}")

    def test_new_server_or_second_site_changes_inventory(self):
        path = next(iter(REGISTRY))
        base = {path: 'new LocalServerSocket("first")'}
        expected = {path: 1}
        self.assertEqual(inventory(base), expected)
        self.assertNotEqual(inventory({**base, "new/module/Server.java":
                                      'new android.net.LocalServerSocket("extra")'}), expected)
        self.assertNotEqual(inventory({path: base[path] + '; new LocalServerSocket("second")'}), expected)
        self.assertNotEqual(inventory({**base, "tests/Extra.kt":
                                      'android.net.LocalServerSocket("test-server")'}), expected)

    def test_java_kotlin_qualified_multiline_and_alias(self):
        for source in ('new LocalServerSocket("x")', 'new android.net.LocalServerSocket\n("x")',
                       'android.net.LocalServerSocket("x")',
                       'import android.net.LocalServerSocket as Server\nval s = Server("x")'):
            with self.subTest(source=source):
                self.assertEqual(socket_sites(source), (True, 1))
        self.assertEqual(socket_sites('val factory = ::LocalServerSocket'), (True, 0))

    def test_comments_and_literals_do_not_register_servers(self):
        self.assertEqual(socket_sites('''// LocalServerSocket("example")
            /* new LocalServerSocket("example") */
            String s = "LocalServerSocket(ignored)";
            val raw = """LocalServerSocket("ignored")"""
        '''), (False, 0))


if __name__ == "__main__":
    unittest.main()
