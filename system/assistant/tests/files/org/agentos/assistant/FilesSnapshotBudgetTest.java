package org.agentos.assistant;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;

public final class FilesSnapshotBudgetTest {
    private static final long LARGE = FilesLogic.MAX_READ_BYTES;
    private static int checks;
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); checks++; }
    private static Runnable open(FilesSnapshotBudget budget, int uid, long size) throws IOException {
        return budget.open(uid, size, onClose -> onClose);
    }
    private static void busy(FilesSnapshotBudget budget, int uid, long size) throws IOException {
        try { open(budget, uid, size); throw new AssertionError("Exceeded quota"); }
        catch (FileNotFoundException expected) { check("FILE_READ_BUSY".equals(expected.getMessage()), "Busy code"); }
    }

    public static void main(String[] args) throws Exception {
        var budget = new FilesSnapshotBudget();
        var first = open(budget, 1, LARGE);
        var second = open(budget, 1, LARGE);
        busy(budget, 1, 1); // The copies finished, but their descriptors remain open.
        var third = open(budget, 2, LARGE);
        var fourth = open(budget, 2, LARGE);
        busy(budget, 3, 1);
        first.run(); first.run(); // Close callbacks can arrive after cleanup.
        var replacement = open(budget, 3, LARGE);
        busy(budget, 1, 1);
        second.run(); third.run(); fourth.run(); replacement.run();

        List<Runnable> retained = new ArrayList<>();
        for (int i = 0; i < 4; i++) retained.add(open(budget, 1, 1));
        busy(budget, 1, 1);
        for (int i = 0; i < 4; i++) retained.add(open(budget, 2, 1));
        busy(budget, 3, 1);
        retained.forEach(Runnable::run);
        for (int i = 0; i < 10; i++) {
            try { budget.open(1, LARGE, close -> { throw new IOException("Failed before handoff"); }); }
            catch (IOException expected) { check("Failed before handoff".equals(expected.getMessage()), "Failed open returns capacity"); }
            try { budget.open(1, LARGE, close -> { close.run(); throw new CancellationException(); }); }
            catch (CancellationException expected) { checks++; }
        }
        var recovered = open(budget, 1, LARGE);
        var last = open(budget, 1, LARGE);
        busy(budget, 1, 1);
        recovered.run(); last.run();
        System.out.println("FilesSnapshotBudgetTest: " + checks + " checks passed");
    }
}
