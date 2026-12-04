package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.*;

import static org.agentos.lab.PhoneSubgoalModel.Kind;

final class PhoneSubgoalActor implements PhoneNativeTools.Dispatch {
    private static final String REJECTED = "rejected_before_input";
    private static final String UNKNOWN = "unknown";
    private static final String DISPATCHED = "dispatched";
    private static final Executor TIMEOUT_REPLIES = Executors.newSingleThreadExecutor(
            task -> PhoneSubgoalDeadline.daemon(task, "phone-subgoal-timeout-reply"));
    private static final int MAX_STEPS = 16;
    private static final int BATCH_PACE_MS = 120;
    private static final int[] SETTLE_DELAYS_MS = {450, 650};
    private static final int MAX_TIMEOUT_MS = 60000;
    private static final int DEFAULT_TIMEOUT_MS = 25000;
    private static final Set<String> ARGUMENTS = Set.of("goal", "maxSteps", "timeoutMs", "model", "effort", "returnFinalFrame");

    record Options(String goal, int maxSteps, int timeoutMs, String model, String effort, boolean returnFinalFrame) {}
    record WatchedFrame(PhoneExecutionScreens.Frame frame, PhoneSubgoalSurface.Snapshot surface, PhoneSubgoalSurface.Luma luma) {}
    private record Signature(PhoneSubgoalModel.Action action, PhoneSubgoalSurface.Snapshot surface, PhoneSubgoalSurface.Region region) {}

    private record Batch(PhoneActionObservation lastInput, String stopReason) {}

    private static final class BatchBoundary extends IOException {
        BatchBoundary(String reason) { super(reason); }
    }

    @FunctionalInterface
    interface Settings { String read(PhoneSubgoalDeadline deadline) throws Exception; }
    @FunctionalInterface
    interface TapInput {
        void send(PhoneExecutionScreens.Screen screen, int x, int y, PhoneSubgoalDeadline deadline,
                  Consumer<java.lang.Process> unconfirmed) throws Exception;
    }

    @FunctionalInterface
    interface InputCommand {
        String run(PhoneSubgoalDeadline deadline, Consumer<java.lang.Process> unconfirmed, byte[] stdin,
                   String... command) throws Exception;
    }

    record Dependencies(Settings settings, PhoneSubgoalModel model, PhoneSubgoalSurface.Probe probe,
                        PhoneSubgoalSurface.LumaDecoder decoder, TapInput tap, InputCommand inputCommand) {}

    private static final InputCommand BOUNDED_INPUT = (deadline, unconfirmed, stdin, command) -> {
        File directory = new File(TaskBroker.ROOT, "phone-subgoal");
        return stdin == null ? BoundedCommand.run(directory, deadline, unconfirmed, command)
                : BoundedCommand.runWithInput(directory, deadline, unconfirmed, stdin, command);
    };
    private static Dependencies deviceDependencies() {
        return new Dependencies(SystemAi::phoneSubgoalConfig, new PhoneSubgoalModel(3425, MagpieGatewayAuth.DEFAULT_ROOT),
                new PhoneSubgoalProbeSession(), PhoneSubgoalSurface::decode, (screen, x, y, deadline, unconfirmed) ->
                BOUNDED_INPUT.run(deadline.cap(1500), unconfirmed, null, "/system/bin/input", "-d", Integer.toString(screen.displayId),
                        "tap", Integer.toString(x), Integer.toString(y)), BOUNDED_INPUT);
    }

    static JSONObject definition() throws Exception {
        JSONObject properties = new JSONObject()
                .put("goal", PhoneNativeTools.string(1000))
                .put("maxSteps", integerSchema(1, MAX_STEPS, 6))
                .put("timeoutMs", integerSchema(1000, MAX_TIMEOUT_MS, DEFAULT_TIMEOUT_MS))
                .put("model", PhoneNativeTools.string(160).put("default", PhoneSubgoalModel.DEFAULT_MODEL))
                .put("effort", PhoneNativeTools.string(16).put("default", PhoneSubgoalModel.DEFAULT_EFFORT))
                .put("returnFinalFrame", new JSONObject().put("type", "boolean").put("default", true));
        return PhoneNativeTools.tool("act_subgoal",
                "Run one short visible goal on the held App and return progress and at most one verified final image. "
                        + "Use a concrete stopping condition. Requires full permission and a verified page. "
                        + "Handle blocked, needs_brain, budget_exhausted and unknown delivery in the main conversation.",
                properties, "goal");
    }

    private static JSONObject integerSchema(int min, int max, int defaultValue) throws JSONException {
        return new JSONObject().put("type", "integer").put("minimum", min).put("maximum", max).put("default", defaultValue);
    }

    static Options parse(JSONObject args) throws IOException {
        if (args == null) throw error("INVALID_ARGUMENT");
        PhoneSubgoalModel.requireFields(args, ARGUMENTS);
        if (!(args.opt("goal") instanceof String original)) throw error("INVALID_ARGUMENT");
        String goal = original.strip();
        if (goal.isEmpty() || goal.codePointCount(0, goal.length()) > 1000
                || goal.getBytes(StandardCharsets.UTF_8).length > 4096) throw error("INVALID_ARGUMENT");
        int steps = integer(args, "maxSteps", 1, MAX_STEPS, 6);
        int timeout = integer(args, "timeoutMs", 1000, MAX_TIMEOUT_MS, DEFAULT_TIMEOUT_MS);
        Object frame = args.opt("returnFinalFrame");
        if (args.has("returnFinalFrame") && !(frame instanceof Boolean)) throw error("INVALID_ARGUMENT");
        return new Options(goal, steps, timeout, override(args, "model", 160), override(args, "effort", 16),
                !Boolean.FALSE.equals(frame));
    }

    private static int integer(JSONObject args, String key, int min, int max, int fallback) throws IOException {
        if (!args.has(key)) return fallback;
        Object value = args.opt(key);
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < min
                || ((Number) value).longValue() > max) throw error("INVALID_ARGUMENT");
        return ((Number) value).intValue();
    }

    private static String override(JSONObject args, String key, int max) throws IOException {
        if (!args.has(key)) return null;
        if (!(args.opt(key) instanceof String value)) throw error("INVALID_ARGUMENT");
        if (value.length() > max || value.isBlank()) throw error("MODEL_NOT_ALLOWED");
        return value;
    }

    static PhoneNativeTools.Dispatch bind(JSONObject call, boolean booking, File receipts, long received) {
        return bind(call, booking, receipts, received, deviceDependencies());
    }

    static PhoneNativeTools.Dispatch bind(JSONObject call, boolean booking, File receipts, long received, Dependencies deps) {
        try (CleanupWork.Held held = NativeBridge.lock()) {
            if (booking) return () -> denied("BOOKING_USE_GUARDED_TOOL");
            Options options = parse(call.optJSONObject("arguments"));
            String thread = requiredID(call, "threadId"), turn = requiredID(call, "turnId"), id = requiredID(call, "callId");
            requirePermission(call);
            DedicatedScreens screens = DedicatedScreensOnDevice.shared();
            DedicatedScreens.ActorTarget target = screens.actorTarget(thread, turn);
            return new PhoneSubgoalActor(call, id, options, new PhoneSubgoalDeadline(received, options.timeoutMs),
                    screens, target, NativeBridge.swipeGrant(thread), receipts, deps);
        } catch (Exception failed) {
            String reason = reason(failed);
            return () -> denied(reason);
        }
    }

    private static String requiredID(JSONObject call, String field) throws IOException {
        if (!(call.opt(field) instanceof String value) || value.isBlank()) throw error("ACTION_CALL_ID_REQUIRED");
        return value;
    }

    static JSONObject denied(String reason) throws Exception {
        String status = switch (reason) {
            case "ASK_REQUIRES_SINGLE_ACTION", "BOOKING_USE_GUARDED_TOOL", "SURFACE_UNVERIFIED" -> "needs_brain";
            case "TURN_STOPPED", "CONTROL_CHANGED" -> "takeover";
            default -> REJECTED;
        };
        return render(status, reason, 0, "DUPLICATE_CALL".equals(reason) ? UNKNOWN : REJECTED, List.of(), null, 0);
    }

    private final JSONObject parent;
    private final String id;
    private final Options options;
    private final PhoneSubgoalDeadline budget;
    private final DedicatedScreens screens;
    private final DedicatedScreens.ActorTarget target;
    private final BooleanSupplier grant;
    private final File receipts;
    private final Dependencies deps;
    private final String actorSession = UUID.randomUUID().toString();
    private final List<String> trace = new ArrayList<>();
    private final Deque<Signature> attempts = new ArrayDeque<>();

    // The worker publishes input state under the bridge lock, shared with timeout and reply delivery.
    private long revision;
    private volatile PhoneTasks.Task task;
    private List<PhoneSubgoalSurface.SurfaceProfile> profiles;
    private WatchedFrame verified;
    private boolean pendingFrame;
    private int steps, stillBatches;
    private String actionState = REJECTED, inFlightSummary;
    private ScheduledFuture<?> expiry;
    private boolean enrolled;

    private PhoneSubgoalActor(JSONObject parent, String id, Options options, PhoneSubgoalDeadline budget,
                             DedicatedScreens screens, DedicatedScreens.ActorTarget target, BooleanSupplier grant,
                             File receipts, Dependencies deps) {
        this.parent = parent;
        this.id = id;
        this.options = options;
        this.budget = budget;
        this.screens = screens;
        this.target = target;
        this.grant = grant;
        this.receipts = receipts;
        this.deps = deps;
        this.revision = target.inputRevision;
    }

    @Override
    public void armDeadline(Consumer<JSONObject> reply) {
        expiry = budget.onExpiry(() -> TIMEOUT_REPLIES.execute(() -> {
            try (CleanupWork.Held held = NativeBridge.lock()) {
                reply.accept(result("budget_exhausted", "TIME_LIMIT", false));
            } catch (Exception failed) {
                System.err.println("Phone subgoal timeout reply failed");
            }
        }));
    }

    @Override
    public void cancel() { budget.cancel(); }

    @Override
    public void close() {
        try {
            closeProbe();
        } finally {
            if (expiry != null) expiry.cancel(false);
            if (enrolled) screens.endActor(target);
        }
    }

    @Override
    public JSONObject run() throws Exception {
        try {
            try (CleanupWork.Held held = NativeBridge.lock()) {
                requireGrant();
                budget.check();
                if (!PhoneActionObservation.claim(receipts, identity("actor-parent-", id)))
                    return denied("DUPLICATE_CALL");
                screens.beginActor(target);
                enrolled = true;
            }
            PhoneSubgoalModel.Config config;
            try {
                config = PhoneSubgoalModel.Config.read(deps.settings.read(budget));
            } catch (Exception invalid) {
                if (invalid instanceof InterruptedException) throw invalid;
                if ("SURFACE_UNVERIFIED".equals(invalid.getMessage())) throw invalid;
                throw error("MODEL_NOT_ALLOWED");
            }
            if (!config.enabled()) throw error("MODEL_NOT_ALLOWED");
            PhoneSubgoalModel.Route route = config.route(options.model, options.effort);
            profiles = config.profiles();

            WatchedFrame current = publish(observe(null));
            while (true) {
                validateBinding(true);
                var tag = new PhoneSubgoalModel.CallTag(actorSession, UUID.randomUUID().toString());
                System.err.println("phone_subgoal session=" + tag.session() + " request=" + tag.request()
                        + " thread=" + target.session + " turn=" + target.turn + " call="
                        + UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8)) + " step=" + steps);
                int remaining = options.maxSteps - steps;
                var plan = deps.model.decide(route, options.goal, current.frame, trace, remaining, budget, tag);
                validateBinding(true);
                Kind first = plan.actions().get(0).kind();
                if (first == Kind.DONE || first == Kind.BLOCKED || remaining == 0) {
                    confirmTerminal(current);
                    if (first == Kind.DONE) return result("done", "GOAL_VISIBLE", true);
                    if (first == Kind.BLOCKED) return result("blocked", "MODEL_BLOCKED", true);
                    return result("budget_exhausted", "STEP_LIMIT", true);
                }
                List<PhoneSubgoalModel.Action> actions = plan.actions().subList(0, Math.min(remaining, plan.actions().size()));
                for (var action : actions) {
                    if (action.kind() == Kind.TYPE_TEXT && !PhoneSubgoalModel.authorizedText(options.goal, action.text()))
                        throw error("MODEL_INVALID");
                }
                Batch batch = dispatchBatch(current, actions);
                if (batch.lastInput != null) {
                    WatchedFrame next = publish(observe(batch.lastInput));
                    boolean still = current.surface.samePage(next.surface) && next.surface.progress() <= current.surface.progress()
                            && current.luma.unchanged(next.luma);
                    stillBatches = still ? stillBatches + 1 : 0;
                    current = next;
                }
                if (batch.stopReason != null) {
                    if (batch.lastInput == null) confirmTerminal(current);
                    return result("REPEATED_ACTION".equals(batch.stopReason) ? "blocked" : "needs_brain", batch.stopReason, true);
                }
                if (stillBatches >= 2) return result("blocked", "NO_VISUAL_PROGRESS", true);
            }
        } catch (Exception failed) {
            String code = reason(failed);
            if (code.equals("SCENE_CHANGED")) PhoneSubgoalSurface.warnSceneChanged(failed);
            if (failed instanceof InterruptedException) {
                try (CleanupWork.Held held = NativeBridge.lock()) { requireGrant(); }
                catch (Exception revoked) { code = reason(revoked); }
            }
            if (budget.expired() && !"TURN_STOPPED".equals(code) && !"CONTROL_CHANGED".equals(code))
                code = "TIME_LIMIT";
            if (code.equals("TURN_STOPPED") || code.equals("CONTROL_CHANGED"))
                return result("takeover", code, false);
            if (code.equals("TIME_LIMIT")) return result("budget_exhausted", code, true);
            if (actionState.equals(UNKNOWN) && !code.equals("ACTION_PERMISSION_CHANGED"))
                return result("needs_brain", "INPUT_UNCERTAIN", false);
            if ((!enrolled || Set.of("MODEL_NOT_ALLOWED", "APP_NOT_HELD", "APPS_NOT_REQUESTED").contains(code))
                    && !code.equals("SURFACE_UNVERIFIED") && steps == 0) return denied(code);
            boolean retainFrame = false;
            if (verified != null && Set.of("MODEL_INVALID", "UPSTREAM_TIMEOUT", "UPSTREAM_ERROR", "UPSTREAM_BUSY").contains(code)) {
                try {
                    confirmTerminal(verified);
                    retainFrame = true;
                } catch (Exception stale) {
                    String failure = reason(stale);
                    if (failure.equals("CONTROL_CHANGED") || failure.equals("TURN_STOPPED"))
                        return result("takeover", failure, false);
                    if (failure.equals("ACTION_PERMISSION_CHANGED")) code = failure;
                }
            }
            return result("needs_brain", code, retainFrame);
        } finally {
            closeProbe();
        }
    }

    private void closeProbe() {
        try {
            deps.probe.close();
        } catch (IOException cleanup) {
            System.err.println("phone_subgoal automation cleanup failed");
        }
    }

    private PhoneActionObservation.CallIdentity identity(String domain, String value) {
        return new PhoneActionObservation.CallIdentity(target.session, target.turn, domain, value);
    }

    private static void requirePermission(JSONObject call) throws Exception {
        if (!NativeBridge.phoneTurnActive(call)) throw error("TURN_STOPPED");
        String mode = NativeBridge.phonePermissions.getOrDefault(call.getString("threadId"), "full");
        if (NativeBridge.hasPhoneQuestion(call.getString("threadId")) || NativeBridge.pendingPhonePolicy(call))
            throw error("ACTION_PERMISSION_CHANGED");
        if (mode.equals("ask")) throw error("ASK_REQUIRES_SINGLE_ACTION");
        if (!mode.equals("full")) throw error("ACTION_PERMISSION_CHANGED");
    }

    private void requireGrant() throws Exception {
        if (!NativeBridge.phoneTurnActive(parent)) throw error("TURN_STOPPED");
        if (!grant.getAsBoolean()) throw error("ACTION_PERMISSION_CHANGED");
        requirePermission(parent);
    }

    private void validateBinding(boolean checkBudget) throws Exception {
        try (CleanupWork.Held held = NativeBridge.lock()) {
            requireGrant();
            if (task != null) screens.requireActor(target, revision, task.packageName());
            if (checkBudget) budget.check();
        }
    }

    private PhoneSubgoalSurface.Snapshot inspect(DedicatedScreens.ActorSnapshot snapshot,
                                                PhoneSubgoalDeadline deadline) throws Exception {
        if (task == null) task = snapshot.task();
        if (!task.equals(snapshot.task())) throw PhoneSubgoalSurface.sceneChanged("task");
        acquireAutomation(deadline);
        try {
            DiningPollInput.requireAutomationAvailable();
            return deps.probe.inspect(snapshot.screen(), task.packageName(), profiles, deadline.cap(PhoneSubgoalSurface.INSPECT_MS));
        } catch (InterruptedException stopped) {
            throw stopped;
        } catch (Exception unavailable) {
            if (unavailable.getMessage() != null && Set.of("AUTOMATION_CLEANUP_UNVERIFIED", "TURN_STOPPED", "CONTROL_CHANGED",
                    "ACTION_PERMISSION_CHANGED").contains(unavailable.getMessage())) throw unavailable;
            throw error("SURFACE_UNVERIFIED");
        } finally {
            PhoneTextInput.AUTOMATION_LOCK.unlock();
        }
    }

    private static void acquireAutomation(PhoneSubgoalDeadline deadline) throws Exception {
        if (!PhoneTextInput.AUTOMATION_LOCK.tryLock(deadline.cap(100).remainingMs(), TimeUnit.MILLISECONDS))
            throw error("INPUT_BUSY");
    }

    private WatchedFrame observe(PhoneActionObservation after) throws Exception {
        validateBinding(true);
        if (after != null) {
            long rejectedSequence = -1;
            for (int attempt = 0; ; attempt++) {
                // The first frame is fenced to the input. Retries capture again after the animation delay.
                PhoneExecutionScreens.Frame frame = capture(after.screen, attempt == 0 ? after : null, budget);
                long sequence = frame == null ? -1 : frame.metadata().getLong("frameSequence");
                try {
                    if (frame != null && sequence <= rejectedSequence) throw error("SURFACE_UNVERIFIED");
                    return screens.withActorInput(target, revision, budget,
                            snapshot -> checkedFrame(frame, inspect(snapshot, budget)));
                } catch (IOException unverified) {
                    if (!"SURFACE_UNVERIFIED".equals(unverified.getMessage()) || attempt == SETTLE_DELAYS_MS.length
                            || budget.remainingMs() <= SETTLE_DELAYS_MS[attempt]) throw unverified;
                    rejectedSequence = Math.max(rejectedSequence, sequence);
                    Thread.sleep(SETTLE_DELAYS_MS[attempt]);
                    validateBinding(true);
                }
            }
        }
        record Ticket(PhoneExecutionScreens.Screen screen, PhoneSubgoalSurface.Snapshot surface) {}
        Ticket ticket = screens.withActorInput(target, revision, budget,
                snapshot -> new Ticket(snapshot.screen(), inspect(snapshot, budget)));
        WatchedFrame watched = checkedFrame(capture(ticket.screen, null, budget), ticket.surface);
        screens.withActorInput(target, revision, budget, snapshot -> {
            PhoneSubgoalSurface.verify(ticket.surface, inspect(snapshot, budget), null);
            return null;
        });
        validateBinding(true);
        return watched;
    }

    private PhoneExecutionScreens.Frame capture(PhoneExecutionScreens.Screen screen, PhoneActionObservation after,
                                                PhoneSubgoalDeadline deadline) throws Exception {
        try {
            return after == null ? PhoneGestures.capture(screen, "compact", -1, 0, deadline)
                    : after.captureAfterInput(deadline);
        } catch (InterruptedException stopped) {
            throw stopped;
        } catch (Exception missing) {
            validateBinding(true);
            throw error("NO_NEW_FRAME");
        }
    }

    private WatchedFrame checkedFrame(PhoneExecutionScreens.Frame frame, PhoneSubgoalSurface.Snapshot surface) throws Exception {
        if (frame == null || !"image/jpeg".equals(frame.metadata().opt("mime"))
                || frame.metadata().optInt("width") != 720 || frame.metadata().optInt("height") != 1280)
            throw error("NO_NEW_FRAME");
        PhoneSubgoalSurface.Luma luma;
        try { luma = deps.decoder.decode(frame.image()); }
        catch (Exception invalid) { throw error("NO_NEW_FRAME"); }
        if (luma == null || !luma.usable()) throw error("NO_NEW_FRAME");
        return new WatchedFrame(frame, surface, luma);
    }

    private WatchedFrame publish(WatchedFrame frame) throws Exception {
        try (CleanupWork.Held held = NativeBridge.lock()) {
            validateBinding(true);
            if (pendingFrame) {
                trace.add(steps + " " + inFlightSummary + " → fresh_frame");
                pendingFrame = false;
            }
            verified = frame;
            return frame;
        }
    }

    private void confirmTerminal(WatchedFrame expected) throws Exception {
        validateBinding(true);
        screens.withActorInput(target, revision, budget, snapshot -> {
            PhoneSubgoalSurface.verify(expected.surface, inspect(snapshot, budget), null);
            return null;
        });
        validateBinding(true);
    }

    private Batch dispatchBatch(WatchedFrame frame, List<PhoneSubgoalModel.Action> actions) throws Exception {
        return screens.withActorInput(target, revision, budget, snapshot -> {
            PhoneActionObservation lastInput = null;
            for (var action : actions) {
                boolean continuing = lastInput != null;
                try {
                    frame.surface.region(action);
                } catch (IOException denied) {
                    if (continuing) break;
                    if ("ACTION_REQUIRES_BRAIN".equals(denied.getMessage()))
                        return new Batch(null, "ACTION_REQUIRES_BRAIN");
                    throw denied;
                }
                if (continuing) {
                    if (budget.remainingMs() <= BATCH_PACE_MS) break;
                    Thread.sleep(BATCH_PACE_MS);
                }
                validateBinding(true);
                try {
                    lastInput = dispatch(snapshot, frame, action, continuing);
                } catch (BatchBoundary boundary) {
                    return new Batch(lastInput, boundary.getMessage());
                }
                if (action.kind() == Kind.BACK) break;
            }
            return new Batch(lastInput, null);
        });
    }

    private Signature checkScene(DedicatedScreens.ActorSnapshot snapshot, WatchedFrame frame,
                                 PhoneSubgoalModel.Action action, boolean continuing) throws Exception {
        try {
            var live = inspect(snapshot, budget.cap(PhoneSubgoalSurface.INSPECT_MS));
            if (continuing) {
                // An action can change selections or focus. The page and next target must still be allowed.
                if (!frame.surface.samePage(live)) throw new BatchBoundary(null);
            } else {
                PhoneSubgoalSurface.verify(frame.surface, live, null);
            }
            return new Signature(action, live, live.region(action));
        } catch (IOException changed) {
            if (continuing && ("SURFACE_UNVERIFIED".equals(changed.getMessage())
                    || "ACTION_REQUIRES_BRAIN".equals(changed.getMessage()))) throw new BatchBoundary(null);
            throw changed;
        }
    }

    private PhoneActionObservation dispatch(DedicatedScreens.ActorSnapshot snapshot, WatchedFrame current,
                                            PhoneSubgoalModel.Action action, boolean continuing) throws Exception {
        int step = steps + 1;
        String stepId = id + "\n" + step;
        JSONObject args = action.arguments();
        JSONObject call = new JSONObject().put("tool", "taku_phone." + action.name()).put("arguments", args)
                .put("threadId", target.session).put("turnId", target.turn).put("callId", stepId)
                .put("actionTarget", target.actionTarget());
        class Boundary implements PhoneActionObservation.ActorBoundary, AutoCloseable {
            private boolean ownsAutomation;
            private Signature input;

            @Override
            public PhoneSubgoalDeadline deadline() { return budget; }

            @Override
            public BooleanSupplier commit(long beforeSequence) throws Exception {
                if (beforeSequence < current.frame.metadata().getLong("frameSequence"))
                    throw PhoneSubgoalSurface.sceneChanged("input_frame_sequence");
                input = checkScene(snapshot, current, action, continuing);
                if (repeated(input, continuing)) throw new BatchBoundary("REPEATED_ACTION");
                if (continuing) return commitInput();
                return screens.withActorInput(target, revision, budget, confirmed -> {
                    if (!task.equals(confirmed.task())) throw PhoneSubgoalSurface.sceneChanged("task");
                    return commitInput();
                });
            }

            private BooleanSupplier commitInput() throws Exception {
                if (action.kind() == Kind.TYPE_TEXT) {
                    acquireAutomation(budget);
                    ownsAutomation = true;
                    // ACTION_SET_TEXT needs exclusive automation and verifies the live signature again.
                    deps.probe.close();
                    DiningPollInput.requireAutomationAvailable();
                }
                try (CleanupWork.Held held = NativeBridge.lock()) {
                    requireGrant();
                    BooleanSupplier control = screens.requireActionControl(target.session, target.turn,
                            snapshot.screen(), target.actionTarget());
                    revision = screens.commitActor(target, revision, task.packageName(), budget,
                            () -> PhoneActionObservation.claim(receipts, identity("actor-step-", stepId)));
                    if (pendingFrame) trace.add(steps + " " + inFlightSummary + " → batched");
                    steps = step;
                    verified = null;
                    pendingFrame = true;
                    actionState = UNKNOWN;
                    inFlightSummary = action.summary();
                    attempts.addLast(input);
                    if (attempts.size() > 3) attempts.removeFirst();
                    return () -> grant.getAsBoolean() && control.getAsBoolean();
                }
            }

            @Override
            public void check() throws Exception { validateBinding(true); }

            @Override
            public void tap(PhoneExecutionScreens.Screen screen, int x, int y) throws Exception {
                deps.tap.send(screen, x, y, budget, process -> screens.holdUnconfirmedActorInput(target, process));
            }
            @Override
            public void close() {
                if (ownsAutomation) PhoneTextInput.AUTOMATION_LOCK.unlock();
            }
        }
        try (var boundary = new Boundary()) {
            PhoneActionObservation observation = new PhoneActionObservation(call, false, receipts, boundary);
            observation.screen = snapshot.screen();
            if (action.kind() == Kind.BACK || action.kind() == Kind.TYPE_TEXT) {
                PhoneNativeTools.prepareObservedInput(snapshot.screen(), action.name(), budget);
                observation.beforeInput();
                dispatchAuxiliary(observation, boundary.input);
            } else {
                PhoneNativeTools.dispatchObservedInput(call, args, action.name(), snapshot.screen(), observation);
            }
            try (CleanupWork.Held held = NativeBridge.lock()) {
                if (!DISPATCHED.equals(observation.receipt().state())) throw error("INPUT_UNCERTAIN");
                actionState = DISPATCHED;
            }
            return observation;
        }
    }

    private void dispatchAuxiliary(PhoneActionObservation observation, Signature input) throws Exception {
        var screen = observation.screen;
        var action = input.action;
        observation.requireControl();
        observation.requireSwipeGrant();
        if (action.kind() == Kind.BACK) {
            deps.inputCommand.run(budget.cap(1500), process -> screens.holdUnconfirmedActorInput(target, process), null,
                    "/system/bin/input", "-d", Integer.toString(screen.displayId), "keyevent", "4");
        } else {
            PhoneTextInput.enter(screen.displayId, action.text(), input.surface.signature(), input.region.nodeIndex(),
                    budget, (deadline, request, command) -> deps.inputCommand.run(deadline, process -> {
                        PhoneTextInput.holdUnconfirmedAutomation(process);
                        screens.holdUnconfirmedActorInput(target, process);
                    }, request, command));
        }
        observation.dispatched();
    }

    private boolean repeated(Signature candidate, boolean continuing) {
        Signature last = attempts.peekLast();
        boolean reversing = last != null && last.surface.samePage(candidate.surface)
                && candidate.surface.progress() <= last.surface.progress()
                && similar(last.action, candidate.action, true);
        if (candidate.action.kind() == Kind.SWIPE && stillBatches == 0) return continuing && reversing;
        for (Signature previous : attempts) {
            if (!previous.surface.samePage(candidate.surface)) continue;
            if (candidate.surface.progress() > previous.surface.progress()
                    && !candidate.region.identity().equals(previous.region.identity())) continue;
            if (similar(previous.action, candidate.action, false)) return true;
        }
        return reversing;
    }

    private static boolean similar(PhoneSubgoalModel.Action a, PhoneSubgoalModel.Action b, boolean reverse) {
        if (a.kind() != b.kind()) return false;
        if (a.kind() == Kind.TAP) return !reverse && near(a.x(), a.y(), b.x(), b.y(), 12);
        if (a.kind() == Kind.BACK) return !reverse;
        if (a.kind() == Kind.TYPE_TEXT) return !reverse && a.text().equals(b.text());
        PhoneSwipe first = a.swipe(), second = b.swipe();
        if (first.durationMs() / 200 != second.durationMs() / 200) return false;
        if (reverse) return near(first.fromX(), first.fromY(), second.toX(), second.toY(), 20)
                && near(first.toX(), first.toY(), second.fromX(), second.fromY(), 20);
        return near(first.fromX(), first.fromY(), second.fromX(), second.fromY(), 20)
                && near(first.toX(), first.toY(), second.toX(), second.toY(), 20);
    }

    private static boolean near(int ax, int ay, int bx, int by, int within) {
        return Math.abs(ax - bx) <= within && Math.abs(ay - by) <= within;
    }

    @Override
    public JSONObject finalizeReply(JSONObject reply) throws Exception {
        if (!enrolled) return reply;
        try { validateBinding(false); }
        catch (Exception invalid) {
            String code = reason(invalid);
            if (code.equals("INPUT_BUSY") && actionState.equals(UNKNOWN)) return reply;
            return result(code.equals("CONTROL_CHANGED") || code.equals("TURN_STOPPED") ? "takeover" : "needs_brain", code, false);
        }
        return reply;
    }

    private JSONObject result(String status, String reason, boolean includeFrame) throws Exception {
        try (CleanupWork.Held held = NativeBridge.lock()) {
            WatchedFrame frame = includeFrame && options.returnFinalFrame && !pendingFrame ? verified : null;
            List<String> stepsTrace = new ArrayList<>(trace);
            if (pendingFrame) stepsTrace.add(steps + " " + inFlightSummary + " → " + actionState);
            return render(status, reason, steps, actionState, stepsTrace, frame, budget.elapsedMs());
        }
    }

    private static JSONObject render(String status, String reason, int steps, String state, List<String> trace,
                                     WatchedFrame last, long elapsed) throws Exception {
        Object frame = JSONObject.NULL;
        if (last != null) {
            JSONObject metadata = last.frame.metadata();
            frame = new JSONObject().put("frameSequence", metadata.getLong("frameSequence")).put("width", 720)
                    .put("height", 1280).put("mime", "image/jpeg").put("actionStep", steps);
        }
        JSONObject result = new JSONObject().put("status", status).put("stepsExecuted", steps).put("lastActionState", state)
                .put("trace", new JSONArray(trace)).put("reasonCode", reason).put("finalFrame", frame).put("elapsedMs", elapsed);
        if (last != null) return PhoneNativeTools.image(result, "image/jpeg", last.frame.image());
        if (status.equals(REJECTED) || status.equals("takeover")) return PhoneNativeTools.failure(result.toString());
        return PhoneNativeTools.text(result.toString());
    }

    private static IOException error(String reason) { return new IOException(reason); }

    private static String reason(Exception error) {
        if (error instanceof InterruptedException) return "TURN_STOPPED";
        String message = error.getMessage();
        if (message == null) return "INPUT_UNAVAILABLE";
        String first = message.split(":", 2)[0];
        return switch (first) {
            case "TIME_LIMIT", "INVALID_ARGUMENT", "ACTION_CALL_ID_REQUIRED", "SURFACE_UNVERIFIED", "MODEL_NOT_ALLOWED",
                    "APP_NOT_HELD", "APPS_NOT_REQUESTED", "MODEL_INVALID", "UPSTREAM_TIMEOUT", "UPSTREAM_ERROR",
                    "UPSTREAM_BUSY", "ACTOR_BUSY", "SCENE_CHANGED", "INPUT_BUSY", "NO_NEW_FRAME", "INPUT_UNCERTAIN",
                    "DUPLICATE_CALL", "TURN_STOPPED", "CONTROL_CHANGED", "ACTION_PERMISSION_CHANGED",
                    "ASK_REQUIRES_SINGLE_ACTION" -> first;
            case "APP_NOT_ALLOWED" -> "ACTION_PERMISSION_CHANGED";
            case "ACTION_CONTROL_CHANGED", "SCREEN_AGENT_PAUSED", "SCREEN_GENERATION_CHANGED" -> "CONTROL_CHANGED";
            case "AUTOMATION_CLEANUP_UNVERIFIED" -> "INPUT_BUSY";
            default -> "INPUT_UNAVAILABLE";
        };
    }
}
