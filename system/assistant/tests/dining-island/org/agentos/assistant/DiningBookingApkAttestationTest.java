package org.agentos.assistant;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;

public final class DiningBookingApkAttestationTest {
    public static void main(String[] args) throws Exception {
        Path folder = Files.createTempDirectory("dining-apk-proof-");
        Path apk = folder.resolve("base.apk");
        Path replacement = folder.resolve("replacement.apk");
        Path alias = folder.resolve("alias.apk");
        try {
            byte[] accepted = "trusted content".getBytes(StandardCharsets.UTF_8);
            byte[] rejected = "changed content".getBytes(StandardCharsets.UTF_8);
            var digest = MessageDigest.getInstance("SHA-256").digest(accepted);
            var attestation = new DiningBookingApkAttestation(
                    accepted.length, HexFormat.of().formatHex(digest));

            Files.write(apk, accepted);
            var initial = attestation.verify(apk);
            check(initial != null && DiningBookingApkAttestation.isCurrent(initial),
                    "The exact APK digest establishes a current proof");
            check(attestation.verify(apk) == initial, "Retries reuse the same completed proof");

            var modified = Files.getLastModifiedTime(apk);
            Files.write(apk, rejected);
            Files.setLastModifiedTime(apk, modified);
            check(!DiningBookingApkAttestation.isCurrent(initial)
                            && attestation.verify(apk) == null,
                    "A same-size rewrite with restored mtime invalidates the cached proof");

            Files.write(apk, accepted);
            var repaired = attestation.verify(apk);
            check(repaired != null, "A previous failed digest cannot mask a later correction");
            Files.write(replacement, accepted);
            Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(apk));
            Files.move(replacement, apk, StandardCopyOption.REPLACE_EXISTING);
            check(!DiningBookingApkAttestation.isCurrent(repaired),
                    "Replacing the package file invalidates an outstanding proof");
            check(attestation.verify(apk) != null && attestation.verify(apk) != repaired,
                    "A replacement file with the approved digest receives its own proof");

            Files.createSymbolicLink(alias, apk);
            check(attestation.verify(alias) == null,
                    "Symlinks do not attest as a package-managed file");
            Files.delete(apk);
            check(attestation.verify(apk) == null, "A removed APK cannot use a cached result");
            System.out.println("Dining APK attestation: 8 checks passed");
        } finally {
            Files.deleteIfExists(alias);
            Files.deleteIfExists(replacement);
            Files.deleteIfExists(apk);
            Files.delete(folder);
        }
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
