#!/usr/bin/env python3
"""Static and host contract tests for Taku Agent Vault (Zero-Disclosure Secret Use)."""
import pathlib
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[1]
ANDROID_NS = '{http://schemas.android.com/apk/res/android}'


class TakuVaultContractTests(unittest.TestCase):
    def test_module_and_rom_packaging(self):
        bp = (ROOT / 'system/vault/Android.bp').read_text(encoding='utf-8')
        self.assertIn('name: "TakuVault"', bp)
        self.assertIn('certificate: "platform"', bp)
        self.assertIn('system_ext_specific: true', bp)
        mk = (ROOT / 'image/core/taku-core.mk').read_text(encoding='utf-8')
        self.assertIn('TakuVault \\', mk)

    def test_manifest_security_hardening(self):
        manifest = ET.parse(ROOT / 'system/vault/AndroidManifest.xml').getroot()
        self.assertEqual(manifest.attrib.get('package'), 'org.taku.vault')
        app = manifest.find('application')
        self.assertIsNotNone(app)
        self.assertEqual(app.attrib.get(f'{ANDROID_NS}allowBackup'), 'false')
        self.assertEqual(app.attrib.get(f'{ANDROID_NS}usesCleartextTraffic'), 'false')
        self.assertEqual(app.attrib.get(f'{ANDROID_NS}debuggable'), 'false')
        # VaultConfirmActivity must not be exported
        confirm = [a for a in app.findall('activity') if a.attrib.get(f'{ANDROID_NS}name') == '.VaultConfirmActivity']
        self.assertEqual(len(confirm), 1)
        self.assertEqual(confirm[0].attrib.get(f'{ANDROID_NS}exported'), 'false')
        # AutofillService must require BIND_AUTOFILL_SERVICE
        af = [s for s in app.findall('service') if s.attrib.get(f'{ANDROID_NS}name') == '.VaultAutofillService']
        self.assertEqual(len(af), 1)
        self.assertEqual(af[0].attrib.get(f'{ANDROID_NS}permission'), 'android.permission.BIND_AUTOFILL_SERVICE')

    def test_flag_secure_on_gui_and_confirm_activities(self):
        for rel in ('system/vault/src/org/taku/vault/VaultActivity.kt',
                    'system/vault/src/org/taku/vault/VaultConfirmActivity.kt'):
            src = (ROOT / rel).read_text(encoding='utf-8')
            self.assertIn('WindowManager.LayoutParams.FLAG_SECURE', src, rel)

    def test_open_access_provider_forbids_plaintext_secret_reads(self):
        src = (ROOT / 'system/vault/src/org/taku/vault/VaultProvider.kt').read_text(encoding='utf-8')
        self.assertIn('SECRET_READ_DISALLOWED', src)
        self.assertIn('content://org.agentos.assistant.permissions', src)
        self.assertIn('internal/', src)
        self.assertIn('Process.ROOT_UID', src)

    def test_apps_see_only_their_own_items_and_changes_need_the_user(self):
        provider = (ROOT / 'system/vault/src/org/taku/vault/VaultProvider.kt').read_text(encoding='utf-8')
        apps = re.search(r'APP_METHODS = setOf\(([^)]*)\)', provider)
        self.assertIsNotNone(apps)
        allowed = set(re.findall(r'"([^"]+)"', apps.group(1)))
        self.assertEqual(allowed, {'capabilities', 'settings/read', 'health/summary', 'items/list',
                                   'items/get', 'audit/list', 'items/revokeOrigin'})
        self.assertIn('ownerPackages = app', provider)
        # capabilities counts only the calling app's own items (behaviour: system/vault/test-host.sh).
        self.assertIn('"capabilities" -> store.capabilities(ownerPackages = app)', provider)
        # A caller-supplied flag must never stand in for the user's confirmation.
        self.assertNotIn('userConfirmed', provider)
        for request in ('requestPolicyUpdate', 'requestDelete', 'requestSettingsUpdate', 'requestUpsert'):
            self.assertIn(request, provider)
        store = (ROOT / 'system/vault/src/org/taku/vault/VaultStore.kt').read_text(encoding='utf-8')
        self.assertNotIn('Thread.sleep', store, 'No sleeping while the store lock is held')
        self.assertIn('BIOMETRIC_UNAVAILABLE', store)
        self.assertIn('"biometric")', store, 'Only the Vault confirmation issues biometric grants')
        http = store[store.index('fun resolveHttpVault'):store.index('fun offerAutofill')]
        self.assertIn('AUTO_FOR_BOUND_ORIGIN', http)
        self.assertIn('requireBiometric', http)
        manifest = (ROOT / 'system/vault/AndroidManifest.xml').read_text(encoding='utf-8')
        self.assertIn('android.permission.START_ACTIVITIES_FROM_BACKGROUND', manifest)
        broker = (ROOT / 'system/assistant/broker/org/agentos/lab/PhoneVault.kt').read_text(encoding='utf-8')
        self.assertNotIn('"approvalMethod"', broker, 'The broker must not claim how the user approved')

    def test_web_and_native_fills_refuse_agent_prepared_targets(self):
        page = (ROOT / 'system/taku-surf/src/org/taku/surf/SurfPage.kt').read_text(encoding='utf-8')
        self.assertIn('DOCUMENT_AGENT_SCRIPTED', page)
        self.assertIn('selected.agentScripted = true', page)
        native = (ROOT / 'system/assistant/broker/org/agentos/lab/PhoneVaultNativeFill.java').read_text(encoding='utf-8')
        self.assertIn('fitsSecretField(target, field)', native)
        bridge = (ROOT / 'system/assistant/broker/org/agentos/lab/NativeBridge.java').read_text(encoding='utf-8')
        self.assertIn('prepareVaultFill(server', bridge, 'vault_fill must be prepared off the broker lock')

    def test_autofill_suggestions_hold_no_values(self):
        service = (ROOT / 'system/vault/src/org/taku/vault/VaultAutofillService.kt').read_text(encoding='utf-8')
        code = re.sub(r'/\*[\s\S]*?\*/|//[^\n]*', '', service)
        self.assertIn('setAuthentication(sender)', code)
        self.assertNotIn('AutofillValue', code, 'Autofill suggestions must carry no values')
        self.assertNotIn('decrypt', code)
        auth = (ROOT / 'system/vault/src/org/taku/vault/VaultAutofillAuthActivity.kt').read_text(encoding='utf-8')
        for token in ('FLAG_SECURE', 'setHideOverlayWindows(true)', 'BiometricPrompt', 'completeAutofill(nonce, verified)',
                      'isDeviceSecure != true', 'EXTRA_AUTHENTICATION_RESULT'):
            self.assertIn(token, auth)
        manifest = ET.parse(ROOT / 'system/vault/AndroidManifest.xml').getroot()
        app = manifest.find('application')
        activity = [a for a in app.findall('activity')
                    if a.attrib.get(f'{ANDROID_NS}name') == '.VaultAutofillAuthActivity']
        self.assertEqual(len(activity), 1)
        self.assertEqual(activity[0].attrib.get(f'{ANDROID_NS}exported'), 'false')

    def test_confirmation_refuses_overlays_and_covered_touches(self):
        confirm = (ROOT / 'system/vault/src/org/taku/vault/VaultConfirmActivity.kt').read_text(encoding='utf-8')
        self.assertIn('window.setHideOverlayWindows(true)', confirm)
        self.assertIn('filterTouchesWhenObscured = true', confirm)
        self.assertIn('FLAG_WINDOW_IS_PARTIALLY_OBSCURED', confirm)
        self.assertEqual(confirm.count('.also(::refuseObscuredTouches)'), 2, 'both buttons refuse covered touches')
        manifest = (ROOT / 'system/vault/AndroidManifest.xml').read_text(encoding='utf-8')
        self.assertIn('android.permission.HIDE_OVERLAY_WINDOWS', manifest)

    def test_agent_reaches_vault_only_through_assistant_forwarding(self):
        forward = (ROOT / 'system/assistant/src/org/agentos/assistant/VaultOpenAccess.java').read_text(encoding='utf-8')
        self.assertIn('inner.startsWith("internal/")', forward)
        self.assertIn('content://org.taku.vault.open-access', forward)
        provider = (ROOT / 'system/assistant/src/org/agentos/assistant/AgentOpenAccessProvider.java').read_text(encoding='utf-8')
        denial = provider.index('AgentOpenAccessPolicy.denial(')
        self.assertLess(denial, provider.index('VaultOpenAccess.call('), 'vault/* is authorized before forwarding')
        policy = (ROOT / 'system/assistant/src/org/agentos/assistant/AgentOpenAccessPolicy.java').read_text(encoding='utf-8')
        self.assertIn('method.startsWith("vault/")', policy)

    def test_native_fill_never_uses_clipboard_or_shell_input_text(self):
        raw = (ROOT / 'system/assistant/broker/org/agentos/lab/PhoneVaultNativeFill.java').read_text(encoding='utf-8')
        code = re.sub(r'/\*[\s\S]*?\*/|//[^\n]*', '', raw)
        self.assertIn('ACTION_SET_TEXT', code)
        self.assertNotIn('ClipboardManager', code)
        self.assertNotIn('/system/bin/input', code)

    def test_surf_taints_origin_and_blocks_runtime_evaluate(self):
        page = (ROOT / 'system/taku-surf/src/org/taku/surf/SurfPage.kt').read_text(encoding='utf-8')
        # The taint belongs to the origin for the page's life, not to one document (behaviour:
        # system/taku-surf/test-host.sh).
        self.assertIn('private val taint = SurfSecretTaint()', page)
        self.assertIn('taint.taint(selected.origin)', page)
        self.assertIn('taint.requireEvaluationAllowed(selected.origin)', page)
        self.assertIn('taint.requireScriptAllowed(selected.origin)', page)
        taint = (ROOT / 'system/taku-surf/src/org/taku/surf/SurfSecretTaint.kt').read_text(encoding='utf-8')
        self.assertIn('DOCUMENT_SECRET_TAINTED', taint)
        browser = (ROOT / 'system/taku-surf/src/org/taku/surf/SurfBrowser.kt').read_text(encoding='utf-8')
        self.assertIn('"vault/fill"', browser)
        self.assertIn('"vault/pageInfo"', browser)

    def test_scrubber_and_broker_hooks_present(self):
        scrubber = (ROOT / 'system/assistant/broker/org/agentos/lab/VaultSecretScrubber.kt').read_text(encoding='utf-8')
        self.assertIn('[VAULT_REDACTED]', scrubber)
        self.assertIn('redactImage', scrubber)
        self.assertIn('redactUiSnapshot', scrubber)
        bridge = (ROOT / 'system/assistant/broker/org/agentos/lab/NativeBridge.java').read_text(encoding='utf-8')
        self.assertIn('VaultSecretScrubber.scrubToolReply', bridge)
        self.assertIn('VaultSecretScrubber.clearTurn', bridge)
        self.assertIn('PhoneVault.prepareFill', bridge)
        ws_inspect = (ROOT / 'system/assistant/broker/org/agentos/lab/WorkspaceInspection.kt').read_text(encoding='utf-8')
        self.assertIn('VaultSecretScrubber.redactUiSnapshot', ws_inspect)
        sensitive = (ROOT / 'system/assistant/broker/org/agentos/lab/SensitiveAppPolicy.java').read_text(encoding='utf-8')
        self.assertIn('"org.taku.vault"', sensitive)

    def test_ui_tree_accessibility_data_sensitive_on_secret_views(self):
        for rel in (
            'system/vault/src/org/taku/vault/VaultWidgets.kt',
            'system/vault/src/org/taku/vault/VaultDetailSheet.kt',
            'system/vault/src/org/taku/vault/VaultEditorSheet.kt',
        ):
            src = (ROOT / rel).read_text(encoding='utf-8')
            self.assertIn('ACCESSIBILITY_DATA_SENSITIVE_YES', src, rel)

    def test_shortcut_http_vault_guards_present(self):
        engine = (ROOT / 'system/assistant/broker/org/agentos/lab/ShortcutEngine.kt').read_text(encoding='utf-8')
        self.assertIn('VAULT_HTTP_PLACEHOLDER', engine)
        self.assertIn('HTTPS_REQUIRED', engine)
        self.assertIn('HOST_NOT_ALLOWED', engine)
        self.assertIn('scrubHttpResponse', engine)
        ondev = (ROOT / 'system/assistant/broker/org/agentos/lab/ShortcutEngineOnDevice.kt').read_text(encoding='utf-8')
        self.assertIn('allowedRedirectHosts', ondev)
        self.assertIn('HOST_NOT_ALLOWED', ondev)

    def test_sms_event_source_keeps_otp_out_of_event_bus(self):
        sms = (ROOT / 'system/assistant/src/org/agentos/assistant/SmsEventSource.java').read_text(encoding='utf-8')
        match = re.search(r'if\s*\(OneTimeCodeFilter\.matches\(body\)\)\s*\{[\s\S]*?continue;\s*\}', sms)
        self.assertIsNotNone(match, 'OneTimeCodeFilter block must continue before DeviceEventSources.publish')
        self.assertIn('internal/captureSmsOtp', match.group(0))

    def test_skill_documents_vault_contract_and_boundary(self):
        skill = (ROOT / 'system/assistant/assets/skills/taku-open-access/references/vault.md').read_text(encoding='utf-8')
        for token in (
            'content://org.taku.vault.open-access',
            '--method vault/settings/set',
            'allowLoopbackWebFills',
            'taku_phone.vault_list',
            'taku_phone.vault_fill',
            'taku_phone.vault_generate_login',
            'SECRET_READ_DISALLOWED',
            'DOCUMENT_SECRET_TAINTED',
            'HOST_NOT_ALLOWED',
            'confirmations/await',
            'pending_user_confirmation',
            'DOCUMENT_AGENT_SCRIPTED',
        ):
            self.assertIn(token, skill)


if __name__ == '__main__':
    unittest.main()
