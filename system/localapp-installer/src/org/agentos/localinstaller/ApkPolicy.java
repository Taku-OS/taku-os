package org.agentos.localinstaller;

import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PathPermission;
import android.content.pm.ProviderInfo;
import android.content.pm.ServiceInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.content.pm.Signature;
import android.content.res.XmlResourceParser;
import android.os.Build;
import com.android.apksig.ApkSigner;
import com.android.apksig.ApkVerifier;
import com.android.apksig.apk.ApkSigningBlockNotFoundException;
import com.android.apksig.apk.ApkUtils;
import com.android.apksig.util.DataSources;
import java.io.File;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

final class ApkPolicy {
    private static final String ANDROID = "http://schemas.android.com/apk/res/android";
    private static final Pattern NAME = Pattern.compile("org\\.agentos\\.localapp(?:\\.[a-z][a-z0-9_]*)+");
    private static final Set<String> PERMISSIONS = Set.of("android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE");

    static void require(boolean condition, String message) {
        if (!condition) throw new SecurityException(message);
    }

    static void checkCaller(int uid, boolean platformSigned) {
        require(uid == 0 || uid == android.os.Process.SYSTEM_UID || uid == android.os.Process.SHELL_UID
                || platformSigned, "Untrusted installer caller");
    }

    static void checkName(String name) {
        require(name != null && name.length() <= 223 && NAME.matcher(name).matches(), "Package outside the local app namespace");
    }

    /**
     * The package a begin call names, or null when its extras have no package key. A key that is
     * present must hold a valid local app name: Bundle.getString reads an explicit null or a
     * non-string value as null, and that is rejected rather than read as "no package named".
     */
    static String requestedPackage(boolean named, String value) {
        if (!named) return null;
        checkName(value);
        return value;
    }

    static void checkRequested(String requested, String declared) {
        require(requested == null || requested.equals(declared), "APK is not the requested package");
    }

    static void checkPermission(String permission) {
        require(PERMISSIONS.contains(permission), "Permission outside the local app allowlist");
    }

    static void checkSdk(int target, int device) {
        require(target >= device, "Target SDK below the device SDK");
    }

    static PackageInfo inspect(Context context, File apk) throws Exception {
        PackageManager pm = context.getPackageManager();
        PackageInfo info = pm.getPackageArchiveInfo(apk.getPath(), PackageManager.GET_ACTIVITIES | PackageManager.GET_SERVICES
                | PackageManager.GET_RECEIVERS | PackageManager.GET_PROVIDERS | PackageManager.GET_PERMISSIONS
                | PackageManager.GET_INSTRUMENTATION | PackageManager.MATCH_DISABLED_COMPONENTS);
        require(info != null && info.applicationInfo != null, "Invalid base APK");
        checkParsedComponents(info);
        checkName(info.packageName);
        checkSdk(info.applicationInfo.targetSdkVersion, Build.VERSION.SDK_INT);
        require(info.sharedUserId == null, "Shared UIDs are forbidden");
        if (info.requestedPermissions != null) for (String permission : info.requestedPermissions) {
            checkPermission(permission);
            PermissionInfo definition = pm.getPermissionInfo(permission, 0);
            require("android".equals(definition.packageName) && definition.getProtection() == PermissionInfo.PROTECTION_NORMAL,
                    "Permission is not a normal platform permission");
        }
        ApplicationInfo app = info.applicationInfo;
        app.sourceDir = app.publicSourceDir = apk.getPath();
        try (XmlResourceParser xml = pm.getResourcesForApplication(app).getAssets().openXmlResourceParser("AndroidManifest.xml")) {
            while (xml.next() != XmlResourceParser.END_DOCUMENT) {
                if (xml.getEventType() != XmlResourceParser.START_TAG) continue;
                String tag = xml.getName();
                if (tag.startsWith("uses-permission")) checkPermission(xml.getAttributeValue(ANDROID, "name"));
                require(!Set.of("instrumentation", "overlay", "original-package", "adopt-permissions", "permission",
                        "permission-group", "permission-tree", "static-library", "sdk-library", "package-verifier",
                        "protected-broadcast").contains(tag), "Unsupported manifest declaration");
                if (tag.equals("manifest")) {
                    require(xml.getAttributeValue(null, "split") == null, "Split APKs are forbidden");
                    require(xml.getAttributeValue(ANDROID, "sharedUserId") == null, "Shared UIDs are forbidden");
                }
                for (String attr : List.of("permission", "readPermission", "writePermission")) {
                    String value = xml.getAttributeValue(ANDROID, attr);
                    if (value != null) checkPermission(value);
                }
            }
        }
        return info;
    }

    static void checkParsedComponents(PackageInfo info) {
        if (info.applicationInfo != null) checkOptionalPermission(info.applicationInfo.permission);
        require(info.permissions == null || info.permissions.length == 0, "Custom permissions are forbidden");
        require(info.instrumentation == null || info.instrumentation.length == 0, "Instrumentation is forbidden");
        require(info.splitNames == null || info.splitNames.length == 0, "Split APKs are forbidden");
        if (info.activities != null) for (ActivityInfo activity : info.activities) checkOptionalPermission(activity.permission);
        if (info.receivers != null) for (ActivityInfo receiver : info.receivers) checkOptionalPermission(receiver.permission);
        if (info.services != null) for (ServiceInfo service : info.services) checkOptionalPermission(service.permission);
        if (info.providers != null) for (ProviderInfo provider : info.providers) {
            checkOptionalPermission(provider.readPermission);
            checkOptionalPermission(provider.writePermission);
            if (provider.pathPermissions != null) for (PathPermission path : provider.pathPermissions) {
                checkOptionalPermission(path.getReadPermission());
                checkOptionalPermission(path.getWritePermission());
            }
        }
    }

    private static void checkOptionalPermission(String permission) {
        if (permission != null) checkPermission(permission);
    }

    static void checkUnsigned(File apk) throws Exception {
        try (RandomAccessFile input = new RandomAccessFile(apk, "r")) {
            try {
                ApkUtils.findApkSigningBlock(DataSources.asDataSource(input));
                throw new SecurityException("Expected an unsigned build");
            } catch (ApkSigningBlockNotFoundException expected) { /* Unsigned input has no signing block. */ }
        }
        try (ZipFile zip = new ZipFile(apk)) {
            Set<String> names = new HashSet<>();
            var entries = zip.entries();
            long expanded = 0;
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                require(names.size() < 16384 && names.add(name) && !name.startsWith("/") && !name.contains("\\")
                        && !Arrays.asList(name.split("/")).contains(".."), "Ambiguous APK entry");
                require(entry.getSize() >= 0 && entry.getSize() <= 67108864, "Invalid APK entry size");
                expanded += entry.getSize();
                require(expanded <= 134217728, "APK exceeds the expanded size limit");
                require(!name.toUpperCase(Locale.ROOT).matches("META-INF/(SIG-.*|.*\\.(SF|RSA|DSA|EC))"), "Expected an unsigned build");
            }
        }
    }

    static void sign(File input, File output, DeviceIdentity identity) throws Exception {
        var signer = new ApkSigner.SignerConfig.Builder("local", identity.key(), List.of(identity.certificate())).build();
        new ApkSigner.Builder(List.of(signer)).setInputApk(input).setOutputApk(output)
                .setV1SigningEnabled(false).setV2SigningEnabled(true).setV3SigningEnabled(true)
                .setV4SigningEnabled(false).build().sign();
    }

    static void verify(File apk, X509Certificate expected, int sdk) throws Exception {
        var result = new ApkVerifier.Builder(apk).setMinCheckedPlatformVersion(sdk).setMaxCheckedPlatformVersion(sdk).build().verify();
        require(result.isVerified() && (result.isVerifiedUsingV2Scheme() || result.isVerifiedUsingV3Scheme())
                && result.getSignerCertificates().size() == 1
                && MessageDigest.isEqual(expected.getEncoded(), result.getSignerCertificates().get(0).getEncoded()),
                "APK signature does not match this device");
    }

    static PackageInfo checkInstalled(PackageManager pm, PackageInfo candidate, X509Certificate expected) throws Exception {
        PackageInfo info;
        try {
            info = pm.getPackageInfo(candidate.packageName, PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.MATCH_UNINSTALLED_PACKAGES);
        } catch (PackageManager.NameNotFoundException absent) { return null; }
        Signature[] signers = info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners();
        checkReplacement(info.applicationInfo == null ? ApplicationInfo.FLAG_SYSTEM : info.applicationInfo.flags,
                signers != null && signers.length == 1 ? signers[0].toByteArray() : null, expected.getEncoded());
        checkUpdateVersion(info.getLongVersionCode(), candidate.getLongVersionCode());
        return info;
    }

    static void checkUpdateVersion(long installed, long candidate) {
        require(candidate > installed, "Update requires a higher versionCode");
    }

    static void checkReplacement(int flags, byte[] installedSigner, byte[] expected) {
        require((flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) == 0, "System package replacement denied");
        require(installedSigner != null && MessageDigest.isEqual(installedSigner, expected),
                "Existing package belongs to a different signer");
    }
}
