#!/usr/bin/env python3
"""Contract tests for the standalone isolated Taku AI homescreen app (org.taku.ai)."""

from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent.parent
ANDROID = "{http://schemas.android.com/apk/res/android}"


class TakuAiAppContractTest(unittest.TestCase):
    def test_android_bp_and_rom_packaging(self):
        bp = (ROOT / "system/taku-ai/Android.bp").read_text(encoding="utf-8")
        self.assertIn('name: "TakuAi"', bp)
        self.assertIn('certificate: "platform"', bp)
        self.assertIn("system_ext_specific: true", bp)
        self.assertIn("static_kotlin_stdlib: true", bp)

        core_mk = (ROOT / "image/core/taku-core.mk").read_text(encoding="utf-8")
        self.assertIn("TakuAi", core_mk)

    def test_manifest_is_standalone_launcher_app_and_settings_handler(self):
        tree = ET.parse(ROOT / "system/taku-ai/AndroidManifest.xml")
        root = tree.getroot()
        self.assertEqual(root.get("package"), "org.taku.ai")

        perms = {el.get(ANDROID + "name") for el in root.findall("uses-permission")}
        self.assertIn("org.agentos.permission.AGENT_CLIENT", perms)

        app = root.find("application")
        self.assertIsNotNone(app)
        activities = app.findall("activity")
        self.assertEqual(len(activities), 1)
        act = activities[0]
        self.assertEqual(act.get(ANDROID + "name"), ".TakuAiActivity")
        self.assertEqual(act.get(ANDROID + "exported"), "true")

        filters = act.findall("intent-filter")
        has_launcher = False
        has_ai_settings = False
        for flt in filters:
            actions = {a.get(ANDROID + "name") for a in flt.findall("action")}
            cats = {c.get(ANDROID + "name") for c in flt.findall("category")}
            if "android.intent.action.MAIN" in actions and "android.intent.category.LAUNCHER" in cats:
                has_launcher = True
            if "org.agentos.action.AI_SETTINGS" in actions and "android.intent.category.DEFAULT" in cats:
                has_ai_settings = True
        self.assertTrue(has_launcher, "TakuAiActivity must be launchable as an isolated homescreen app")
        self.assertTrue(has_ai_settings, "TakuAiActivity must handle org.agentos.action.AI_SETTINGS")

        # Must not declare any exported provider/service/receiver without permission.
        self.assertEqual(len(app.findall("provider")), 0)
        self.assertEqual(len(app.findall("service")), 0)
        self.assertEqual(len(app.findall("receiver")), 0)

    def test_isolated_outside_taku_folder(self):
        presentation = (
            ROOT / "system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/apps/LauncherPresentation.kt"
        ).read_text(encoding="utf-8")
        self.assertNotIn('"org.taku.ai"', presentation)

    def test_gateway_authorization_is_scoped_and_signed(self):
        proto = (ROOT / "system/assistant/src/org/agentos/assistant/AgentGatewayProtocol.kt").read_text(encoding="utf-8")
        provider = (ROOT / "system/assistant/src/org/agentos/assistant/AgentGatewayProvider.kt").read_text(encoding="utf-8")
        self.assertIn('const val TAKU_AI_PACKAGE = "org.taku.ai"', proto)
        self.assertIn("val TAKU_AI_ACTIONS", proto)
        self.assertIn("AgentGatewayProtocol.TAKU_AI_PACKAGE", provider)
        self.assertIn("AgentGatewayProtocol.TAKU_AI_ACTIONS", provider)
        self.assertIn("PackageManager.SIGNATURE_MATCH", provider)

    def test_zero_js_or_webview_runtime(self):
        src_dir = ROOT / "system/taku-ai/src"
        for kt in src_dir.rglob("*.kt"):
            text = kt.read_text(encoding="utf-8")
            self.assertNotIn("WebView", text)
            self.assertNotIn("ReactActivity", text)

    def test_app_permission_modes_match_policy_contract(self):
        activity = (ROOT / "system/taku-ai/src/org/taku/ai/TakuAiActivity.kt").read_text(encoding="utf-8")
        for mode in ('"deny"', '"manual"', '"auto"', '"yolo"'):
            self.assertIn(mode, activity)
        self.assertNotIn('"ask" to "Ask"', activity)


if __name__ == "__main__":
    unittest.main()
