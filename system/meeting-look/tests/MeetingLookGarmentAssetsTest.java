// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import java.security.MessageDigest;
import java.util.Arrays;

public final class MeetingLookGarmentAssetsTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private static void invalid(Runnable action) { checks++; try { action.run(); throw new AssertionError("invalid asset accepted"); } catch (IllegalArgumentException expected) { } }
    private static String sha(byte[] bytes) throws Exception {
        StringBuilder out = new StringBuilder(); for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) out.append(String.format("%02x", value & 255)); return out.toString();
    }
    public static void main(String[] args) throws Exception {
        String first = "a".repeat(32), second = "b".repeat(32);
        byte[] original = {(byte) 255, (byte) 216, 12, 42, (byte) 255, (byte) 217};
        String digest = sha(original);
        check(MeetingLookGarmentAssets.read(first) == null, "no image exists before actual publication");
        invalid(() -> MeetingLookGarmentAssets.publish(first, "0".repeat(64), original));
        invalid(() -> MeetingLookGarmentAssets.publish("untrusted-path", digest, original));
        invalid(() -> MeetingLookGarmentAssets.publish(first, digest, new byte[] {1, 2, 3, 4}));
        invalid(() -> MeetingLookGarmentAssets.publish(first, digest, new byte[351 * 1024]));
        MeetingLookGarmentAssets.publish(first, digest, original);
        check(MeetingLookGarmentAssets.matches(first, digest), "published proposal is bound to exact JPEG SHA-256");
        check(!MeetingLookGarmentAssets.matches(second, digest) && !MeetingLookGarmentAssets.matches(first, "0".repeat(64)), "another proposal or image digest cannot inherit approval");
        check(digest.equals(MeetingLookGarmentAssets.sha256(first)), "API metadata returns same digest");
        byte[] api = MeetingLookGarmentAssets.read(first);
        check(Arrays.equals(api, original) && digest.equals(sha(api)), "API returns bytes of the displayed/sent image");
        original[2] = 0; api[2] = 0;
        check(digest.equals(sha(MeetingLookGarmentAssets.read(first))), "caller and reader mutations cannot alter approved bytes");
        byte[] replacement = {(byte) 255, (byte) 216, 7, 99, (byte) 255, (byte) 217}; String next = sha(replacement);
        MeetingLookGarmentAssets.publish(second, next, replacement);
        check(MeetingLookGarmentAssets.read(first) == null && MeetingLookGarmentAssets.sha256(first) == null, "new recommendation revokes old content URI");
        MeetingLookGarmentAssets.retire(first);
        check(MeetingLookGarmentAssets.matches(second, next), "old cleanup callback cannot revoke new image");
        MeetingLookGarmentAssets.retire(second);
        check(MeetingLookGarmentAssets.read(second) == null && !MeetingLookGarmentAssets.matches(second, next), "cancel/leaving retires current image and approval capability");
        check(MeetingLookGarmentAssets.uri("org.taku.tryon", second).equals("content://org.taku.tryon.api/meeting-look-garments/" + second), "standard URI is same package authority");
        System.out.println("Meeting garment asset identity: " + checks + " checks passed; no real network/camera");
    }
}
