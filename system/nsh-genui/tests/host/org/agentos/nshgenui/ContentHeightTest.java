package org.agentos.nshgenui;

import java.util.List;
import org.agentos.nshgenui.ContentHeight.Frame;

/** How high a project says it is. The surface of a new Feed card is 280 dp, 734 px here. */
public final class ContentHeightTest {
    private static final int HOST = 734;
    private static final float DENSITY = 2.625f;

    private static void check(int expected, int actual, String message) {
        if (expected != actual) throw new AssertionError(message + ": " + actual + ", not " + expected);
    }

    private static Frame box(int top, int bottom, Frame... children) { return new Frame(top, bottom, List.of(children), children.length == 0, false, false); }

    /** A scroll view, a drawing or anything else that is as high as its frame. */
    private static Frame leaf(int top, int bottom) { return new Frame(top, bottom, List.of(), false, false, false); }

    private static Frame text(int top, int bottom) { return new Frame(top, bottom, List.of(), false, false, true); }

    /** A box that cuts off what reaches out of it. */
    private static Frame window(int top, int bottom, Frame... children) { return new Frame(top, bottom, List.of(children), false, true, false); }

    /** A number of [places] on its way from one value to another: in each place all ten digits and the first again, below each other. */
    private static Frame counting(int top, int line, int places) {
        Frame[] wheels = new Frame[places];
        java.util.Arrays.setAll(wheels, place -> box(0, line, text(0, line), box(0, 11 * line, digits(line))));
        return window(top, top + line, wheels);
    }

    private static Frame[] digits(int line) {
        Frame[] digits = new Frame[11];
        java.util.Arrays.setAll(digits, digit -> text(digit * line, (digit + 1) * line));
        return digits;
    }

    private static int measure(int host, Frame... roots) { return ContentHeight.INSTANCE.of(List.of(box(0, host, roots)), host, DENSITY); }

    /** `TakuSurface`, which is as high as its host. */
    private static int surface(int host, Frame... children) { return measure(host, box(0, host, children)); }

    private static void aHighCardIsNotCutToItsFirstHeight() {
        check(1100, surface(HOST, box(0, 1100, leaf(0, 60), leaf(1000, 1100))), "the button below the sliders");
        check(1100, surface(1100, box(0, 1100, leaf(0, 60), leaf(1000, 1100))), "and it stays there");
    }

    /** Chat mounts a card in 360 dp and once cut it off at 560, with its buttons. */
    private static void aChatCardIsAsHighAsItsContent() {
        int first = Math.round(360 * DENSITY);
        for (int dp : new int[] {800, 1200}) {
            int high = Math.round(dp * DENSITY);
            check(high, settle(first, host -> box(0, host, box(0, high, leaf(0, 60), leaf(high - 126, high)))), dp + " dp");
        }
    }

    private static void aLowCardTakesNoMoreThanItNeeds() {
        check(356, surface(HOST, box(0, 356, leaf(0, 356))), "a flight");
        check(356, surface(356, box(0, 356, leaf(0, 356))), "and it stays there");
    }

    private static void whatReachesOutOfItsParentsCounts() {
        Frame rows = box(0, 700, box(20, 600, leaf(0, 50), leaf(900, 980)));
        check(20 + 980, surface(HOST, rows), "the lowest view, through every parent");
        check(16 + 8 + 1200 + 16, surface(HOST, box(16, HOST - 16, box(8, HOST - 40, leaf(0, 1200)))), "a card stretched to its surface, with the padding of the surface");
        check(1200 + 6, measure(HOST, box(0, 500, leaf(0, 1200))), "a root of its own height");
    }

    private static void thePaddingBelowIsTheOneAbove() {
        check(42 + 1000 + 42, surface(HOST, box(42, 1042, leaf(0, 1000))), "a high panel");
        check(42 + 300 + 42, surface(HOST, box(42, 342, leaf(0, 300))), "a low one");
        check(300 + 200 + 63, surface(HOST, box(300, 500, leaf(0, 200))), "content in the middle has no such padding");
    }

    private static void aScrollViewIsAsHighAsItsFrame() {
        check(HOST, surface(HOST, leaf(0, 60), leaf(60, HOST)), "a list below a header");
        check(HOST, surface(HOST, leaf(42, HOST)), "which stands on the bottom edge");
    }

    /** What a card asks for, until it asks for what it has. */
    private static int settle(java.util.function.IntFunction<Frame> root) { return settle(HOST, root); }

    private static int settle(int first, java.util.function.IntFunction<Frame> root) {
        int host = first;
        for (int turn = 0; turn < 8; turn++) {
            int asked = measure(host, root.apply(host));
            if (Math.abs(asked - host) < 4) return host;
            host = asked;
        }
        throw new AssertionError("never settles, now at " + host);
    }

    private static void everyCardSettles() {
        check(1100, settle(host -> box(0, host, box(0, 1100, leaf(0, 1100)))), "high");
        check(356, settle(host -> box(0, host, box(0, 356, leaf(0, 356)))), "low");
        check(406, settle(host -> box(0, 400, leaf(0, 360))), "a root of its own height with padding only below");
        check(400, settle(host -> box(0, host, box(0, 400, leaf(0, 360)))), "and one in a surface");
        check(HOST, settle(host -> box(0, host, leaf(42, 100), leaf(host - 60, host))), "a button held at the bottom edge");
        check(HOST, settle(host -> box(0, host, leaf(0, 300), box(host - 100, host + 40))), "a shape that bleeds out below");
        check(1000, settle(host -> box(0, host, box(0, 1000, leaf(0, 1000), box(900, 1100)))), "also out of a card that is high itself");
    }

    /** The storage card from 80 to 137, which became 640 dp high while it counted. */
    private static void aNumberThatCountsKeepsTheCardAsHighAsItIs() {
        int line = 105;
        java.util.function.IntFunction<Frame> card = places -> box(0, 620, leaf(0, 40), places == 0 ? text(60, 60 + line) : counting(60, line, places), leaf(560, 620));
        for (int host : new int[] {HOST, 620}) {
            int rest = surface(host, card.apply(0));
            check(620, rest, "at rest");
            for (int places = 1; places <= 4; places++) check(rest, surface(host, card.apply(places)), "counting in " + places + " places");
        }
        // The number is all there is, or stands last.
        check(line, surface(line, counting(0, line, 3)), "a card that is only the number");
        check(300, surface(300, box(0, 300, leaf(0, 40), counting(300 - line, line, 3))), "a number on the bottom edge");
        check(300 + 6, measure(HOST, box(0, 300, counting(300 - line, line, 3))), "in a root of its own height");
        check(300, surface(300, box(0, 300, box(16, 284, leaf(0, 40), counting(268 - line, line, 3)))), "above the padding of a box in the card");
        for (int wheel : new int[] {line, 300}) check(620, settle(host -> box(0, host, box(0, 620, leaf(0, 40), counting(620 - wheel, wheel, 3)))), "however large its text, " + wheel);
    }

    /** What is cut off only because the surface is low is content: the surface grows for it. */
    private static void aBoxThatFillsItsSurfaceAndCutsOffStillGrows() {
        check(1200, settle(host -> box(0, host, window(0, host, leaf(0, 1200)))), "a scene as high as the surface");
        check(16 + 1200 + 16, settle(host -> box(0, host, window(16, host - 16, leaf(0, 1200)))), "with padding around it");
        check(1200, settle(host -> box(0, host, leaf(0, 100), window(100, host, leaf(0, 1100)))), "below a title");
        check(1000 + 6, settle(host -> box(0, host, window(0, 1000, leaf(0, 1000), leaf(940, 1300)))), "one of its own height keeps that");
    }

    /** Where the surface ends is handed on through every box that ends there, however low it is at first. */
    private static void whatTheSurfaceEndsIsFoundThroughTheBoxesAroundIt() {
        check(1200, settle(host -> box(0, host, box(0, host, window(0, host, leaf(0, 1200))))), "a box around the scene");
        check(1200, settle(host -> box(0, host, box(0, host, box(0, host, window(0, host, box(0, host, leaf(0, 1200))))))), "and more, also in it");
        check(8 + 16 + 1200 + 16 + 8, settle(host -> box(0, host, box(8, host - 8, window(16, host - 32, leaf(0, 1200))))), "each with its padding");
        check(1200, settle(host -> box(0, host, window(0, host, window(0, host, leaf(0, 1200))))), "a scene in a card that cuts off too");
        check(16 + 710 + 16, settle(host -> box(0, host, window(16, host - 16, leaf(0, 710)))), "what lacks less than the padding");
        check(1200, settle(210, host -> box(0, host, window(0, host, leaf(0, 1200)))), "a surface of 80 dp");
        check(1200, settle(210, host -> box(0, host, window(0, host, leaf(0, host), leaf(0, 1200)))), "with a drawing behind it");
        check(HOST - 210 + 1200, settle(host -> box(0, host, leaf(0, HOST - 210), window(HOST - 210, host, leaf(0, 1200)))), "80 dp left below a title");
        check(HOST - 210 + 1200, settle(host -> box(0, host, box(0, host, leaf(0, HOST - 210), window(HOST - 210, host, leaf(0, 1200))))), "in a box as well");
    }

    private static void aWindowWithAHeightOfItsOwnKeepsIt() {
        java.util.function.IntFunction<Frame> card = host -> box(0, host, box(0, 620, leaf(0, 40), window(60, 480, leaf(0, 1200)), leaf(500, 620)));
        for (int first : new int[] {210, 480, 620, HOST}) check(620, settle(first, card), "inside a card, from " + first);
        java.util.function.IntFunction<Frame> last = host -> box(0, host, box(0, 620, leaf(0, 40), window(60, 620, leaf(0, 1200))));
        for (int first : new int[] {210, 620, HOST}) check(620 + 6, settle(first, last), "at the end of one, from " + first);
    }

    private static void nothingToMeasureIsNoHeight() {
        check(0, ContentHeight.INSTANCE.of(List.of(), HOST, DENSITY), "no root yet");
        check(0, surface(0), "no surface yet");
        check(HOST, surface(HOST), "an empty surface asks for nothing");
    }

    public static void main(String[] args) {
        aHighCardIsNotCutToItsFirstHeight();
        aChatCardIsAsHighAsItsContent();
        aLowCardTakesNoMoreThanItNeeds();
        whatReachesOutOfItsParentsCounts();
        thePaddingBelowIsTheOneAbove();
        aScrollViewIsAsHighAsItsFrame();
        everyCardSettles();
        aNumberThatCountsKeepsTheCardAsHighAsItIs();
        aBoxThatFillsItsSurfaceAndCutsOffStillGrows();
        whatTheSurfaceEndsIsFoundThroughTheBoxesAroundIt();
        aWindowWithAHeightOfItsOwnKeepsIt();
        nothingToMeasureIsNoHeight();
        System.out.println("ContentHeightTest passed");
    }
}
