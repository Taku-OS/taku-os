"""Check the delivered button in the actual Activity on a disposable SDK AVD.

Run after emulator.py. Uses two temporary, ordinary-UID test apps, not Taku Chat.
Requires Pillow, the SDK and the pinned AOSP development keys in out/development-signing.
With --through-assistant, require the preinstalled Assistant and compile the real
Kotlin receipt resolver from the Chat app. Neither probe declares the permission.
"""
import argparse
from contextlib import ExitStack
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path
import re
import secrets
import shlex
import subprocess
import tempfile
import time
from zipfile import ZipFile

from PIL import Image

ROOT = Path(__file__).resolve().parents[3]
KEYS = ROOT / 'out/development-signing'
DEV_KEY = ROOT / 'system/web-preview/out/dev.jks'
HOST = 'org.agentos.webpreview'
ASSISTANT = 'org.agentos.assistant'
RESOLVER = ROOT / 'system/agent-app/modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/WebAppLaunch.kt'
PERMISSION = 'org.agentos.permission.AGENT_CLIENT'
MANIFEST = """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{package}">
  <uses-sdk android:minSdkVersion="36" android:targetSdkVersion="36"/>
  {declaration}
  <uses-permission android:name="{permission}"/>
  <queries><package android:name="org.agentos.webpreview"/>{queries}</queries>
  <application android:testOnly="true" android:allowBackup="false" android:label="Web Preview Test">
    <activity android:name=".Main" android:exported="true" android:permission="android.permission.DUMP"/>
  </application>
</manifest>"""
PROBE = """package PACKAGE;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;
import org.json.JSONObject;

public final class Main extends Activity {
    static final String HOST = "org.agentos.webpreview";
    static final String TAG = "LOG_TAG";
    static final String ID = "PROJECT";
    static final String REV = "REVISION";
    static final boolean TRUSTED = IS_TRUSTED;
    static final boolean THROUGH_ASSISTANT = VIA_GATEWAY;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().getDecorView().post(() -> new Thread(() -> {
            try {
                probe();
            } catch (Exception | AssertionError e) {
                Log.e(TAG, "FAIL " + e.getClass().getSimpleName() + " " + e.getMessage());
            }
        }).start());
    }

    private Bundle call(String method, String revision) {
        Bundle args = new Bundle();
        args.putString("revision", revision);
        return getContentResolver().call(Uri.parse("content://" + HOST), method,
                "list".equals(method) ? null : ID, args);
    }

    private void probe() throws Exception {
        PackageManager pm = getPackageManager();
        boolean platform = pm.checkSignatures("android", getPackageName()) == PackageManager.SIGNATURE_MATCH;
        boolean granted = checkSelfPermission("org.agentos.permission.AGENT_CLIENT") == PackageManager.PERMISSION_GRANTED;
        if (Process.myUid() < 10000 || platform != TRUSTED || granted != TRUSTED)
            throw new AssertionError("unexpected UID, signer or permission");
        if (THROUGH_ASSISTANT) {
            var owner = pm.getPermissionInfo("org.agentos.permission.AGENT_CLIENT", 0);
            if (!"org.agentos.assistant".equals(owner.packageName)
                    || owner.getProtection() != android.content.pm.PermissionInfo.PROTECTION_SIGNATURE)
                throw new AssertionError("Assistant must own the signature permission");
        }
        Intent target = new Intent().setClassName(HOST, HOST + ".PreviewActivity")
            .putExtra("project", ID).putExtra("revision", REV);
        if (TRUSTED) {
            Bundle result = call("receipt", REV);
            if (!result.getBoolean("ok")) throw new AssertionError("receipt rejected");
            JSONObject receipt = new JSONObject(result.getString("json"));
            if (!ID.equals(receipt.getString("project")) || !REV.equals(receipt.getString("revision")))
                throw new AssertionError("receipt mismatch");
            if (call("receipt", "0".repeat(64)).getBoolean("ok")) throw new AssertionError("unknown receipt");
            RESOLVE_INTENT
            startActivity(target);
            Log.i(TAG, "trusted-receipt-and-launch");
        } else {
            if (THROUGH_ASSISTANT) {
                try {
                    getContentResolver().call(Uri.parse("content://org.agentos.assistant.open-access"),
                            "webPreview/list", null, new Bundle());
                    throw new AssertionError("Assistant forwarded an ordinary app request");
                } catch (SecurityException expected) {
                    if (!String.valueOf(expected.getMessage()).contains("TRUSTED_CLI_REQUIRED")) throw expected;
                    Log.i(TAG, "ordinary-assistant-list-denied");
                }
            }
            for (String method : new String[]{"list", "receipt"}) {
                try {
                    call(method, REV);
                    throw new AssertionError(method + " did not throw");
                } catch (SecurityException expected) { }
            }
            try {
                startActivity(target);
                throw new AssertionError("direct start allowed");
            } catch (SecurityException expected) { }
            Log.i(TAG, "ordinary-list-receipt-and-launch-denied");
        }
    }
}
"""
RESOLVE_INTENT = """
            var bridge = org.agentos.agent.bridge.WebAppLaunch.INSTANCE;
            if (bridge.resolve(this, ID, "0".repeat(64)) != null)
                throw new AssertionError("bridge accepted unknown revision");
            Intent resolved = bridge.resolve(this, ID, REV);
            if (resolved == null || !target.getComponent().equals(resolved.getComponent())
                    || !ID.equals(resolved.getStringExtra("project")) || !REV.equals(resolved.getStringExtra("revision")))
                throw new AssertionError("bridge did not resolve an explicit versioned intent");
            Log.i(TAG, "trusted-kotlin-resolver-verified");
            target = resolved;"""


def require(ok, reason):
    if not ok:
        raise AssertionError(reason)


def build(folder, package, trusted, tag, project, revision, through_assistant=False):
    folder.mkdir()
    variables = subprocess.check_output(
        ['bash', '-ec', 'source scripts/android-env.sh; printf "%s\\n" "$JDK" "$TOOLS" "$ANDROID_JAR"'],
        text=True, cwd=ROOT).splitlines()
    jdk, tools, android = map(Path, variables)
    use_bridge = trusted and through_assistant
    declaration = (f'<permission android:name="{PERMISSION}" android:protectionLevel="signature"/>'
                   if trusted and not through_assistant else '')
    queries = f'<package android:name="{ASSISTANT}"/>' if through_assistant else ''
    (folder / 'AndroidManifest.xml').write_text(MANIFEST.format(package=package, declaration=declaration,
                                                               permission=PERMISSION, queries=queries))
    (folder / 'Main.java').write_text(PROBE.replace('PACKAGE', package).replace('LOG_TAG', tag)
                                     .replace('PROJECT', project).replace('REVISION', revision)
                                     .replace('IS_TRUSTED', str(trusted).lower())
                                     .replace('VIA_GATEWAY', str(through_assistant).lower())
                                     .replace('RESOLVE_INTENT', RESOLVE_INTENT if use_bridge else ''))

    def run(*words, timeout=60):
        subprocess.run(words, cwd=folder, check=True, timeout=timeout)

    run(tools / 'aapt2', 'link', '-I', android, '--manifest', 'AndroidManifest.xml', '-o', 'base.apk')
    libraries = []
    if use_bridge:
        # Compile the production source directly. All classes and dex files stay in the temporary build.
        stdlib = subprocess.check_output(['bash', '-ec', '''
            source scripts/android-env.sh
            source scripts/compile-jvm.sh
            compile_jvm "$1/classes" "$ANDROID_JAR" "$2" "$1/Main.java" >&2
            printf '%s' "$KOTLIN_LIB/kotlin-stdlib.jar"
        ''', 'build-test-client', folder, RESOLVER], cwd=ROOT, text=True, timeout=90)
        libraries.append(stdlib)
    else:
        run(jdk / 'bin/javac', '--release', '17', '-cp', android, '-d', 'classes', 'Main.java')
    run(jdk / 'bin/jar', '--create', '--file', 'probe.jar', '-C', 'classes', '.')
    run(tools / 'd8', '-JXmx512M', '-JXX:ActiveProcessorCount=2', '--min-api', '36', '--lib', android,
        '--output', '.', 'probe.jar', *libraries, timeout=180)
    with ZipFile(folder / 'base.apk', 'a') as apk:
        apk.write(folder / 'classes.dex', 'classes.dex')
    run(tools / 'zipalign', '4', 'base.apk', 'aligned.apk')
    credentials = (['--key', KEYS / 'platform.pk8', '--cert', KEYS / 'platform.x509.pem'] if trusted else
                   ['--ks', DEV_KEY, '--ks-key-alias', 'dev', '--ks-pass', 'pass:android', '--key-pass', 'pass:android'])
    run(tools / 'apksigner', 'sign', *credentials, '--out', 'test.apk', 'aligned.apk')
    run(tools / 'apksigner', 'verify', 'test.apk')
    return folder / 'test.apk'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--avd', required=True)
    parser.add_argument('--report', required=True, type=Path)
    parser.add_argument('--through-assistant', action='store_true',
                        help='Require the preinstalled Assistant, use the Chat Kotlin resolver and test gateway denial')
    args = parser.parse_args()
    if not re.fullmatch(r'emulator-[0-9]+', args.serial) or not re.fullmatch(r'[A-Za-z0-9._-]+', args.avd):
        parser.error('Use an explicit disposable emulator and AVD')
    report = json.loads(args.report.read_text())
    require(report['kind'] == 'synthetic-android-webview' and report['passed'] is True, 'Need a passing emulator.py report')
    button = report['frames']['button']
    project, revision = button['project'], button['revision']
    require(button['passed'] and re.fullmatch(r'button-[a-f0-9]{12}', project)
            and re.fullmatch(r'[a-f0-9]{64}', revision), 'Invalid button fixture')

    def adb(*words):
        result = subprocess.run(['adb', '-s', args.serial, *words], capture_output=True, timeout=60)
        require(result.returncode == 0, f'adb {words[0]} failed: {result.stderr.decode(errors="replace")[:200]}')
        return result.stdout

    def shell(*words):
        return adb('shell', '-T', shlex.join(words)).decode().strip()

    token = secrets.token_hex(6)
    tag = 'WebRead' + token
    signed, unsigned = [f'org.agentos.webtest.t{token}.{name}' for name in ('trusted', 'ordinary')]

    def verify_target():
        names = adb('emu', 'avd', 'name').decode().strip().splitlines()
        require(names and names[0].strip() == args.avd and shell('getprop', 'ro.kernel.qemu') == '1', 'Wrong AVD')
        require(shell('getprop', 'ro.build.version.sdk') == '36' and shell('getenforce') == 'Enforcing'
                and 'test-keys' in shell('getprop', 'ro.build.tags'),
                'Requires stock API 36 with SELinux enforcing')
        packages = set(shell('pm', 'list', 'packages', '-u').splitlines())
        require('package:android' in packages and 'package:' + HOST in packages, 'Missing Web Preview host')
        for package in ('org.agentos.agent', signed, unsigned):
            require('package:' + package not in packages, 'Requires AVD without Taku Chat or existing test packages')
        permissions = shell('pm', 'list', 'permissions')
        require('android.permission.INTERNET' in permissions, 'Unable to verify installed permissions')
        if args.through_assistant:
            # A same-signer update runs from /data/app while retaining its read-only system base.
            system = set(shell('pm', 'list', 'packages', '-s').splitlines())
            require(shell('getprop', 'ro.build.type') == 'userdebug' and PERMISSION in permissions
                    and {'package:' + ASSISTANT, 'package:' + HOST}.issubset(system),
                    'Requires userdebug AVD with the real Assistant and Web Preview installed in system_ext')
            shell('test', '-f', '/system_ext/priv-app/TakuAssistant/TakuAssistant.apk')
            shell('test', '-f', '/system_ext/app/TakuWebPreview/TakuWebPreview.apk')
        else:
            require('package:' + ASSISTANT not in packages and PERMISSION not in permissions,
                    'Stock mode cannot declare an existing AGENT_CLIENT permission')

    def launch(package, marker):
        status = shell('am', 'start', '-W', '--user', '0', '-n', package + '/.Main')
        require('Status: ok' in status, status)
        for _ in range(40):
            log = shell('logcat', '-d', '-v', 'raw', tag + ':I', '*:S')
            require('FAIL' not in log, log)
            if marker in log:
                if args.through_assistant:
                    expected = 'trusted-kotlin-resolver-verified' if package == signed else 'ordinary-assistant-list-denied'
                    require(expected in log, 'Missing probe marker ' + expected)
                return
            time.sleep(.25)
        raise AssertionError('No probe result for ' + marker)

    def preview_focused():
        return any('mCurrentFocus=' in line and HOST + '/' in line and '.PreviewActivity' in line
                   for line in shell('dumpsys', 'window', 'displays').splitlines())

    def capture(label, changed):
        for _ in range(45):
            time.sleep(.25)
            if not preview_focused():
                continue
            png = adb('exec-out', 'screencap', '-p')
            with Image.open(BytesIO(png)) as image:
                width, height = image.size
                # Sample the full-screen button away from its centered text.
                pixel = image.getpixel((width // 4, height // 2))[:3]
            orange = all(abs(channel - expected) < 25 for channel, expected in zip(pixel, (227, 147, 57)))
            neutral = max(pixel) - min(pixel) < 30 and 130 < min(pixel) < 254
            if (orange if changed else neutral) and preview_focused():
                (evidence / (label + '.png')).write_bytes(png)
                return (width // 2, height // 2), {'rgb': pixel, 'sha256': sha256(png).hexdigest()}
        raise AssertionError('Expected foreground PreviewActivity and button color for ' + label)

    def uninstall(package):
        require('Success' in adb('uninstall', package).decode(), 'Temporary test package uninstall failed')

    verify_target()
    require(all(p.is_file() for p in (KEYS / 'platform.pk8', KEYS / 'platform.x509.pem', DEV_KEY)),
            'Prepare development keys and build the host first')
    subprocess.run(['python3', 'scripts/aosp-test-keys.py', KEYS], cwd=ROOT, check=True)
    evidence = args.report.parent / ('launch-' + token)
    evidence.mkdir()
    with tempfile.TemporaryDirectory() as temp, ExitStack() as cleanup:
        trusted = build(Path(temp) / 'a', signed, True, tag, project, revision, args.through_assistant)
        ordinary = build(Path(temp) / 'b', unsigned, False, tag, project, revision, args.through_assistant)
        verify_target()
        for package, apk in ((signed, trusted), (unsigned, ordinary)):
            installed = adb('install', '--no-incremental', '-t', str(apk)).decode()
            require('Success' in installed, 'Temporary test package install failed')
            cleanup.callback(uninstall, package)
        launch(unsigned, 'ordinary-list-receipt-and-launch-denied')
        launch(signed, 'trusted-receipt-and-launch')
        (x, y), before = capture('before', False)
        require(preview_focused(), 'Refusing input outside Web Preview')
        shell('input', 'tap', str(x), str(y))
        _, after = capture('after', True)
    verify_target()
    summary = {'kind': 'sdk-test-clients-not-chat', 'project': project, 'revision': revision, 'passed': True,
               'throughAssistant': args.through_assistant, 'projectThroughAssistant': report.get('throughAssistant', False),
               'ordinaryUid': True, 'platformReceipt': True, 'unknownReceiptRejected': True,
               'untrustedDenied': ['list', 'receipt', 'launch'], 'before': before, 'after': after}
    if args.through_assistant:
        summary['resolver'] = 'WebAppLaunch.resolve'
        summary['untrustedDenied'].append('Assistant webPreview/list')
    (evidence / 'result.json').write_text(json.dumps(summary, indent=2) + '\n')
    print('PASS: signed client, untrusted caller denial and actual Activity button tap.', evidence)


if __name__ == '__main__':
    main()
