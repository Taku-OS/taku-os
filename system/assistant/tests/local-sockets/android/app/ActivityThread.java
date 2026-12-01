package android.app;

import android.content.pm.IPackageManager;

/** Exercises the production reflective PackageManager lookup, including errors. */
public final class ActivityThread {
    public static String[] packages = {"org.agentos.audio"};
    public static int signatureResult, packageUid, signatureUid, signatureTarget, calls;
    public static boolean unavailable, packageFailure, signatureFailure;
    public static IPackageManager getPackageManager() {
        calls++;
        if (unavailable) throw new IllegalStateException("PackageManager unavailable");
        return new IPackageManager() {
            public String[] getPackagesForUid(int uid) {
                packageUid = uid;
                if (packageFailure) throw new IllegalStateException("package lookup failed");
                return packages;
            }
            public int checkUidSignatures(int uid, int otherUid) {
                signatureUid = uid;
                signatureTarget = otherUid;
                if (signatureFailure) throw new IllegalStateException("signature lookup failed");
                return signatureResult;
            }
        };
    }
    public static void reset() {
        packages = new String[]{"org.agentos.audio"};
        signatureResult = calls = 0;
        packageUid = signatureUid = signatureTarget = -1;
        unavailable = packageFailure = signatureFailure = false;
    }
}
