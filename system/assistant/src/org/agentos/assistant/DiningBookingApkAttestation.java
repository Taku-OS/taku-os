package org.agentos.assistant;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Attests the package manager's base APK while its file identity remains current. */
final class DiningBookingApkAttestation {
    private final long expectedSize;
    private final String expectedDigest;
    private Result last;

    DiningBookingApkAttestation(long expectedSize, String expectedDigest) {
        this.expectedSize = expectedSize;
        this.expectedDigest = expectedDigest;
    }

    record FileIdentity(
            Path path, long device, long inode, long size, FileTime modified, FileTime changed) {}

    private record Result(FileIdentity file, boolean matches) {}

    synchronized FileIdentity verify(Path apk) {
        try {
            FileIdentity before = identity(apk);
            if (before == null || before.size() != expectedSize) return null;
            if (last != null && last.file().equals(before)) {
                return last.matches() ? last.file() : null;
            }
            boolean matches = matchesDigest(apk);
            if (!before.equals(identity(apk))) return null;
            last = new Result(before, matches);
            return matches ? before : null;
        } catch (IOException | NoSuchAlgorithmException | SecurityException unavailable) {
            return null;
        }
    }

    static boolean isCurrent(FileIdentity file) {
        try {
            return file.equals(identity(file.path()));
        } catch (IOException | SecurityException unavailable) {
            return false;
        }
    }

    private static FileIdentity identity(Path apk) throws IOException {
        try {
            var attrs = Files.readAttributes(apk, "unix:isRegularFile,dev,ino,size,lastModifiedTime,ctime",
                    LinkOption.NOFOLLOW_LINKS);
            if (!Boolean.TRUE.equals(attrs.get("isRegularFile"))
                    || !(attrs.get("dev") instanceof Long device)
                    || !(attrs.get("ino") instanceof Long inode)
                    || !(attrs.get("size") instanceof Long size)
                    || !(attrs.get("lastModifiedTime") instanceof FileTime modified)
                    || !(attrs.get("ctime") instanceof FileTime changed)) return null;
            // A same-size in-place change can preserve mtime, but it still changes ctime.
            return new FileIdentity(apk, device, inode, size, modified, changed);
        } catch (UnsupportedOperationException | IllegalArgumentException unavailable) {
            return null;
        }
    }

    private boolean matchesDigest(Path apk) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(apk, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = new byte[64 * 1024];
            long size = 0;
            for (int count; (count = input.read(bytes)) != -1; ) {
                size += count;
                if (size > expectedSize) return false;
                digest.update(bytes, 0, count);
            }
            return size == expectedSize && expectedDigest.equals(HexFormat.of().formatHex(digest.digest()));
        }
    }
}
