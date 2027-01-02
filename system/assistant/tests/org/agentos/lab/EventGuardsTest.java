package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The four rules every event task stands on, each over all of its cases: what the user's word reaches, the
 * one-way life of a wake, one open question per schedule, and a change the user asked for. Uses the same
 * bus, file store and task directories as {@link ProactiveEventsTest}.
 */
public final class EventGuardsTest {
    private static final String A = ProactiveEventsTest.A, B = ProactiveEventsTest.B, SHOP = "com.example.shop";
    private static final ProactiveEvents.VoucherCheck TAPPED = (key, thread, turn, decision, voucher) -> voucher.equals("minted");
    private static int checks;

    private static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    private static void rejects(String code, ProactiveEventBusTest.Action action, String reason) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException | java.io.IOException expected) { check(expected.getMessage().equals(code), reason + ": expected " + code + ", got " + expected.getMessage()); return; }
        throw new AssertionError(reason + ": expected " + code);
    }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("taku-event-guards").toFile();
        try {
            reachIsTheOneReading();
            everyWriteIsJudgedByItsReach(new File(root, "reach"));
            aRunKeepsNothingItsScheduleLost(new File(root, "run"));
            anOmittedModeStays(new File(root, "mode"));
            wakesOnlyMoveForward();
            recoveryRunsNothingTwice(new File(root, "recovery"));
            oldStoresKeepWhatHappened(new File(root, "old"));
            oneQuestionPerSchedule(new File(root, "attention"));
            oneYesAnswersEveryQuestion(new File(root, "answer"));
            lateAnswersAreStale(new File(root, "late"));
            changesStayOpenUntilTheirOwnApproval();
        } finally { ProactiveEventsTest.delete(root); }
        System.out.println("EventGuardsTest: " + checks + " checks passed");
    }

    // ---------------------------------------------------------------- fixtures

    private static JSONObject scope(String... packages) throws Exception {
        return packages.length == 0 ? new JSONObject().put("capabilities", new JSONArray())
                : new JSONObject().put("capabilities", new JSONArray().put("background_apps")).put("packages", new JSONArray(packages));
    }

    private static JSONObject schedule(ProactiveEvents events, JSONObject scope) throws Exception {
        return events.tool(A, new JSONObject().put("action", "subscribe").put("label", "Order status").put("instructions", "Check the order.")
                .put("cron", new JSONObject().put("expr", "* * * * *").put("timeZone", "UTC")).put("requestedScope", scope)).getJSONObject("binding");
    }

    private static JSONObject tap(ProactiveEvents events, JSONObject request) throws Exception {
        return events.request(new JSONObject(request.toString()).put("uiVoucher", "minted"), TAPPED);
    }

    private static JSONObject authorize(JSONObject binding, String authorization) throws Exception {
        return new JSONObject().put("action", "authorize").put("id", binding.getString("id")).put("authorization", authorization)
                .put("expectedRevision", binding.getLong("revision")).put("expectedDecision", binding.optLong("decision"));
    }

    private static JSONObject confirm(JSONObject binding, File job, boolean always) throws Exception {
        return new JSONObject().put("action", "confirm").put("taskId", job.getName()).put("expectedRevision", binding.getLong("revision")).put("always", always);
    }

    private static JSONObject binding(ProactiveEvents events) throws Exception { return events.control(new JSONObject().put("action", "list")).getJSONArray("bindings").getJSONObject(0); }

    private static File nextRun(ProactiveEvents events, File root) throws Exception {
        ProactiveEventsTest.clock.addAndGet(60_000);
        check(ProactiveEventsTest.tick(events) == 1, "One run is due");
        return ProactiveEventsTest.task(root, ProactiveEventsTest.onlyTask(root));
    }

    private static void later(ProactiveEvents events) throws Exception { ProactiveEventsTest.clock.addAndGet(1000); ProactiveEventsTest.tick(events); }

    private static String state(ProactiveEvents events, File job) throws Exception { return events.bus.wake(job.getName()).getString("state"); }

    /** What waits for the user, as "proposals/grants/blocked"; the counts of the status read must say the same. */
    private static String waiting(ProactiveEvents events) throws Exception {
        JSONObject rows = events.control(new JSONObject().put("action", "proposals")), counts = events.control(new JSONObject().put("action", "status"));
        String shown = rows.getJSONArray("proposals").length() + "/" + rows.getJSONArray("grants").length() + "/" + rows.getJSONArray("blocked").length();
        check(shown.equals(counts.getInt("openProposals") + "/" + counts.getInt("pendingGrants") + "/" + counts.getInt("blockedRuns")), "Cards and counts come from one place: " + shown);
        return shown;
    }

    private static EventOutcome.Verdict verdict(String state, String message) { return new EventOutcome.Verdict(state, message); }

    // ---------------------------------------------------------------- 1. reach

    private static void reachIsTheOneReading() throws Exception {
        JSONObject open = new JSONObject().put("packageName", SHOP);
        JSONObject given = new JSONObject().put("enabled", true).put("authorization", "preauthorized").put("permissionMode", "readOnly").put("executionScope", scope(SHOP));
        EventReach scoped = EventReach.of(given), asking = EventReach.of(new JSONObject(given.toString()).put("permissionMode", "ask"));
        EventReach reading = EventReach.of(new JSONObject(given.toString()).put("executionScope", scope()));
        check(scoped.autoWake() && !scoped.askable() && scoped.permits("open_app", open), "readOnly carries exactly its scope and asks for nothing");
        check(asking.autoWake() && asking.askable() && !asking.permits("open_app", open), "ask asks for every action and ignores the scope");
        check(reading.autoWake() && !reading.equals(EventReach.NONE), "Waking by itself to read is an allowance of its own");
        for (String gone : new String[]{"proposal", "wait"}) check(EventReach.of(new JSONObject(given.toString()).put("authorization", gone)).equals(EventReach.NONE), gone + " allows nothing");
        check(EventReach.of(new JSONObject(given.toString()).put("enabled", false)).equals(EventReach.NONE), "nor does a binding that is off");
        check(EventReach.mode(new JSONObject().put("permissionMode", "full")).equals("readOnly"), "No event is ever full");
    }

    /** Every pair of authorization, mode and scope, through every user write that can make the change. */
    private static void everyWriteIsJudgedByItsReach(File root) throws Exception {
        String[][] states = new String[8][];
        for (int i = 0; i < 8; i++) states[i] = new String[]{i < 4 ? "proposal" : "preauthorized", i % 4 < 2 ? "readOnly" : "ask", i % 2 == 0 ? "" : SHOP};
        int pair = 0;
        for (String[] from : states) for (String[] to : states) for (String way : new String[]{"set", "authorize"}) {
            // Only an edit can change the scope.
            if (way.equals("authorize") && !from[2].equals(to[2])) continue;
            String name = way + " " + String.join("/", from) + " to " + String.join("/", to);
            File home = new File(root, Integer.toString(pair++));
            ProactiveEvents events = ProactiveEventsTest.open(home);
            JSONObject made = schedule(events, from[2].isEmpty() ? scope() : scope(from[2]));
            JSONObject before = tap(events, authorize(made, from[0]).put("permissionMode", from[1])).getJSONObject("binding");
            File job = nextRun(events, home);
            before = binding(events);
            if (from[0].equals("preauthorized")) check(events.bus.admit(job.getName(), A) != null, "Running");
            JSONObject request = authorize(before, to[0]).put("permissionMode", to[1]);
            if (way.equals("set")) request.put("action", "set").put("requestedScope", to[2].isEmpty() ? scope() : scope(to[2]));
            boolean yes = to[0].equals("preauthorized");
            if (yes) {
                JSONObject blind = new JSONObject(request.toString());
                blind.remove("expectedRevision");
                rejects("EVENT_REVISION_REQUIRED", () -> tap(events, blind), name);
                rejects("UI_CONFIRMATION_REQUIRED", () -> events.request(request, TAPPED), name);
                rejects("EVENT_BINDING_STALE_REVISION", () -> tap(events, new JSONObject(request.toString()).put("expectedRevision", request.getLong("expectedRevision") + 1)), name);
                check(binding(events).getLong("revision") == before.getLong("revision"), "A refused write changes nothing: " + name);
            }
            JSONObject after = (yes ? tap(events, request) : events.request(request, TAPPED)).getJSONObject("binding");
            check(after.getString("authorization").equals(to[0]) && after.getString("permissionMode").equals(to[1]), "It says what the user said: " + name);
            EventReach now = EventReach.of(after), left = events.bus.turnReach(job.getName(), A);
            check(now.covers(left), "No run keeps more than is allowed now: " + name + " " + left + " / " + now);
            boolean lost = from[0].equals("preauthorized") && !now.covers(EventReach.of(before));
            if (from[0].equals("preauthorized") && (lost || !from[2].equals(to[2])))
                check(left.equals(EventReach.NONE), "Less than before ends what was allowed before: " + name);
            if (lost) check(new File(job, "cancel").isFile() && state(events, job).equals("stopping"), "and stops it: " + name);
        }
        // A mode alone can widen too, without a word about authorization.
        for (String[] modes : new String[][]{{"readOnly", "ask"}, {"ask", "readOnly"}}) {
            File home = new File(root, "mode-" + modes[1]);
            ProactiveEvents events = ProactiveEventsTest.open(home);
            JSONObject binding = tap(events, authorize(schedule(events, scope(SHOP)), "preauthorized").put("permissionMode", modes[0])).getJSONObject("binding");
            JSONObject edit = new JSONObject().put("action", "set").put("id", binding.getString("id")).put("permissionMode", modes[1]);
            rejects("EVENT_REVISION_REQUIRED", () -> tap(events, edit), "mode only");
            rejects("UI_CONFIRMATION_REQUIRED", () -> events.request(new JSONObject(edit.toString()).put("expectedRevision", binding.getLong("revision")), TAPPED), "mode only");
            JSONObject after = tap(events, edit.put("expectedRevision", binding.getLong("revision"))).getJSONObject("binding");
            check(after.getString("authorization").equals("preauthorized") && after.getString("permissionMode").equals(modes[1]), "The schedule stays allowed in its new mode");
        }
    }

    /** One run was allowed to look things up unasked, on a schedule that asks for everything. Then the user decides about the schedule. */
    private static void aRunKeepsNothingItsScheduleLost(File root) throws Exception {
        JSONObject lookup = new JSONObject().put("action", "refresh");
        for (boolean running : new boolean[]{false, true}) for (String way : new String[]{"authorize", "set", "mode", "always", "quiet"}) {
            String name = way + (running ? " while it runs" : " while it waits");
            File home = new File(root, way + running);
            ProactiveEvents events = ProactiveEventsTest.open(home);
            JSONObject made = schedule(events, new JSONObject().put("capabilities", new JSONArray().put("web_lookup")));
            tap(events, authorize(made, "proposal").put("permissionMode", "ask"));
            File job = nextRun(events, home);
            tap(events, confirm(binding(events), job, false).put("permissionMode", "readOnly"));
            if (running) check(events.bus.admit(job.getName(), A) != null && events.bus.turnReach(job.getName(), A).permits("weather", lookup), "The run looks up without asking");
            JSONObject seen = binding(events), edit = new JSONObject().put("action", "set").put("id", seen.getString("id")).put("expectedRevision", seen.getLong("revision"));
            check(seen.getString("permissionMode").equals("ask") && seen.getString("authorization").equals("proposal"), "Its schedule still asks");
            switch (way) {
                case "authorize" -> tap(events, authorize(seen, "preauthorized").put("permissionMode", "ask"));
                case "set" -> tap(events, authorize(seen, "preauthorized").put("permissionMode", "ask").put("action", "set"));
                case "mode" -> events.request(edit.put("permissionMode", "ask"), TAPPED);
                case "always" -> {
                    ProactiveEventsTest.clock.addAndGet(60_000);
                    check(ProactiveEventsTest.tick(events) == 1, "The next run asks");
                    tap(events, confirm(seen, new File(events.control(new JSONObject().put("action", "proposals")).getJSONArray("proposals").getJSONObject(0).getString("taskId")), true));
                }
                default -> events.request(edit.put("doNotDisturb", new JSONObject().put("start", "22:00").put("end", "07:00").put("timeZone", "UTC")), TAPPED);
            }
            boolean kept = way.equals("quiet");
            check(state(events, job).equals(kept ? running ? "running" : "confirmed" : running ? "stopping" : "revoked"), name + ": " + state(events, job));
            check(new File(job, "cancel").isFile() != kept, "and its job with it: " + name);
            if (!running) check((events.bus.admit(job.getName(), A) != null) == kept, "It starts only if it still may: " + name);
            check(events.bus.turnReach(job.getName(), A).permits("weather", lookup) == kept, "No lookup goes unasked any more: " + name);
        }
    }

    private static void anOmittedModeStays(File root) throws Exception {
        ProactiveEvents events = ProactiveEventsTest.open(root);
        JSONObject binding = tap(events, authorize(schedule(events, scope()), "preauthorized").put("permissionMode", "ask")).getJSONObject("binding");
        binding = events.request(authorize(binding, "proposal"), TAPPED).getJSONObject("binding");
        check(binding.getString("permissionMode").equals("ask"), "Taking the grant back says nothing about the mode");
        binding = tap(events, authorize(binding, "preauthorized")).getJSONObject("binding");
        check(binding.getString("permissionMode").equals("ask") && binding.getString("authorization").equals("preauthorized"), "nor does giving it again");
        binding = events.control(new JSONObject().put("action", "set").put("id", binding.getString("id")).put("instructions", "Else.")).getJSONObject("binding");
        check(binding.getString("permissionMode").equals("ask") && binding.getString("authorization").equals("proposal"), "nor does a change that withdraws it");
    }

    // ---------------------------------------------------------------- 2. life of a wake

    private static void wakesOnlyMoveForward() throws Exception {
        Map<String, List<String>> next = Map.ofEntries(
                Map.entry("materializing", List.of("proposed", "confirmed", "declined", "revoked")), Map.entry("proposed", List.of("snoozed", "confirmed", "declined", "revoked", "expired")),
                Map.entry("snoozed", List.of("proposed", "confirmed", "declined", "revoked")), Map.entry("queued", List.of("running", "revoked", "concluded")),
                Map.entry("confirmed", List.of("running", "revoked", "concluded")), Map.entry("running", List.of("stopping", "concluded")),
                Map.entry("stopping", List.of("concluded")), Map.entry("concluded", List.of("finished")),
                Map.entry("finished", List.of()), Map.entry("declined", List.of()), Map.entry("expired", List.of()), Map.entry("revoked", List.of()));
        for (String from : next.keySet()) for (String to : next.keySet()) {
            JSONObject wake = new JSONObject().put("kind", "proposal").put("state", from).put("noticePending", true).put("snoozeUntil", 1);
            boolean moved;
            try { WakeState.move(wake, to, 5); moved = true; } catch (IllegalStateException refused) { moved = false; }
            check(moved == next.get(from).contains(to) && wake.getString("state").equals(moved ? to : from), from + " to " + to);
            check(!moved || !wake.has("snoozeUntil") && wake.optBoolean("noticePending") == (to.equals("proposed") || to.equals("expired")), "Waiting leaves with the wait: " + from + " to " + to);
        }
        JSONObject auto = new JSONObject().put("kind", "wake").put("state", "materializing");
        for (String to : new String[]{"proposed", "confirmed", "declined"})
            try { WakeState.move(auto, to, 1); throw new AssertionError("An allowed run asks nobody: " + to); } catch (IllegalStateException refused) { checks++; }
        check(WakeState.move(auto, "queued", 1).getString("state").equals("queued"), "It is queued");
    }

    /** The broker dies after each durable step of a run; each time a new process reads the same store. */
    private static void recoveryRunsNothingTwice(File root) throws Exception {
        EventOutcome.Verdict interrupted = verdict("failed", "restarted"), reached = verdict("needs_user", "sign in");
        for (String step : new String[]{"queued", "admit", "conclude", "state", "done", "withdrawn", "revoked"}) {
            File home = new File(root, step);
            ProactiveEvents events = ProactiveEventsTest.open(home);
            JSONObject binding = tap(events, authorize(schedule(events, scope(SHOP)), "preauthorized")).getJSONObject("binding");
            File job = nextRun(events, home);
            String id = job.getName(), disk = "queued";
            check(events.bus.admit(id, B) == null && state(events, job).equals("queued"), "Another conversation's task is refused before anything moves");
            if (!Set("queued", "revoked").contains(step)) { check(events.bus.admit(id, A) != null, "Admitted"); disk = "running"; }
            if (Set("conclude", "state", "done").contains(step)) check(events.bus.conclude(id, reached).equals(reached), "Concluded");
            if (Set("state", "done").contains(step)) disk = reached.state();
            if (Set("withdrawn", "revoked").contains(step)) events.control(authorize(binding, "proposal"));
            ProactiveEvents restarted = ProactiveEventsTest.open(home);
            if (!step.equals("queued")) check(restarted.bus.admit(id, A) == null, "Never admitted again after " + step);
            EventOutcome.Verdict end = restarted.bus.recover(id, verdict(disk, "on disk"), interrupted);
            switch (step) {
                case "queued" -> {
                    check(end == null && restarted.bus.admit(id, A) != null && restarted.bus.admit(id, A) == null, "What never started waits for the queue, once");
                    continue;
                }
                case "admit" -> check(end.equals(interrupted), "What had started is over, and its result unknown");
                case "withdrawn", "revoked" -> check(end.state().equals("cancelled"), step + " ends cancelled: " + end);
                default -> check(end.equals(reached), "A stored conclusion stands after " + step + ": " + end);
            }
            check(ProactiveEventsTest.open(home).bus.recover(id, verdict(end.state(), end.message()), interrupted).state().equals(end.state()), "and a second restart reads the same");
            check(restarted.bus.conclude(id, verdict("completed", "late")).state().equals(end.state()), "Nothing said later replaces it");
            ProactiveEventJobs.write(new File(job, "done"), end.state());
            later(restarted);
            check(state(restarted, job).equals(step.equals("revoked") ? "revoked" : "finished"), "It is settled: " + step);
            if (!step.equals("revoked")) check(restarted.bus.wake(id).getString("outcome").equals(end.state()), "The bus and the record agree: " + step);
        }
        // Cancelled or failed before it started: also an end, and also only once.
        File home = new File(root, "early");
        ProactiveEvents events = ProactiveEventsTest.open(home);
        tap(events, authorize(schedule(events, scope()), "preauthorized"));
        File job = nextRun(events, home);
        check(events.bus.conclude(job.getName(), verdict("needs_user", "no account")).state().equals("needs_user") && events.bus.admit(job.getName(), A) == null, "A run that ended before it started never starts");
    }

    private static java.util.Set<String> Set(String... values) { return java.util.Set.of(values); }

    /** Stores written before a run had states of its own carry flags instead. */
    private static void oldStoresKeepWhatHappened(File root) throws Exception {
        EventOutcome.Verdict interrupted = verdict("failed", "restarted");
        String[][] cases = {{"startedAt", "running", "failed"}, {"startedAt,concluded", "needs_user", "needs_user"}, {"startedAt,concluded", "running", "failed"}, {"startedAt,revokedAt", "running", "cancelled"}};
        for (int i = 0; i < cases.length; i++) {
            File home = new File(root, Integer.toString(i));
            ProactiveEvents events = ProactiveEventsTest.open(home);
            tap(events, authorize(schedule(events, scope()), "preauthorized"));
            File job = nextRun(events, home);
            JSONObject store = events.bus.snapshot(), wake = store.getJSONArray("wakes").getJSONObject(0);
            for (String flag : cases[i][0].split(",")) wake.put(flag, flag.equals("concluded") ? (Object) true : ProactiveEventsTest.clock.get());
            new ProactiveEventStore(new File(home, "events")).save(store);
            ProactiveEvents restarted = ProactiveEventsTest.open(home);
            check(restarted.bus.admit(job.getName(), A) == null, "An old started run is not run again: " + cases[i][0]);
            EventOutcome.Verdict end = restarted.bus.recover(job.getName(), verdict(cases[i][1], "on disk"), interrupted);
            check(end.state().equals(cases[i][2]), cases[i][0] + " with " + cases[i][1] + " on disk ends " + end);
        }
    }

    // ---------------------------------------------------------------- 3. one question

    private static void oneQuestionPerSchedule(File root) throws Exception {
        ProactiveEvents events = ProactiveEventsTest.open(root);
        JSONObject binding = schedule(events, scope(SHOP));
        check(waiting(events).equals("0/1/0"), "A new schedule asks");
        File first = nextRun(events, root);
        check(waiting(events).equals("1/0/0"), "A due run asks for it");
        events.control(new JSONObject().put("action", "snooze").put("taskId", first.getName()).put("delayMinutes", 5));
        check(waiting(events).equals("1/0/0"), "Snoozing does not bring the schedule's own card back");
        tap(events, confirm(binding, first, false));
        check(waiting(events).equals("0/0/0"), "Answered");
        events.bus.admit(first.getName(), A);
        events.bus.conclude(first.getName(), verdict("needs_user", "sign in"));
        ProactiveEventJobs.write(new File(first, "done"), "needs_user");
        later(events);
        check(waiting(events).equals("0/0/1"), "A run that needs the user says so");
        File second = nextRun(events, root);
        check(waiting(events).equals("1/0/0"), "The next time replaces it");
        tap(events, confirm(binding, second, false));
        check(waiting(events).equals("0/0/0"), "and while that one works nothing else is asked");
        events.bus.admit(second.getName(), A);
        ProactiveEventJobs.write(new File(second, "done"), "completed");
        later(events);
        check(waiting(events).equals("0/0/0"), "An older stop does not come back after a newer run");
        // The revision a run ended under is fixed by its conclusion, not by when its record is read.
        File third = nextRun(events, root);
        tap(events, confirm(binding, third, false));
        events.bus.admit(third.getName(), A);
        events.bus.conclude(third.getName(), verdict("needs_user", "permission"));
        tap(events, authorize(binding(events), "preauthorized"));
        ProactiveEventJobs.write(new File(third, "done"), "needs_user");
        later(events);
        check(waiting(events).equals("0/0/0"), "A grant given after the run ended has answered what it stopped on");
    }

    /** The schedule's card is answered while its first run is in each stage of asking. */
    private static void oneYesAnswersEveryQuestion(File root) throws Exception {
        for (String stage : new String[]{"materializing", "proposed", "snoozed"}) for (String answer : new String[]{"authorize", "set", "always", "no"}) {
            if (answer.equals("always") && stage.equals("materializing")) continue;
            File home = new File(root, stage + answer);
            ProactiveEvents events = ProactiveEventsTest.open(home);
            JSONObject binding = schedule(events, scope(SHOP));
            File job;
            if (stage.equals("materializing")) {
                ProactiveEventsTest.clock.addAndGet(60_000);
                String id = events.bus.flushDue(at -> { try { return events.jobs.allocate(at); } catch (java.io.IOException full) { throw new AssertionError(full); } }).get(0).getString("taskId");
                job = ProactiveEventsTest.task(home, id);
            } else {
                job = nextRun(events, home);
                if (stage.equals("snoozed")) events.control(new JSONObject().put("action", "snooze").put("taskId", job.getName()).put("delayMinutes", 5));
            }
            String name = answer + " while " + stage;
            switch (answer) {
                case "authorize" -> tap(events, authorize(binding, "preauthorized"));
                case "set" -> tap(events, authorize(binding, "preauthorized").put("action", "set"));
                case "always" -> tap(events, confirm(binding, job, true));
                default -> events.request(authorize(binding, "proposal"), TAPPED);
            }
            boolean yes = !answer.equals("no");
            check(waiting(events).equals("0/0/0"), "Nothing is asked twice: " + name);
            check(state(events, job).equals(yes ? "confirmed" : "declined") && new File(job, "ready").isFile() == yes, "The run that asked has the same answer: " + name);
            JSONArray deliveries = events.bus.snapshot().getJSONArray("deliveries");
            check(deliveries.length() == 1 && deliveries.getJSONObject(0).getString("state").equals(yes ? "woken" : "declined"), "with its event: " + name);
            JSONObject record = ProactiveEventsTest.read(new File(job, "state.json"));
            check(record.getString("state").equals(yes ? "queued" : "cancelled") && new File(job, "done").isFile() != yes, "and its record: " + name);
            ProactiveEvents restarted = ProactiveEventsTest.open(home);
            later(restarted);
            check((restarted.bus.admit(job.getName(), A) != null) == yes && restarted.bus.unmaterialized().isEmpty(), "also after a restart: " + name);
            if (yes) check(restarted.bus.turnReach(job.getName(), A).permits("open_app", new JSONObject().put("packageName", SHOP)), "It has what was allowed: " + name);
        }
        // The process ends between the answer and its record: the next one writes it.
        File home = new File(root, "crash");
        ProactiveEvents events = ProactiveEventsTest.open(home);
        schedule(events, scope());
        File job = nextRun(events, home);
        events.bus.decline(job.getName());
        check(!new File(job, "done").exists(), "Stopped before the record");
        ProactiveEvents restarted = ProactiveEventsTest.open(home);
        later(restarted);
        check(ProactiveEventsTest.read(new File(job, "state.json")).getString("message").equals(ProactiveEventJobs.DECLINED) && new File(job, "done").isFile()
                && restarted.bus.unclosed().isEmpty(), "A no is never lost");
    }

    private static void lateAnswersAreStale(File root) throws Exception {
        for (String first : new String[]{"once", "decline", "no"}) for (String late : new String[]{"authorize", "set", "no"}) {
            File home = new File(root, first + late);
            ProactiveEvents events = ProactiveEventsTest.open(home);
            JSONObject card = schedule(events, scope(SHOP));
            if (!first.equals("no")) {
                File job = nextRun(events, home);
                if (first.equals("once")) tap(events, confirm(card, job, false));
                else events.control(new JSONObject().put("action", "decline").put("taskId", job.getName()));
            } else events.request(authorize(card, "proposal"), TAPPED);
            JSONObject now = binding(events);
            check(now.getLong("revision") == card.getLong("revision") && now.getLong("decision") == 1, "One answer, and the schedule itself is unchanged");
            JSONObject again = authorize(card, late.equals("no") ? "proposal" : "preauthorized");
            if (late.equals("set")) again.put("action", "set");
            rejects("EVENT_BINDING_STALE_REVISION", () -> tap(events, again), late + " after " + first);
            if (!late.equals("no")) {
                again.remove("expectedDecision");
                rejects("EVENT_BINDING_STALE_REVISION", () -> tap(events, again), late + " after " + first + " from a card that names no question");
            }
            check(binding(events).toString().equals(now.toString()), "A late answer changes nothing: " + late + " after " + first);
            check(tap(events, authorize(now, "preauthorized")).getJSONObject("binding").getString("authorization").equals("preauthorized"), "The user can still allow it from what they see now");
        }
    }

    // ---------------------------------------------------------------- 4. changes the user asked for

    private static JSONObject call(String tool, String target, String revises) throws Exception {
        JSONObject arguments = new JSONObject().put("target", target);
        if (revises != null) arguments.put("revises", revises);
        return new JSONObject().put("tool", tool).put("arguments", arguments);
    }

    private static JSONObject receipt(boolean success, String text) throws Exception {
        return new JSONObject().put("success", success).put("contentItems", new JSONArray().put(new JSONObject().put("type", "inputText").put("text", text)));
    }

    private static JSONObject card(String decision, String id) throws Exception {
        return receipt(true, new JSONObject().put("decision", decision).put("confirmationId", id).toString());
    }

    private static void changesStayOpenUntilTheirOwnApproval() throws Exception {
        for (boolean nativeCard : new boolean[]{false, true}) {
            String tool = nativeCard ? "execute" : "confirm_action";
            EventOutcome turn = new EventOutcome();
            answer(turn, nativeCard, call(tool, "send A", null), "modify", "c1");
            check(turn.verdict("").state().equals("needs_user"), "A change is asked for, nothing was approved");
            answer(turn, nativeCard, call(tool, "send B", null), "confirm", "c2");
            turn.answered(new JSONObject().put("tool", "memory_search"), receipt(true, "{}"), false);
            check(turn.verdict("").state().equals("needs_user"), "Approving something else, by the same tool, does not settle it");
            answer(turn, nativeCard, call(tool, "send B", "unknown"), "confirm", "c3");
            check(turn.verdict("").state().equals("needs_user"), "nor does a chain nobody started");
            answer(turn, nativeCard, call(tool, "send A+", "c1"), "modify", "c4");
            check(turn.verdict("").state().equals("needs_user"), "A second change keeps it open");
            answer(turn, nativeCard, call(tool, "send A++", "c4"), "confirm", "c5");
            check(turn.verdict("done").equals(verdict("completed", "done")), "Approving the changed version settles the whole chain, with no failure left behind: " + turn.verdict(""));
        }
        for (String last : new String[]{"cancel", "timeout", "modify", "words"}) {
            EventOutcome turn = new EventOutcome();
            turn.answered(call("confirm_action", "send A", null), card("modify", "c1"), false);
            switch (last) {
                case "cancel", "modify" -> turn.answered(call("confirm_action", "send A+", "c1"), card(last, "c2"), false);
                case "timeout" -> turn.unanswered(call("confirm_action", "send A+", "c1"));
                default -> turn.answered(new JSONObject().put("tool", "ask_user"), receipt(true, "{\"optionIndex\":0}"), false);
            }
            check(turn.verdict("").state().equals("needs_user"), "The change is still open after " + last);
        }
        EventOutcome failed = new EventOutcome();
        failed.modified(call("execute", "send A", null), "c1");
        failed.approved(call("execute", "send A+", "c1"));
        failed.answered(call("execute", "send A+", "c1"), receipt(false, "TIMEOUT"), false);
        check(failed.verdict("").state().equals("failed"), "An approved change that then fails has failed");
    }

    /** What the broker records for a card: confirm_action answers through its own receipt, a native card through the bridge, and then its tool's result. */
    private static void answer(EventOutcome turn, boolean nativeCard, JSONObject call, String decision, String id) throws Exception {
        if (!nativeCard) { turn.answered(call, card(decision, id), false); return; }
        if (decision.equals("modify")) { turn.modified(call, id); return; }
        turn.approved(call);
        turn.answered(call, receipt(true, "{\"successful\":true}"), false);
    }
}
