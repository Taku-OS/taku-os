// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import java.security.MessageDigest;
import java.util.Arrays;

/** The exact, bounded JPEG displayed for the one active outfit proposal. No disk or cloud history. */
public final class MeetingLookGarmentAssets {
    private static String currentId, currentSha256;
    private static byte[] currentJpeg;
    private MeetingLookGarmentAssets() { }

    public static synchronized void publish(String proposalId, String sha256, byte[] jpeg) {
        if (proposalId == null || !proposalId.matches("[a-f0-9]{32}") || sha256 == null
                || !sha256.matches("[a-f0-9]{64}") || jpeg == null || jpeg.length < 4
                || jpeg.length > 350 * 1024 || (jpeg[0] & 255) != 255 || (jpeg[1] & 255) != 216
                || !sha256.equals(digest(jpeg))) throw new IllegalArgumentException("invalid_garment_asset");
        clear(); currentId = proposalId; currentSha256 = sha256; currentJpeg = jpeg.clone();
    }

    public static synchronized void retire(String proposalId) {
        if (proposalId != null && proposalId.equals(currentId)) clear();
    }

    public static synchronized boolean matches(String proposalId, String sha256) {
        return currentJpeg != null && currentId.equals(proposalId) && currentSha256.equals(sha256);
    }

    public static synchronized byte[] read(String proposalId) {
        return currentJpeg != null && currentId.equals(proposalId) ? currentJpeg.clone() : null;
    }

    public static synchronized String sha256(String proposalId) {
        return currentJpeg != null && currentId.equals(proposalId) ? currentSha256 : null;
    }

    public static String uri(String packageName, String proposalId) {
        return "content://" + packageName + ".api/meeting-look-garments/" + proposalId;
    }

    private static void clear() {
        if (currentJpeg != null) Arrays.fill(currentJpeg, (byte) 0);
        currentJpeg = null; currentId = currentSha256 = null;
    }

    private static String digest(byte[] bytes) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes); StringBuilder text = new StringBuilder(64);
            for (byte value : hash) text.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
            return text.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
