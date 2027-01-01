#!/usr/bin/env python3
"""Verify a completed Pixel 9 build; never equate archive presence with boot.

Runs the two verifier layers: image/core/verify-core-artifacts.py (Core modules,
platform signatures, 16 KB alignment, no device leakage, sizes) and
image/devices/tokay/verify-device-artifacts.py (tokay identity, partitions, OTA
device), then binds the build identity and OTA baseline into the receipt.
"""
import argparse,datetime,hashlib,io,json,pathlib,re,runpy,ssl,struct,sys,tempfile,zipfile
REPOSITORY=pathlib.Path(__file__).resolve().parents[1]
device_gate=runpy.run_path(str(REPOSITORY/'image/devices/tokay/verify-device-artifacts.py'),run_name='tokay_device_gate')
board_config_gate=runpy.run_path(str(REPOSITORY/'image/devices/tokay/board_config.py'),run_name='tokay_board_config_gate')
core_gate=runpy.run_path(str(REPOSITORY/'image/core/verify-core-artifacts.py'),run_name='core_gate')
EXPECTED_ANDROID_RELEASE='17'
EXPECTED_ANDROID_SDK='37'

WEB_APK = 'SYSTEM_EXT/app/TakuWebPreview/TakuWebPreview.apk'
WEB_CLI = 'SYSTEM_EXT/bin/taku-web'
NSH_GENUI_APK = 'SYSTEM_EXT/app/TakuNshGenUi/TakuNshGenUi.apk'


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


def verify_nsh_genui(archive, platform_sha256):
    """Verify isolated non-privileged NSH GenUI APK identity, zero network perms, and assets."""
    try:
        raw = archive.read(NSH_GENUI_APK)
        cert = core_gate['apk_signer_certificate'](raw)
        if not cert or not platform_sha256 or hashlib.sha256(cert).hexdigest() == platform_sha256:
            raise SystemExit('NSH GenUI requires a non-platform signing certificate')
        with zipfile.ZipFile(io.BytesIO(raw)) as apk:
            manifest = apk.read('AndroidManifest.xml')
            if not any('manifest'.encode(encoding) in manifest for encoding in ('utf-8', 'utf-16le')):
                raise SystemExit('Missing NSH GenUI manifest root')
            if any(token.encode(encoding) in manifest for encoding in ('utf-8', 'utf-16le')
                   for token in ('sharedUserId', 'android.permission.INTERNET', 'android.permission.ACCESS_NETWORK_STATE')):
                raise SystemExit('NSH GenUI must not request network permissions or a shared UID')
            for desc in (b'Lorg/agentos/nshgenui/CompilerProvider;', b'Lorg/agentos/nshgenui/RenderHostProvider;'):
                if not has_dex_class(apk, desc):
                    raise SystemExit('Missing NSH GenUI component in APK: ' + desc.decode())
            if 'assets/taku-ui/index.tsx' not in apk.namelist():
                raise SystemExit('Missing bundled taku-ui in NSH GenUI APK')
            required_libs = ('lib/arm64-v8a/libnsh.so', 'lib/arm64-v8a/libtaku_nsh_compiler.so')
            for lib in required_libs:
                if lib not in apk.namelist():
                    raise SystemExit('Missing NSH GenUI native library in APK: ' + lib)
                info = apk.getinfo(lib)
                if info.file_size <= 0 or info.compress_type != zipfile.ZIP_STORED:
                    raise SystemExit('NSH GenUI native library must be stored uncompressed in APK: ' + lib)
        return {'apkSha256': hashlib.sha256(raw).hexdigest(),
                'certificateSha256': hashlib.sha256(cert).hexdigest(),
                'nativeLibraries': list(required_libs)}
    except (KeyError, OSError, zipfile.BadZipFile, core_gate['CoreViolation']) as error:
        raise SystemExit('Invalid NSH GenUI integration: ' + str(error))


def _parse_security_patch(value, label):
    if not isinstance(value, str) or not re.fullmatch(r'\d{4}-\d{2}-\d{2}', value):
        raise SystemExit(f'Missing or invalid {label}: {value!r}')
    try:
        datetime.date.fromisoformat(value)
    except ValueError as error:
        raise SystemExit(f'Invalid calendar date for {label}: {value!r}') from error
    return value


def _extract_bootloader_version(android_info, misc_info, vendor):
    if android_info:
        for line in android_info.splitlines():
            stripped = line.strip()
            if not stripped or stripped.startswith('#'):
                continue
            match = re.fullmatch(r'(?:require\s+)?version-bootloader\s*=\s*(.+)', stripped)
            if match and match.group(1).strip():
                return match.group(1).strip()
    for candidate in (misc_info.get('bootloader_version'), vendor.get('ro.build.expect.bootloader'),
                      vendor.get('ro.bootloader')):
        if isinstance(candidate, str) and candidate.strip():
            return candidate.strip()
    return None


def _avb_rollback_index(raw_bytes):
    size = len(raw_bytes)
    if size < 256 or raw_bytes[:4] == b'\x3a\xff\x26\xed':
        return None
    offset = 0
    if raw_bytes[-64:-60] == b'AVBf':
        vbmeta_offset, vbmeta_size = struct.unpack_from('>QQ', raw_bytes, size - 64 + 20)
        if vbmeta_offset + vbmeta_size > size - 64 or vbmeta_size < 256:
            return None
        offset = vbmeta_offset
    if raw_bytes[offset:offset + 4] != b'AVB0':
        return None
    return struct.unpack_from('>Q', raw_bytes, offset + 112)[0]


def _extract_avb_rollback_indices(archive, names):
    indices = {}
    for entry in sorted(n for n in names if n.startswith('IMAGES/') and n.endswith('.img')):
        part = entry[len('IMAGES/'):-len('.img')]
        if not part or '/' in part:
            continue
        with archive.open(entry) as stream:
            head = stream.read(256)
            if len(head) < 256:
                continue
            if head[:4] == b'AVB0':
                indices[part] = struct.unpack_from('>Q', head, 112)[0]
                continue
            # Check trailing AVBf footer for chained/boot images without reading huge partitions unnecessarily.
            info = archive.getinfo(entry)
            if info.file_size <= 160 * 1024 * 1024:
                stream.seek(0)
                idx = _avb_rollback_index(stream.read())
                if idx is not None:
                    indices[part] = idx
    return dict(sorted(indices.items()))


def _read_previous_rollback_map(record):
    nodes_map = None
    explicit_map = None
    if record.get('avb') is not None:
        avb = record['avb']
        if not isinstance(avb, dict) or not isinstance(avb.get('nodes'), list) or not avb['nodes']:
            raise SystemExit('Previous release-signing.json is missing avb.nodes for ARB check')
        nodes_map = {}
        for node in avb['nodes']:
            if not isinstance(node, dict):
                raise SystemExit('Previous release-signing.json contains malformed AVB node')
            part = node.get('partition')
            idx = node.get('rollbackIndex')
            if not isinstance(part, str) or not part or type(idx) is not int or idx < 0:
                raise SystemExit(f'Previous release-signing.json has invalid AVB rollbackIndex for {part!r}: {idx!r}')
            if part in nodes_map:
                raise SystemExit(f'Previous release-signing.json has duplicate AVB node: {part}')
            nodes_map[part] = idx
        nodes_map = dict(sorted(nodes_map.items()))
    if record.get('avbRollbackIndices') is not None:
        raw_map = record['avbRollbackIndices']
        if not isinstance(raw_map, dict) or not raw_map:
            raise SystemExit('Previous release-signing.json has invalid or empty avbRollbackIndices')
        explicit_map = {}
        for part, idx in raw_map.items():
            if not isinstance(part, str) or not part or type(idx) is not int or idx < 0:
                raise SystemExit(f'Previous release-signing.json has invalid avbRollbackIndices[{part!r}]: {idx!r}')
            explicit_map[part] = idx
        explicit_map = dict(sorted(explicit_map.items()))
    if nodes_map is not None and explicit_map is not None and nodes_map != explicit_map:
        raise SystemExit('Previous release-signing.json avbRollbackIndices disagrees with avb.nodes')
    result = nodes_map if nodes_map is not None else explicit_map
    if not result:
        raise SystemExit('Previous release-signing.json is missing AVB rollback indices for ARB check')
    return result


def verify_arb_against_previous(previous_path, current_spl, current_vspl, current_bootloader, current_rollbacks):
    try:
        raw = previous_path.read_bytes()
        previous = json.loads(raw.decode('utf-8'))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as error:
        raise SystemExit(f'Missing or invalid previous release-signing.json: {error}')
    if not isinstance(previous, dict):
        raise SystemExit('Previous release-signing.json must be a JSON object')
    prev_spl = _parse_security_patch(previous.get('platformSecurityPatch'), 'previous platformSecurityPatch')
    curr_spl = _parse_security_patch(current_spl, 'current platformSecurityPatch')
    if curr_spl < prev_spl:
        raise SystemExit(f'ARB violation: platformSecurityPatch regressed ({prev_spl} -> {curr_spl})')
    prev_vspl = _parse_security_patch(previous.get('vendorSecurityPatch'), 'previous vendorSecurityPatch')
    curr_vspl = _parse_security_patch(current_vspl, 'current vendorSecurityPatch')
    if curr_vspl < prev_vspl:
        raise SystemExit(f'ARB violation: vendorSecurityPatch regressed ({prev_vspl} -> {curr_vspl})')
    prev_rb = _read_previous_rollback_map(previous)
    if not current_rollbacks:
        raise SystemExit('ARB violation: current build is missing AVB rollback indices')
    missing = sorted(set(prev_rb) - set(current_rollbacks))
    if missing:
        raise SystemExit('ARB violation: current build dropped AVB partitions: ' + ', '.join(missing))
    for part in sorted(prev_rb):
        if current_rollbacks[part] < prev_rb[part]:
            raise SystemExit(
                f'ARB violation: AVB rollbackIndex decreased for {part} ({prev_rb[part]} -> {current_rollbacks[part]})'
            )
    return {
        'previousReleaseSigningPath': str(previous_path),
        'previousReleaseSigningSha256': hashlib.sha256(raw).hexdigest(),
        'previousPlatformSecurityPatch': prev_spl,
        'platformSecurityPatch': curr_spl,
        'previousVendorSecurityPatch': prev_vspl,
        'vendorSecurityPatch': curr_vspl,
        'previousBootloaderVersion': previous.get('bootloaderVersion'),
        'bootloaderVersion': current_bootloader,
        'avbPartitionsChecked': sorted(prev_rb),
        'addedAvbPartitions': sorted(set(current_rollbacks) - set(prev_rb)),
        'monotonic': True,
    }


cli_parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
cli_parser.add_argument('product', type=pathlib.Path)
cli_parser.add_argument('results', type=pathlib.Path)
cli_parser.add_argument('--previous-release-signing', type=pathlib.Path)
cli_args = cli_parser.parse_args()
product=cli_args.product;results=cli_args.results
previous_release_signing=cli_args.previous_release_signing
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
nsh_genui_integration=None
release_variant_evidence=None
core_integration=None
device_integration=None
arb_verification=None
vendor_security_patch=None
bootloader_version=None
avb_rollback_indices={}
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
    vendor_security_patch=(vendor.get('ro.vendor.build.security_patch') or '').strip() or None
    android_info=archive.read('OTA/android-info.txt').decode('utf-8',errors='replace') if 'OTA/android-info.txt' in names else None
    identity={'systemDevice':system['ro.product.system.device'],'productDevice':product_props['ro.product.product.device'],
              'vendorDevice':vendor['ro.product.vendor.device'],'buildType':system['ro.build.type'],
              'buildTags':system.get('ro.build.tags'),'androidRelease':release,'androidSdk':int(sdk),
              'platformSecurityPatch':system['ro.build.version.security_patch'],
              'buildNumber':build_number,'buildFingerprint':system['ro.build.fingerprint'],
              'buildTimestamp':int(system['ro.build.date.utc'])}
    if vendor_security_patch:
        identity['vendorSecurityPatch']=vendor_security_patch
    required_metadata=['META/misc_info.txt','META/ab_partitions.txt','META/apkcerts.txt']
    for entry in required_metadata:
        if entry not in names:raise SystemExit('Missing OTA baseline metadata: '+entry)
    misc_info=properties('META/misc_info.txt')
    bootloader_version=_extract_bootloader_version(android_info,misc_info,vendor)
    if bootloader_version:
        identity['bootloaderVersion']=bootloader_version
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
    avb_rollback_indices=_extract_avb_rollback_indices(archive,names)
    signing_evidence['avbRollbackIndices']=avb_rollback_indices
    if previous_release_signing is not None:
        arb_verification=verify_arb_against_previous(
            previous_release_signing,
            identity['platformSecurityPatch'],
            vendor_security_patch,
            bootloader_version,
            avb_rollback_indices,
        )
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
    # Pixel builds default to preinstallation. Nightly explicitly selects on-demand.
    # Legacy standalone receipts without a snapshot have no frozen ROM inputs.
    if 'acpPreinstall' in run_input or 'snapshotPath' in run_input:
        try:
            core_gate['verify_frozen_acp'](
                archive, REPOSITORY / 'adapters/multi-runtime/downloads/rom',
                run_input.get('acpPreinstall', True))
        except core_gate['CoreViolation'] as error:
            raise SystemExit(str(error))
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
    surf_entries=('SYSTEM_EXT/app/TakuSurf/TakuSurf.apk',)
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
    if 'system/nsh-genui/Android.bp' in inputs or NSH_GENUI_APK in names:
        nsh_genui_integration = verify_nsh_genui(archive, core_integration['signatures']['platformCertificateSha256'])
        assistant_assets.append('assets/skills/taku-open-access/references/genui.md')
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
            if nsh_genui_integration and not has_dex_class(apk, b'Lorg/agentos/assistant/GenUiCoordinator;'):
                raise SystemExit('Missing GenUiCoordinator in TakuAssistant')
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
if nsh_genui_integration:receipt['nshGenUiIntegration']=nsh_genui_integration
if release_variant_evidence:
    receipt['releaseVariant']=release_variant_evidence
    state['releaseVariant']=release_variant_evidence['variant']
receipt['coreVerification']=core_integration
receipt['deviceVerification']=device_integration
receipt['partitionLayout']=partition_layout
if arb_verification is not None:
    receipt['arbVerification']=arb_verification
    state['arbVerification']=arb_verification
receipt_path=results/'baseline-receipt.json'
receipt_bytes=(json.dumps(receipt,indent=2)+'\n').encode()
temporary=receipt_path.with_suffix('.tmp');temporary.write_bytes(receipt_bytes);temporary.replace(receipt_path)
state['baselineReceipt']={'path':str(receipt_path),'sha256':hashlib.sha256(receipt_bytes).hexdigest()}
(results/'status.json').write_text(json.dumps(state,indent=2)+'\n')
print(json.dumps(state,indent=2))
