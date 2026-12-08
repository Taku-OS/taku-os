package org.agentos.lab;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.json.JSONArray;

/**
 * What an observed main-display frame is bound to. Android-free so host tests cover it.
 *
 * <p>A frame is the WMS state plus the accessibility tree of the focused application window.
 * Pixels alone may move (cursor blink, spinner, thinking animation, video) without invalidating
 * observe, start or act; any change to window, activity, UID, user, size, rotation, key/focus
 * epoch, lock/secure state, or to the tree itself (node ids, classes, bounds, text, flags) does.
 *
 * <p>Pages the tree cannot describe (no matching accessibility root, or only the root node:
 * games, canvases, accessibility-hostile apps) stay bound to exact screenshot bytes, as before.
 */
final class ForegroundFrame {
    /** Trees with at most this many rows keep exact-pixel binding. */
    static final int PIXEL_BOUND_ROWS = 1;

    static boolean pixelBound(JSONArray tree) { return tree.length() <= PIXEL_BOUND_ROWS; }

    static String content(String imageHash, JSONArray tree) throws Exception {
        String binding = pixelBound(tree) ? "pixels:" + imageHash : "tree";
        return sha256(binding + "\n" + tree);
    }

    /**
     * The tree was read before and after the screenshot. Both reads and a final WMS read must
     * agree with the state the screenshot carried, so the screenshot cannot come from another
     * page, window or app than the returned tree.
     */
    static void requireSettled(ForegroundSession.State expected, ForegroundSession.State after,
                               JSONArray before, JSONArray captured) throws IOException {
        if (!expected.equals(after) || !before.toString().equals(captured.toString()))
            throw new IOException("FRAME_CHANGED");
    }

    private static String sha256(String value) throws Exception {
        byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(String.format("%02x", b & 255));
        return out.toString();
    }
}
