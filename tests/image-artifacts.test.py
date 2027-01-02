#!/usr/bin/env python3
"""Package contract tests, not simulated phone acceptance."""
import base64,hashlib,io,json,pathlib,runpy,struct,subprocess,sys,tempfile,unittest,warnings,zipfile
ROOT=pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'tests'))
import apk_signing_fixture
BUILD_NUMBER='20261020010000'
BUILD_TIMESTAMP='1792458000'
PLATFORM_APKS = ('TakuAssistant', 'TakuSetupWizard', 'TakuMemory', 'TakuNotebook', 'TakuClock', 'TakuMusic', 'TakuGestureOverlay')
WIZARD_APK = 'SYSTEM_EXT/priv-app/TakuSetupWizard/TakuSetupWizard.apk'
WIZARD_POLICY = 'SYSTEM_EXT/etc/permissions/TakuSetupWizard.xml'
BOOT_ANIMATION = 'PRODUCT/media/bootanimation.zip'
BOOT_SOURCE = 'image/bootanimation/bootanimation.zip'
ACP_HOST = 'SYSTEM_EXT/priv-app/TakuAcpHost/TakuAcpHost.apk'
AGY_PIN = 'SYSTEM_EXT/etc/taku-acp/agy.txt'
AGY_LAUNCHER = 'SYSTEM_EXT/bin/agy-acp'
AGY_ROW = runpy.run_path(str(ROOT / 'adapters/multi-runtime/prepare-rom.py'))['agy_pin'](
    json.loads((ROOT / 'adapters/multi-runtime/agy.lock.json').read_bytes())).encode()
RUNTIME_SOURCE = 'adapters/multi-runtime/runtime-channel.json'
RUNTIME_ENTRY = 'SYSTEM_EXT/etc/taku-acp/runtime-channel.json'
OC_PIN = 'SYSTEM_EXT/etc/taku-acp/opencode.txt'
BROKER_RC = 'SYSTEM_EXT/etc/init/taku-runtime.rc'
OC_ROW = f"opencode {'4'*64} 40 https://nightly.taku.ai/runtimes/sha256/{'4'*64}/opencode"
# Pixel products retain a stock fingerprint independently of our build number.
BUILD_FINGERPRINT='google/tokay/tokay:17/CP2A.260805.005/stock-id:user/release-keys'
# Public AOSP test certificate, not a private key. Its DER fingerprint is fixed.
# platform/build android17-release/target/product/security/testkey.x509.pem
AOSP_TEST_CERTIFICATE='''-----BEGIN CERTIFICATE-----
MIIEqDCCA5CgAwIBAgIJAJNurL4H8gHfMA0GCSqGSIb3DQEBBQUAMIGUMQswCQYD
VQQGEwJVUzETMBEGA1UECBMKQ2FsaWZvcm5pYTEWMBQGA1UEBxMNTW91bnRhaW4g
VmlldzEQMA4GA1UEChMHQW5kcm9pZDEQMA4GA1UECxMHQW5kcm9pZDEQMA4GA1UE
AxMHQW5kcm9pZDEiMCAGCSqGSIb3DQEJARYTYW5kcm9pZEBhbmRyb2lkLmNvbTAe
Fw0wODAyMjkwMTMzNDZaFw0zNTA3MTcwMTMzNDZaMIGUMQswCQYDVQQGEwJVUzET
MBEGA1UECBMKQ2FsaWZvcm5pYTEWMBQGA1UEBxMNTW91bnRhaW4gVmlldzEQMA4G
A1UEChMHQW5kcm9pZDEQMA4GA1UECxMHQW5kcm9pZDEQMA4GA1UEAxMHQW5kcm9p
ZDEiMCAGCSqGSIb3DQEJARYTYW5kcm9pZEBhbmRyb2lkLmNvbTCCASAwDQYJKoZI
hvcNAQEBBQADggENADCCAQgCggEBANaTGQTexgskse3HYuDZ2CU+Ps1s6x3i/waM
qOi8qM1r03hupwqnbOYOuw+ZNVn/2T53qUPn6D1LZLjk/qLT5lbx4meoG7+yMLV4
wgRDvkxyGLhG9SEVhvA4oU6Jwr44f46+z4/Kw9oe4zDJ6pPQp8PcSvNQIg1QCAcy
4ICXF+5qBTNZ5qaU7Cyz8oSgpGbIepTYOzEJOmc3Li9kEsBubULxWBjf/gOBzAzU
RNps3cO4JFgZSAGzJWQTT7/emMkod0jb9WdqVA2BVMi7yge54kdVMxHEa5r3b97s
zI5p58ii0I54JiCUP5lyfTwE/nKZHZnfm644oLIXf6MdW2r+6R8CAQOjgfwwgfkw
HQYDVR0OBBYEFEhZAFY9JyxGrhGGBaR0GawJyowRMIHJBgNVHSMEgcEwgb6AFEhZ
AFY9JyxGrhGGBaR0GawJyowRoYGapIGXMIGUMQswCQYDVQQGEwJVUzETMBEGA1UE
CBMKQ2FsaWZvcm5pYTEWMBQGA1UEBxMNTW91bnRhaW4gVmlldzEQMA4GA1UEChMH
QW5kcm9pZDEQMA4GA1UECxMHQW5kcm9pZDEQMA4GA1UEAxMHQW5kcm9pZDEiMCAG
CSqGSIb3DQEJARYTYW5kcm9pZEBhbmRyb2lkLmNvbYIJAJNurL4H8gHfMAwGA1Ud
EwQFMAMBAf8wDQYJKoZIhvcNAQEFBQADggEBAHqvlozrUMRBBVEY0NqrrwFbinZa
J6cVosK0TyIUFf/azgMJWr+kLfcHCHJsIGnlw27drgQAvilFLAhLwn62oX6snb4Y
LCBOsVMR9FXYJLZW2+TcIkCRLXWG/oiVHQGo/rWuWkJgU134NDEFJCJGjDbiLCpe
+ZTWHdcwauTJ9pUbo8EvHRkU3cYfGmLaLfgn9gP+pWA7LFQNvXwBnDa6sppCccEX
31I828XzgXpJ4O+mDL1/dBd+ek8ZPUP0IgdyZm5MTYPhvVqGCHzzTy3sIeJFymwr
sBbmg2OAUNLEMO6nwmocSdN2ClirfxqCzJOLSDE4QyS9BAH6EhY6UFcOaE0=
-----END CERTIFICATE-----
'''
class ArtifactBoundary(unittest.TestCase):
    def fixture(self,device='tokay',omit=None,google=False,system_device=None,vendor_device=None,variant='user',stale_agent=False,release='17',sdk='37',ota_sdk='37',build_incremental=BUILD_NUMBER,omit_identity=None,ota_changes=None,run_input=True,product_incremental=None,certificate=None,vbmeta_flags=0,vbmeta_rollback=0,debuggable=None,adb_secure=None,extra_entries=None,init_rc_text=None,assistant_manifest=b'<manifest/>',signers=None,misc_info_extra='',vendor_props_extra='',android_info=None):
        temp=tempfile.TemporaryDirectory();self.addCleanup(temp.cleanup)
        base=pathlib.Path(temp.name);product=base/'product';results=base/'results';results.mkdir()
        if run_input:
            (results/'run-input.json').write_text(json.dumps({'buildNumber':BUILD_NUMBER,'snapshotDigest':'a'*64,'sourceCommit':'b'*40}))
        folder=product/'obj/PACKAGING/target_files_intermediates';folder.mkdir(parents=True)
        with zipfile.ZipFile(folder/'target.zip','w') as z:
            system_props='ro.product.system.device='+(system_device or device)+'\nro.build.type='+variant+'\n'
            if debuggable is not None:system_props+='ro.debuggable='+debuggable+'\n'
            if adb_secure is not None:system_props+='ro.adb.secure='+adb_secure+'\n'
            if release is not None:system_props+='ro.build.version.release='+release+'\n'
            if sdk is not None:system_props+='ro.build.version.sdk='+sdk+'\n'
            for key,value in {'ro.build.version.incremental':build_incremental,'ro.build.fingerprint':BUILD_FINGERPRINT,'ro.build.date.utc':BUILD_TIMESTAMP,'ro.build.version.security_patch':'2026-10-01'}.items():
                if key!=omit_identity:system_props+=key+'='+value+'\n'
            z.writestr('SYSTEM/build.prop',system_props)
            product_props='ro.product.product.device='+device+'\nro.product.build.type='+variant+'\n'
            if product_incremental is not None:product_props+='ro.build.version.incremental='+product_incremental+'\n'
            if omit!='gesture-default':product_props+='ro.boot.vendor.overlay.theme=com.android.internal.systemui.navbar.gestural\n'
            z.writestr('PRODUCT/etc/build.prop',product_props)
            for overlay in ['PRODUCT/overlay/NavigationBarModeGestural/NavigationBarModeGesturalOverlay.apk','SYSTEM_EXT/overlay/TakuGestureOverlay/TakuGestureOverlay.apk']:
                if omit!=overlay.rsplit('/',1)[1]:z.writestr(overlay,b'overlay fixture')
            z.writestr('VENDOR/build.prop','ro.product.vendor.device='+(vendor_device or device)+'\n'+vendor_props_extra)
            if android_info is not None:
                z.writestr('OTA/android-info.txt', android_info)
            z.writestr('META/misc_info.txt','ab_update=true\ndefault_system_dev_certificate=build/make/target/product/security/testkey\navb_enable=true\navb_vbmeta_algorithm=SHA256_RSA4096\n'+misc_info_extra)
            z.writestr('META/ab_partitions.txt','boot\nsystem\nsystem_ext\nproduct\nvendor\n')
            z.writestr('META/apkcerts.txt',''.join('name="'+m+'.apk" certificate="platform.x509.pem"\n' for m in PLATFORM_APKS))
            if certificate is not None:
                memory=io.BytesIO()
                with zipfile.ZipFile(memory,'w') as nested:nested.writestr('testkey.x509.pem',certificate)
                z.writestr('SYSTEM/etc/security/otacerts.zip',memory.getvalue())
            for name in ['boot','init_boot','vendor_boot','vendor_kernel_boot','dtbo','pvmfw','system','system_ext','product','vendor','vendor_dlkm','system_dlkm','vbmeta']:
                content=b'contract fixture only'
                if name=='vbmeta':
                    content=bytearray(256);content[:4]=b'AVB0';struct.pack_into('>Q',content,112,vbmeta_rollback);struct.pack_into('>I',content,120,vbmeta_flags)
                if name!=omit:z.writestr('IMAGES/'+name+'.img',content)
            for name in ['priv-app/TakuAssistant/TakuAssistant.apk','framework/agentos-task-broker.jar','framework/agentos-virtual-display.jar','framework/agentos-resolver-bridge.jar','bin/phone-display','bin/taku-ui-inspect','bin/taku-display-host','bin/taku-display-lock','bin/taku-display-migrate','bin/taku-device','bin/device-probe.sh','bin/taku-runtime-start','bin/taku-web-input','bin/taku-netguard','bin/taku-data-owner','bin/codex-aarch64-unknown-linux-musl','bin/codex-code-mode-host','bin/magpie','bin/taku-magpie-gate','bin/magpie-runtime','etc/init/taku-magpie.rc','etc/magpie-LICENSE']:
                if omit=='SYSTEM_EXT/'+name:continue
                content=b'contract fixture only'
                if name=='etc/init/taku-magpie.rc' and init_rc_text is not None:
                    content=init_rc_text.encode()
                if name.endswith('TakuAssistant.apk') and not stale_agent:
                    memory=io.BytesIO()
                    with zipfile.ZipFile(memory,'w') as nested:
                        if assistant_manifest is not None:
                            nested.writestr('AndroidManifest.xml',assistant_manifest)
                        for entry in ['assets/native/protocol.json','assets/skills/taku-music-widgets/SKILL.md','assets/skills/taku-app-development/SKILL.md','assets/skills/taku-app-development/references/native.md','assets/skills/taku-app-development/references/menu-scan.md','res/raw/taku_harness.json']:
                            nested.writestr(entry,(ROOT/'system/assistant'/entry).read_bytes())
                        if 'TakuWebPreview' in (signers or {}):
                            if omit != 'gateway':
                                nested.writestr('classes.dex', b'Lorg/agentos/assistant/WebPreviewGateway;')
                            reference = 'assets/skills/taku-app-development/references/web.md'
                            if omit != reference:
                                nested.writestr(reference, (ROOT / 'system/assistant' / reference).read_bytes())
                        if 'TakuNshGenUi' in (signers or {}):
                            if omit != 'coordinator':
                                nested.writestr('classes.dex', b'Lorg/agentos/assistant/GenUiCoordinator;')
                            genui_ref = 'assets/skills/taku-open-access/references/genui.md'
                            if omit != genui_ref:
                                nested.writestr(genui_ref, (ROOT / 'system/assistant' / genui_ref).read_bytes())
                    content=memory.getvalue()
                if name.endswith('agentos-task-broker.jar'):
                    memory=io.BytesIO()
                    with zipfile.ZipFile(memory,'w') as nested:
                        nested.writestr('classes.dex',b'fixture strings only\n'+b'\n'.join(('Lorg/agentos/lab/'+c+';').encode() for c in ['TurnProcesses','HarnessContext','SkillCommunity','NativeBridge','PhoneNativeTools','ModelConnection']))
                    content=memory.getvalue()
                z.writestr('SYSTEM_EXT/'+name,content)
            for name in ('bin/claude', 'bin/claude-acp', 'bin/dsh', 'bin/dsh-acp', 'bin/taku-claude',
                         'bin/taku-node', 'bin/ld-musl', 'bin/taku-prepare-acp', 'etc/taku-acp/modules.tar.gz',
                         'etc/taku-acp/modules.sha256', 'etc/taku-acp/lib/libgcc_s.so.1',
                         'etc/taku-acp/lib/libstdc++.so.6','lib64/libtaku_acp_compat.so','bin/taku-acp-run',
                         'bin/taku-acp-verify-tree','etc/taku-acp/exec-path.cjs'):
                if omit == 'preinstalled-acp' and name in ('bin/taku-node', 'bin/taku-claude', 'etc/taku-acp/modules.tar.gz'):
                    continue
                z.writestr('SYSTEM_EXT/'+name, b'2'*64 if name == 'etc/taku-acp/modules.sha256' else b'contract fixture only')
            hosted = {AGY_PIN: AGY_ROW, AGY_LAUNCHER: b'launcher',
                      ACP_HOST: b'host fixture', BROKER_RC: (ROOT / 'image/runtime/taku-runtime.rc').read_bytes(),
                      'SYSTEM_EXT/bin/opencode-acp': b'launcher fixture',
                      'SYSTEM_EXT/etc/taku-acp/OPENCODE-NOTICES': b'notices fixture'}
            if 'SYSTEM_EXT/etc/taku-acp/downloads.txt' not in (extra_entries or {}):
                hosted[OC_PIN] = OC_ROW.encode()
            for name, content in hosted.items():
                if name != omit and name not in (extra_entries or {}):
                    z.writestr(name, content)
            if omit != RUNTIME_ENTRY and RUNTIME_ENTRY not in (extra_entries or {}):
                z.writestr(RUNTIME_ENTRY, (ROOT / RUNTIME_SOURCE).read_bytes())
            for entry_path,entry_data in (extra_entries or {}).items():
                z.writestr(entry_path,entry_data)
            if omit != WIZARD_APK:
                z.writestr(WIZARD_APK, b'wizard fixture')
            if omit != WIZARD_POLICY:
                z.writestr(WIZARD_POLICY, b'<permissions/>')
            if omit != BOOT_ANIMATION:
                z.writestr(BOOT_ANIMATION, (ROOT / BOOT_SOURCE).read_bytes(), compress_type=zipfile.ZIP_DEFLATED)
            assistant_permissions='SYSTEM_EXT/etc/default-permissions/taku-assistant.xml'
            if omit!=assistant_permissions:
                z.writestr(assistant_permissions,(ROOT/'system/assistant/default-permissions.xml').read_bytes())
            for name in ['SYSTEM_EXT/app/TakuNotebook/TakuNotebook.apk','SYSTEM_EXT/priv-app/TakuMemory/TakuMemory.apk','SYSTEM_EXT/etc/default-permissions/taku-memory.xml','SYSTEM_EXT/app/TakuClock/TakuClock.apk','SYSTEM_EXT/app/TakuMusic/TakuMusic.apk']:
                if omit!=name:z.writestr(name,b'contract fixture only')
            for name in (ROOT / 'image/app-kit-files.txt').read_text().splitlines():
                entry = 'SYSTEM_EXT/etc/taku/app-kit/' + name
                if entry != omit:
                    z.write(ROOT / 'tooling/app-kit' / name, entry)
            if omit != 'resolver':
                z.writestr('SYSTEM_EXT/etc/resolv.conf','nameserver 127.0.0.1\n')
            if google:z.writestr('PRODUCT/priv-app/NexusLauncher/NexusLauncher.apk',b'forbidden package fixture')
        # Core platform modules share the image platform key (image/core/core-artifacts.json).
        platform_signers={name:AOSP_TEST_CERTIFICATE for name in PLATFORM_APKS}
        platform_signers['TakuAcpHost'] = apk_signing_fixture.OTHER_CERTIFICATE
        platform_signers.update(signers or {})
        apk_signing_fixture.sign_archive_apks(folder/'target.zip',platform_signers)
        with zipfile.ZipFile(product/'test-ota.zip','w') as z:
            metadata={'pre-device':device,'ota-type':'AB','post-build':BUILD_FINGERPRINT,
                      'post-build-incremental':BUILD_NUMBER,'post-timestamp':BUILD_TIMESTAMP,
                      'post-security-patch-level':'2026-10-01'}
            if ota_sdk is not None:metadata['post-sdk-level']=ota_sdk
            for key,value in (ota_changes or {}).items():
                if value is None:metadata.pop(key,None)
                else:metadata[key]=value
            z.writestr('META-INF/com/android/metadata',''.join(key+'='+value+'\n' for key,value in metadata.items()))
            z.writestr('payload.bin',b'contract fixture only')
        return product,results
    def invoke(self,**kw):
        product,results=self.fixture(**kw)
        p=subprocess.run([sys.executable,str(ROOT/'image/verify-artifacts.py'),str(product),str(results)],capture_output=True,text=True)
        return p,results
    def test_only_vendor_pin_ships_for_agy_on_both_layouts(self):
        for options in ({}, self.on_demand_options()):
            for extra in ({AGY_PIN: AGY_ROW.replace(b'googleapis.com', b'example.test')},
                          {'SYSTEM_EXT/bin/agy': b'payload'}):
                entries = {**options.get('extra_entries', {}), **extra}
                result, _ = self.invoke(**{**options, 'extra_entries': entries})
                self.assertNotEqual(result.returncode, 0)
                self.assertIn('Antigravity', result.stderr)
        for required in (AGY_PIN, AGY_LAUNCHER):
            result, _ = self.invoke(omit=required)
            self.assertIn(required, result.stderr)

    def test_preinstalled_requires_separately_signed_opencode_host(self):
        for entry in (OC_PIN, ACP_HOST, 'SYSTEM_EXT/bin/opencode-acp', 'SYSTEM_EXT/etc/taku-acp/OPENCODE-NOTICES'):
            with self.subTest(omitted=entry):
                result, _ = self.invoke(omit=entry)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(entry, result.stderr)
        result, _ = self.invoke(signers={'TakuAcpHost': AOSP_TEST_CERTIFICATE})
        self.assertIn('signed separately', result.stderr)
        options = self.on_demand_options()
        options['extra_entries'][OC_PIN] = OC_ROW.encode()
        result, _ = self.invoke(**options)
        self.assertIn('Conflicting ACP manifests', result.stderr)

    def test_hosted_opencode_requires_system_broker(self):
        for options in ({}, self.on_demand_options()):
            result, results = self.invoke(**options)
            self.assertEqual(result.returncode, 0, result.stderr)
            receipt = json.loads((results / 'baseline-receipt.json').read_text())
            manifest = 'SYSTEM_EXT/etc/taku-acp/downloads.txt' if options else OC_PIN
            self.assertEqual(receipt['coreVerification']['managedOpenCode'],
                             {'manifest': manifest, 'sha256': '4'*64, 'bytes': 40, 'brokerUid': 1000})
            bad_rc = b'service taku_broker /system_ext/bin/taku-runtime-start broker\n    user root\n'
            entries = {**options.get('extra_entries', {}), BROKER_RC: bad_rc}
            result, _ = self.invoke(**{**options, 'extra_entries': entries})
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('system-UID taku_broker', result.stderr)

    def test_frozen_acp_layout_and_opencode_identity(self):
        core = runpy.run_path(str(ROOT / 'image/core/verify-core-artifacts.py'))
        verify, error = core['verify_frozen_acp'], core['CoreViolation']
        full = self.on_demand_options()['extra_entries']
        pin = (OC_ROW + '\n').encode()
        other = pin.replace(b'4' * 64, b'5' * 64)
        with tempfile.TemporaryDirectory() as tmp, zipfile.ZipFile(io.BytesIO(), 'w') as archive:
            stage = pathlib.Path(tmp)
            for name in ('downloads.txt', 'modules.tree'):
                data = full['SYSTEM_EXT/etc/taku-acp/' + name]
                (stage / name).write_bytes(data)
                archive.writestr('SYSTEM_EXT/etc/taku-acp/' + name, data)
            verify(archive, stage, False)
            with self.assertRaisesRegex(error, 'Preinstalled ACP pins'):
                verify(archive, stage, True)
            with self.assertRaisesRegex(error, 'Invalid run-input'):
                verify(archive, stage, 'false')
            (stage / 'modules.tree').write_bytes(b'changed')
            with self.assertRaisesRegex(error, 'modules.tree'):
                verify(archive, stage, False)
            with zipfile.ZipFile(io.BytesIO(), 'w') as single:
                single.writestr(OC_PIN, pin)
                (stage / 'opencode.txt').write_bytes(pin)
                verify(single, stage, True)
                with self.assertRaisesRegex(error, 'On-demand ACP pins'):
                    verify(single, stage, False)
                (stage / 'opencode.txt').write_bytes(other)
                with self.assertRaisesRegex(error, 'opencode.txt'):
                    verify(single, stage, True)
                (stage / 'opencode.txt').write_bytes(pin)
                for bad in (other, pin + pin, b''):
                    (stage / 'downloads.txt').write_bytes(bad)
                    with self.assertRaisesRegex(error, 'on-demand pin'):
                        verify(single, stage, True)

    def test_preinstalled_opencode_pin(self):
        pins, row = OC_PIN, OC_ROW
        for content, error in [(row, None), (row.replace('nightly.taku.ai', 'example.org'), 'Untrusted'),
                               (row + '\n' + row, 'Incomplete')]:
            with self.subTest(error=error):
                result, _ = self.invoke(extra_entries={pins: content.encode()})
                if error:
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn(error, result.stderr)
                else:
                    self.assertEqual(result.returncode, 0, result.stderr)

    def test_musl_compat_rejects_android_packed_pointers(self):
        core = runpy.run_path(str(ROOT / 'image/core/verify-core-artifacts.py'))
        raw = bytearray(208)
        raw[:6] = b'\x7fELF\x02\x01'
        struct.pack_into('<H', raw, 18, 183)
        struct.pack_into('<Q', raw, 32, 64)
        struct.pack_into('<HH', raw, 54, 56, 2)
        struct.pack_into('<IIQQQQQQ', raw, 64, 1, 0, 0, 0, 0, len(raw), len(raw), 16384)
        struct.pack_into('<IIQQQQQQ', raw, 120, 2, 0, 176, 176, 0, 32, 32, 8)
        for tag in (0x6000000f, 0x60000011, 0x6fffe000, 7):
            struct.pack_into('<QQ', raw, 176, tag, 1)
            report = core['native_report']([('SYSTEM_EXT/lib64/libtaku_acp_compat.so', bytes(raw)),
                                            ('SYSTEM_EXT/lib64/libother.so', bytes(raw))])
            self.assertEqual(len(report['violations']), 0 if tag == 7 else 1)
            if tag != 7:
                self.assertIn('incompatible with musl', report['violations'][0])

    def test_runtime_channel_matches_frozen_input_in_both_layouts(self):
        raw = (ROOT / RUNTIME_SOURCE).read_bytes()
        for options in ({}, self.on_demand_options()):
            with self.subTest(layout=options.get('omit', 'preinstalled')):
                result, results = self.invoke(**options)
                self.assertEqual(result.returncode, 0, result.stderr)
                receipt = json.loads((results / 'baseline-receipt.json').read_text())
                proof = receipt['coreVerification']['runtimeChannel']
                pin = base64.b64decode(json.loads(raw)['publicKey'])
                self.assertEqual(proof, {'configSha256': hashlib.sha256(raw).hexdigest(),
                                         'configured': bool(pin),
                                         'publicKeySha256': hashlib.sha256(pin).hexdigest() if pin else None})
                stale = {**options.get('extra_entries', {}), RUNTIME_ENTRY: raw + b'\n'}
                result, results = self.invoke(**{**options, 'extra_entries': stale})
                self.assertIn('Runtime channel differs', result.stderr)
                self.assertFalse((results / 'baseline-receipt.json').exists())
        result, _ = self.invoke(omit=RUNTIME_ENTRY)
        self.assertIn(RUNTIME_ENTRY, result.stderr)
        product, results = self.fixture()
        with warnings.catch_warnings(), zipfile.ZipFile(next(product.rglob('target.zip')), 'a') as z:
            warnings.simplefilter('ignore', UserWarning)
            z.writestr(RUNTIME_ENTRY, raw)
        result = subprocess.run([sys.executable, str(ROOT / 'image/verify-artifacts.py'), str(product), str(results)],
                                capture_output=True, text=True)
        self.assertIn('Ambiguous runtime channel', result.stderr)
        self.assertFalse((results / 'baseline-receipt.json').exists())

    def test_runtime_channel_snapshot_and_product_tree(self):
        core = runpy.run_path(str(ROOT / 'image/core/verify-core-artifacts.py'))
        # Only public fixture material. The protected builder validates the signer.
        public = subprocess.check_output(['openssl', 'x509', '-pubkey', '-noout'],
                                         input=apk_signing_fixture.OTHER_CERTIFICATE.encode())
        der = subprocess.check_output(['openssl', 'pkey', '-pubin', '-outform', 'DER'], input=public)
        config = json.loads((ROOT / RUNTIME_SOURCE).read_bytes())
        config['publicKey'] = base64.b64encode(der).decode()
        raw = json.dumps(config).encode()
        for manifest, merged in [('input-manifest.json', False), ('emulator-input.json', True)]:
            with self.subTest(manifest=manifest), tempfile.TemporaryDirectory() as work:
                root = pathlib.Path(work)
                source = root / RUNTIME_SOURCE
                product = root / 'product'
                target = product / ('system' if merged else '') / 'system_ext/etc/taku-acp/runtime-channel.json'
                for path in (source, target):
                    path.parent.mkdir(parents=True)
                    path.write_bytes(raw)
                tree = core['ProductTree'](product, merged_system=merged)
                record = {'path': RUNTIME_SOURCE, 'sha256': hashlib.sha256(raw).hexdigest()}
                def verify(records):
                    (root / manifest).write_text(json.dumps({'files': records}))
                    return core['verify_runtime_channel'](tree, root)
                proof = verify([record])
                self.assertTrue(proof['configured'])
                self.assertEqual(proof['publicKeySha256'], hashlib.sha256(der).hexdigest())
                swapped = dict(config, publicKey=base64.b64encode(der[::-1]).decode())
                target.write_bytes(json.dumps(swapped).encode())
                with self.assertRaisesRegex(core['CoreViolation'], 'Runtime channel differs'):
                    verify([record])
                target.write_bytes(raw)
                for records in ([], [record, record], [{**record, 'sha256': '0' * 64}]):
                    with self.assertRaisesRegex(core['CoreViolation'], 'frozen'):
                        verify(records)
                duplicate = b'{"publicKey":"",' + raw[1:]
                source.write_bytes(duplicate)
                target.write_bytes(duplicate)
                with self.assertRaisesRegex(core['CoreViolation'], 'Duplicate'):
                    verify([{**record, 'sha256': hashlib.sha256(duplicate).hexdigest()}])

    def on_demand_options(self):
        paths = json.loads((ROOT/'image/core/core-artifacts.json').read_text())['onDemandAcp']
        entries = {path: b'fixture' for path in paths}
        pins = 'SYSTEM_EXT/etc/taku-acp/downloads.txt'
        entries[pins] = (f"node {'1'*64} 10 https://nightly.taku.ai/runtimes/sha256/{'1'*64}/node\n"
                         f"modules.tar.gz {'2'*64} 20 https://nightly.taku.ai/runtimes/sha256/{'2'*64}/modules.tar.gz\n"
                         f"claude {'3'*64} 30 https://downloads.claude.ai/fixture\n"
                         f"opencode {'4'*64} 40 https://nightly.taku.ai/runtimes/sha256/{'4'*64}/opencode\n").encode()
        return dict(omit='preinstalled-acp', extra_entries=entries)

    def test_on_demand_acp(self):
        options = self.on_demand_options()
        entries = options['extra_entries']
        pins = 'SYSTEM_EXT/etc/taku-acp/downloads.txt'
        p, _ = self.invoke(**options)
        self.assertEqual(p.returncode, 0, p.stderr)
        p, _ = self.invoke(**{**options, 'extra_entries': {**entries, 'SYSTEM_EXT/bin/opencode': b'payload'}})
        self.assertIn('OpenCode must be downloaded on demand', p.stderr)
        p, _ = self.invoke(extra_entries=entries)
        self.assertIn('Duplicate preinstalled ACP', p.stderr)
        p, _ = self.invoke(**{**options, 'signers': {'TakuAcpHost': AOSP_TEST_CERTIFICATE}})
        self.assertIn('signed separately', p.stderr)
        entries[pins] = entries[pins].replace(b'nightly.taku.ai', b'example.invalid')
        p, _ = self.invoke(**options)
        self.assertIn('Untrusted ACP', p.stderr)

    def test_declared_web_preview_requires_offline_host_cli_and_agent(self):
        apk = 'SYSTEM_EXT/app/TakuWebPreview/TakuWebPreview.apk'
        cli = 'SYSTEM_EXT/bin/taku-web'
        reference = 'assets/skills/taku-app-development/references/web.md'
        libs = {'assets/three.module.min.js': b'fixture module', 'assets/three.core.min.js': b'fixture core'}
        hashes = {key: hashlib.sha256(data).hexdigest() for key, data in libs.items()}
        with tempfile.TemporaryDirectory() as tmp:
            snapshot = pathlib.Path(tmp)
            (snapshot / 'image').mkdir()
            script = snapshot / 'image/verify-artifacts.py'
            script.write_bytes((ROOT / 'image/verify-artifacts.py').read_bytes())
            for name in ('image/core', 'image/devices', 'image/app-kit-files.txt', 'system', 'tooling'):
                (snapshot / name).symlink_to(ROOT / name)
            (snapshot / 'input-manifest.json').write_text(json.dumps({
                'files': [{'path': 'system/web-preview/Android.bp'}]}))
            for fault, message in [
                (None, None), ('missing-both', cli), ('missing-apk', apk),
                ('stale-cli', 'Stale Web preview launcher'), ('platform', 'non-platform signing'),
                ('empty', 'Missing Web preview manifest root'), ('internet', 'must not request'),
                ('permission', 'must not request'), ('shared', 'must not request'),
                ('dex', 'Missing WebCli'), ('gateway', 'Missing WebPreviewGateway'), (reference, reference),
                ('length', 'library lock'), *[(key, 'library lock: ' + key) for key in libs],
            ]:
                with self.subTest(fault=fault):
                    locks = [{'path': 'system/web-preview/' + key, 'bytes': len(data) + int(fault == 'length'),
                              'sha256': hashes[key]} for key, data in libs.items()]
                    (snapshot / 'image/runtime-assets.lock.json').write_text(json.dumps({'assets': locks}))
                    payload = io.BytesIO()
                    with zipfile.ZipFile(payload, 'w') as app:
                        manifest = b'<manifest/>'
                        if fault == 'empty':
                            manifest = b''
                        if fault == 'internet':
                            manifest = b'<manifest><uses-permission name="android.permission.INTERNET"/></manifest>'
                        if fault == 'permission':
                            manifest = '<manifest><uses-permission name="android.permission.CAMERA"/></manifest>'.encode('utf-16le')
                        if fault == 'shared':
                            manifest = b'<manifest android:sharedUserId="android.uid.system"/>'
                        app.writestr('AndroidManifest.xml', manifest)
                        if fault != 'dex':
                            app.writestr('classes.dex', b'Lorg/agentos/webpreview/WebCli;')
                        for key, data in libs.items():
                            app.writestr(key, data[::-1] if key == fault else data)
                    entries = {apk: payload.getvalue(), cli: (ROOT / 'system/web-preview/taku-web').read_bytes()}
                    if fault == 'missing-both':
                        entries.clear()
                    if fault == 'missing-apk':
                        entries.pop(apk)
                    if fault == 'stale-cli':
                        entries[cli] += b'changed'
                    cert = AOSP_TEST_CERTIFICATE if fault == 'platform' else apk_signing_fixture.OTHER_CERTIFICATE
                    product, results = self.fixture(omit=fault, extra_entries=entries, signers={'TakuWebPreview': cert})
                    result = subprocess.run([sys.executable, str(script), str(product), str(results)],
                                            capture_output=True, text=True)
                    receipt = results / 'baseline-receipt.json'
                    if message:
                        self.assertNotEqual(result.returncode, 0)
                        self.assertIn(message, result.stderr)
                        self.assertFalse(receipt.exists())
                    else:
                        self.assertEqual(result.returncode, 0, result.stderr)
                        self.assertEqual(json.loads(receipt.read_text())['webPreviewIntegration']['libraries'], hashes)

    def test_declared_nsh_genui_requires_non_platform_isolated_apk(self):
        apk = 'SYSTEM_EXT/app/TakuNshGenUi/TakuNshGenUi.apk'
        genui_ref = 'assets/skills/taku-open-access/references/genui.md'
        with tempfile.TemporaryDirectory() as tmp:
            snapshot = pathlib.Path(tmp)
            (snapshot / 'image').mkdir()
            script = snapshot / 'image/verify-artifacts.py'
            script.write_bytes((ROOT / 'image/verify-artifacts.py').read_bytes())
            for name in ('image/core', 'image/devices', 'image/app-kit-files.txt', 'system', 'tooling'):
                (snapshot / name).symlink_to(ROOT / name)
            (snapshot / 'input-manifest.json').write_text(json.dumps({
                'files': [{'path': 'system/nsh-genui/Android.bp'}]}))
            for fault, message in [
                (None, None), ('missing-apk', apk), ('platform', 'non-platform signing'),
                ('internet', 'network permissions'), ('shared', 'network permissions'),
                ('dex', 'Missing NSH GenUI component'), ('taku-ui', 'Missing bundled taku-ui'),
                ('missing-libnsh', 'Missing NSH GenUI native library'),
                ('missing-libcompiler', 'Missing NSH GenUI native library'),
                ('compressed-libnsh', 'stored uncompressed'),
                ('coordinator', 'Missing GenUiCoordinator'), (genui_ref, genui_ref),
            ]:
                with self.subTest(fault=fault):
                    payload = io.BytesIO()
                    with zipfile.ZipFile(payload, 'w') as app:
                        manifest = b'<manifest/>'
                        if fault == 'internet':
                            manifest = b'<manifest><uses-permission name="android.permission.INTERNET"/></manifest>'
                        if fault == 'shared':
                            manifest = b'<manifest android:sharedUserId="android.uid.system"/>'
                        app.writestr('AndroidManifest.xml', manifest)
                        if fault != 'dex':
                            app.writestr('classes.dex', b'Lorg/agentos/nshgenui/CompilerProvider;\nLorg/agentos/nshgenui/RenderHostProvider;')
                        if fault != 'taku-ui':
                            app.writestr('assets/taku-ui/index.tsx', b'export const TAKU_UI_VERSION = "1.0.0";')
                        if fault != 'missing-libnsh':
                            lib_info = zipfile.ZipInfo('lib/arm64-v8a/libnsh.so')
                            lib_info.compress_type = zipfile.ZIP_DEFLATED if fault == 'compressed-libnsh' else zipfile.ZIP_STORED
                            app.writestr(lib_info, b'\x7fELFlibnsh')
                        if fault != 'missing-libcompiler':
                            comp_info = zipfile.ZipInfo('lib/arm64-v8a/libtaku_nsh_compiler.so')
                            comp_info.compress_type = zipfile.ZIP_STORED
                            app.writestr(comp_info, b'\x7fELFlibcompiler')
                    entries = {} if fault == 'missing-apk' else {apk: payload.getvalue()}
                    cert = AOSP_TEST_CERTIFICATE if fault == 'platform' else apk_signing_fixture.OTHER_CERTIFICATE
                    product, results = self.fixture(omit=fault, extra_entries=entries, signers={'TakuNshGenUi': cert})
                    result = subprocess.run([sys.executable, str(script), str(product), str(results)],
                                            capture_output=True, text=True)
                    receipt = results / 'baseline-receipt.json'
                    if message:
                        self.assertNotEqual(result.returncode, 0)
                        self.assertIn(message, result.stderr)
                        self.assertFalse(receipt.exists())
                    else:
                        self.assertEqual(result.returncode, 0, result.stderr)
                        self.assertIn('nshGenUiIntegration', json.loads(receipt.read_text()))

    def test_gesture_navigation_is_part_of_the_image(self):
        for omit,message in [('gesture-default','Gesture navigation is not the default'),
                             ('NavigationBarModeGesturalOverlay.apk','Missing navigation integration'),
                             ('TakuGestureOverlay.apk','Missing navigation integration')]:
            result,_=self.invoke(omit=omit)
            self.assertNotEqual(result.returncode,0,omit)
            self.assertIn(message,result.stderr+result.stdout,omit)

    def test_assistant_default_permissions_are_part_of_the_image(self):
        entry='SYSTEM_EXT/etc/default-permissions/taku-assistant.xml'
        result,results=self.invoke(omit=entry)
        self.assertNotEqual(result.returncode,0)
        self.assertIn('Missing Taku integration: '+entry,result.stderr)
        self.assertFalse((results/'baseline-receipt.json').exists())

    def test_menu_builder_must_be_in_target_files(self):
        entry = 'SYSTEM_EXT/etc/taku/app-kit/menu-app/build.sh'
        result, _ = self.invoke(omit=entry)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Missing or stale Menu App image file: ' + entry, result.stderr)

    def test_notebook_and_default_permissions_are_part_of_the_image(self):
        for entry in ['SYSTEM_EXT/app/TakuNotebook/TakuNotebook.apk','SYSTEM_EXT/priv-app/TakuMemory/TakuMemory.apk','SYSTEM_EXT/etc/default-permissions/taku-memory.xml']:
            with self.subTest(entry=entry):
                result,results=self.invoke(omit=entry)
                self.assertNotEqual(result.returncode,0)
                self.assertIn('Missing Taku integration: '+entry,result.stderr)
                self.assertFalse((results/'baseline-receipt.json').exists())

    def test_boot_animation_must_match_the_build_input(self):
        raw = (ROOT / BOOT_SOURCE).read_bytes()
        for entries, message in [
            ({'PRODUCT/media/bootanimation-dark.zip': raw}, 'Missing Taku integration: '),
            ({BOOT_ANIMATION: raw[:-1] + bytes([raw[-1] ^ 1])}, 'Boot animation differs from build input: '),
        ]:
            with self.subTest(message=message):
                result, results = self.invoke(omit=BOOT_ANIMATION, extra_entries=entries)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(message + BOOT_ANIMATION, result.stderr)
                self.assertFalse((results / 'baseline-receipt.json').exists())

    def test_boot_animation_uses_the_frozen_snapshot_and_product_layout(self):
        core = runpy.run_path(str(ROOT / 'image/core/verify-core-artifacts.py'))
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            manifest = root / 'input-manifest.json'
            manifest.write_text(json.dumps({'files': []}))
            tree = core['ProductTree'](root)
            core['verify_bootanimation'](tree, set(tree.namelist()), root)
            payload = b'previous snapshot animation'
            manifest.write_text(json.dumps({'files': [
                {'path': BOOT_SOURCE, 'sha256': hashlib.sha256(payload).hexdigest()}]}))
            for layout in ('product', 'system/product'):
                with self.subTest(layout=layout):
                    product = root / layout.replace('/', '-')
                    animation = product / layout / 'media/bootanimation.zip'
                    animation.parent.mkdir(parents=True)
                    animation.write_bytes(payload)
                    tree = core['ProductTree'](product, merged_system=layout.startswith('system/'))
                    core['verify_bootanimation'](tree, set(tree.namelist()), root)
                    animation.write_bytes(b'stale')
                    with self.assertRaisesRegex(core['CoreViolation'], 'Boot animation differs'):
                        core['verify_bootanimation'](tree, set(tree.namelist()), root)

    def test_setup_wizard_requires_platform_signature_and_policy(self):
        for entry in (WIZARD_APK, WIZARD_POLICY):
            with self.subTest(entry=entry):
                result, _ = self.invoke(omit=entry)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn('Missing Taku integration: ' + entry, result.stderr)
        result, _ = self.invoke(signers={'TakuSetupWizard': apk_signing_fixture.OTHER_CERTIFICATE})
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Core platform modules are signed by different keys', result.stderr)

    def test_setup_wizard_replaces_lineage_and_provision_but_allows_google_frp(self):
        for entry in ('SYSTEM_EXT/priv-app/LineageSetupWizard/LineageSetupWizard.apk',
                      'SYSTEM_EXT/priv-app/SdkSetup/SdkSetup.apk',
                      'SYSTEM/priv-app/Provision/Provision.apk'):
            with self.subTest(entry=entry):
                result, _ = self.invoke(extra_entries={entry: b'old wizard'})
                self.assertNotEqual(result.returncode, 0)
                self.assertIn('Overridden APK still installed: ' + entry.rsplit('/', 1)[-1], result.stderr)
        result, _ = self.invoke(extra_entries={'SYSTEM_EXT/priv-app/SetupWizard/SetupWizard.apk': b'google'})
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_declared_new_home_cannot_be_omitted_from_the_rom(self):
        product,results=self.fixture()
        path=results/'run-input.json'
        inputs=json.loads(path.read_text());inputs['agentUi']={'versionCode':8}
        path.write_text(json.dumps(inputs))
        result=subprocess.run([sys.executable,str(ROOT/'image/verify-artifacts.py'),str(product),str(results)],capture_output=True,text=True)
        self.assertNotEqual(result.returncode,0)
        self.assertIn('ROM is missing the pinned TakuAgent UI',result.stderr)
        self.assertFalse((results/'baseline-receipt.json').exists())

    def test_wrong_device_is_rejected(self):
        p,r=self.invoke(device='marble');self.assertNotEqual(p.returncode,0);self.assertFalse((r/'status.json').exists())
    def test_canary_profile_requires_the_actual_archived_uri(self):
        product,results=self.fixture()
        inputs=json.loads((results/'run-input.json').read_text());inputs['integrationProfile']='updater-canary'
        (results/'run-input.json').write_text(json.dumps(inputs))
        target=next((product/'obj/PACKAGING/target_files_intermediates').glob('*.zip'))
        with zipfile.ZipFile(target,'a') as archive:
            archive.writestr('SYSTEM_EXT/etc/build.prop','lineage.updater.uri=https://unrelated.invalid/feed\n')
        result=subprocess.run([sys.executable,str(ROOT/'image/verify-artifacts.py'),str(product),str(results)],capture_output=True,text=True)
        self.assertNotEqual(result.returncode,0)
        self.assertIn('Updater canary URI differs',result.stderr)
        self.assertFalse((results/'baseline-receipt.json').exists())
    def test_branding_profile_cannot_relabel_an_existing_unbranded_target(self):
        product,results=self.fixture()
        path=results/'run-input.json'
        inputs=json.loads(path.read_text());inputs['integrationProfile']='taku-branding-v1'
        path.write_text(json.dumps(inputs))
        result=subprocess.run([sys.executable,str(ROOT/'image/verify-artifacts.py'),str(product),str(results)],capture_output=True,text=True)
        self.assertNotEqual(result.returncode,0)
        self.assertIn('product branding differs',result.stderr)
        self.assertFalse((results/'baseline-receipt.json').exists())
    def test_branding_properties_use_system_ext_and_last_loaded_product(self):
        version=json.loads((ROOT/'image/product-branding.json').read_text())['productVersion']
        brand=f'ro.taku.product.name=TakuOS\nro.taku.product.version={version}\nro.taku.display.version=TakuOS{version}\n'
        display=f'ro.build.display.id=TakuOS{version}-'+BUILD_NUMBER+'\n'
        uri='lineage.updater.uri=https://worker.taku.ai/os-update/v1/canary/{device}/{type}/{incr}\n'
        for correct in (False,True):
            with self.subTest(systemExt=correct):
                product,results=self.fixture()
                path=results/'run-input.json';inputs=json.loads(path.read_text());inputs['integrationProfile']='taku-branding-v1';path.write_text(json.dumps(inputs))
                target=next((product/'obj/PACKAGING/target_files_intermediates').glob('*.zip'))
                with zipfile.ZipFile(target) as archive:contents={name:archive.read(name) for name in archive.namelist()}
                contents['SYSTEM/build.prop']+=('ro.build.id=CP2A.260605.016\n'+('' if correct else brand)).encode()
                contents['SYSTEM_EXT/etc/build.prop']=(uri+(brand if correct else '')).encode()
                contents['PRODUCT/etc/build.prop']+=display.encode()
                with zipfile.ZipFile(target,'w') as archive:
                    for name,data in contents.items():archive.writestr(name,data)
                result=subprocess.run([sys.executable,str(ROOT/'image/verify-artifacts.py'),str(product),str(results)],capture_output=True,text=True)
                self.assertNotEqual(result.returncode,0)
                # The correct property partition reaches the independent APK
                # gate; this synthetic fixture is deliberately not an APK/ROM.
                self.assertIn('Missing platform Updater integration' if correct else 'product branding differs',result.stderr)
                self.assertFalse((results/'baseline-receipt.json').exists())
    def test_disabled_boot_verification_is_not_a_measurable_ota_baseline(self):
        for flags in (2,3,4):
            with self.subTest(flags=flags):
                p,r=self.invoke(vbmeta_flags=flags)
                self.assertNotEqual(p.returncode,0);self.assertIn('cannot measure OTA baseline',p.stderr)
                self.assertFalse((r/'baseline-receipt.json').exists())
    def variant_fixture(self,hardened,system='',system_ext='ro.adb.secure=1\n',extra=None,vbmeta_flags=0,variant='userdebug'):
        product,results=self.fixture(variant=variant,vbmeta_flags=vbmeta_flags)
        path=results/'run-input.json';inputs=json.loads(path.read_text());inputs['releaseHardened']=hardened
        path.write_text(json.dumps(inputs))
        target=next((product/'obj/PACKAGING/target_files_intermediates').glob('*.zip'))
        with zipfile.ZipFile(target) as archive:contents={name:archive.read(name) for name in archive.namelist()}
        contents['SYSTEM/build.prop']+=system.encode()
        contents['SYSTEM_EXT/etc/build.prop']=system_ext.encode()
        for name,data in (extra or {}).items():contents[name]=data.encode()
        with zipfile.ZipFile(target,'w') as archive:
            for name,data in contents.items():archive.writestr(name,data)
        result=subprocess.run([sys.executable,str(ROOT/'image/verify-artifacts.py'),str(product),str(results)],capture_output=True,text=True)
        return result,results
    def test_verity_flag_is_separate_from_boot_verification(self):
        p,r=self.invoke(vbmeta_flags=1);self.assertEqual(p.returncode,0,p.stderr)
        self.assertEqual(json.loads((r/'baseline-receipt.json').read_text())['signingEvidence']['vbmetaFlags'],1)
    def test_generic_system_with_tokay_product_vendor_is_accepted(self):
        p,r=self.invoke(system_device='generic');self.assertEqual(p.returncode,0,p.stderr)
        self.assertEqual(json.loads((r/'status.json').read_text())['identity']['productDevice'],'tokay')
    def test_generic_system_does_not_hide_wrong_vendor(self):
        p,r=self.invoke(system_device='generic',vendor_device='marble');self.assertNotEqual(p.returncode,0)
    def test_device_name_prefix_is_not_a_match(self):
        p,r=self.invoke(device='tokay_pro',system_device='generic');self.assertNotEqual(p.returncode,0)
    def test_eng_variant_is_rejected(self):
        p,r=self.invoke(variant='eng');self.assertNotEqual(p.returncode,0)
    def test_user_and_userdebug_variants_are_accepted(self):
        for variant, debuggable in (('user', '0'), ('userdebug', '1')):
            with self.subTest(variant=variant, debuggable=debuggable):
                p,r=self.invoke(variant=variant, debuggable=debuggable);self.assertEqual(p.returncode,0,p.stderr)
                self.assertEqual(json.loads((r/'status.json').read_text())['variant'],variant)
    def test_hardened_security_invariants_reject_regressions(self):
        p,_=self.invoke(variant='user', debuggable='1')
        self.assertNotEqual(p.returncode,0);self.assertIn('ro.debuggable=1',p.stderr)
        p,_=self.invoke(variant='userdebug', adb_secure='0')
        self.assertNotEqual(p.returncode,0);self.assertIn('ro.adb.secure=0',p.stderr)
        p,_=self.invoke(adb_secure='0')
        self.assertNotEqual(p.returncode,0);self.assertIn('ro.adb.secure=0',p.stderr)
        p,_=self.invoke(extra_entries={'SYSTEM_EXT/priv-app/TakuGodMode/TakuGodMode.apk':b'leak'})
        self.assertNotEqual(p.returncode,0);self.assertIn('dev/RE artifacts',p.stderr)
        p,_=self.invoke(extra_entries={'SYSTEM_EXT/bin/taku-rea-mcp':b'leak'})
        self.assertNotEqual(p.returncode,0);self.assertIn('dev/RE artifacts',p.stderr)
        for cam_path in ('SYSTEM_EXT/framework/taku-camera-effect.apk', 'SYSTEM_EXT/etc/init/taku-camera-effect.rc'):
            p,_=self.invoke(extra_entries={cam_path:b'leak'})
            self.assertNotEqual(p.returncode,0);self.assertIn('dev/RE artifacts',p.stderr)
        p,_=self.invoke(init_rc_text='service taku_magpie /system_ext/bin/magpie\n    seclabel u:r:su:s0\n')
        self.assertNotEqual(p.returncode,0);self.assertIn('u:r:su:s0',p.stderr)
        p,_=self.invoke(assistant_manifest=b'<manifest><receiver android:name=".JevTestTrigger"/></manifest>')
        self.assertNotEqual(p.returncode,0);self.assertIn('JevTestTrigger',p.stderr)

    def test_android_16_and_inconsistent_platform_versions_are_rejected(self):
        for release,sdk in [('16','36'),('17','36'),('16','37'),(None,'37'),('17',None)]:
            with self.subTest(release=release,sdk=sdk):
                p,r=self.invoke(release=release,sdk=sdk)
                self.assertNotEqual(p.returncode,0);self.assertIn('Wrong Android platform',p.stderr)
                self.assertFalse((r/'status.json').exists())
    def test_android_17_target_files_do_not_hide_an_old_or_unidentified_ota(self):
        for sdk in ['36',None]:
            with self.subTest(ota_sdk=sdk):
                p,r=self.invoke(ota_sdk=sdk)
                self.assertNotEqual(p.returncode,0);self.assertIn('Wrong OTA Android platform',p.stderr)
                self.assertFalse((r/'status.json').exists())
    def test_missing_boot_stack_is_rejected(self):
        for omitted in ('vendor_kernel_boot', 'pvmfw'):
            with self.subTest(omit=omitted):
                p,r=self.invoke(omit=omitted);self.assertNotEqual(p.returncode,0);self.assertIn('Missing images',p.stderr)

    def test_arb_metadata_and_previous_release_signing_gate(self):
        def avb_footer_image(rollback):
            hdr = bytearray(256)
            hdr[:4] = b'AVB0'
            struct.pack_into('>Q', hdr, 112, rollback)
            prefix = b'BOOT' * 32
            footer = struct.pack('>4sIIQQQ28s', b'AVBf', 1, 0, len(prefix), len(prefix), len(hdr), b'\0' * 28)
            return prefix + bytes(hdr) + footer

        extra_boot = {'IMAGES/pvmfw.img': avb_footer_image(42)}
        product, results = self.fixture(
            omit='pvmfw',
            vbmeta_rollback=12345,
            vendor_props_extra='ro.vendor.build.security_patch=2026-10-05\n',
            android_info='require board=tokay\nrequire version-bootloader=ripcurrent-15.4-12345678\n',
            extra_entries=extra_boot,
        )

        prev = results / 'prev-release-signing.json'
        def run_with_prev(data):
            prev.write_text(json.dumps(data))
            return subprocess.run(
                [sys.executable, str(ROOT / 'image/verify-artifacts.py'), str(product), str(results),
                 '--previous-release-signing', str(prev)],
                capture_output=True, text=True,
            )

        base_prev = {
            'platformSecurityPatch': '2026-10-01',
            'vendorSecurityPatch': '2026-08-05',
            'bootloaderVersion': 'ripcurrent-15.3-11111111',
            'avbRollbackIndices': {'pvmfw': 40, 'vbmeta': 12345},
        }
        ok = run_with_prev(base_prev)
        self.assertEqual(ok.returncode, 0, ok.stderr)
        receipt = json.loads((results / 'baseline-receipt.json').read_text())
        self.assertEqual(receipt['buildIdentity']['vendorSecurityPatch'], '2026-10-05')
        self.assertEqual(receipt['buildIdentity']['bootloaderVersion'], 'ripcurrent-15.4-12345678')
        self.assertEqual(receipt['signingEvidence']['avbRollbackIndices'], {'pvmfw': 42, 'vbmeta': 12345})
        self.assertTrue(receipt['arbVerification']['monotonic'])

        # Negative fail-closed cases.
        for label, bad_prev, needle in (
            ('spl-regression', {**base_prev, 'platformSecurityPatch': '2026-11-01'}, 'platformSecurityPatch regressed'),
            ('vspl-regression', {**base_prev, 'vendorSecurityPatch': '2026-11-05'}, 'vendorSecurityPatch regressed'),
            ('rb-regression', {**base_prev, 'avbRollbackIndices': {'pvmfw': 43, 'vbmeta': 12345}}, 'rollbackIndex decreased'),
            ('dropped-part', {**base_prev, 'avbRollbackIndices': {'vbmeta': 12345, 'boot': 1}}, 'dropped AVB partitions'),
            ('missing-vspl', {k: v for k, v in base_prev.items() if k != 'vendorSecurityPatch'}, 'vendorSecurityPatch'),
            ('missing-avb', {k: v for k, v in base_prev.items() if k != 'avbRollbackIndices'}, 'AVB rollback indices'),
        ):
            with self.subTest(case=label):
                (results / 'baseline-receipt.json').unlink(missing_ok=True)
                res = run_with_prev(bad_prev)
                self.assertNotEqual(res.returncode, 0)
                self.assertIn(needle, res.stderr)
                self.assertFalse((results / 'baseline-receipt.json').exists())

        # Missing vendorSecurityPatch in current target-files fails closed too.
        p2, r2 = self.fixture(vbmeta_rollback=12345)
        prev2 = r2 / 'prev.json'
        prev2.write_text(json.dumps(base_prev))
        res_missing_curr = subprocess.run(
            [sys.executable, str(ROOT / 'image/verify-artifacts.py'), str(p2), str(r2),
             '--previous-release-signing', str(prev2)],
            capture_output=True, text=True,
        )
        self.assertNotEqual(res_missing_curr.returncode, 0)
        self.assertIn('vendorSecurityPatch', res_missing_curr.stderr)
    def test_google_launcher_is_rejected(self):
        p,r=self.invoke(google=True);self.assertNotEqual(p.returncode,0);self.assertIn('Unexpected Google',p.stderr)
    def test_old_agent_package_is_rejected(self):
        p,r=self.invoke(stale_agent=True);self.assertNotEqual(p.returncode,0);self.assertIn('Agent package contents missing',p.stderr)
    def test_build_input_and_target_incremental_must_match(self):
        p,r=self.invoke(build_incremental='20261019010000')
        self.assertNotEqual(p.returncode,0);self.assertIn('run-input buildNumber',p.stderr)
        self.assertFalse((r/'baseline-receipt.json').exists())
    def test_run_input_is_required(self):
        p,r=self.invoke(run_input=False)
        self.assertNotEqual(p.returncode,0);self.assertIn('run-input.json',p.stderr)
    def test_missing_build_identity_cannot_be_used_as_a_baseline(self):
        for key in ['ro.build.version.incremental','ro.build.fingerprint','ro.build.date.utc','ro.build.version.security_patch']:
            with self.subTest(key=key):
                p,r=self.invoke(omit_identity=key)
                self.assertNotEqual(p.returncode,0);self.assertIn('Missing target-files build identity',p.stderr)
    def test_product_build_identity_cannot_conflict_with_system(self):
        p,r=self.invoke(product_incremental='another-build')
        self.assertNotEqual(p.returncode,0);self.assertIn('Product/system build identity differs',p.stderr)
    def test_android_17_ota_must_belong_to_the_same_build(self):
        for key,value in [('post-build','different-fingerprint'),('post-build-incremental','older-build'),
                          ('post-timestamp','1'),('post-security-patch-level','2026-09-01')]:
            for changed in [value,None]:
                with self.subTest(key=key,value=changed):
                    p,r=self.invoke(ota_changes={key:changed})
                    self.assertNotEqual(p.returncode,0);self.assertIn('OTA build identity differs',p.stderr)
                    self.assertFalse((r/'baseline-receipt.json').exists())
    def test_incremental_and_non_ab_packages_cannot_be_full_baselines(self):
        for changes in [{'pre-build':'old-fingerprint'},{'pre-build-incremental':'old-build'},{'ota-type':'BLOCK'},{'ota-type':None}]:
            with self.subTest(changes=changes):
                p,r=self.invoke(ota_changes=changes)
                self.assertNotEqual(p.returncode,0);self.assertFalse((r/'baseline-receipt.json').exists())
    def test_malformed_certificate_evidence_is_rejected(self):
        p,r=self.invoke(certificate='not a PEM certificate')
        self.assertNotEqual(p.returncode,0);self.assertIn('certificate evidence',p.stderr)
    def test_duplicate_trust_store_entries_are_rejected(self):
        # The vendor_boot recovery store that recovery refused with kDuplicateEntry.
        memory=io.BytesIO()
        with warnings.catch_warnings():
            warnings.simplefilter('ignore',UserWarning)
            with zipfile.ZipFile(memory,'w') as nested:
                nested.writestr('releasekey.x509.pem',AOSP_TEST_CERTIFICATE);nested.writestr('releasekey.x509.pem',AOSP_TEST_CERTIFICATE)
        store='VENDOR_BOOT/RAMDISK/system/etc/security/otacerts.zip'
        p,r=self.invoke(certificate=AOSP_TEST_CERTIFICATE,extra_entries={store:memory.getvalue()})
        self.assertNotEqual(p.returncode,0);self.assertIn('Duplicate OTA certificate entries in '+store,p.stderr)
        self.assertFalse((r/'baseline-receipt.json').exists())
    def test_repeated_trust_store_paths_are_rejected(self):
        # A reader by name sees only the last copy; the first, broken one could still reach the image.
        def store(*names):
            memory=io.BytesIO()
            with warnings.catch_warnings():
                warnings.simplefilter('ignore',UserWarning)
                with zipfile.ZipFile(memory,'w') as nested:
                    for name in names:nested.writestr(name,AOSP_TEST_CERTIFICATE)
            return memory.getvalue()
        path='VENDOR_BOOT/RAMDISK/system/etc/security/otacerts.zip'
        product,results=self.fixture(certificate=AOSP_TEST_CERTIFICATE,
                                     extra_entries={path:store('releasekey.x509.pem','releasekey.x509.pem')})
        with warnings.catch_warnings():
            warnings.simplefilter('ignore',UserWarning)
            with zipfile.ZipFile(product/'obj/PACKAGING/target_files_intermediates/target.zip','a') as target:
                target.writestr(path,store('releasekey.x509.pem'))
        p=subprocess.run([sys.executable,str(ROOT/'image/verify-artifacts.py'),str(product),str(results)],capture_output=True,text=True)
        self.assertNotEqual(p.returncode,0);self.assertIn('Duplicate OTA certificate stores in target-files: '+path,p.stderr)
        self.assertFalse((results/'baseline-receipt.json').exists())
    def test_declared_extra_trust_keys_are_rejected(self):
        for field in ('extra_recovery_keys','extra_ota_keys'):
            with self.subTest(field=field):
                p,r=self.invoke(misc_info_extra=field+'=vendor/lineage/build/target/product/security/lineage\n')
                self.assertNotEqual(p.returncode,0);self.assertIn('extra OTA/recovery trust keys: '+field,p.stderr)
                self.assertFalse((r/'baseline-receipt.json').exists())
    def test_receipt_fingerprints_only_the_certificate_actually_in_the_image(self):
        p,r=self.invoke(certificate=AOSP_TEST_CERTIFICATE);self.assertEqual(p.returncode,0,p.stderr)
        signing=json.loads((r/'baseline-receipt.json').read_text())['signingEvidence']
        self.assertEqual(signing['trustedOtaCertificates'],[{
            'archive':'SYSTEM/etc/security/otacerts.zip','certificate':'testkey.x509.pem',
            'derSha256':'a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc'}])
        self.assertFalse(signing['otaPackageSignatureVerified'])
    def test_receipt_preserves_identity_and_does_not_invent_signature_validation(self):
        p,r=self.invoke();self.assertEqual(p.returncode,0,p.stderr)
        receipt_bytes=(r/'baseline-receipt.json').read_bytes()
        receipt=json.loads(receipt_bytes)
        status=json.loads((r/'status.json').read_text())
        self.assertEqual(status['baselineReceipt'],{'path':str(r/'baseline-receipt.json'),'sha256':hashlib.sha256(receipt_bytes).hexdigest()})
        self.assertEqual(receipt['buildIdentity']['buildNumber'],BUILD_NUMBER)
        self.assertEqual(receipt['buildIdentity']['buildFingerprint'],BUILD_FINGERPRINT)
        self.assertEqual(receipt['fullOtas'][0]['metadata']['post-build-incremental'],BUILD_NUMBER)
        self.assertEqual(receipt['buildInput']['snapshotDigest'],'a'*64)
        self.assertEqual(receipt['signingEvidence']['trustedOtaCertificates'],[])
        for name in ['otaPackageSignatureVerified','payloadSignatureVerified','avbSignatureVerified']:
            self.assertFalse(receipt['signingEvidence'][name])
        self.assertFalse(receipt['incrementalOtaReady']);self.assertFalse(receipt['physicalDeviceVerified'])
        self.assertEqual(set(receipt['targetFilesMetadataSha256']),{'META/misc_info.txt','META/ab_partitions.txt','META/apkcerts.txt'})
    def test_package_pass_never_claims_phone_pass(self):
        p,r=self.invoke();self.assertEqual(p.returncode,0,p.stderr)
        d=json.loads((r/'status.json').read_text());self.assertFalse(d['physicalDeviceVerified']);self.assertFalse(d['coldBootVerified']);self.assertFalse(d['safeToFlashWithoutDeviceFirmwareAssessment'])
        self.assertEqual(d['identity']['androidRelease'],'17');self.assertEqual(d['identity']['androidSdk'],37)

    def test_reserved_size_in_misc_info_is_rejected_and_dynamic_layout_recorded(self):
        for bad_key in ('product_reserved_size', 'system_reserved_size', 'system_ext_reserved_size'):
            with self.subTest(bad_key=bad_key):
                product, results = self.fixture()
                target = next((product / 'obj/PACKAGING/target_files_intermediates').glob('*.zip'))
                with zipfile.ZipFile(target) as zf:
                    contents = {name: zf.read(name) for name in zf.namelist()}
                contents['META/misc_info.txt'] += f'{bad_key}=1188036608\n'.encode()
                with zipfile.ZipFile(target, 'w') as zf:
                    for name, data in contents.items():
                        zf.writestr(name, data)
                res = subprocess.run([sys.executable, str(ROOT / 'image/verify-artifacts.py'), str(product), str(results)],
                                     capture_output=True, text=True)
                self.assertNotEqual(res.returncode, 0)
                self.assertIn('Unexpected reserved size', res.stderr)
                self.assertFalse((results / 'baseline-receipt.json').exists())

        product, results = self.fixture(extra_entries={
            'IMAGES/system_other.img': b'system other fixture',
            'META/dynamic_partitions_info.txt': (
                'use_dynamic_partitions=true\n'
                'virtual_ab=true\n'
                'super_partition_alignment=1048576\n'
                'dynamic_partition_list=product system system_dlkm system_ext vendor vendor_dlkm\n'
                'super_partition_groups=google_dynamic_partitions\n'
                'super_google_dynamic_partitions_group_size=8527020032\n'
                'super_google_dynamic_partitions_partition_list=product system system_dlkm system_ext vendor vendor_dlkm\n'
                'super_partition_size=8531214336\n'
                'super_partition_error_limit=8006926336\n'
            ),
        })
        res = subprocess.run([sys.executable, str(ROOT / 'image/verify-artifacts.py'), str(product), str(results)],
                             capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, res.stderr)
        receipt = json.loads((results / 'baseline-receipt.json').read_text())
        self.assertTrue(receipt['partitionLayout']['withoutReservedSize'])
        factory = receipt['partitionLayout']['factorySuper']
        self.assertTrue(factory['includesSystemOther'])
        self.assertIn('system_other', factory['partitions'])
        self.assertEqual(factory['factorySuperUsedBytes'], 7 * 1048576)
class KernelDistributionBoundary(unittest.TestCase):
    def invoke(self,missing=False):
        temp=tempfile.TemporaryDirectory();self.addCleanup(temp.cleanup)
        base=pathlib.Path(temp.name);dist=base/'dist';dest=base/'kernel';results=base/'results'
        for p in [dist,dest,results]:p.mkdir()
        (dest/'system_dlkm.modules.load').write_text('kernel/arch/arm64/geniezone/gzvm.ko\n')
        (dist/'boot.img').write_bytes(b'fixture only')
        if not missing:(dist/'gzvm.ko').write_bytes(b'fixture only')
        p=subprocess.run([sys.executable,str(ROOT/'image/install-kernel.py'),str(dist),str(dest),str(results)],capture_output=True,text=True)
        return p,dest,results
    def test_missing_module_stops_installation(self):
        p,d,r=self.invoke(missing=True);self.assertNotEqual(p.returncode,0)
        self.assertIn('gzvm.ko',p.stderr);self.assertFalse((d/'boot.img').exists())
    def test_nested_module_name_and_provenance(self):
        p,d,r=self.invoke();self.assertEqual(p.returncode,0,p.stderr)
        self.assertTrue((d/'gzvm.ko').exists());self.assertTrue((d/'system_dlkm.modules.load').exists())
        record=json.loads((r/'kernel-artifacts.json').read_text())
        self.assertEqual(record['requiredModuleCount'],1);self.assertFalse(record['physicalDeviceVerified'])
if __name__=='__main__':unittest.main()
