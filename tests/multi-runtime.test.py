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

        for action in (
            '"runtime/list"',
            '"runtime/read"',
            '"runtime/select"',
            '"runtime/configure"',
            '"runtime/test"',
            '"runtime/remove"',
            '"runtime/account/read"',
            '"runtime/account/save"',
            '"runtime/account/clear"',
            '"runtime/account/login"',
            '"runtime/account/cancel"',
            '"runtime/account/auth"',
        ):
            self.assertIn(action, proto)
        self.assertIn('method.startsWith("runtime/")', provider)
        self.assertIn('method.startsWith("runtime/")', open_access)
        self.assertIn('"runtime/configure"', open_access)
        self.assertIn('"runtime/account/save"', open_access)
        self.assertIn('"runtime/account/login"', open_access)
        self.assertIn('"runtime/account/cancel"', open_access)
        self.assertIn("redactChallenges", open_access)
        self.assertIn('"runtime/list"', policy)
        self.assertIn('"runtime/account/read"', policy)
        self.assertIn('method.startsWith("runtime/")', policy)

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

    def test_taku_ai_ui_and_skill_docs_cover_runtimes(self):
        activity = (ROOT / "system/taku-ai/src/org/taku/ai/TakuAiActivity.kt").read_text(encoding="utf-8")
        sheets = (ROOT / "system/taku-ai/src/org/taku/ai/TakuAiSheets.kt").read_text(encoding="utf-8")
        skill = (ROOT / "system/assistant/assets/skills/taku-open-access/references/assistant.md").read_text(encoding="utf-8")
        self.assertIn("AGENT RUNTIMES", activity)
        self.assertIn("Magpie gateway", activity)
        self.assertIn("openRuntimeSheet", sheets)
        self.assertIn("openRuntimeAccountSheet", sheets)
        self.assertIn("ACCESSIBILITY_DATA_SENSITIVE_YES", sheets)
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
