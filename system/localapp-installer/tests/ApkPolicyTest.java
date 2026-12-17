package org.agentos.localinstaller;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;

public final class ApkPolicyTest {
    interface Check { void run() throws Exception; }

    private static void rejected(Check check) throws Exception {
        try { check.run(); }
        catch (Exception expected) { return; }
        throw new AssertionError("Invalid input accepted");
    }

    private static DeviceIdentity identity(Path file) throws Exception {
        KeyStore keys = KeyStore.getInstance("PKCS12");
        char[] password = "temporary-test".toCharArray();
        try (InputStream in = Files.newInputStream(file)) { keys.load(in, password); }
        return new DeviceIdentity((X509Certificate) keys.getCertificate("device"), (PrivateKey) keys.getKey("device", password));
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        for (int uid : List.of(0, 1000, 2000)) ApkPolicy.checkCaller(uid, false);
        ApkPolicy.checkCaller(10001, true);
        for (int uid : List.of(10000, 10001, 101000)) {
            try {
                ApkPolicy.checkCaller(uid, false);
                throw new AssertionError("Accepted UID " + uid);
            } catch (SecurityException expected) {
                if (!"Untrusted installer caller".equals(expected.getMessage())) throw expected;
            }
        }
        ApkPolicy.checkName("org.agentos.localapp.meal_1.order");
        for (String name : List.of("", "android", "com.example.todo", "org.agentos.localapp",
                "org.agentos.localapp.", "org.agentos.localapp.A", "org.agentos.localapp..a",
                "org.agentos.localapp.a.", "org.agentos.localapp./a", "org.agentos.localapp.1a",
                "org.agentos.localapp.a\nb", "org.agentos.localapp." + "a".repeat(224))) {
            rejected(() -> ApkPolicy.checkName(name));
        }
        if (ApkPolicy.requestedPackage(false, null) != null) throw new AssertionError("No package key names a package");
        if (!"org.agentos.localapp.menu.order".equals(ApkPolicy.requestedPackage(true, "org.agentos.localapp.menu.order"))) {
            throw new AssertionError("A valid package key was not kept");
        }
        // Bundle.getString yields null for an explicit null and for a value of another type.
        for (String value : Arrays.asList(null, "", "com.example.todo", "org.agentos.localapp.A")) {
            rejected(() -> ApkPolicy.requestedPackage(true, value));
        }
        ApkPolicy.checkRequested(null, "org.agentos.localapp.menu.order");
        ApkPolicy.checkRequested("org.agentos.localapp.menu.order", "org.agentos.localapp.menu.order");
        rejected(() -> ApkPolicy.checkRequested("org.agentos.localapp.menu.order", "org.agentos.localapp.menu.other"));
        for (String permission : List.of("REQUEST_INSTALL_PACKAGES", "SYSTEM_ALERT_WINDOW", "BIND_ACCESSIBILITY_SERVICE",
                "READ_SMS", "RECEIVE_SMS", "CALL_PHONE", "MANAGE_EXTERNAL_STORAGE", "WRITE_SETTINGS", "QUERY_ALL_PACKAGES",
                "INSTALL_PACKAGES", "CAMERA", "POST_NOTIFICATIONS", "SCHEDULE_EXACT_ALARM")) {
            rejected(() -> ApkPolicy.checkPermission("android.permission." + permission));
        }
        rejected(() -> ApkPolicy.checkPermission("com.example.custom"));
        ApkPolicy.checkPermission("android.permission.INTERNET");
        ApkPolicy.checkSdk(36, 36);
        rejected(() -> ApkPolicy.checkSdk(35, 36));
        ApkPolicy.checkUpdateVersion(57, 58);
        rejected(() -> ApkPolicy.checkUpdateVersion(58, 58));
        rejected(() -> ApkPolicy.checkUpdateVersion(59, 58));
        DeviceIdentity a = identity(dir.resolve("a")), b = identity(dir.resolve("b"));
        if (a.certificate().equals(b.certificate())) throw new AssertionError("Identical independent identities");
        byte[] local = a.certificate().getEncoded();
        ApkPolicy.checkReplacement(0, local, local);
        rejected(() -> ApkPolicy.checkReplacement(0, b.certificate().getEncoded(), local));
        rejected(() -> ApkPolicy.checkReplacement(0, null, local));
        rejected(() -> ApkPolicy.checkReplacement(android.content.pm.ApplicationInfo.FLAG_SYSTEM, local, local));
        rejected(() -> ApkPolicy.checkReplacement(android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP, local, local));
        File raw = dir.resolve("unsigned.apk").toFile(), signed = dir.resolve("signed.apk").toFile();
        ApkPolicy.checkUnsigned(raw);
        rejected(() -> ApkPolicy.verify(raw, a.certificate(), 36));
        ApkPolicy.sign(raw, signed, a);
        ApkPolicy.verify(signed, identity(dir.resolve("a")).certificate(), 36);
        rejected(() -> ApkPolicy.checkUnsigned(signed));
        rejected(() -> ApkPolicy.verify(signed, b.certificate(), 36));
        // Corrupt the stored payload without changing the central directory or the signing block.
        byte[] bytes = Files.readAllBytes(signed.toPath());
        byte[] payload = "local-app-integrity-fixture".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        int index = java.util.Collections.indexOfSubList(asList(bytes), asList(payload));
        if (index < 0) throw new AssertionError("Missing stored test payload");
        bytes[index] ^= 1;
        Files.write(signed.toPath(), bytes);
        rejected(() -> ApkPolicy.verify(signed, a.certificate(), 36));
        System.out.println("Package names, SDK, permissions, unsigned input, signer mismatch and content integrity passed.");
    }

    private static List<Byte> asList(byte[] bytes) {
        var result = new java.util.ArrayList<Byte>(bytes.length);
        for (byte value : bytes) result.add(value);
        return result;
    }
}
