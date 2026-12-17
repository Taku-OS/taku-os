package org.agentos.lab;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/**
 * A screen where Taku Vault filled a credential never gives its picture out unmasked: when the
 * picture cannot be decoded, copied or encoded again, redactImage refuses instead of returning it.
 */
public final class VaultImageRedactionTest {
    private static final int DISPLAY = 7;
    private static final byte[] FRAME = "raw frame with the password".getBytes();
    private static int checks;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }

    private static void reset(BitmapFactory.Decode decode) {
        BitmapFactory.mode = decode;
        BitmapFactory.calls = 0;
        Bitmap.copyFails = false;
        Bitmap.compressFails = false;
        Bitmap.recycled = 0;
    }

    private static void refused(String message) {
        try {
            byte[] out = VaultSecretScrubber.redactImage(DISPLAY, "image/jpeg", FRAME);
            throw new AssertionError(message + ": returned " + new String(out));
        } catch (IOException error) {
            check("VAULT_REDACTION_FAILED".equals(error.getMessage()), message + ": " + error.getMessage());
            // Callers report the deepest cause, so a cause would replace the documented code.
            check(error.getCause() == null, message + ": carries no cause");
        }
    }

    public static void main(String[] args) throws Exception {
        // Without a mask, nothing is decoded and the frame passes through.
        reset(BitmapFactory.Decode.THROWS);
        check(VaultSecretScrubber.redactImage(DISPLAY, "image/jpeg", FRAME) == FRAME, "An unmasked screen keeps its frame");
        check(BitmapFactory.calls == 0, "An unmasked screen is not decoded");

        List<VaultSecretScrubber.RedactionRect> rects = Arrays.asList(new VaultSecretScrubber.RedactionRect(20, 30, 40, 10));
        VaultSecretScrubber.registerDisplayMask(DISPLAY, "thread\nturn", rects);

        reset(BitmapFactory.Decode.MUTABLE);
        String masked = new String(VaultSecretScrubber.redactImage(DISPLAY, "image/jpeg", FRAME));
        check(masked.equals("masked JPEG 16,26 16,26"), "A masked screen is drawn over and encoded again: " + masked);
        check(Bitmap.recycled == 1, "The drawn picture is released once");

        reset(BitmapFactory.Decode.READ_ONLY);
        check(new String(VaultSecretScrubber.redactImage(DISPLAY, "image/png", FRAME)).startsWith("masked PNG"),
                "A read-only picture is masked on a copy");
        check(Bitmap.recycled == 2, "Both the decoded picture and its copy are released");

        reset(BitmapFactory.Decode.THROWS);
        refused("A frame that fails to decode");
        reset(BitmapFactory.Decode.NULL);
        refused("A frame that decodes to nothing");
        reset(BitmapFactory.Decode.READ_ONLY);
        Bitmap.copyFails = true;
        refused("A read-only picture that cannot be copied");
        check(Bitmap.recycled == 1, "The decoded picture is released when the copy fails");
        reset(BitmapFactory.Decode.MUTABLE);
        Bitmap.compressFails = true;
        refused("A masked picture that cannot be encoded");
        check(Bitmap.recycled == 1, "The picture is released when encoding fails");

        // A turn ending keeps the mask; only the end of the conversation drops it.
        VaultSecretScrubber.clearTurn("thread", "turn");
        reset(BitmapFactory.Decode.THROWS);
        refused("A screen whose filling turn ended");
        VaultSecretScrubber.clearTurn("thread", null);
        reset(BitmapFactory.Decode.THROWS);
        check(VaultSecretScrubber.redactImage(DISPLAY, "image/jpeg", FRAME) == FRAME, "An ended conversation's screen keeps its frame");
        System.out.println("VaultImageRedactionTest passed (" + checks + " checks)");
    }
}
