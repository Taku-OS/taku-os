#!/usr/bin/env python3
"""Verify a completed Pixel 9 build; never equate archive presence with boot.

Runs the two verifier layers: image/core/verify-core-artifacts.py (Core modules,
platform signatures, 16 KB alignment, no device leakage, sizes) and
image/devices/tokay/verify-device-artifacts.py (tokay identity, partitions, OTA
device), then binds the build identity and OTA baseline into the receipt.
"""
import datetime,hashlib,io,json,pathlib,runpy,ssl,struct,sys,tempfile,zipfile
REPOSITORY=pathlib.Path(__file__).resolve().parents[1]
device_gate=runpy.run_path(str(REPOSITORY/'image/devices/tokay/verify-device-artifacts.py'),run_name='tokay_device_gate')
board_config_gate=runpy.run_path(str(REPOSITORY/'image/devices/tokay/board_config.py'),run_name='tokay_board_config_gate')
core_gate=runpy.run_path(str(REPOSITORY/'image/core/verify-core-artifacts.py'),run_name='core_gate')
EXPECTED_ANDROID_RELEASE='17'
EXPECTED_ANDROID_SDK='37'

WEB_APK = 'SYSTEM_EXT/app/TakuWebPreview/TakuWebPreview.apk'
WEB_CLI = 'SYSTEM_EXT/bin/taku-web'


def has_dex_class(apk, descriptor):
    return any(descriptor in apk.read(name) for name in apk.namelist()
               if name.startswith('classes') and name.endswith('.dex') and '/' not in name)


def verify_web_preview(archive, platform_sha256):
    """Verify the CLI's read-only code path, isolated identity and pinned offline dependencies."""
    try:
        if archive.read(WEB_CLI) != (REPOSITORY / 'system/web-preview/taku-web').read_bytes():
            raise SystemExit('Stale Web preview launcher')
        raw = archive.read(WEB_APK)
        cert = core_gate['apk_signer_certificate'](raw)
        if not cert or not platform_sha256 or hashlib.sha256(cert).hexdigest() == platform_sha256:
            raise SystemExit('Web preview requires a non-platform signing certificate')
        locked = json.loads((REPOSITORY / 'image/runtime-assets.lock.json').read_text())['assets']
        libraries = {}
        with zipfile.ZipFile(io.BytesIO(raw)) as apk:
            manifest = apk.read('AndroidManifest.xml')
            # Android binary XML string pools use UTF-8 or UTF-16LE. No uses-permission
            # variant or shared identity is allowed in the unprivileged renderer.
            if not any('manifest'.encode(encoding) in manifest for encoding in ('utf-8', 'utf-16le')):
                raise SystemExit('Missing Web preview manifest root')
            if any(token.encode(encoding) in manifest for encoding in ('utf-8', 'utf-16le')
                   for token in ('uses-permission', 'sharedUserId', 'android.permission.INTERNET')):
                raise SystemExit('Web preview must not request permissions or a shared UID')
            if not has_dex_class(apk, b'Lorg/agentos/webpreview/WebCli;'):
                raise SystemExit('Missing WebCli in Web preview APK')
            for name in ('assets/three.module.min.js', 'assets/three.core.min.js'):
                matches = [item for item in locked if item['path'] == 'system/web-preview/' + name]
                data = apk.read(name)
                libraries[name] = hashlib.sha256(data).hexdigest()
                if (len(matches) != 1 or matches[0]['bytes'] != len(data)
                        or matches[0]['sha256'] != libraries[name]):
                    raise SystemExit('Missing or stale Web preview library lock: ' + name)
        return {'apkSha256': hashlib.sha256(raw).hexdigest(), 'libraries': libraries,
                'certificateSha256': hashlib.sha256(cert).hexdigest()}
    except (KeyError, OSError, json.JSONDecodeError, zipfile.BadZipFile, core_gate['CoreViolation']) as error:
        raise SystemExit('Invalid Web preview integration: ' + str(error))


product=pathlib.Path(sys.argv[1]);results=pathlib.Path(sys.argv[2])
try:
    run_input_bytes=(results/'run-input.json').read_bytes()
    run_input=json.loads(run_input_bytes)
except (OSError,ValueError) as error:raise SystemExit('Missing or invalid build run-input.json: '+str(error))
build_number=run_input.get('buildNumber')
if isinstance(build_number,bool) or not isinstance(build_number,(str,int)) or not str(build_number).strip():
    raise SystemExit('Missing or invalid run-input buildNumber')
build_number=str(build_number)
packages=list((product/'obj/PACKAGING/target_files_intermediates').glob('*.zip'))
if len(packages)!=1:raise SystemExit('Expected one target-files package')
updater_integration=None
product_branding=None
branding_boot_properties=None
google_services_integration=None
google_apps_integration=None
carrier_defaults_integration=None
agent_ui_integration=None
web_preview_integration=None
release_variant_evidence=None
core_integration=None
device_integration=None
with zipfile.ZipFile(packages[0]) as archive:
    names=set(archive.namelist())
    audio_root=pathlib.Path(__file__).resolve().parents[1]/'system/audio-engine'
    if run_input.get('audioIntegration') or 'SYSTEM_EXT/priv-app/TakuAudioEngine/TakuAudioEngine.apk' in names:
        if run_input.get('audioIntegration') and run_input['audioIntegration']['lockSha256']!=hashlib.sha256((audio_root/'rom-input-lock.json').read_bytes()).hexdigest():
            raise SystemExit('Audio release lock differs from build input')
        audio=runpy.run_path(str(audio_root/'verify-rom.py'))
        audio['verify'](archive.read,archive.namelist(),json.loads((audio_root/'rom-input-lock.json').read_text()))
    flclash_root=pathlib.Path(__file__).resolve().parents[1]/'adapters/network-client'
    if 'SYSTEM_EXT/app/TakuPersonalProxy/TakuPersonalProxy.apk' in names:
        # A system app is never extracted; without these Android 17 crashes FlClash on launch.
        flclash=runpy.run_path(str(flclash_root/'prepare-rom.py'))
        flclash['verify_target_files'](archive,json.loads((flclash_root/'rom-jni-lock.json').read_text()))
    if not run_input.get('googleApps') and any('/TakuInternal' in name for name in names):
        raise SystemExit('Undeclared internal Google app content in an unscoped image')
    if archive.testzip():raise SystemExit('target-files archive failed CRC')
    def properties(path):
        return dict(line.split('=',1) for line in archive.read(path).decode().splitlines() if '=' in line and not line.startswith('#'))
    system=properties('SYSTEM/build.prop')
    product_props=properties('PRODUCT/etc/build.prop')
    vendor=properties('VENDOR/build.prop')
    device_gate['verify_identity'](system,product_props,vendor)
    build_type=system.get('ro.build.type')
    expected_variant=run_input.get('buildVariant')
    if build_type not in ('user','userdebug') or product_props.get('ro.product.build.type')!=build_type:
        raise SystemExit('Wrong target build variant')
    if expected_variant and build_type!=expected_variant:
        raise SystemExit(f'Target-files build variant {build_type} differs from requested {expected_variant}')
    for prop_name, prop_map in [('SYSTEM/build.prop', system), ('PRODUCT/etc/build.prop', product_props), ('VENDOR/build.prop', vendor)]:
        debuggable_val = prop_map.get('ro.debuggable')
        if build_type == 'user' and debuggable_val not in (None, '0'):
            raise SystemExit(f'Hardened user build must not set ro.debuggable={debuggable_val} ({prop_name})')
        adb_secure_val = prop_map.get('ro.adb.secure')
        if adb_secure_val == '0':
            raise SystemExit(f'Hardened build must not set ro.adb.secure={adb_secure_val} ({prop_name})')
    # This is the ROM platform contract, independent of the Agent APK's targetSdk.
    release=system.get('ro.build.version.release')
    sdk=system.get('ro.build.version.sdk')
    if release!=EXPECTED_ANDROID_RELEASE or sdk!=EXPECTED_ANDROID_SDK:
        raise SystemExit('Wrong Android platform: expected Android '+EXPECTED_ANDROID_RELEASE+
                         ' / API '+EXPECTED_ANDROID_SDK+', got release='+str(release)+' / API '+str(sdk))
    # Releasetools uses these independent properties. A Pixel fingerprint may
    # retain the stock build ID, so do not derive our incremental ID from it.
    build_props=['ro.build.version.incremental','ro.build.fingerprint',
                 'ro.build.date.utc','ro.build.version.security_patch']
    for key in build_props:
        if not system.get(key):raise SystemExit('Missing target-files build identity: '+key)
    if system['ro.build.version.incremental']!=build_number:
        raise SystemExit('Target-files build number differs from run-input buildNumber')
    if not system['ro.build.date.utc'].isdigit():raise SystemExit('Invalid target-files build timestamp')
    for key in build_props:
        if key in product_props and product_props[key]!=system[key]:
            raise SystemExit('Product/system build identity differs: '+key)
    identity={'systemDevice':system['ro.product.system.device'],'productDevice':product_props['ro.product.product.device'],
              'vendorDevice':vendor['ro.product.vendor.device'],'buildType':system['ro.build.type'],
              'buildTags':system.get('ro.build.tags'),'androidRelease':release,'androidSdk':int(sdk),
              'platformSecurityPatch':system['ro.build.version.security_patch'],
              'buildNumber':build_number,'buildFingerprint':system['ro.build.fingerprint'],
              'buildTimestamp':int(system['ro.build.date.utc'])}
    required_metadata=['META/misc_info.txt','META/ab_partitions.txt','META/apkcerts.txt']
    for entry in required_metadata:
        if entry not in names:raise SystemExit('Missing OTA baseline metadata: '+entry)
    misc_info=properties('META/misc_info.txt')
    if misc_info.get('ab_update')!='true':raise SystemExit('Target-files is not an A/B update baseline')
    try:
        board_config_evidence=board_config_gate['verify_target_files_misc_info'](misc_info)
    except ValueError as error:
        raise SystemExit(str(error))
    partition_layout=dict(board_config_evidence)
    if 'META/dynamic_partitions_info.txt' in names:
        import mixed_build as _mixed_build
        try:
            _tokay_pack=_mixed_build.load_device('tokay')
            _,_dyn_total,_dyn_limit,_factory_super=_mixed_build.dynamic_layout(archive,misc_info,_tokay_pack)
            partition_layout['expandedDynamicBytes']=_dyn_total
            partition_layout['dynamicErrorLimitBytes']=_dyn_limit
            partition_layout['factorySuper']=_factory_super
        except ValueError as error:
            raise SystemExit(str(error))
    ab_partitions=archive.read('META/ab_partitions.txt').decode().split()
    if not ab_partitions:raise SystemExit('Empty OTA baseline A/B partition list')
    metadata_hashes={entry:hashlib.sha256(archive.read(entry)).hexdigest() for entry in required_metadata}
    signing_evidence={
        'declaredDefaultCertificate':misc_info.get('default_system_dev_certificate'),
        'declaredAvbEnabled':misc_info.get('avb_enable'),
        'declaredAvbAlgorithm':misc_info.get('avb_vbmeta_algorithm'),
        'trustedOtaCertificates':[],
        # These public certificates describe image trust, not proof that an
        # OTA's ZIP footer, payload or AVB signature was actually verified.
        'otaPackageSignatureVerified':False,'payloadSignatureVerified':False,
        'avbSignatureVerified':False,
    }
    trust_stores=[n for n in archive.namelist() if n.endswith('/etc/security/otacerts.zip')]
    # A repeated path would be read as its last copy only, hiding a broken store the image may hold.
    repeated_stores=sorted({n for n in trust_stores if trust_stores.count(n)>1})
    if repeated_stores:raise SystemExit('Duplicate OTA certificate stores in target-files: '+', '.join(repeated_stores))
    for entry in sorted(trust_stores):
        try:
            with zipfile.ZipFile(io.BytesIO(archive.read(entry))) as certificates:
                # Recovery's libziparchive refuses a trust store with a repeated entry (kDuplicateEntry).
                if len(certificates.namelist())!=len(set(certificates.namelist())):
                    raise SystemExit('Duplicate OTA certificate entries in '+entry)
                for certificate in sorted(n for n in certificates.namelist() if not n.endswith('/')):
                    der=ssl.PEM_cert_to_DER_cert(certificates.read(certificate).decode('ascii'))
                    signing_evidence['trustedOtaCertificates'].append({
                        'archive':entry,'certificate':certificate,'derSha256':hashlib.sha256(der).hexdigest()})
        except (zipfile.BadZipFile,UnicodeError,ValueError) as error:
            raise SystemExit('Invalid target-files OTA certificate evidence: '+str(error))
    device_integration=device_gate['verify_archive'](archive)
    with archive.open('IMAGES/vbmeta.img') as image:vbmeta_header=image.read(256)
    if len(vbmeta_header)!=256 or vbmeta_header[:4]!=b'AVB0':
        raise SystemExit('Invalid root vbmeta header')
    vbmeta_flags=struct.unpack_from('>I',vbmeta_header,120)[0]
    if vbmeta_flags & ~1:
        raise SystemExit('Root vbmeta disables boot verification or has unsupported flags; cannot measure OTA baseline')
    signing_evidence['vbmetaFlags']=vbmeta_flags
    # dev / release-preview / user (image/release_variant.py). Candidates recorded before
    # the switch existed carry no releaseHardened and keep hardened defaults from main.
    is_hardened=True if build_type=='user' else run_input.get('releaseHardened',True)
    if 'releaseHardened' in run_input:
        if not isinstance(run_input['releaseHardened'],bool):
            raise SystemExit('Invalid run-input releaseHardened')
        import release_variant
        try:
            release_variant_evidence=release_variant.verify_target_files(
                archive.read,names,run_input['releaseHardened'],misc_info,vbmeta_flags,build_variant=build_type)
        except ValueError as error:
            raise SystemExit(str(error))
    if is_hardened:
        forbidden_dev_tokens=('TakuGodMode','taku-godmode','taku-adb','taku-rea','rea-provider','rea-pack.conf','codex.tar.gz','code-mode-host.tar.gz','taku-camera-effect')
        dev_leaks=[n for n in names if any(tok in n for tok in forbidden_dev_tokens)]
        if dev_leaks:raise SystemExit('Hardened build must not include dev/RE artifacts: '+str(dev_leaks))
    for init_rc in sorted(n for n in names if n.startswith('SYSTEM_EXT/etc/init/') and n.endswith('.rc')):
        if not is_hardened and init_rc.endswith('/taku-godmode.rc'):
            continue
        rc_text=archive.read(init_rc).decode('utf-8',errors='replace')
        if 'u:r:su:s0' in rc_text or 'seclabel u:r:su:' in rc_text:
            raise SystemExit('Hardened init rc must not reference u:r:su:s0: '+init_rc)
    # Core modules (including gesture navigation as the default mode), platform
    # signer consistency, 16 KB alignment, device leakage and sizes. The platform
    # key is the one in this build tree; release keys are bound per product line
    # by image/core/signing_keys.py after signing.
    if run_input.get('acpPreinstall') is False:
        for name in ('downloads.txt', 'modules.tree'):
            pins = 'SYSTEM_EXT/etc/taku-acp/' + name
            staged = REPOSITORY / 'adapters/multi-runtime/downloads/rom' / name
            if pins not in archive.namelist() or not staged.is_file() or archive.read(pins) != staged.read_bytes():
                raise SystemExit('On-demand ACP pins differ from the frozen build input: ' + name)
    platform_certificate=pathlib.Path.cwd()/'build/make/target/product/security/platform.x509.pem'
    expected_platform=None
    if platform_certificate.is_file():
        expected_platform=hashlib.sha256(ssl.PEM_cert_to_DER_cert(platform_certificate.read_text())).hexdigest()
    try:
        core_integration=core_gate['verify_archive'](
            archive,expected_platform_sha256=expected_platform,
            tryon_preinstall=bool(run_input.get('tryonPreinstall')))
    except core_gate['CoreViolation'] as error:
        raise SystemExit(str(error))
    # Package presence alone does not prove that this source snapshot's Agent was built.
    repository=REPOSITORY
    # Historical baselines did not contain the independent Home APK. New frozen
    # inputs declare it explicitly; omission from either the image or run-input
    # must not silently fall back to the old native home.
    input_manifest=repository/'input-manifest.json'
    inputs = {item['path'] for item in json.loads(input_manifest.read_text())['files']} if input_manifest.is_file() else set()
    agent_ui_declared = 'system/agent-app/out/TakuAgent.apk' in inputs
    surf_entries=('SYSTEM_EXT/app/TakuSurf/TakuSurf.apk',
                  'SYSTEM_EXT/overlay/TakuSurfBrowserOverlay.apk')
    surf_declared = 'system/taku-surf/Android.bp' in inputs
    if surf_declared or any(entry in names for entry in surf_entries):
        for entry in surf_entries:
            if entry not in names or not archive.getinfo(entry).file_size:
                raise SystemExit('Missing Taku Surf integration: '+entry)
    if agent_ui_declared or run_input.get('agentUi') or 'SYSTEM_EXT/app/TakuAgent/TakuAgent.apk' in names:
        ui_gate=runpy.run_path(str(repository/'image/agent_ui.py'))
        agent_ui_integration=ui_gate['verify_archive'](
            repository, archive, pathlib.Path.cwd()/'out/host/linux-x86/bin', results)
        if run_input.get('agentUi')!=ui_gate['input_identity'](ui_gate['load_lock'](repository)):
            raise SystemExit('New Home APK run-input differs from frozen input lock')
    expected_root=repository/'system/assistant'
    skill_root = 'assets/skills/taku-app-development/'
    assistant_assets = ['assets/native/protocol.json', skill_root + 'SKILL.md',
                        skill_root + 'references/native.md', 'res/raw/taku_harness.json']
    if 'system/web-preview/Android.bp' in inputs or WEB_APK in names or WEB_CLI in names:
        web_preview_integration = verify_web_preview(archive, core_integration['signatures']['platformCertificateSha256'])
        assistant_assets.append(skill_root + 'references/web.md')
    music_skill = 'assets/skills/taku-music-widgets/SKILL.md'
    if (expected_root / music_skill).is_file():
        assistant_assets.append(music_skill)
    # Historical input snapshots predate the ROM menu kit.
    kit_manifest = repository / 'image/app-kit-files.txt'
    if kit_manifest.is_file():
        assistant_assets.append(skill_root + 'references/menu-scan.md')
        for name in kit_manifest.read_text().splitlines():
            entry = 'SYSTEM_EXT/etc/taku/app-kit/' + name
            if entry not in names or archive.read(entry) != (repository / 'tooling/app-kit' / name).read_bytes():
                raise SystemExit('Missing or stale Menu App image file: ' + entry)
    asset_hashes={}
    apk_name=next(n for n in names if n.endswith('/TakuAssistant.apk'))
    try:
        with zipfile.ZipFile(io.BytesIO(archive.read(apk_name))) as apk:
            manifest_bytes=apk.read('AndroidManifest.xml')
            if b'JevTestTrigger' in manifest_bytes or 'JevTestTrigger'.encode('utf-16le') in manifest_bytes:
                raise SystemExit('Hardened TakuAssistant.apk must not export JevTestTrigger')
            aapt2=pathlib.Path.cwd()/'out/host/linux-x86/bin/aapt2'
            if aapt2.is_file():
                with tempfile.NamedTemporaryFile(suffix='.apk',dir=results) as tmp_apk:
                    tmp_apk.write(archive.read(apk_name));tmp_apk.flush()
                    xmltree=__import__('subprocess').check_output([str(aapt2),'dump','xmltree',tmp_apk.name,'--file','AndroidManifest.xml'],text=True,errors='replace')
                    if 'JevTestTrigger' in xmltree:
                        raise SystemExit('Hardened TakuAssistant.apk must not declare JevTestTrigger')
            if web_preview_integration and not has_dex_class(apk, b'Lorg/agentos/assistant/WebPreviewGateway;'):
                raise SystemExit('Missing WebPreviewGateway in TakuAssistant')
            for entry in assistant_assets:
                actual=apk.read(entry)
                if actual!=(expected_root/entry).read_bytes():raise SystemExit('Agent asset differs from immutable source: '+entry)
                asset_hashes[entry]=hashlib.sha256(actual).hexdigest()
        broker_name=next(n for n in names if n.endswith('/agentos-task-broker.jar'))
        with zipfile.ZipFile(io.BytesIO(archive.read(broker_name))) as broker:
            dex=broker.read('classes.dex')
            for runtime_class in ['TurnProcesses','HarnessContext','SkillCommunity','NativeBridge','PhoneNativeTools','ModelConnection']:
                if ('Lorg/agentos/lab/'+runtime_class+';').encode() not in dex:
                    raise SystemExit('Missing current Agent runtime class: '+runtime_class)
    except (zipfile.BadZipFile,KeyError) as error:raise SystemExit('Current Agent package contents missing: '+str(error))
    if 'SYSTEM/etc/resolv.conf' in names:
        raise SystemExit('Core resolver configuration must not be installed in system')
    if ('SYSTEM_EXT/etc/resolv.conf' not in names
            or b'nameserver 127.0.0.1' not in archive.read('SYSTEM_EXT/etc/resolv.conf')):
        raise SystemExit('Missing loopback resolver configuration')
    if run_input.get('integrationProfile') in ('updater-canary','taku-branding-v1'):
        branded=run_input['integrationProfile']=='taku-branding-v1'
        helper=runpy.run_path(str(pathlib.Path(__file__).parent/('apply-product-branding.py' if branded else 'apply-updater-patches.py')),run_name='updater_artifact_verifier')
        if branded:
            import product_branding as branding
            config,_,_=helper['load_contract']()
            product_branding=branding.build_identity(config,build_number)
            try:
                branding_boot_properties=branding.verify_boot_properties(archive,product_branding)
            except ValueError as error:
                raise SystemExit('Target-files product branding differs from immutable source: '+str(error))
            contract={'uri':helper['BASE']['URI']}
        else:
            contract,_=helper['load_contract'](pathlib.Path(__file__).parent/'updater/manifest.json')
        ext_props=properties('SYSTEM_EXT/etc/build.prop')
        if ext_props.get('lineage.updater.uri')!=contract['uri']:
            raise SystemExit('Updater canary URI differs from immutable integration contract')
        apk_entry='SYSTEM_EXT/priv-app/Updater/Updater.apk'
        if apk_entry not in names:raise SystemExit('Missing platform Updater integration')
        raw=archive.read(apk_entry)
        with tempfile.TemporaryDirectory(prefix='updater-apk-',dir=results) as temporary:
            apk=pathlib.Path(temporary)/'Updater.apk';apk.write_bytes(raw)
            apk_proof=helper['verify_apk'](pathlib.Path.cwd(),apk,results)
        updater_integration={
            'uri':contract['uri'],'versionCode':config['updaterVersionCode'] if branded else 2,'apkEntry':apk_entry,
            'apkSha256':hashlib.sha256(raw).hexdigest(),'apkBytes':len(raw),
            'platformCertificateSha256':apk_proof['platformCertificateSha256'],
            'manifestSha256':apk_proof['manifestSha256'],
            'sourceEvidenceSha256':hashlib.sha256((results/'updater-integration.json').read_bytes()).hexdigest(),
            'apkEvidenceSha256':hashlib.sha256((results/'updater-apk-verification.json').read_bytes()).hexdigest(),
            'apkSignatureVerified':True,'physicalDeviceVerified':False,
        }
    if 'googleServices' in run_input:
        import google_services
        google_services_integration=google_services.verify_artifacts(
            archive,results,run_input,pathlib.Path.cwd()/'out/host/linux-x86/bin/aapt2')
    if 'googleApps' in run_input:
        import google_apps
        google_apps_integration=google_apps.verify_artifacts(
            archive,results,run_input,pathlib.Path.cwd()/'out/host/linux-x86/bin/aapt2')
    if 'carrierDefaults' in run_input:
        import carrier_defaults
        carrier_defaults_integration=carrier_defaults.verify_archive(archive,results,run_input)
    prohibited=['NexusLauncher','Gemini']+([] if google_services_integration else ['Velvet'])
    forbidden=[n for n in names if n.endswith('.apk') and any(p in n for p in prohibited)]
    if forbidden:raise SystemExit('Unexpected Google launcher/assistant packages: '+str(forbidden))
    firmware=[n for n in names if n.startswith('RADIO/')]
if product_branding:
    ota=[product/product_branding['fullOtaFileName']]
    if not ota[0].is_file() or ota[0].is_symlink():raise SystemExit('Missing completed branded full OTA')
else:
    ota=list(dict.fromkeys(list(product.glob('*ota*.zip'))+list(product.glob('lineage-*.zip'))+list(product.glob('taku-*.zip'))))
if not ota:raise SystemExit('Missing OTA package')
ota_metadata={}
for p in ota:
    with zipfile.ZipFile(p) as archive:
        if archive.testzip():raise SystemExit('OTA archive failed CRC')
        metadata=dict(line.split('=',1) for line in archive.read('META-INF/com/android/metadata').decode().splitlines() if '=' in line)
        device_gate['verify_ota_metadata'](metadata)
        if metadata.get('post-sdk-level')!=EXPECTED_ANDROID_SDK:
            raise SystemExit('Wrong OTA Android platform: expected post-sdk-level='+EXPECTED_ANDROID_SDK+
                             ', got '+str(metadata.get('post-sdk-level')))
        if metadata.get('ota-type')!='AB':raise SystemExit('Expected a full A/B OTA package')
        if 'pre-build' in metadata or 'pre-build-incremental' in metadata:
            raise SystemExit('Incremental OTA cannot serve as the full-image baseline')
        expected_metadata={
            'post-build':system['ro.build.fingerprint'],
            'post-build-incremental':build_number,
            'post-timestamp':system['ro.build.date.utc'],
            'post-security-patch-level':system['ro.build.version.security_patch'],
        }
        for key,expected in expected_metadata.items():
            if metadata.get(key)!=expected:
                raise SystemExit('OTA build identity differs from target-files: '+key+' in '+p.name)
        if 'payload.bin' not in archive.namelist():raise SystemExit('Missing A/B OTA payload')
        ota_metadata[str(p)]={key:metadata[key] for key in ['ota-type','pre-device','post-sdk-level',*expected_metadata]}
files=[packages[0]]+ota
records=[]
for p in dict.fromkeys(files):
    h=hashlib.sha256()
    with p.open('rb') as f:
        for chunk in iter(lambda:f.read(8*1024*1024),b''):h.update(chunk)
    records.append({'path':str(p),'bytes':p.stat().st_size,'sha256':h.hexdigest()})
state={'phase':'artifact-verified','updatedAt':datetime.datetime.now(datetime.timezone.utc).isoformat(),'romBuilt':True,'target':'tokay','variant':build_type,'artifacts':records,'firmwareEntries':firmware,'physicalDeviceVerified':False,'coldBootVerified':False,'safeToFlashWithoutDeviceFirmwareAssessment':False,'signing':'development build; certificate evidence in baseline receipt; OTA/payload/AVB signatures not verified','security':'enforcing taku sepolicy domains (no u:r:su:s0 persistent services)'}
state['identity']=identity
state['agentAssetsSha256']=asset_hashes
receipt={
    'schema':'taku.image-baseline/1','verifiedAt':state['updatedAt'],
    'buildIdentity':identity,
    'buildInput':{key:run_input.get(key) for key in ['buildNumber','snapshotDigest','sourceCommit']},
    'runInputSha256':hashlib.sha256(run_input_bytes).hexdigest(),
    'targetFiles':records[0],
    'fullOtas':[dict(record,metadata=ota_metadata[record['path']]) for record in records[1:]],
    'targetFilesMetadataSha256':metadata_hashes,'abPartitions':ab_partitions,
    'signingEvidence':signing_evidence,
    'physicalDeviceVerified':False,'coldBootVerified':False,'incrementalOtaReady':False,
    'remainingValidation':['OTA/payload/AVB signature verification',
                           'Install and boot this exact full-image candidate',
                           'Validate a future incremental package against this preserved baseline'],
}
if updater_integration:receipt['updaterIntegration']=updater_integration
if product_branding:receipt['productBranding']=product_branding
if branding_boot_properties:receipt['productBrandingBootProperties']=branding_boot_properties
if google_services_integration:receipt['googleServicesIntegration']=google_services_integration
if google_apps_integration:receipt['googleAppsIntegration']=google_apps_integration
if carrier_defaults_integration:receipt['carrierDefaultsIntegration']=carrier_defaults_integration
if agent_ui_integration:receipt['agentUiIntegration']=agent_ui_integration
if web_preview_integration:receipt['webPreviewIntegration']=web_preview_integration
if release_variant_evidence:
    receipt['releaseVariant']=release_variant_evidence
    state['releaseVariant']=release_variant_evidence['variant']
receipt['coreVerification']=core_integration
receipt['deviceVerification']=device_integration
receipt['partitionLayout']=partition_layout
receipt_path=results/'baseline-receipt.json'
receipt_bytes=(json.dumps(receipt,indent=2)+'\n').encode()
temporary=receipt_path.with_suffix('.tmp');temporary.write_bytes(receipt_bytes);temporary.replace(receipt_path)
state['baselineReceipt']={'path':str(receipt_path),'sha256':hashlib.sha256(receipt_bytes).hexdigest()}
(results/'status.json').write_text(json.dumps(state,indent=2)+'\n')
print(json.dumps(state,indent=2))
