package org.agentos.nshgenui;

import java.util.List;
import org.agentos.nshgenui.ContentWidth.Frame;

/** How wide a capsule says it is. A control of the Feed has 372 dp, 976 px here. */
public final class ContentWidthTest {
    private static final int HOST = 976;
    private static final float DENSITY = 2.625f;

    private static void check(int expected, int actual, String message) {
        if (expected != actual) throw new AssertionError(message + ": " + actual + ", not " + expected);
    }

    private static Frame box(int left, int right, Frame... children) { return new Frame(left, right, List.of(children)); }

    private static int measure(Frame... roots) { return ContentWidth.INSTANCE.of(List.of(box(0, HOST, roots)), HOST, DENSITY); }

    /** `TakuPill` with something before its words: 8 dp before that and 16 dp after them. */
    private static Frame pill(int width) { return box(0, width, box(21, 126), box(147, width - 42, box(0, width - 189))); }

    public static void main(String[] args) {
        Frame said = box(0, 540, box(20, 130), box(150, 500, box(0, 300), box(0, 350)));
        check(540, measure(said), "a capsule with the room after its words");
        check(540, measure(box(0, HOST, said)), "in the project's root");
        check(20 + 540, measure(box(20, HOST, said)), "which can have an edge of its own");
        check(HOST, measure(box(0, HOST, box(0, HOST))), "a line that is drawn from edge to edge");
        check(HOST, measure(box(0, HOST, box(0, 300), box(HOST - 60, HOST))), "a switch at the end of the row");
        check(HOST - 1, measure(box(0, HOST, pill(HOST - 1))), "a capsule that just leaves room");
        check(HOST, measure(box(0, HOST, pill(HOST))), "one that leaves none keeps its padding");
        check(HOST, measure(pill(HOST)), "also as the project's root");
        check(42 + 500 + 42, measure(box(0, HOST, box(42, 542))), "words in a row that is only stretched");
        check(HOST, measure(box(0, HOST + 200)), "never more than there is");
        check(0, ContentWidth.INSTANCE.of(List.of(), HOST, DENSITY), "no root yet");
        check(0, ContentWidth.INSTANCE.of(List.of(box(0, 0)), 0, DENSITY), "no surface yet");
        System.out.println("ContentWidthTest passed");
    }
}
