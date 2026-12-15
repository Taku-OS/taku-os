#!/usr/bin/env python3
"""Isolated emulator end-to-end verification for Taku Agent Vault.

The Vault provider decides by calling UID, so the checks run as two callers: UID 0, the
broker's identity, which alone may use `internal/*`, and UID 2000, the ADB shell / agent
path. Images do not ship `su`, so the identity comes from adbd itself: `adb root` for UID 0
and `adb unroot` for UID 2000. That restarts adbd, so the checks are grouped instead of
switching per call: root (provisioning, fills, Shortcut HTTP, Surf checkout), shell
(discovery, internal/* denial, user-confirmed changes), then root again (SMS OTP, which the
shell phase turned on, and cleanup). adbd is left as it was found. Requires a userdebug image.
"""
import base64
import hashlib
import hmac
import http.server
import json
import os
import re
import shlex
import socketserver
import struct
import subprocess
import sys
import threading
import time
import urllib.parse

ADB = os.environ.get('ADB', '/Users/hou/Library/Android/sdk/platform-tools/adb')
SERIAL = os.environ.get('ANDROID_SERIAL', 'emulator-5680')
VAULT_URI = 'content://org.taku.vault.open-access'


def adb(*args, check=True, timeout=30):
    cmd = [ADB, '-s', SERIAL, *args]
    res = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    if check and res.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed ({res.returncode}): {res.stdout}\n{res.stderr}")
    return res.stdout.strip()


_adbd_root = None  # identity adbd currently runs as; None until first checked


def adbd_uid():
    return adb('shell', 'id', '-u', check=False).strip()


def use_identity(as_root):
    """Restart adbd as root (UID 0) or shell (UID 2000) when it is not already."""
    global _adbd_root
    if _adbd_root is None:
        _adbd_root = adbd_uid() == '0'
    if _adbd_root == as_root:
        return
    res = subprocess.run([ADB, '-s', SERIAL, 'root' if as_root else 'unroot'],
                         capture_output=True, text=True, timeout=30)
    said = (res.stdout + res.stderr).strip()
    if 'production builds' in said:
        sys.exit(f"adbd cannot run as root on this image ({said}); use a userdebug image")
    want = '0' if as_root else '2000'
    deadline = time.time() + 60
    while time.time() < deadline:
        subprocess.run([ADB, '-s', SERIAL, 'wait-for-device'], capture_output=True, timeout=60)
        if adbd_uid() == want:
            _adbd_root = as_root
            return
        time.sleep(1.0)
    raise RuntimeError(f"adbd did not come back as UID {want} after adb {'root' if as_root else 'unroot'}: {said}")


def parse_call_result(out, what):
    prefix = 'Result: Bundle[{result='
    idx = out.find(prefix)
    if idx < 0:
        raise RuntimeError(f"Unexpected call output for {what}: {out}")
    raw = out[idx + len(prefix):]
    if raw.endswith('}]'):
        raw = raw[:-2]
    return json.loads(raw)


def content_call(method, arg_obj=None, as_root=False):
    use_identity(as_root)
    arg = json.dumps(arg_obj or {}, separators=(',', ':'))
    inner = f"content call --user 0 --uri {VAULT_URI} --method {shlex.quote(method)} --arg {shlex.quote(arg)}"
    return parse_call_result(adb('shell', inner), method)


def answer_in_vault(pending, approve=True):
    """Answer a Taku Vault confirmation on screen like the user would; returns its id."""
    assert pending['ok'] is True and pending['result']['status'] == 'pending_user_confirmation', pending
    label = 'Approve' if approve else 'Deny'
    deadline = time.time() + 20
    while time.time() < deadline:
        adb('shell', 'uiautomator', 'dump', '/sdcard/taku-vault-ui.xml', check=False)
        xml = adb('shell', 'cat', '/sdcard/taku-vault-ui.xml', check=False)
        m = re.search(r'text="%s"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"' % label, xml)
        if m and 'org.taku.vault' in xml:
            x1, y1, x2, y2 = map(int, m.groups())
            adb('shell', 'input', 'tap', str((x1 + x2) // 2), str((y1 + y2) // 2))
            return pending['result']['confirmationId']
        time.sleep(0.5)
    raise AssertionError('Taku Vault confirmation did not appear on screen')


def assistant_call(method, arg_obj=None, as_root=False):
    """The Agent's path to the Vault: `vault/<method>` on the Assistant's open-access provider."""
    use_identity(as_root)
    arg = json.dumps(arg_obj or {}, separators=(',', ':'))
    inner = (f"content call --user 0 --uri content://org.agentos.assistant.open-access "
             f"--method {shlex.quote('vault/' + method)} --arg {shlex.quote(arg)}")
    return parse_call_result(adb('shell', inner), f"vault/{method}")


def await_confirmation(confirmation_id, as_root=False):
    return content_call('confirmations/await', {'confirmationId': confirmation_id, 'waitMs': 8000}, as_root=as_root)


# Random identifiers and times can contain a short secret's digits by chance (a 3-digit CVV
# inside an eventId), so they are not searched; field names and other keys are not values.
NON_SECRET_KEYS = {
    'eventId', 'vaultId', 'confirmationId', 'grantNonce', 'documentId', 'targetId', 'sessionId',
    'timestampMs', 'createdAtMs', 'updatedAtMs', 'lastUsedAtMs', 'approvedAtMs', 'expiresAtMs',
}


def string_values(node, key=None):
    """Every string value in a decoded JSON response, skipping identifier and time fields."""
    if key in NON_SECRET_KEYS:
        return
    if isinstance(node, dict):
        for k, v in node.items():
            yield from string_values(v, k)
    elif isinstance(node, list):
        for v in node:
            yield from string_values(v, key)
    elif isinstance(node, str):
        yield node


def assert_no_secrets(response, secrets, where):
    """No secret value appears in any string value. Short secrets (a CVV) must match as a whole
    token, so they are not found inside unrelated longer numbers or words."""
    for value in string_values(response):
        for name, secret in secrets.items():
            if len(secret) >= 6:
                leaked = secret in value
            else:
                leaked = re.search(r'(?<![0-9A-Za-z])' + re.escape(secret) + r'(?![0-9A-Za-z])', value) is not None
            assert not leaked, f"SECRET LEAKED ({name}) in {where}: {value!r}"


def assert_no_password_value(item, where):
    """A generated login exposes the field name `password` (in `fields`), never a value."""
    assert 'password' not in item and 'password' not in item.get('publicFields', {}), f"password value in {where}: {item}"
    specs = {f['name']: f.get('sensitivity') for f in item.get('fields', [])}
    assert specs.get('password', 'secret') == 'secret', f"password must stay a secret field in {where}: {item}"


def rfc6238_totp(secret_b32, t=None, digits=6, period=30):
    if t is None:
        t = int(time.time())
    key = base64.b32decode(secret_b32.upper().replace(' ', '') + '=' * ((8 - len(secret_b32) % 8) % 8))
    counter = struct.pack('>Q', t // period)
    h = hmac.new(key, counter, hashlib.sha1).digest()
    offset = h[-1] & 0x0F
    code = (struct.unpack('>I', h[offset:offset + 4])[0] & 0x7FFFFFFF) % (10 ** digits)
    return str(code).zfill(digits)


SECRETS = {
    'pw': 'Sup3r$ecretPass!99',
    'pan': '4111111111114242',
    'cvv': '739',
    'seed': 'JBSWY3DPEHPK3PXP',
    'api': 'sk-live-secret-token-98765',
    'hidden_pw': 'NeverVisibleSecret42',
}


def main():
    print(f"=== Verifying Taku Agent Vault on {SERIAL} ===")
    original_root = adbd_uid() == '0'
    use_identity(True)  # fails fast on images without adb root
    original_settings = content_call('settings/read', as_root=True)['result']
    created = []
    try:
        ids = root_phase(created)
        shell_phase(ids, created)
        otp_phase()
    finally:
        # Test items are removed through the root-only provisioning method.
        for vid in created:
            try:
                content_call('internal/deleteItem', {'vaultId': vid}, as_root=True)
            except Exception as error:
                print(f"[WARN] could not delete test item {vid}: {error}")
        restore_settings(original_settings)
        use_identity(original_root)
    print("=== ALL TAKU AGENT VAULT EMULATOR CHECKS PASSED ===")


def restore_settings(original):
    """Put back every setting the run changes, even after a failure. Restoring a looser value
    is itself a loosening, so it may need the on-screen confirmation."""
    keys = ('captureSmsOtp', 'maskFilledFieldsInScreenshots', 'allowLoopbackWebFills')
    try:
        current = content_call('settings/read', as_root=True)['result']
        patch = {k: original[k] for k in keys if current.get(k) != original.get(k)}
        if not patch:
            return
        res = content_call('settings/set', patch, as_root=True)
        if res['ok'] and res['result'].get('status') == 'pending_user_confirmation':
            res = await_confirmation(answer_in_vault(res), as_root=True)
        assert res['ok'] is True, res
    except Exception as error:
        print(f"[WARN] could not restore Vault settings {keys} to {original}: {error}")


def root_phase(created):
    """UID 0, the broker's identity: provisioning and every internal/* fill path."""
    secrets = SECRETS
    print("--- root phase (adb root, UID 0) ---")

    def upsert(item):
        res = content_call('internal/upsertItem', item, as_root=True)
        assert res['ok'] is True, res
        created.append(res['result']['vaultId'])
        return res['result']['vaultId']

    ids = {}
    ids['login'] = upsert({
        'kind': 'login',
        'label': 'GitHub Test',
        'publicFields': {'username': 'alice@example.com'},
        'secretFields': {'password': secrets['pw']},
        'origins': ['https://login.good.test'],
        'policy': {'mode': 'auto_for_bound_origin', 'requireBiometric': False},
    })
    ids['card'] = upsert({
        'kind': 'card',
        'label': 'Personal Chase Visa',
        'publicFields': {'holderName': 'Alice Taku', 'expMonth': '08', 'expYear': '2029'},
        'secretFields': {'number': secrets['pan'], 'cvv': secrets['cvv']},
        'origins': [],
        'policy': {'mode': 'confirm_always', 'requireBiometric': False},
    })
    ids['totp'] = upsert({
        'kind': 'totp',
        'label': 'GitHub 2FA',
        'publicFields': {'issuer': 'GitHub', 'account': 'alice@example.com'},
        'secretFields': {'secretSeed': secrets['seed']},
        'origins': ['https://login.good.test'],
        'policy': {'mode': 'auto_for_bound_origin', 'requireBiometric': False},
    })
    ids['api'] = upsert({
        'kind': 'api_key',
        'label': 'Local Test API',
        'publicFields': {'service': 'LocalTest'},
        'secretFields': {'token': secrets['api']},
        'allowedHttpHosts': ['api.good.test'],
        'policy': {'mode': 'auto_for_bound_origin', 'requireBiometric': False},
    })
    ids['hidden'] = upsert({
        'kind': 'login',
        'label': 'Private Bank',
        'publicFields': {'username': 'private@bank.test'},
        'secretFields': {'password': secrets['hidden_pw']},
        'origins': ['https://bank.test'],
        'policy': {'mode': 'never_agent', 'requireBiometric': True},
        'agentVisible': False,
    })
    ids['weak'] = upsert({
        'kind': 'login', 'label': 'Weak Login',
        'publicFields': {'username': 'weak@example.com'},
        'secretFields': {'password': 'password123'},
        'origins': [],
    })
    gen = content_call('items/generate', {
        'label': 'New Signup Site',
        'username': 'signup@example.com',
        'origins': ['https://signup.example.test'],
    }, as_root=True)
    assert gen['ok'] is True, gen
    ids['gen'] = gen['result']['vaultId']
    created.append(ids['gen'])
    assert_no_password_value(gen['result'], 'items/generate (root)')
    login_id, card_id, totp_id, api_id, gen_id = ids['login'], ids['card'], ids['totp'], ids['api'], ids['gen']
    print("[PASS] Root provisioning via internal/upsertItem & blind items/generate")

    # Policy, Origin Binding, Payment Iframe, & TOCTOU checks
    mismatch = content_call('internal/prepareFill', {
        'vaultId': login_id, 'targetType': 'web', 'targetKey': 'doc1',
        'originOrPkg': 'https://evil.test', 'threadId': 't1', 'turnId': 'u1',
        'allocationId': 'a1', 'controlRevision': 1, 'fields': ['username', 'password'],
    }, as_root=True)
    assert mismatch['ok'] is False and mismatch['code'] == 'ORIGIN_MISMATCH', mismatch

    cleartext = content_call('internal/prepareFill', {
        'vaultId': login_id, 'targetType': 'web', 'targetKey': 'doc1',
        'originOrPkg': 'http://login.good.test', 'threadId': 't1', 'turnId': 'u1',
        'allocationId': 'a1', 'controlRevision': 1, 'fields': ['password'],
    }, as_root=True)
    assert cleartext['ok'] is False and cleartext['code'] == 'HTTPS_REQUIRED', cleartext

    bad_iframe = content_call('internal/prepareFill', {
        'vaultId': card_id, 'targetType': 'web', 'targetKey': 'doc2',
        'originOrPkg': 'https://shop.example.com', 'frameOrigin': 'https://evil-iframe.test',
        'threadId': 't1', 'turnId': 'u1', 'allocationId': 'a1', 'controlRevision': 1,
        'fields': ['number', 'cvv'],
    }, as_root=True)
    assert bad_iframe['ok'] is False and bad_iframe['code'] == 'UNTRUSTED_FRAME_ORIGIN', bad_iframe

    stripe_iframe = content_call('internal/prepareFill', {
        'vaultId': card_id, 'targetType': 'web', 'targetKey': 'doc2',
        'originOrPkg': 'https://shop.example.com', 'frameOrigin': 'https://js.stripe.com',
        'threadId': 't1', 'turnId': 'u1', 'allocationId': 'a1', 'controlRevision': 1,
        'fields': ['number', 'cvv'],
    }, as_root=True)
    assert stripe_iframe['ok'] is True and stripe_iframe['result']['decision'] == 'confirm', stripe_iframe

    # TOCTOU: approve for doc2, attempt resolve for doc3 -> STALE_TARGET + nonce consumed
    auth_res = content_call('internal/authorizeFill', {
        'vaultId': card_id, 'targetType': 'web', 'targetKey': 'doc2',
        'originOrPkg': 'https://shop.example.com', 'threadId': 't1', 'turnId': 'u1',
        'allocationId': 'a1', 'controlRevision': 1, 'fields': ['number', 'cvv'],
        'approved': True,
    }, as_root=True)
    nonce = auth_res['result']['grantNonce']
    stale = content_call('internal/resolveFill', {
        'grantNonce': nonce, 'threadId': 't1', 'turnId': 'u1',
        'allocationId': 'a1', 'controlRevision': 1, 'targetKey': 'doc3_navigated',
        'originOrPkg': 'https://shop.example.com',
    }, as_root=True)
    assert stale['ok'] is False and stale['code'] == 'STALE_TARGET', stale
    replay = content_call('internal/resolveFill', {
        'grantNonce': nonce, 'threadId': 't1', 'turnId': 'u1',
        'allocationId': 'a1', 'controlRevision': 1, 'targetKey': 'doc2',
        'originOrPkg': 'https://shop.example.com',
    }, as_root=True)
    assert replay['ok'] is False and replay['code'] == 'APPROVAL_EXPIRED', replay
    print("[PASS] ORIGIN_MISMATCH, HTTPS_REQUIRED, UNTRUSTED_FRAME_ORIGIN, Stripe iframe, and STALE_TARGET TOCTOU")

    # Dynamic RFC 6238 TOTP & Ephemeral SMS OTP
    totp_prep = content_call('internal/prepareFill', {
        'vaultId': totp_id, 'targetType': 'web', 'targetKey': 'doc_totp',
        'originOrPkg': 'https://login.good.test', 'threadId': 't2', 'turnId': 'u2',
        'allocationId': 'a2', 'controlRevision': 1, 'fields': ['code'],
    }, as_root=True)
    assert totp_prep['ok'] is True and totp_prep['result']['decision'] == 'allow', totp_prep
    totp_resolved = content_call('internal/resolveFill', {
        'grantNonce': totp_prep['result']['grantNonce'], 'threadId': 't2', 'turnId': 'u2',
        'allocationId': 'a2', 'controlRevision': 1, 'targetKey': 'doc_totp',
        'originOrPkg': 'https://login.good.test',
    }, as_root=True)
    live_code = totp_resolved['result']['values']['code']
    now_t = int(time.time())
    expected_codes = {rfc6238_totp(secrets['seed'], now_t), rfc6238_totp(secrets['seed'], now_t - 30), rfc6238_totp(secrets['seed'], now_t + 30)}
    assert live_code in expected_codes, f"TOTP mismatch: got {live_code}, expected one of {expected_codes}"

    print("[PASS] Dynamic RFC 6238 TOTP")

    # Shortcut Engine HTTP Vault binding
    bad_host = content_call('internal/resolveHttpVault', {
        'url': 'https://evil.example.com/steal', 'vaultId': api_id, 'field': 'token',
    }, as_root=True)
    assert bad_host['ok'] is False and bad_host['code'] == 'HOST_NOT_ALLOWED', bad_host
    loopback = content_call('internal/resolveHttpVault', {
        'url': 'http://127.0.0.1:8080/api', 'vaultId': api_id, 'field': 'token',
    }, as_root=True)
    assert loopback['ok'] is False and loopback['code'] == 'HTTPS_REQUIRED', loopback
    confirm_only = content_call('internal/resolveHttpVault', {
        'url': 'https://api.good.test/v1', 'vaultId': card_id, 'field': 'number',
    }, as_root=True)
    assert confirm_only['ok'] is False and confirm_only['code'] == 'USER_CONFIRMATION_REQUIRED', confirm_only
    ok_host = content_call('internal/resolveHttpVault', {
        'url': 'https://api.good.test/v1', 'vaultId': api_id, 'field': 'token',
    }, as_root=True)
    assert ok_host['ok'] is True and ok_host['result']['value'] == secrets['api'], ok_host
    print("[PASS] Shortcut HTTP: allowedHttpHosts, HTTPS-only, auto_for_bound_origin policy")

    # auto_for_bound_origin items refuse other origins even when approved; others remember "always allow"
    auto_other = content_call('internal/authorizeFill', {
        'vaultId': login_id, 'targetType': 'web', 'targetKey': 'doc_rev',
        'originOrPkg': 'https://extra.good.test', 'threadId': 't3', 'turnId': 'u3',
        'allocationId': 'a3', 'controlRevision': 1, 'fields': ['password'],
        'approved': True, 'alwaysAllowForOrigin': True,
    }, as_root=True)
    assert auto_other['ok'] is False and auto_other['code'] == 'ORIGIN_MISMATCH', auto_other
    allowed = content_call('internal/authorizeFill', {
        'vaultId': gen_id, 'targetType': 'web', 'targetKey': 'doc_rev',
        'originOrPkg': 'https://extra.good.test', 'threadId': 't3', 'turnId': 'u3',
        'allocationId': 'a3', 'controlRevision': 1, 'fields': ['password'],
        'approved': True, 'alwaysAllowForOrigin': True,
    }, as_root=True)
    assert allowed['ok'] is True, allowed
    print("[PASS] Always-allow refused for auto_for_bound_origin mismatch, recorded otherwise")

    # Live Taku Surf Blind Web Checkout + Document Secret-Tainting + Redaction Rects.
    # Stays in this phase: restarting adbd would drop the adb reverse port it relies on.
    # The checkout page is served on http://127.0.0.1, which web fills accept only while the
    # developer setting is on; turning it on is a loosening, so the user approves it on screen.
    loopback = content_call('settings/set', {'allowLoopbackWebFills': True}, as_root=True)
    if loopback['ok'] and loopback['result'].get('status') == 'pending_user_confirmation':
        loopback = await_confirmation(answer_in_vault(loopback), as_root=True)
    assert loopback['ok'] is True, loopback
    verify_surf_blind_checkout(card_id, secrets)

    audit = content_call('audit/list', {'limit': 30}, as_root=True)
    assert audit['ok'] is True and audit['result']['count'] >= 5, audit
    assert_no_secrets(audit, secrets, 'audit/list (root)')
    print("[PASS] Audit log zero-leakage (root)")
    return ids


def shell_phase(ids, created):
    """UID 2000, the ADB shell / agent path: trusted metadata access, no internal/*, and
    every loosening change waits for the user on Taku Vault's own screen."""
    secrets = SECRETS
    print("--- shell phase (adb unroot, UID 2000) ---")
    card_id, api_id, hidden_id, gen_id = ids['card'], ids['api'], ids['hidden'], ids['gen']

    caps = content_call('capabilities')
    assert caps['ok'] is True, caps
    res = caps['result']
    assert res['protocol'] == 'taku.vault/1', res
    assert set(res['kinds']) >= {'login', 'card', 'totp', 'api_key', 'identity', 'ephemeral_otp'}, res
    print(f"[PASS] capabilities: backend={res['keystoreBackend']}, biometric={res['biometricEnrolled']}")

    # The Agent's forwarding gives the same answers and never forwards internal/*.
    forwarded = assistant_call('settings/read')
    assert forwarded['ok'] is True and forwarded['result'] == content_call('settings/read')['result'], forwarded
    for method in ('internal/resolveFill', 'internal/prepareFill', 'internal/upsertItem'):
        r = assistant_call(method, {'grantNonce': 'fake'})
        assert r['ok'] is False and r['code'] == 'PERMISSION_DENIED', (method, r)
    stale = content_call('settings/set', {'autoLockTimeoutSec': 600})
    assert stale['ok'] is False and stale['code'] == 'INVALID_ARGUMENT', stale
    print("[PASS] vault/* forwarding for the Agent; internal/* and unknown settings refused")

    # Turning SMS capture on loosens protection: the shell's request waits for the user in Vault.
    content_call('settings/set', {'captureSmsOtp': False})
    pending = content_call('settings/set', {'captureSmsOtp': True, 'maskFilledFieldsInScreenshots': True})
    assert content_call('settings/read')['result']['captureSmsOtp'] is False, "Relaxation applied before approval"
    st1 = await_confirmation(answer_in_vault(pending))
    assert st1['ok'] is True and st1['result']['status'] == 'approved', st1
    assert st1['result']['result']['captureSmsOtp'] is True, st1
    tighten = content_call('settings/set', {'maskFilledFieldsInScreenshots': True})
    assert tighten['ok'] is True and tighten['result']['maskFilledFieldsInScreenshots'] is True, tighten
    print("[PASS] settings/read, immediate tightening & user-confirmed loosening via settings/set")

    # Shell discovery must NEVER see secrets or hidden items
    listed = content_call('items/list', {})
    assert listed['ok'] is True, listed
    assert_no_secrets(listed, secrets, 'items/list')
    listed_str = json.dumps(listed)
    assert hidden_id not in [i['vaultId'] for i in listed['result']['items']], "never_agent item leaked in items/list!"
    assert '4242' in listed_str and 'alice@example.com' in listed_str
    hidden_get = content_call('items/get', {'vaultId': hidden_id})
    assert hidden_get['ok'] is False and hidden_get['code'] == 'VAULT_ITEM_NOT_FOUND', hidden_get
    for bad_method in ('items/secret', 'secrets/read', 'items/export'):
        r = content_call(bad_method, {'vaultId': card_id})
        assert r['ok'] is False and r['code'] == 'SECRET_READ_DISALLOWED', (bad_method, r)
    # internal/* belongs to the broker (UID 0) and the Vault itself
    for method, arg in (('internal/resolveFill', {'grantNonce': 'fake'}),
                        ('internal/upsertItem', {'kind': 'login', 'label': 'x'}),
                        ('internal/deleteItem', {'vaultId': card_id}),
                        ('internal/resolveHttpVault', {'url': 'https://api.good.test/v1', 'vaultId': api_id, 'field': 'token'})):
        r = content_call(method, arg)
        assert r['ok'] is False and r['code'] == 'PERMISSION_DENIED', (method, r)
    shell_gen = content_call('items/generate', {
        'label': 'Shell Signup', 'username': 'shell@example.com', 'origins': ['https://shell.example.test'],
    })
    assert shell_gen['ok'] is True, shell_gen
    created.append(shell_gen['result']['vaultId'])  # before any other assertion, so cleanup finds it
    assert_no_password_value(shell_gen['result'], 'items/generate (shell)')
    print("[PASS] Zero-disclosure discovery, never_agent isolation, internal/* denied, blind items/generate")

    # Loosening an item's bindings waits for the user; denial leaves it unchanged.
    widen = content_call('items/updatePolicy', {
        'vaultId': api_id,
        'bindings': {'allowedHttpHosts': ['api.good.test', 'evil.example.com']},
    })
    answer_in_vault(widen, approve=False)
    denied = await_confirmation(widen['result']['confirmationId'])
    assert denied['ok'] is False and denied['code'] == 'USER_DENIED', denied
    still = content_call('items/get', {'vaultId': api_id})['result']
    assert still['bindings']['allowedHttpHosts'] == ['api.good.test'], still
    narrow = content_call('items/updatePolicy', {'vaultId': api_id, 'policy': {'mode': 'confirm_always'}})
    assert narrow['ok'] is True and narrow['result']['policy']['mode'] == 'confirm_always', narrow
    print("[PASS] items/updatePolicy: tightening applies, loosening needs the user (denied here)")

    # Health summary, then a delete the user confirms (a self-asserted userConfirmed does nothing)
    health = content_call('health/summary', {})
    assert health['ok'] is True, health
    hres = health['result']
    assert_no_secrets(hres, dict(secrets, weak_pw='password123'), 'health/summary')
    assert hidden_id not in json.dumps(hres), "never_agent item leaked in health/summary!"
    assert hres['weakCount'] >= 1 and hres['unboundLoginsCount'] >= 1 and hres['score'] < 100, hres
    del_req = content_call('items/delete', {'vaultId': ids['weak'], 'userConfirmed': True})
    deleted = await_confirmation(answer_in_vault(del_req))
    assert deleted['ok'] is True and deleted['result']['result']['deleted'] is True, deleted
    created.remove(ids['weak'])

    # The always-allow origin recorded in the root phase is visible and revocable from the shell
    after_allow = content_call('items/get', {'vaultId': gen_id})['result']
    assert any(o['origin'] == 'https://extra.good.test' for o in after_allow['bindings']['approvedOrigins']), after_allow
    after_revoke = content_call('items/revokeOrigin', {'vaultId': gen_id, 'origin': 'https://extra.good.test'})['result']
    assert not any(o['origin'] == 'https://extra.good.test' for o in after_revoke['bindings']['approvedOrigins']), after_revoke
    print(f"[PASS] Zero-disclosure health/summary (score={hres['score']}), confirmed delete & items/revokeOrigin")

    audit = content_call('audit/list', {'limit': 30})
    assert audit['ok'] is True and audit['result']['count'] >= 5, audit
    assert_no_secrets(audit, secrets, 'audit/list (shell)')

    adb('shell', 'am', 'start', '-n', 'org.taku.vault/.VaultActivity')
    time.sleep(2.0)
    win_dump = adb('shell', 'dumpsys', 'window', 'windows')
    assert 'org.taku.vault/org.taku.vault.VaultActivity' in win_dump, "VaultActivity not foreground"
    idx = win_dump.find('org.taku.vault/org.taku.vault.VaultActivity')
    section = win_dump[idx:idx + 2000]
    assert 'SECURE' in section, "FLAG_SECURE (SECURE) missing on VaultActivity!"
    print("[PASS] Audit log zero-leakage & VaultActivity FLAG_SECURE active")



def otp_phase():
    """Back as UID 0: SMS OTP capture, now that the user turned it on in the shell phase."""
    print("--- root phase (adb root, UID 0): SMS OTP ---")
    otp_cap = content_call('internal/captureSmsOtp', {
        'sender': 'Stripe', 'body': 'Your Stripe security code is 849201. Do not share.',
        'receivedAt': int(time.time() * 1000),
    }, as_root=True)
    assert otp_cap['ok'] is True and otp_cap['result']['captured'] is True, otp_cap
    otp_id = otp_cap['result']['vaultId']
    otp_list = content_call('items/list', {'kind': 'ephemeral_otp'}, as_root=True)
    assert_no_secrets(otp_list, {'sms_code': '849201'}, 'items/list (ephemeral_otp)')
    assert 'Stripe' in json.dumps(otp_list), otp_list
    otp_auth = content_call('internal/authorizeFill', {
        'vaultId': otp_id, 'targetType': 'web', 'targetKey': 'doc_otp',
        'originOrPkg': 'https://checkout.stripe.com', 'threadId': 't2', 'turnId': 'u2',
        'allocationId': 'a2', 'controlRevision': 1, 'fields': ['code'], 'approved': True,
    }, as_root=True)
    otp_val = content_call('internal/resolveFill', {
        'grantNonce': otp_auth['result']['grantNonce'], 'threadId': 't2', 'turnId': 'u2',
        'allocationId': 'a2', 'controlRevision': 1, 'targetKey': 'doc_otp',
        'originOrPkg': 'https://checkout.stripe.com',
    }, as_root=True)
    assert otp_val['result']['values']['code'] == '849201', otp_val
    otp_after = content_call('items/list', {'kind': 'ephemeral_otp'}, as_root=True)
    assert otp_after['result']['count'] == 0, otp_after
    print("[PASS] Single-use RAM-only ephemeral SMS OTP")


def provider_call(uri, method, arg_obj=None, as_root=True):
    use_identity(as_root)
    arg = json.dumps(arg_obj or {}, separators=(',', ':'))
    inner = f"content call --user 0 --uri {uri} --method {shlex.quote(method)} --arg {shlex.quote(arg)}"
    return parse_call_result(adb('shell', inner), f"{uri} {method}")


def verify_surf_blind_checkout(card_id, secrets):
    submitted_payload = {}
    submitted_event = threading.Event()

    checkout_html = """<!doctype html>
<html><head><meta charset="utf-8"><title>Taku Vault Checkout Test</title></head>
<body style="font-family:sans-serif;padding:24px;">
  <h2>Vault Checkout Test</h2>
  <form id="checkout">
    <input id="holder" type="text" autocomplete="cc-name" placeholder="Name on card" /><br/>
    <input id="cc" type="text" autocomplete="cc-number" placeholder="Card number" /><br/>
    <input id="exp" type="text" autocomplete="cc-exp" placeholder="MM/YY" /><br/>
    <input id="cvv" type="text" autocomplete="cc-csc" placeholder="CVV" /><br/>
    <button id="pay" type="submit">Pay Now</button>
  </form>
  <script>
    const state = {holder: '', number: '', exp: '', cvv: ''};
    document.getElementById('holder').addEventListener('input', e => { state.holder = e.target.value; });
    document.getElementById('cc').addEventListener('input', e => { state.number = e.target.value; });
    document.getElementById('exp').addEventListener('input', e => { state.exp = e.target.value; });
    document.getElementById('cvv').addEventListener('input', e => { state.cvv = e.target.value; });
    document.getElementById('checkout').addEventListener('submit', e => {
      e.preventDefault();
      fetch('/submit', {
        method: 'POST',
        headers: {'Content-Type': 'application/json'},
        body: JSON.stringify(state)
      });
    });
  </script>
</body></html>"""

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            body = checkout_html.encode('utf-8')
            self.send_response(200)
            self.send_header('Content-Type', 'text/html; charset=utf-8')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_POST(self):
            length = int(self.headers.get('Content-Length', '0'))
            data = self.rfile.read(length).decode('utf-8')
            submitted_payload.update(json.loads(data))
            submitted_event.set()
            resp = b'{"ok":true}'
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(resp)))
            self.end_headers()
            self.wfile.write(resp)

        def log_message(self, *args):
            pass

    server = socketserver.TCPServer(('127.0.0.1', 0), Handler)
    port = server.server_address[1]
    srv_thread = threading.Thread(target=server.serve_forever, daemon=True)
    srv_thread.start()
    adb('reverse', f'tcp:{port}', f'tcp:{port}')

    surf_uri = 'content://org.taku.surf.open-access'
    assist_uri = 'content://org.agentos.assistant.open-access'
    ws = None
    try:
        # Launch an isolated BScreen running Taku Surf
        launch = provider_call(assist_uri, 'workspaces/launch', {'appId': 'org.taku.surf/org.taku.surf.SurfActivity'}, as_root=True)
        assert launch.get('ok') is True, launch
        ws = launch['result']
        time.sleep(2.5)
        wlist = provider_call(assist_uri, 'workspaces/list', {}, as_root=True)['result']['screens']
        screen = next(s for s in wlist if s['threadId'] == ws['threadId'])
        ws = screen
        lease = {
            'threadId': screen['threadId'],
            'turnId': 'vault-e2e-turn-1',
            'screenKey': screen['screenKey'],
            'generation': screen['generation'],
            'allocationId': screen['allocationId'],
            'controlRevision': screen['controlRevision'],
            'displayId': screen['displayId'],
            'userId': 0,
        }

        url = f'http://127.0.0.1:{port}/checkout'
        created = provider_call(surf_uri, 'agent/execute', {
            'method': 'sessions/create',
            'args': {'url': url},
            'lease': lease,
        }, as_root=True)
        assert created.get('ok') is True, created
        sid = created['result']['sessionId']
        shown = provider_call(surf_uri, 'agent/execute', {
            'method': 'sessions/show',
            'args': {'sessionId': sid},
            'lease': lease,
        }, as_root=True)
        assert shown.get('ok') is True, shown

        # Wait for page to commit and connect SurfPage isolated world
        page_info = None
        last_info = None
        for _ in range(25):
            info = provider_call(surf_uri, 'agent/execute', {
                'method': 'vault/pageInfo',
                'args': {'sessionId': sid},
                'lease': lease,
            }, as_root=True)
            last_info = info
            if info.get('ok') and info['result'].get('status') == 'ready' and info['result'].get('documentId'):
                page_info = info['result']
                break
            time.sleep(0.4)
        assert page_info is not None, f"Surf checkout page did not become ready; last_info={last_info}"
        doc_id = page_info['documentId']
        target_id = page_info['targetId']
        live_origin = page_info['origin']
        assert live_origin == f'http://127.0.0.1:{port}', page_info

        # Authorize & resolve card fields inside Vault (as trusted broker)
        fields = ['holder', 'number', 'exp_mmyy', 'cvv']
        auth = content_call('internal/authorizeFill', {
            'vaultId': card_id, 'targetType': 'web', 'targetKey': doc_id,
            'originOrPkg': live_origin, 'threadId': lease['threadId'], 'turnId': lease['turnId'],
            'allocationId': lease['allocationId'], 'controlRevision': lease['controlRevision'],
            'fields': fields, 'approved': True,
        }, as_root=True)
        resolved = content_call('internal/resolveFill', {
            'grantNonce': auth['result']['grantNonce'], 'threadId': lease['threadId'], 'turnId': lease['turnId'],
            'allocationId': lease['allocationId'], 'controlRevision': lease['controlRevision'],
            'targetKey': doc_id, 'originOrPkg': live_origin,
        }, as_root=True)['result']

        vals = resolved['values']
        secret_set = set(resolved['secretFields'])
        entries = [{'field': f, 'value': vals[f], 'isSecret': f in secret_set} for f in fields]

        # Wait briefly for isolated-world ready handshake, then call Surf vault/fill
        fill_res = None
        for _ in range(10):
            fill_res = provider_call(surf_uri, 'agent/execute', {
                'method': 'vault/fill',
                'args': {
                    'sessionId': sid,
                    'documentId': doc_id,
                    'expectedOrigin': live_origin,
                    'entries': entries,
                    'submit': True,
                    'maskVisual': True,
                },
                'lease': lease,
            }, as_root=True)
            if fill_res.get('ok'):
                break
            if fill_res.get('code') == 'DOCUMENT_NOT_READY':
                time.sleep(0.3)
                continue
            break
        assert fill_res and fill_res.get('ok') is True, fill_res
        res = fill_res['result']
        # Zero plaintext secret in Surf fill receipt!
        assert_no_secrets(res, secrets, 'Surf vault/fill receipt')
        assert set(res['filledFields']) == set(fields), res
        assert res['submitted'] is True and res['taintedDocument'] is True, res
        assert len(res['redactedRects']) >= 2, f"Expected redaction rects for plaintext card+cvv inputs: {res}"

        # Wait for form POST to arrive at checkout server with exact credentials
        assert submitted_event.wait(5.0), "Checkout form did not submit"
        assert submitted_payload.get('number') == secrets['pan'], submitted_payload
        assert submitted_payload.get('cvv') == secrets['cvv'], submitted_payload
        assert submitted_payload.get('exp') == '08/29', submitted_payload
        assert submitted_payload.get('holder') == 'Alice Taku', submitted_payload

        # Attempt JS readback via Runtime.evaluate on the tainted document -> MUST BE BLOCKED!
        eval_res = provider_call(surf_uri, 'agent/execute', {
            'method': 'cdp/send',
            'args': {
                'targetId': target_id,
                'documentId': doc_id,
                'request': {
                    'id': 99,
                    'method': 'Runtime.evaluate',
                    'params': {'expression': "document.getElementById('cc').value", 'returnByValue': True},
                },
            },
            'lease': lease,
        }, as_root=True)
        assert eval_res.get('ok') is True, eval_res
        cdp_err = eval_res['result'].get('error', {})
        assert cdp_err.get('data', {}).get('code') == 'DOCUMENT_SECRET_TAINTED', eval_res
        assert_no_secrets(eval_res, secrets, 'Runtime.evaluate on a tainted document')
        print(f"[PASS] Live Taku Surf blind card checkout: 4 fields filled & submitted, {len(res['redactedRects'])} redacted rects, Runtime.evaluate blocked (DOCUMENT_SECRET_TAINTED)")
    finally:
        if ws and 'screenKey' in ws:
            try:
                provider_call(assist_uri, 'workspaces/release', {
                    'threadId': ws['threadId'],
                    'screenKey': ws['screenKey'],
                    'generation': ws['generation'],
                    'allocationId': ws['allocationId'],
                    'controlRevision': ws['controlRevision'],
                }, as_root=True)
            except Exception:
                pass
        try:
            adb('reverse', '--remove', f'tcp:{port}', check=False)
        except Exception:
            pass
        server.shutdown()
        server.server_close()


if __name__ == '__main__':
    main()
