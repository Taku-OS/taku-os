"""Reserve local app names at session validation, after Android resolves the actual APK name."""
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


def apply(source_root, results_dir, verify_only=False):
    edits = []
    for name, digest, anchor, guard in (
            (TARGET, SOURCE, ANCHOR, GUARD),
            (EXISTING, 'f9c83556d2ffc4f47dafd3a0db4d44eb288e5ba26bc7269c46db51bb45777fe3',
             EXISTING_ANCHOR, EXISTING_GUARD)):
        path = Path(source_root) / name
        source = path.read_text()
        original = source.replace(guard + anchor, anchor, 1)
        if original.count(anchor) != 1 or hashlib.sha256(original.encode()).hexdigest() != digest:
            raise ValueError(f'Unexpected package manager source: {name}')
        patched = original.replace(anchor, guard + anchor)
        if source != patched:
            if verify_only:
                raise ValueError(f'Missing local app namespace guard: {name}')
            edits.append((path, patched))
    for path, patched in edits:
        path.write_text(patched)
