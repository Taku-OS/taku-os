"""Reserve local app names at session validation, after Android resolves the actual APK name."""
import argparse
import hashlib
from pathlib import Path

TARGET = 'frameworks/base/services/core/java/com/android/server/pm/PackageInstallerSession.java'
SOURCE = '747ef277d743c3a875df9891e3facaed39b7276faa4a63bbdcfade607c3ae4f0'
ANCHOR = '        final PackageStateInternal existingPkgSetting = pmi.getPackageStateInternal(mPackageName);'
GUARD = '''        if (mPackageName != null && mPackageName.startsWith("org.agentos.localapp.")) {
            final ApplicationInfo owner = mPm.snapshotComputer().getApplicationInfo(
                    "org.agentos.localinstaller", PackageManager.MATCH_SYSTEM_ONLY, userId);
            if (owner == null || !owner.isSystemApp() || !owner.isSignedWithPlatformKey()
                    || userId != UserHandle.USER_SYSTEM || mInstallerUid != owner.uid
                    || mInstallSource.mOriginalInstallerUid != owner.uid) {
                throw new PackageManagerException(INSTALL_FAILED_VERIFICATION_FAILURE,
                        "Local apps require the system local app installer");
            }
        }
'''


EXISTING = 'frameworks/base/services/core/java/com/android/server/pm/InstallPackageHelper.java'
EXISTING_ANCHOR = '        if (mContext.checkCallingOrSelfPermission(android.Manifest.permission.INSTALL_PACKAGES)'
EXISTING_GUARD = '''        // Re-enabling a retained package for a user also requires a fresh local app session.
        if (packageName != null && packageName.startsWith("org.agentos.localapp.")) {
            return Pair.create(PackageManager.INSTALL_FAILED_USER_RESTRICTED, intentSender);
        }
'''


# LineageOS 24 frameworks/base at 7f6de40b6429462d47ba9ba351b99943269c8067
# (image/manifests/platform.xml). Android 16 r1 lacks InstallSource.mOriginalInstallerUid.
PATCHES = (
    (TARGET, SOURCE, ANCHOR, GUARD),
    (EXISTING, 'f9c83556d2ffc4f47dafd3a0db4d44eb288e5ba26bc7269c46db51bb45777fe3',
     EXISTING_ANCHOR, EXISTING_GUARD),
)


def apply(source_root, results_dir=None, verify_only=False):
    edits = []
    for name, digest, anchor, guard in PATCHES:
        path = Path(source_root) / name
        source = path.read_bytes()
        anchor = anchor.encode()
        guarded = guard.encode() + anchor
        original = source.replace(guarded, anchor, 1)
        if original.count(anchor) != 1 or hashlib.sha256(original).hexdigest() != digest:
            raise ValueError(f'Unexpected package manager source: {name}')
        patched = original.replace(anchor, guarded)
        if source != patched:
            edits.append((path, patched))
    if verify_only and edits:
        raise ValueError(f'Missing local app namespace guard: {edits[0][0]}')
    for path, patched in edits:
        path.write_bytes(patched)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source-root', required=True, type=Path)
    parser.add_argument('--check', action='store_true', help='Verify both installed guards without writing')
    args = parser.parse_args(argv)
    apply(args.source_root, verify_only=args.check)


if __name__ == '__main__':
    main()
