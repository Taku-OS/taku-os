"""Check every installed privileged APK's permissions against the built framework."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import stat
import subprocess
import tempfile
import xml.etree.ElementTree as ET
import zipfile

SOURCE = 'system/memory/org.agentos.memory.xml'
TARGET = 'SYSTEM_EXT/etc/permissions/TakuMemory.xml'
PACKAGE = 'org.agentos.memory'
PERMISSION = 'android.permission.DUMP'
APK = 'SYSTEM_EXT/priv-app/TakuMemory/TakuMemory.apk'
FRAMEWORK = 'SYSTEM/framework/framework-res.apk'
ASSISTANT_APK = 'SYSTEM_EXT/priv-app/TakuAssistant/TakuAssistant.apk'
# Android checks a priv-app against the allowlist of its own partition, which that partition's
# etc/permissions and etc/sysconfig files build (SystemConfig counts odm files as vendor ones).
ALLOWLIST = {'SYSTEM': 'SYSTEM', 'SYSTEM_EXT': 'SYSTEM_EXT', 'PRODUCT': 'PRODUCT', 'VENDOR': 'VENDOR', 'ODM': 'VENDOR'}
PARTITION = '(' + '|'.join(ALLOWLIST) + ')'
POLICY = re.compile(PARTITION + r'/etc/(?:permissions|sysconfig)/[^/]+\.xml')
PRIV_APP = re.compile(PARTITION + r'/priv-app/[^/]+/[^/]+\.apk')
TAKU_APP = re.compile(r'SYSTEM_EXT/priv-app/Taku[^/]+/[^/]+\.apk')


def permission_definitions(xmltree):
    """Read actual aapt2 permission definitions, retaining compact source proof."""
    result, stanza = {}, []
    def finish():
        if not stanza:
            return
        text = '\n'.join(stanza)
        name = re.search(r':name\(0x[0-9a-f]+\)="([^"]+)"', text)
        level = re.search(r':protectionLevel\(0x[0-9a-f]+\)=0x([0-9a-f]+)', text)
        if not name or name[1] in result:
            raise ValueError('Missing or duplicate framework permission definition')
        result[name[1]] = {'protectionLevel': int(level[1], 16) if level else 0, 'aapt2Proof': text}
    for line in xmltree.splitlines():
        if re.match(r'\s*E:', line):
            finish();stanza = []
            if re.match(r'\s*E: permission \(line=', line):
                stanza = [line]
        elif stanza and re.match(r'\s*A:', line):
            stanza.append(line)
    finish()
    if not result:
        raise ValueError('No framework permission definitions')
    return result


def requested_permissions(badging):
    return sorted(set(re.findall(r"^uses-permission(?::|-[^:]+:) name='([^']+)'", badging, re.M)))


def audit(archive, definitions, apk_badging):
    """Every privileged APK must have each privileged permission it requests allowlisted by its own
    partition, or system_server stops at boot. `archive` is a target-files ZipFile (or ProductTree)
    and apk_badging(name) returns aapt2's badging of the APK stored under that name."""
    names = sorted(set(archive.namelist()))
    def single(name, kind):
        if archive.namelist().count(name) != 1 or stat.S_ISLNK(archive.getinfo(name).external_attr >> 16):
            raise ValueError(f'Duplicate or linked {kind}: {name}')
    grants, denies = {}, {}
    for name in names:
        match = POLICY.fullmatch(name)
        if not match:
            continue
        single(name, 'permission policy')
        for node in ET.fromstring(archive.read(name)).iter('privapp-permissions'):
            key = (ALLOWLIST[match[1]], node.get('package'))
            grants.setdefault(key, set()).update(x.get('name') for x in node.findall('permission'))
            denies.setdefault(key, set()).update(x.get('name') for x in node.findall('deny-permission'))
    if not {APK, ASSISTANT_APK} <= set(names):
        raise ValueError('Missing Taku privileged application in permission audit')
    records, used = {}, set()
    for path in (n for n in names if PRIV_APP.fullmatch(n)):
        single(path, 'privileged APK')
        text = apk_badging(path)
        if re.search(r"^package: .*\bsplit='", text, re.M):
            continue  # A split APK's permissions are its base APK's.
        package = re.search(r"^package: name='([^']+)'", text, re.M)
        if not package or package[1] in records:
            raise ValueError('Missing or duplicate privileged package identity: ' + path)
        package = package[1];requested = requested_permissions(text)
        platform = set(requested) & definitions.keys()
        taku = TAKU_APP.fullmatch(path)
        # Taku apps build against this framework; other apps may name permissions of newer releases.
        if taku and any(p.startswith('android.permission.') and p not in definitions for p in requested):
            raise ValueError('Unknown requested Android permission: ' + package)
        used.update(platform)
        privileged = sorted(p for p in platform if definitions[p]['protectionLevel'] & 0x10)
        key = (ALLOWLIST[path.split('/', 1)[0]], package)
        granted, denied = grants.get(key, set()), denies.get(key, set())
        # Android boots when every privileged request is granted or explicitly denied. A Taku app
        # requests only what it uses, so a deny there is a broken feature.
        missing = set(privileged) - (granted - denied if taku else granted | denied)
        if missing:
            raise ValueError(f'Privileged permissions not fully allowed: {package} ({", ".join(sorted(missing))})')
        records[package] = {'path': path, 'apkSha256': digest(archive, path), 'requestedPermissions': requested,
                            'aapt2BadgingProof': text, 'aapt2BadgingSha256': sha(text.encode()),
                            'requiredPrivilegedPermissions': privileged, 'allRequestedPrivilegedPermissionsAllowed': True}
    return {'schema': 'taku.privapp-request-closure/1', 'frameworkApkSha256': digest(archive, FRAMEWORK),
            'frameworkDefinitions': {p: definitions[p] for p in sorted(used)}, 'applications': records,
            'savedValidationScope': 'Recheck bound extraction proof and actual archive hashes/policy; APK manifest extraction is performed at build time.'}


def validate_audit(archive, report):
    definitions = report.get('frameworkDefinitions', {})
    parsed = permission_definitions('\n'.join(x['aapt2Proof'] for x in definitions.values()))
    if parsed != definitions:
        raise ValueError('Saved framework permission definitions differ')
    by_hash = {item['apkSha256']: item for item in report.get('applications', {}).values()}
    def badging(name):
        record = by_hash.get(digest(archive, name))
        if record is None:
            raise ValueError('Saved Taku permission closure differs from actual archive: ' + name)
        text = record['aapt2BadgingProof']
        if sha(text.encode()) != record['aapt2BadgingSha256']:
            raise ValueError('Saved APK permission extraction proof changed')
        return text
    if audit(archive, definitions, badging) != report:
        raise ValueError('Saved Taku permission closure differs from actual archive')


def digest(archive, name):
    """SHA-256 of an archive member, streamed: some privileged APKs are hundreds of MB."""
    value = hashlib.sha256()
    with archive.open(name) as stream:
        while chunk := stream.read(1 << 20):
            value.update(chunk)
    return value.hexdigest()


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def verify(archive, source_sha, requested_permissions):
    if not re.fullmatch(r'[0-9a-f]{64}', source_sha or ''):
        raise ValueError('Missing frozen Memory permission policy input')
    if (not isinstance(requested_permissions, list)
            or any(not isinstance(p, str) for p in requested_permissions)
            or requested_permissions != sorted(set(requested_permissions))
            or PERMISSION not in requested_permissions):
        raise ValueError('Actual Memory APK permission request differs')
    for path in (TARGET, APK):
        if archive.namelist().count(path) != 1 or stat.S_ISLNK(archive.getinfo(path).external_attr >> 16):
            raise ValueError('Missing, duplicate or linked Memory policy/APK: ' + path)
    raw = archive.read(TARGET)
    if sha(raw) != source_sha:
        raise ValueError('Installed Memory permission policy differs from frozen input')
    fs_path = 'META/system_ext_filesystem_config.txt'
    fs = {parts[0]: parts[1:4] for line in archive.read(fs_path).decode().splitlines()
          if len(parts := line.split()) >= 4}
    metadata = fs.get('system_ext/etc/permissions/TakuMemory.xml')
    if not metadata or metadata[:2] != ['0', '0'] or int(metadata[2], 8) != 0o644:
        raise ValueError('Memory permission policy ownership/mode differs')
    root = ET.fromstring(raw)
    if (root.tag != 'permissions' or root.attrib or len(root) != 1
            or root[0].tag != 'privapp-permissions' or root[0].attrib != {'package': PACKAGE}
            or len(root[0]) != 1 or root[0][0].tag != 'permission'
            or root[0][0].attrib != {'name': PERMISSION} or len(root[0][0])):
        raise ValueError('Memory permission policy must grant only its reviewed DUMP permission')
    # A second stanza (including a deny) could change the effective permission.
    for info in archive.infolist():
        if info.filename == TARGET or not re.fullmatch(r'SYSTEM_EXT/etc/permissions/[^/]+\.xml', info.filename):
            continue
        if stat.S_ISLNK(info.external_attr >> 16):
            raise ValueError('Linked system_ext permission policy')
        policy = ET.fromstring(archive.read(info))
        if any(node.get('package') == PACKAGE for node in policy.iter('privapp-permissions')):
            raise ValueError('Conflicting additional Memory permission policy')
    return {'schema': 'taku.memory-privapp-policy/1', 'package': PACKAGE,
            'targetFile': TARGET, 'sourceFile': SOURCE, 'sourceSha256': source_sha,
            'sha256': sha(raw), 'bytes': len(raw), 'grantedPermissions': [PERMISSION],
            'requestedPermissions': requested_permissions, 'apkSha256': sha(archive.read(APK))}


class ProductTree:
    """A staged product directory (emulators have no target-files package), read in place
    through the ZipFile calls audit() makes, under target-files names such as SYSTEM/..."""
    def __init__(self, product):
        self.paths = {}
        found = [product / 'system/framework/framework-res.apk']
        for partition in ALLOWLIST:
            for pattern in ('etc/permissions/*.xml', 'etc/sysconfig/*.xml', 'priv-app/*/*.apk'):
                found += sorted((product / partition.lower()).glob(pattern))
        for path in found:
            relative = path.relative_to(product)
            # Only installed components belong to the audit boundary. The host
            # may place product under a symlink (for example macOS /var or out/).
            component = product
            for part in relative.parts:
                component = component / part
                if component.is_symlink():
                    raise ValueError('Linked permission audit input: ' + str(relative))
            self.paths[str(Path(relative.parts[0].upper(), *relative.parts[1:]))] = path

    def namelist(self):
        return list(self.paths)

    def getinfo(self, name):
        return zipfile.ZipInfo(name)

    def read(self, name):
        return self.paths[name].read_bytes()

    def open(self, name):
        return self.paths[name].open('rb')


def audit_installed(archive, locate, aapt2):
    """audit() with aapt2 reading each APK at the file path locate(name) returns."""
    def dump(name, mode, *args):
        return subprocess.check_output([str(aapt2), 'dump', mode, str(locate(name)), *args], text=True)
    definitions = permission_definitions(dump(FRAMEWORK, 'xmltree', '--file', 'AndroidManifest.xml'))
    return audit(archive, definitions, lambda name: dump(name, 'badging'))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    inputs = parser.add_mutually_exclusive_group(required=True)
    inputs.add_argument('--product', type=Path, help='Staged emulator product directory')
    inputs.add_argument('--target-files', type=Path, help='Target-files ZIP')
    parser.add_argument('--aapt2', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    if args.product is not None:
        tree = ProductTree(args.product)
        report = audit_installed(tree, tree.paths.__getitem__, args.aapt2)
    else:
        with zipfile.ZipFile(args.target_files) as archive, tempfile.TemporaryDirectory(prefix='taku-privapp-') as folder:
            def extract(name):
                apk = Path(folder) / 'component.apk'
                with archive.open(name) as source, apk.open('wb') as target:
                    shutil.copyfileobj(source, target)
                return apk
            report = audit_installed(archive, extract, args.aapt2)
    args.output.write_text(json.dumps(report, indent=2) + '\n')
    print('Verified privileged permission closure for ' + ', '.join(report['applications']))


if __name__ == '__main__':
    main()
