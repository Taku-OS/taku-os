// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.effect;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Properties;

/** First-boot configuration only; preserves an existing device configuration byte for byte. */
final class EffectConfigBootstrap {
    /** The dedicated effect domain creates its named root; init cannot write shell_data_file parents. */
    static void ensurePrivateDirectory(Path directory) throws IOException {
        if (Files.isSymbolicLink(directory)) throw new IOException("Camera directory link refused");
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(directory,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS)
                    .equals(PosixFilePermissions.fromString("rwx------")))
            throw new IOException("Camera directory requires mode0700");
    }
    static boolean ensure(Path source, Path target, EffectBridgeProfile profile) throws IOException {
        if (!profile.framework) return false;
        if (Files.isSymbolicLink(target) || Files.isSymbolicLink(target.getParent()))
            throw new IOException("Camera configuration link refused");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Camera configuration is not a regular file");
            return false;
        }
        if (!Files.isDirectory(target.getParent(), LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(source) || Files.size(source) > 65536)
            throw new IOException("Calibrated camera configuration is unavailable");
        byte[] bytes = Files.readAllBytes(source);
        if (bytes.length == 0 || bytes.length > 65536) throw new IOException("Camera configuration size invalid");
        Properties parsed = new Properties(); parsed.load(new ByteArrayInputStream(bytes));
        try { profile.modelRotation(parsed); profile.cameraRotations(parsed); }
        catch (RuntimeException invalid) { throw new IOException("Camera rotation calibration is missing or invalid"); }
        Path temporary = Files.createTempFile(target.getParent(), ".config-bootstrap-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            try (FileChannel output = FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer input = ByteBuffer.wrap(bytes);
                while (input.hasRemaining()) output.write(input);
                output.force(true);
            }
            // A same-filesystem hard link publishes complete bytes with no-clobber
            // semantics. ATOMIC_MOVE is unsuitable: it may replace an existing target.
            Files.createLink(target, temporary);
        } finally { Files.deleteIfExists(temporary); }
        return true;
    }
}
