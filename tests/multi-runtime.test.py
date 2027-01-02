#!/usr/bin/env python3
"""Contract tests for Taku OS Multi-Runtime Agent Architecture."""

from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parent.parent


class MultiRuntimeContractTest(unittest.TestCase):
    def test_broker_runtime_files_exist(self):
        lab = ROOT / "system/assistant/broker/org/agentos/lab"
        for name in (
            "AgentRuntime.kt",
            "RuntimeRegistry.kt",
            "AcpAgentRuntime.kt",
            "TakuMcpBridge.kt",
            "RuntimeManager.kt",
        ):
            self.assertTrue((lab / name).is_file(), f"Missing {name}")

    def test_gateway_and_open_access_wire_all_runtime_actions(self):
        proto = (ROOT / "system/assistant/src/org/agentos/assistant/AgentGatewayProtocol.kt").read_text(encoding="utf-8")
        provider = (ROOT / "system/assistant/src/org/agentos/assistant/AgentGatewayProvider.kt").read_text(encoding="utf-8")
        open_access = (ROOT / "system/assistant/src/org/agentos/assistant/AgentOpenAccessProvider.java").read_text(encoding="utf-8")
        policy = (ROOT / "system/assistant/src/org/agentos/assistant/AgentOpenAccessPolicy.java").read_text(encoding="utf-8")

        bridge = (ROOT / "system/assistant/src/org/agentos/assistant/RuntimeUiBridge.kt").read_text(encoding="utf-8")
        reads = ("list", "read", "account/read")
        trusted = ("configure", "select", "remove", "install", "install/cancel", "uninstall",
                   "update/check", "update", "update/auto",
                   "account/save", "account/clear", "account/login", "account/cancel", "account/auth")
        for action in (*reads, *trusted, "test"):
            self.assertIn(f'"runtime/{action}"', proto)
            self.assertIn(f'"runtime/{action}"', bridge)
        self.assertIn('method.startsWith("runtime/")', provider)
        self.assertIn('method.startsWith("runtime/")', open_access)
        self.assertIn("RuntimeUiBridge.execute(method, request, extras)", provider)
        self.assertIn("RuntimeUiBridge.execute(method, input, extras)", open_access)
        self.assertIn("RuntimeUiBridge.redactChallenges", open_access)
        # The open-access provider now delegates the trusted-only gate to the shared policy.
        self.assertIn("AgentOpenAccessPolicy.denial(method, trusted", open_access)
        self.assertIn('if (CREDENTIAL_METHODS.contains(method)) return trusted ? null : "PERMISSION_DENIED";', policy)
        self.assertIn('method.startsWith("runtime/")', policy)
        for group, actions in (("CONTROL_READS", reads), ("CREDENTIAL_METHODS", trusted)):
            methods = policy.split(f"{group} = Set.of(", 1)[1].split(");", 1)[0]
            for action in actions:
                self.assertIn(f'"runtime/{action}"', methods)

    def test_mcp_bridge_enforces_loopback_and_constant_time_bearer_auth(self):
        bridge = (ROOT / "system/assistant/broker/org/agentos/lab/TakuMcpBridge.kt").read_text(encoding="utf-8")
        self.assertIn('InetAddress.getByName("127.0.0.1")', bridge)
        self.assertIn("MessageDigest.isEqual", bridge)
        self.assertIn("revokeToken", bridge)
        self.assertIn("PhoneNativeTools.definitions()", bridge)
        self.assertIn("NativeBridge.acpTool(call)", bridge)
        self.assertNotIn("PhoneNativeTools.execute(call)", bridge)

    def test_registry_enforces_loopback_or_pinned_tls_and_token_isolation(self):
        registry = (ROOT / "system/assistant/broker/org/agentos/lab/RuntimeRegistry.kt").read_text(encoding="utf-8")
        self.assertIn("/data/local/agentos/private/runtimes", registry)
        self.assertIn("INVALID_RUNTIME_CONFIG", registry)
        self.assertIn("SPKI_PIN", registry)
        self.assertIn(".meta.json", registry)

    def test_settings_ui_and_skill_docs_cover_runtimes(self):
        pages = ROOT / "system/agent-app/src/settings/pages"
        agent = (pages / "AgentPage.tsx").read_text(encoding="utf-8")
        model = (pages / "ModelPage.tsx").read_text(encoding="utf-8")
        runtime = (pages / "RuntimePage.tsx").read_text(encoding="utf-8")
        bridge = (pages / "BridgePage.tsx").read_text(encoding="utf-8")
        skill = (ROOT / "system/assistant/assets/skills/taku-open-access/references/assistant.md").read_text(encoding="utf-8")
        # Agent picks the runtime and its model service; Account signs each one in; Developer edits bridges.
        self.assertIn("'runtime/select'", agent)
        self.assertIn("'runtime/account/save'", model)
        for action in ("runtime/update/check", "runtime/update", "runtime/update/auto"):
            self.assertIn(f"'{action}'", agent)
            self.assertIn(f" {action} ", skill)
        self.assertIn("runtimeEntry(", agent)
        for action in ("runtime/install", "runtime/install/cancel", "runtime/uninstall", "runtime/read"):
            self.assertIn(f"'{action}'", runtime)
            self.assertIn(action, skill)
        for action in ("'runtime/account/login'", "'runtime/account/cancel'", "'runtime/account/clear'", "'runtime/account/auth'"):
            self.assertIn(action, runtime)
        for action in ("'runtime/configure'", "'runtime/test'", "'runtime/remove'"):
            self.assertIn(action, bridge)
        # Keys, tokens and codes go from the native field to the gateway and keep screenshots out.
        self.assertIn("holdSecureScreen", runtime)
        self.assertIn("holdSecureScreen", bridge)
        for cmd in (
            "runtime/list",
            "runtime/read",
            "runtime/configure",
            "runtime/test",
            "runtime/select",
            "runtime/remove",
            "runtime/account/read",
            "runtime/account/save",
            "runtime/account/login",
            "runtime/account/cancel",
            "runtime/account/clear",
            "runtime/account/auth",
        ):
            self.assertIn(cmd, skill)


if __name__ == "__main__":
    unittest.main()
