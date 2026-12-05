// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.effect;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Properties;
import org.taku.camera.lut.CubeLut;

/** Validated immutable cube plus the public identity used in frame receipts.
 * File access is restricted to the configuration loader, never a frame callback.
 */
final class LutAsset {
    static final int MAX_BYTES = 4 * 1024 * 1024;
    final CubeLut cube;
    final String lutSha256, recipeSha256;
    final int builderVersion;
    private static final LinkedHashMap<String, LutAsset> CACHE = new LinkedHashMap<>(4, .75f, true);
    private static final LinkedHashMap<String, Long> SIZES = new LinkedHashMap<>();
    private static final LinkedHashMap<String, Long> MODIFIED = new LinkedHashMap<>();
    private static final class Warm { static final LutAsset ASSET = new LutAsset(WarmLut.cube(), "", "", 0); }

    private LutAsset(CubeLut cube, String lutSha, String recipeSha, int builder) {
        this.cube = cube; lutSha256 = lutSha; recipeSha256 = recipeSha; builderVersion = builder;
    }

    static LutAsset warm() { return Warm.ASSET; }

    static synchronized LutAsset load(Properties properties, EffectBridgeProfile profile) throws Exception {
        String value = properties.getProperty("lut_path", "");
        String sha = properties.getProperty("lut_sha256", "");
        String recipe = properties.getProperty("recipe_sha256", "");
        String builder = properties.getProperty("builder_version", "");
        if (value.isEmpty()) {
            if (!sha.isEmpty() || !recipe.isEmpty() || !builder.isEmpty()) throw new IllegalArgumentException("incomplete LUT identity");
            return warm();
        }
        if (!sha.matches("[a-f0-9]{64}") || !recipe.matches("[a-f0-9]{64}") || !builder.equals("1"))
            throw new IllegalArgumentException("unsupported LUT identity");
        if (!value.equals(profile.runtimeRoot + "/lut-" + sha + ".cube")) throw new IllegalArgumentException("uncontrolled LUT path");
        File file = new File(value);
        Path path = file.toPath();
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                || !file.getCanonicalPath().equals(value)) throw new IllegalArgumentException("regular private LUT file required");
        long size = file.length(), changed = file.lastModified();
        if (size < 1 || size > MAX_BYTES) throw new IllegalArgumentException("LUT file size outside bound");
        String key = profile.runtimeRoot + ":" + sha + ":" + recipe + ":1";
        LutAsset known = CACHE.get(key);
        if (known != null) {
            if (SIZES.get(key) != size || MODIFIED.get(key) != changed)
                throw new IllegalArgumentException("immutable LUT file changed");
            return known;
        }
        byte[] bytes;
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream((int) size);
            byte[] block = new byte[16384]; int count;
            while ((count = input.read(block)) != -1) {
                if (output.size() + count > MAX_BYTES) throw new IllegalArgumentException("LUT file exceeds bound");
                output.write(block, 0, count);
            }
            bytes = output.toByteArray();
        }
        if (bytes.length != size || file.length() != size || file.lastModified() != changed || !sha256(bytes).equals(sha))
            throw new IllegalArgumentException("LUT content hash mismatch");
        CubeLut cube = CubeLut.parse(bytes);
        if (cube.size() != 33) throw new IllegalArgumentException("recipe LUT must have size 33");
        for (float sample : cube.samplesForEngine())
            if (sample < 0f || sample > 1f) throw new IllegalArgumentException("recipe LUT sample outside 0...1");
        LutAsset result = new LutAsset(cube, sha, recipe, 1);
        CACHE.put(key, result); SIZES.put(key, size); MODIFIED.put(key, changed);
        if (CACHE.size() > 4) {
            String oldest = CACHE.keySet().iterator().next();
            CACHE.remove(oldest); SIZES.remove(oldest); MODIFIED.remove(oldest);
        }
        return result;
    }

    static String sha256(byte[] bytes) throws Exception {
        StringBuilder text = new StringBuilder(64);
        for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes))
            text.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return text.toString();
    }
}
