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
            Clips store = new Clips(root, 104);
            byte[] sample = {1, 2, 3, 4};
            store.append(sample, 4, 2000);
            Clips.Entry first = store.history().get(0);
            Path dir = root.resolve(first.id());
            byte[] wav = Files.readAllBytes(dir.resolve("audio.wav"));
            check(wav.length == 48 && Arrays.equals(sample, Arrays.copyOfRange(wav, 44, 48)));
            Files.writeString(dir.resolve("text"), "fixture");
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
                    check(new Clips(root, 104).history().isEmpty());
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
            CaptureLoop.collect(run, store, run::active, (pcm, offset, length) -> {
                held[0] = pcm;
                Arrays.fill(pcm, offset, offset + length, (byte) 7);
                if (offset > 0) run.end(reason);
                return length;
            });
            check(Arrays.equals(held[0], new byte[Clips.SEGMENT]));
            if (reason == Run.End.GAP) {
                check(store.history().isEmpty());
            } else {
                check(store.history().size() == 1);
                Path audio = root.resolve(store.history().get(0).id()).resolve("audio.wav");
                check(Files.size(audio) == 44 + 3200);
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
        test("unsafe before read", () -> {
            int n = Gate.read(() -> false, () -> { throw new AssertionError(); });
            check(n == 0);
        });
        test("call during read discards block", () -> {
            boolean[] allowed = {true};
            check(Gate.read(() -> allowed[0], () -> { allowed[0] = false; return 3200; }) == 0);
        });
        test("safe block", () -> check(Gate.read(() -> true, () -> 32) == 32));
        for (String scenario : List.of("delete", "rotate", "recover", "invalid", "oversize")) {
            test(scenario, () -> storage(Path.of(args[0]), scenario));
        }
        if (failed > 0) throw new AssertionError(failed + " checks failed");
    }
}
