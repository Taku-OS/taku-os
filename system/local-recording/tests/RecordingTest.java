// SPDX-License-Identifier: Apache-2.0
package org.agentos.recording;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

public final class RecordingTest {
    private static int failed;
    private static void test(String name, Runnable body) {
        try {
            body.run();
            System.out.println("PASS " + name);
        } catch (Throwable failure) {
            failed++;
            System.err.println("FAIL " + name + " (" + failure.getClass().getSimpleName() + ")");
        }
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void storage(Path parent, String scenario) {
        try {
            Path root = Files.createDirectory(parent.resolve(scenario));
            Clips store = new Clips(root, 120);
            byte[] sample = {1, 2, 3, 4};
            store.append(sample, 4, 2000);
            Clips.Entry first = store.history().get(0);
            Path dir = root.resolve(first.id());
            byte[] wav = Files.readAllBytes(dir.resolve("audio.wav"));
            check(wav.length == 48 && Arrays.equals(sample, Arrays.copyOfRange(wav, 44, 48)));
            Files.writeString(dir.resolve("text"), "fixture");
            store.gapAfter(first.id(), 1200);
            check(store.history().get(0).gapAfterMs() == 1200);
            switch (scenario) {
                case "delete" -> {
                    store.delete(first.id());
                    check(store.history().isEmpty() && !Files.exists(dir));
                }
                case "rotate" -> {
                    store.append(sample, 4, 1000);
                    check(store.history().size() == 2);
                    store.append(sample, 4, 500);
                    check(!Files.exists(dir) && store.history().size() == 2);
                    check(store.history().get(0).millis() == 500);
                }
                case "recover" -> {
                    Files.move(dir, root.resolve("trash"));
                    Files.write(Files.createDirectory(root.resolve("pending")).resolve("audio.wav"), sample);
                    check(new Clips(root, 120).history().isEmpty());
                    check(!Files.exists(root.resolve("pending")) && !Files.exists(root.resolve("trash")));
                }
                case "invalid" -> {
                    try {
                        store.delete("..");
                        throw new AssertionError();
                    } catch (IllegalArgumentException expected) { check(Files.exists(dir)); }
                }
                case "oversize" -> {
                    try {
                        store.append(new byte[80], 80, 3000);
                        throw new AssertionError();
                    } catch (IllegalArgumentException expected) { check(Files.exists(dir)); }
                }
                default -> throw new AssertionError();
            }
        } catch (java.io.IOException e) { throw new AssertionError(e); }
    }

    private static void tail(Path root, Run.End reason) {
        Run run = new Run();
        check(run.claim(run.confirm(true, true)));
        run.listening();
        Clips store = new Clips(root, Clips.LIMIT);
        byte[][] held = new byte[1][];
        try {
            new CaptureLoop(run, store, new CaptureLoop.Source() {
                public CaptureLoop.Input check() { return CaptureLoop.Input.READY; }
                public long elapsed() { return 1; }
                public void waitForData() { throw new AssertionError(); }
                public void publish(boolean missing) { throw new AssertionError(); }
                public int read(byte[] pcm) {
                    if (held[0] != null) run.end(reason);
                    held[0] = pcm;
                    Arrays.fill(pcm, (byte) 7);
                    return pcm.length;
                }
            }).collect();
            check(Arrays.equals(held[0], new byte[3200]));
            // Keep the first verified block, never the in-flight block at interruption.
            check(store.history().size() == 1);
            Path audio = root.resolve(store.history().get(0).id()).resolve("audio.wav");
            check(Files.size(audio) == 44 + 3200);
        } catch (java.io.IOException failure) { throw new AssertionError(failure); }
    }

    private static void sampleChecks(Path root, String scenario) {
        Run run = new Run();
        check(run.claim(run.confirm(true, true)));
        run.listening();
        Clips store = new Clips(root, Clips.LIMIT);
        boolean gap = List.of("spike", "leading", "missing", "queued").contains(scenario);
        class Script implements CaptureLoop.Source {
            int reads;
            public long elapsed() { return reads * 100L; }
            public void waitForData() {}
            public void publish(boolean missing) {
                if (missing) run.missing();
                else {
                    RecordingTest.check(scenario.equals("leading") && reads == 4 ||
                            scenario.equals("queued") && reads == 5);
                    run.listening();
                }
            }
            public CaptureLoop.Input check() {
                if (scenario.equals("before") || scenario.equals("during") && reads > 0) return CaptureLoop.Input.STOP;
                if (gap && reads == 0) return CaptureLoop.Input.MISSING;
                return CaptureLoop.Input.READY;
            }
            public int read(byte[] block) {
                reads++;
                RecordingTest.check(reads < 7);
                if (scenario.equals("queued")) {
                    if (reads == 3) return 0; // end of the pre-recovery queue
                    if (reads == 6) run.end(Run.End.STOP);
                    Arrays.fill(block, (byte) (reads < 3 ? 9 : 2));
                    return block.length;
                }
                if (reads == 2 && gap) return 0;
                if (reads == (gap ? 5 : 2)) run.end(Run.End.STOP);
                Arrays.fill(block, (byte) (scenario.equals("missing") || scenario.equals("spike") && reads == 4 ? 0 : 1));
                return block.length;
            }
        }
        Script script = new Script();
        CaptureLoop loop = new CaptureLoop(run, store, script);
        try {
            loop.collect();
            var clips = store.history();
            switch (scenario) {
                case "before" -> check(script.reads == 0 && clips.isEmpty());
                case "during" -> check(script.reads == 1 && clips.isEmpty() && run.interrupted());
                case "clean" -> check(clips.size() == 1 && clips.get(0).durationMs() == 100);
                case "queued" -> {
                    check(clips.size() == 1 && clips.get(0).durationMs() == 200);
                    byte[] audio = Files.readAllBytes(root.resolve(clips.get(0).id()).resolve("audio.wav"));
                    for (int i = 44; i < audio.length; i++) check(audio[i] == 2);
                }
                case "leading" -> check(clips.size() == 1 && clips.get(0).gapBeforeMs() > 0 && clips.get(0).durationMs() == 200);
                default -> check(loop.emptyGap() && clips.isEmpty());
            }
        } catch (java.io.IOException failure) { throw new AssertionError(failure); }
    }

    public static void main(String[] args) {
        for (Run.End reason : Run.End.values()) {
            test("clip tail and buffer wipe on " + reason, () -> tail(Path.of(args[0], reason.name()), reason));
        }
        test("default off / no service replay", () -> {
            Run run = new Run();
            check(!run.claim(0) && !run.active());
        });
        test("foreground consent only", () -> {
            Run run = new Run();
            check(run.confirm(false, true) == 0 && run.confirm(true, false) == 0);
        });
        test("single use / stale request", () -> {
            Run run = new Run();
            int id = run.confirm(true, true);
            check(id > 0 && run.claim(id) && !run.claim(id) && run.confirm(true, true) == 0);
            check(!new Run().claim(id));
        });
        test("stop beats delayed start", () -> {
            Run run = new Run();
            int id = run.confirm(true, true);
            run.end(Run.End.STOP);
            check(!run.claim(id) && !run.active());
        });
        for (Run.End end : Run.End.values()) {
            test("no auto-resume after " + end, () -> {
                Run run = new Run();
                int id = run.confirm(true, true);
                check(run.claim(id) && run.active());
                run.end(end);
                check(!run.active() && !run.claim(id));
                run.finish();
                int next = run.confirm(true, true);
                check(next != id && !run.claim(id) && run.claim(next));
            });
        }
        test("allow healthy input", () -> check(new Gate(true, true, true, true, true, true, true).safe()));
        for (int index = 0; index < 7; index++) {
            int fault = index;
            test(List.of("unknown or disabled settings", "hidden notification", "locked or screen off",
                    "permission revoked", "ringing or call", "VoIP or Live mode", "another mic or silenced").get(index),
                    () -> check(!new Gate(fault != 0, fault != 1, fault != 2, fault != 3,
                            fault != 4, fault != 5, fault != 6).safe()));
        }
        test("existing consent survives lock and calls", () ->
                check(Gate.continuing(true, true, true)));
        test("missing cannot resurrect a stopped session", () -> {
            Run run = new Run();
            check(run.claim(run.confirm(true, true)));
            run.listening();
            run.missing();
            check(run.active() && run.busy() && run.state() == Run.State.MISSING);
            run.end(Run.End.STOP);
            run.listening();
            check(!run.active());
        });
        test("pause keeps checked tail", () -> {
            Run run = new Run();
            check(run.claim(run.confirm(true, true)));
            run.listening();
            check(run.state() == Run.State.RECORDING);
            run.end(Run.End.PAUSE);
            check(!run.interrupted() && !run.active());
            run.finish();
            check(run.state() == Run.State.PAUSED);
        });
        test("interruption wins over stop", () -> {
            Run run = new Run();
            check(run.claim(run.confirm(true, true)));
            run.listening();
            run.end(Run.End.GAP);
            run.end(Run.End.STOP);
            check(run.interrupted());
            run.finish();
            check(run.state() == Run.State.INTERRUPTED);
        });
        for (String scenario : List.of("before", "during", "clean", "spike", "leading", "missing", "queued")) {
            test("sample checks " + scenario, () -> sampleChecks(Path.of(args[0], scenario), scenario));
        }
        for (String scenario : List.of("delete", "rotate", "recover", "invalid", "oversize")) {
            test(scenario, () -> storage(Path.of(args[0]), scenario));
        }
        if (failed > 0) throw new AssertionError(failed + " checks failed");
    }
}
