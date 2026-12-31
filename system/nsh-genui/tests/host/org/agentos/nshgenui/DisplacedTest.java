package org.agentos.nshgenui;

import java.util.List;
import kotlin.Pair;
import org.agentos.genui.MountIdentity;

/** A presentation has one session; the view it is taken from is told, and told again when it is free. */
public final class DisplacedTest {
    private static final String PANEL = "panel:home";

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static MountIdentity mount(String view, long number) { return new MountIdentity(PANEL, view, number); }

    private static void theViewThatLostItIsToldOnceItIsFree() {
        Displaced<String> displaced = new Displaced<>();
        MountIdentity onHome = mount("home", 1);
        check(displaced.take(onHome, "to-home", mount("detail", 1)), "another view took it");
        check(displaced.free("panel:other").isEmpty(), "another presentation is none of its business");
        List<Pair<MountIdentity, String>> told = displaced.free(PANEL);
        check(told.size() == 1 && told.get(0).getFirst().equals(onHome) && told.get(0).getSecond().equals("to-home"), "with the mount it lost: " + told);
        check(displaced.free(PANEL).isEmpty(), "only once");
    }

    private static void aViewThatMountsAgainWaitsForNothing() {
        Displaced<String> displaced = new Displaced<>();
        check(!displaced.take(mount("home", 1), "to-home", mount("home", 2)), "its own next mount takes nothing from it");
        check(displaced.free(PANEL).isEmpty(), "nobody waits");

        displaced.take(mount("home", 2), "to-home", mount("detail", 1));
        displaced.has(mount("home", 3));
        check(displaced.free(PANEL).isEmpty(), "it took the presentation back itself");

        displaced.take(mount("home", 3), "to-home", mount("detail", 2));
        displaced.leaves(mount("home", 3));
        check(displaced.free(PANEL).isEmpty(), "it left");
    }

    private static void everyViewThatLostItIsTold() {
        Displaced<String> displaced = new Displaced<>();
        displaced.take(mount("home", 1), "to-home", mount("list", 1));
        displaced.take(mount("list", 1), "to-list", mount("detail", 1));
        displaced.take(mount("home", 1), "to-home", mount("detail", 1));
        List<Pair<MountIdentity, String>> told = displaced.free(PANEL);
        check(told.size() == 2, "each once: " + told);
        check(told.stream().map(Pair::getSecond).toList().containsAll(List.of("to-home", "to-list")), "both");
    }

    private static void viewsThatNeverComeBackAreForgotten() {
        Displaced<String> displaced = new Displaced<>();
        for (int view = 1; view <= 40; view++) displaced.take(mount("view-" + view, 1), "to-" + view, mount("view-" + (view + 1), 1));
        List<Pair<MountIdentity, String>> told = displaced.free(PANEL);
        check(told.size() <= 8, "not all forty: " + told.size());
        check(told.get(told.size() - 1).getSecond().equals("to-40"), "the last to lose it is among them");
    }

    private static void aPictureIsNoLargerThanItMayBe() {
        check(PictureSize.INSTANCE.of(1080, 900, 2_400_000).equals(new Pair<>(1080, 900)), "an ordinary card as it is");
        Pair<Integer, Integer> high = PictureSize.INSTANCE.of(1080, 5250, 2_400_000);
        check((long) high.getFirst() * high.getSecond() <= 2_400_000L, "within the limit: " + high);
        check(Math.abs(high.getSecond() * 1080.0 / high.getFirst() - 5250) < 12, "in its proportions: " + high);
        check(PictureSize.INSTANCE.of(1, 100_000_000, 2_400_000).getFirst() == 1, "never nothing");
    }

    public static void main(String[] args) {
        theViewThatLostItIsToldOnceItIsFree();
        aViewThatMountsAgainWaitsForNothing();
        everyViewThatLostItIsTold();
        viewsThatNeverComeBackAreForgotten();
        aPictureIsNoLargerThanItMayBe();
        System.out.println("DisplacedTest passed");
    }
}
