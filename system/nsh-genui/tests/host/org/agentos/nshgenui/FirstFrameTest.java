package org.agentos.nshgenui;

import java.util.Arrays;
import kotlin.jvm.functions.Function0;
import org.agentos.nshgenui.FirstFrameEvidence.Node;

/** What counts as a project's first frame, and when the render host may be ended for not giving one. */
public final class FirstFrameTest {
    private static final int GROUND = 0xE6FFFFFF, INK = 0xFF1A1A1A, CARD = 0xFFF4F4F5;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static boolean content(String view, String text, String description, int width, int height) {
        return FirstFrameEvidence.INSTANCE.isContent(new Node("com.longbridge.nsh." + view, text, description, width, height));
    }

    private static int[] area(int fill, int... drawn) {
        int[] pixels = new int[400];
        Arrays.fill(pixels, fill);
        System.arraycopy(drawn, 0, pixels, 37, drawn.length);
        return pixels;
    }

    private static boolean paints(int[] pixels) { return FirstFrameEvidence.INSTANCE.paints(pixels, GROUND); }

    private static void anEmptyCardHasNoContent() {
        check(!content("Box", null, null, 340, 480), "the runtime's root, there before the script");
        check(!content("Box", "", " ", 340, 480), "a surface around nothing");
        check(!content("TextBox", "  ", null, 340, 20), "blank text");
        check(!content("TextBox", "Lunch at 12", null, 340, 0) && !content("ImageBox", null, null, 0, 40), "clipped away");
        check(!paints(area(GROUND)) && !paints(new int[0]), "nothing but the ground");
    }

    private static void oneFlatColorIsNoFrame() {
        check(content("TextBox", "white on white", null, 340, 20) && !paints(area(CARD)), "text nobody can see on a card of one color");
        check(!paints(area(GROUND, 0xE6FDFDFD, 0xE4FFFFFF)), "nor what blending does to one");
        check(!FirstFrameEvidence.INSTANCE.paints(area(0x00FFFFFF, 0x00000000), 0), "transparent is one color whatever its rest says");
    }

    private static void aLateFrameCountsOnceItIsThere() {
        int[][] frames = {area(GROUND), area(CARD), area(CARD, INK, INK)};
        int first = 0;
        while (!paints(frames[first])) first++;
        check(first == 2, "the frame with the text in it: " + first);
        check(content("TextBox", "Lunch at 12", null, 120, 20) && content("Box", null, "Weather, sunny", 40, 40), "text or a description");
    }

    private static void whatPaintsWithoutTextCounts() {
        for (String view : new String[] {"CanvasBox", "ImageBox", "VideoBox"}) check(content(view, null, null, 64, 64), view);
        check(paints(area(GROUND, 0xFF2F6FED, 0xFF2F6FED, 0xFF2F6FED)), "a drawing on the bare ground");
        check(paints(area(0xFF884422, 0xFF224488)), "an image that fills the card");
        check(!paints(area(GROUND)), "an image that has not arrived");
    }

    private static void theHostEndsOnlyWhenItHangs() {
        String self = HostRestart.INSTANCE.getInstanceId();
        Function0<Boolean> hangs = () -> false, well = () -> true, unasked = () -> { throw new AssertionError("not probed"); };
        long longAgo = HostRestart.COOLDOWN_MS;
        check(HostRestart.INSTANCE.mayRestart(self, false, longAgo, hangs) == null, "a mount without an answer, and a main thread that does not run");
        check("HOST_RESPONSIVE".equals(HostRestart.INSTANCE.mayRestart(self, false, longAgo, well)), "one slow card does not end the others or the dedicated screen");
        check("HOST_REPLACED".equals(HostRestart.INSTANCE.mayRestart("an earlier process", false, longAgo, unasked)), "a late request ends nobody else");
        check("MOUNT_ANSWERED".equals(HostRestart.INSTANCE.mayRestart(self, true, longAgo, unasked)), "the mount was not left waiting");
        check("RESTARTED_LATELY".equals(HostRestart.INSTANCE.mayRestart(self, false, longAgo - 1, hangs)), "once, and then not for a while");
        check("HOST_RESPONSIVE".equals(HostRestart.INSTANCE.mayRestart(self, false, longAgo - 1, well)), "a host that is well says so then too");
    }

    public static void main(String[] args) {
        anEmptyCardHasNoContent();
        oneFlatColorIsNoFrame();
        aLateFrameCountsOnceItIsThere();
        whatPaintsWithoutTextCounts();
        theHostEndsOnlyWhenItHangs();
        System.out.println("FirstFrameTest passed");
    }
}
