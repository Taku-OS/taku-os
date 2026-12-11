#!/usr/bin/env python3
"""Isolated emulator end-to-end verification for Taku Agent Vault."""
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


def content_call(method, arg_obj=None, as_root=False):
    arg = json.dumps(arg_obj or {}, separators=(',', ':'))
    inner = f"content call --user 0 --uri {VAULT_URI} --method {shlex.quote(method)} --arg {shlex.quote(arg)}"
    uid = '0' if as_root else '2000'
    out = adb('shell', f"su {uid} sh -c {shlex.quote(inner)}")
    prefix = 'Result: Bundle[{result='
    idx = out.find(prefix)
    if idx < 0:
        raise RuntimeError(f"Unexpected content call output for {method}: {out}")
    raw = out[idx + len(prefix):]
    if raw.endswith('}]'):
        raw = raw[:-2]
    return json.loads(raw)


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


def await_confirmation(confirmation_id, as_root=False):
    return content_call('confirmations/await', {'confirmationId': confirmation_id, 'waitMs': 8000}, as_root=as_root)


def rfc6238_totp(secret_b32, t=None, digits=6, period=30):
    if t is None:
        t = int(time.time())
    key = base64.b32decode(secret_b32.upper().replace(' ', '') + '=' * ((8 - len(secret_b32) % 8) % 8))
    counter = struct.pack('>Q', t // period)
    h = hmac.new(key, counter, hashlib.sha1).digest()
    offset = h[-1] & 0x0F
    code = (struct.unpack('>I', h[offset:offset + 4])[0] & 0x7FFFFFFF) % (10 ** digits)
    return str(code).zfill(digits)


def main():
    print(f"=== Verifying Taku Agent Vault on {SERIAL} ===")

    # 1. Capabilities & settings parity
    caps = content_call('capabilities')
    assert caps['ok'] is True, caps
    res = caps['result']
    assert res['protocol'] == 'taku.vault/1', res
    assert set(res['kinds']) >= {'login', 'card', 'totp', 'api_key', 'identity', 'ephemeral_otp'}, res
    print(f"[PASS] capabilities: backend={res['keystoreBackend']}, biometric={res['biometricEnrolled']}")

    st0 = content_call('settings/read')['result']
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

    # 2. Provision items as device owner (root) & test Zero-Disclosure invariants
    secrets = {
        'pw': 'Sup3r$ecretPass!99',
        'pan': '4111111111114242',
        'cvv': '739',
        'seed': 'JBSWY3DPEHPK3PXP',
        'api': 'sk-live-secret-token-98765',
        'hidden_pw': 'NeverVisibleSecret42',
    }
    login_id = content_call('internal/upsertItem', {
        'kind': 'login',
        'label': 'GitHub Test',
        'publicFields': {'username': 'alice@example.com'},
        'secretFields': {'password': secrets['pw']},
        'origins': ['https://login.good.test'],
        'policy': {'mode': 'auto_for_bound_origin', 'requireBiometric': False},
    }, as_root=True)['result']['vaultId']

    card_id = content_call('internal/upsertItem', {
        'kind': 'card',
        'label': 'Personal Chase Visa',
        'publicFields': {'holderName': 'Alice Taku', 'expMonth': '08', 'expYear': '2029'},
        'secretFields': {'number': secrets['pan'], 'cvv': secrets['cvv']},
        'origins': [],
        'policy': {'mode': 'confirm_always', 'requireBiometric': False},
    }, as_root=True)['result']['vaultId']

    totp_id = content_call('internal/upsertItem', {
        'kind': 'totp',
        'label': 'GitHub 2FA',
        'publicFields': {'issuer': 'GitHub', 'account': 'alice@example.com'},
        'secretFields': {'secretSeed': secrets['seed']},
        'origins': ['https://login.good.test'],
        'policy': {'mode': 'auto_for_bound_origin', 'requireBiometric': False},
    }, as_root=True)['result']['vaultId']

    api_id = content_call('internal/upsertItem', {
        'kind': 'api_key',
        'label': 'Local Test API',
        'publicFields': {'service': 'LocalTest'},
        'secretFields': {'token': secrets['api']},
        'allowedHttpHosts': ['api.good.test'],
        'policy': {'mode': 'auto_for_bound_origin', 'requireBiometric': False},
    }, as_root=True)['result']['vaultId']

    hidden_id = content_call('internal/upsertItem', {
        'kind': 'login',
        'label': 'Private Bank',
        'publicFields': {'username': 'private@bank.test'},
        'secretFields': {'password': secrets['hidden_pw']},
        'origins': ['https://bank.test'],
        'policy': {'mode': 'never_agent', 'requireBiometric': True},
        'agentVisible': False,
    }, as_root=True)['result']['vaultId']

    # Shell discovery must NEVER see secrets or hidden items
    listed = content_call('items/list', {})
    assert listed['ok'] is True, listed
    listed_str = json.dumps(listed)
    for k, s in secrets.items():
        assert s not in listed_str, f"SECRET LEAKED ({k}) in items/list!"
    assert hidden_id not in listed_str, "never_agent item leaked in items/list!"
    assert '4242' in listed_str and 'alice@example.com' in listed_str

    hidden_get = content_call('items/get', {'vaultId': hidden_id})
    assert hidden_get['ok'] is False and hidden_get['code'] == 'VAULT_ITEM_NOT_FOUND', hidden_get

    # Disallowed plaintext reads
    for bad_method in ('items/secret', 'secrets/read', 'items/export'):
        r = content_call(bad_method, {'vaultId': card_id})
        assert r['ok'] is False and r['code'] == 'SECRET_READ_DISALLOWED', (bad_method, r)

    # Shell calling internal/resolveFill must be denied
    r_shell_internal = content_call('internal/resolveFill', {'grantNonce': 'fake'}, as_root=False)
    assert r_shell_internal['ok'] is False and r_shell_internal['code'] == 'PERMISSION_DENIED', r_shell_internal

    # Blind password generation
    gen = content_call('items/generate', {
        'label': 'New Signup Site',
        'username': 'signup@example.com',
        'origins': ['https://signup.example.test'],
    })
    assert gen['ok'] is True, gen
    assert 'password' not in gen['result'].get('publicFields', {}), gen
    assert 'password' not in gen['result'], gen
    gen_id = gen['result']['vaultId']
    print("[PASS] Zero-disclosure negative checks + never_agent isolation + blind items/generate")

    # 3. Policy, Origin Binding, Payment Iframe, & TOCTOU checks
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

    # 4. Dynamic RFC 6238 TOTP & Ephemeral SMS OTP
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

    otp_cap = content_call('internal/captureSmsOtp', {
        'sender': 'Stripe', 'body': 'Your Stripe security code is 849201. Do not share.',
        'receivedAt': int(time.time() * 1000),
    }, as_root=True)
    assert otp_cap['ok'] is True and otp_cap['result']['captured'] is True, otp_cap
    otp_id = otp_cap['result']['vaultId']
    otp_list = content_call('items/list', {'kind': 'ephemeral_otp'})
    assert '849201' not in json.dumps(otp_list) and 'Stripe' in json.dumps(otp_list), otp_list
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
    # Single-use: listing again must show 0 ephemeral OTPs
    otp_after = content_call('items/list', {'kind': 'ephemeral_otp'})
    assert otp_after['result']['count'] == 0, otp_after
    print("[PASS] Dynamic RFC 6238 TOTP & single-use RAM-only ephemeral SMS OTP")

    # 5. Shortcut Engine v2 HTTP Vault binding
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

    # 5a. Loosening an item's bindings waits for the user; denial leaves it unchanged.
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

    # 5b. Vault Health Summary (zero-disclosure weak/reused/expiring checks) & origin revoke
    weak_id = content_call('internal/upsertItem', {
        'kind': 'login', 'label': 'Weak Login',
        'publicFields': {'username': 'weak@example.com'},
        'secretFields': {'password': 'password123'},
        'origins': [],
    }, as_root=True)['result']['vaultId']
    health = content_call('health/summary', {})
    assert health['ok'] is True, health
    hres = health['result']
    assert 'password123' not in json.dumps(hres) and secrets['pw'] not in json.dumps(hres), "Secret leaked in health/summary!"
    assert hidden_id not in json.dumps(hres), "never_agent item leaked in health/summary!"
    assert hres['weakCount'] >= 1 and hres['unboundLoginsCount'] >= 1 and hres['score'] < 100, hres
    # A self-asserted userConfirmed no longer deletes: the user confirms in Vault.
    del_req = content_call('items/delete', {'vaultId': weak_id, 'userConfirmed': True})
    deleted = await_confirmation(answer_in_vault(del_req))
    assert deleted['ok'] is True and deleted['result']['result']['deleted'] is True, deleted
    # Test alwaysAllow + revokeOrigin
    # auto_for_bound_origin items refuse other origins even when approved
    auto_other = content_call('internal/authorizeFill', {
        'vaultId': login_id, 'targetType': 'web', 'targetKey': 'doc_rev',
        'originOrPkg': 'https://extra.good.test', 'threadId': 't3', 'turnId': 'u3',
        'allocationId': 'a3', 'controlRevision': 1, 'fields': ['password'],
        'approved': True, 'alwaysAllowForOrigin': True,
    }, as_root=True)
    assert auto_other['ok'] is False and auto_other['code'] == 'ORIGIN_MISMATCH', auto_other
    content_call('internal/authorizeFill', {
        'vaultId': gen_id, 'targetType': 'web', 'targetKey': 'doc_rev',
        'originOrPkg': 'https://extra.good.test', 'threadId': 't3', 'turnId': 'u3',
        'allocationId': 'a3', 'controlRevision': 1, 'fields': ['password'],
        'approved': True, 'alwaysAllowForOrigin': True,
    }, as_root=True)
    after_allow = content_call('items/get', {'vaultId': gen_id})['result']
    assert any(o['origin'] == 'https://extra.good.test' for o in after_allow['bindings']['approvedOrigins']), after_allow
    after_revoke = content_call('items/revokeOrigin', {'vaultId': gen_id, 'origin': 'https://extra.good.test'})['result']
    assert not any(o['origin'] == 'https://extra.good.test' for o in after_revoke['bindings']['approvedOrigins']), after_revoke
    print(f"[PASS] Zero-disclosure health/summary (score={hres['score']}) & items/revokeOrigin")

    # 6. Live Taku Surf Blind Web Checkout + Document Secret-Tainting + Redaction Rects
    verify_surf_blind_checkout(card_id, secrets)

    # 7. Audit log & FLAG_SECURE GUI check
    audit = content_call('audit/list', {'limit': 30})
    assert audit['ok'] is True and audit['result']['count'] >= 5, audit
    audit_str = json.dumps(audit)
    for k, s in secrets.items():
        assert s not in audit_str, f"SECRET LEAKED ({k}) in audit log!"

    adb('shell', 'am', 'start', '-n', 'org.taku.vault/.VaultActivity')
    time.sleep(2.0)
    win_dump = adb('shell', 'dumpsys', 'window', 'windows')
    assert 'org.taku.vault/org.taku.vault.VaultActivity' in win_dump, "VaultActivity not foreground"
    idx = win_dump.find('org.taku.vault/org.taku.vault.VaultActivity')
    section = win_dump[idx:idx + 2000]
    assert 'SECURE' in section, "FLAG_SECURE (SECURE) missing on VaultActivity!"
    print("[PASS] Audit log zero-leakage & VaultActivity FLAG_SECURE active")

    # Clean up test items
    for vid in (login_id, card_id, totp_id, api_id, hidden_id, gen_id):
        content_call('internal/deleteItem', {'vaultId': vid}, as_root=True)
    restore = content_call('settings/set', {'captureSmsOtp': st0['captureSmsOtp']})
    if restore['ok'] and restore['result'].get('status') == 'pending_user_confirmation':
        await_confirmation(answer_in_vault(restore))
    print("=== ALL TAKU AGENT VAULT EMULATOR CHECKS PASSED ===")


def provider_call(uri, method, arg_obj=None, as_root=True):
    arg = json.dumps(arg_obj or {}, separators=(',', ':'))
    inner = f"content call --user 0 --uri {uri} --method {shlex.quote(method)} --arg {shlex.quote(arg)}"
    uid = '0' if as_root else '2000'
    out = adb('shell', f"su {uid} sh -c {shlex.quote(inner)}")
    prefix = 'Result: Bundle[{result='
    idx = out.find(prefix)
    if idx < 0:
        raise RuntimeError(f"Unexpected call output for {uri} {method}: {out}")
    raw = out[idx + len(prefix):]
    if raw.endswith('}]'):
        raw = raw[:-2]
    return json.loads(raw)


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
        res_str = json.dumps(res)
        # Zero plaintext secret in Surf fill receipt!
        assert secrets['pan'] not in res_str and secrets['cvv'] not in res_str, f"Secret leaked in Surf fill response: {res_str}"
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
        assert secrets['pan'] not in json.dumps(eval_res), "PAN leaked via Runtime.evaluate!"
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
