package org.agentos.assistant;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserManager;
import java.net.SocketTimeoutException;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.agentos.assistant.AgentActionPolicy.Failure;
import org.agentos.assistant.AgentActionPolicy.Request;
import org.agentos.assistant.AgentActionPolicy.Rewrite;
import org.agentos.assistant.AgentActionPolicy.Run;
import org.json.JSONObject;

/**
 * Notification AI actions: `content://org.agentos.assistant.agent-actions`.
 *
 * SystemUI (platform-signed) and the Agent/ADB shell (UID 0/1000/2000) call `run`, `status`,
 * `rewrite` and `cancel`. A run is one text-only answer from the System AI text route of this
 * assistant ("App text processing" in Taku AI), framed so that the posting app's prompt is a request
 * from that app and the notification is data. No Activity opens, nothing is persisted, and the
 * posting app must hold the App Permission Center scope `taku.agent.invoke` (default deny).
 *
 * When only the user's consent is missing (that scope, the assistant's Taku AI switch) `run` answers
 * `CONSENT_REQUIRED` with `needs`; the lock-screen card asks, and its Allow calls `consent`, which
 * writes exactly those through the App Permission Center and Taku AI settings paths their GUIs use.
 */
public final class AgentActionProvider extends ContentProvider {
    public static final String AUTHORITY = "org.agentos.assistant.agent-actions";
    private static final String CONSUMER = "org.agentos.assistant";
    /** "App text processing" in Taku AI: the route a run uses. */
    private static final String TEXT_SCENE = "org.agentos.assistant.text";
    private static final AgentActionPolicy.Runs RUNS = new AgentActionPolicy.Runs(SystemClock::elapsedRealtime);
    // Never queues: the run table admits at most MAX_WORKERS unfinished runs (in flight or canceled).
    private static final ExecutorService WORKER = Executors.newFixedThreadPool(AgentActionPolicy.MAX_WORKERS, r -> {
        Thread thread = new Thread(r, "agent-action");
        thread.setDaemon(true);
        return thread;
    });

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        Context context = getContext();
        int caller = Binder.getCallingUid();
        if (context == null) {
            out.putString("result", AgentActionPolicy.error("UNAVAILABLE"));
            return out;
        }
        if (!AgentActionPolicy.callerAllowed(caller, platformSigned(context, caller))) {
            out.putString("result", AgentActionPolicy.error("CALLER_NOT_ALLOWED"));
            return out;
        }
        long identity = Binder.clearCallingIdentity();
        try {
            String result;
            switch (method == null ? "" : method) {
                case "run": result = run(context, arg); break;
                case "status": result = status(arg); break;
                case "rewrite": result = rewrite(context, arg); break;
                case "cancel": result = cancel(arg); break;
                case "consent": result = consent(context, caller, arg); break;
                default: throw new Failure("UNKNOWN_METHOD");
            }
            out.putString("result", result);
        } catch (Failure failure) {
            out.putString("result", AgentActionPolicy.error(failure));
        } catch (Exception failure) {
            out.putString("result", AgentActionPolicy.error("OPERATION_FAILED"));
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
        return out;
    }

    private static boolean platformSigned(Context context, int uid) {
        try {
            return context.getPackageManager().checkSignatures(uid, Process.SYSTEM_UID)
                    == PackageManager.SIGNATURE_MATCH;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String run(Context context, String arg) throws Exception {
        Request request = AgentActionPolicy.parseRun(arg);
        PackageManager packages = context.getPackageManager();
        if (!postedBy(packages, request.uid, request.packageName)) throw new Failure("PACKAGE_MISMATCH");
        request.appName = label(packages, request.packageName, request.appName);
        admit(context, request);
        String instructions = AgentActionPolicy.instructions(request, Locale.getDefault().toLanguageTag());
        String prompt = AgentActionPolicy.prompt(request);
        return start(request.result, request, instructions, prompt);
    }

    private static String rewrite(Context context, String arg) throws Exception {
        Rewrite rewrite = AgentActionPolicy.parseRewrite(arg);
        Request request = RUNS.rewritable(rewrite.id).request;
        admit(context, request);
        String instructions = AgentActionPolicy.rewriteInstructions(request, rewrite.tone);
        String prompt = AgentActionPolicy.rewritePrompt(request, rewrite.draft);
        return start(AgentActionPolicy.RESULT_REPLY, request, instructions, prompt);
    }

    private static String status(String arg) throws Exception {
        Run run = RUNS.get(AgentActionPolicy.parseId(arg));
        if (run == null) throw new Failure("NOT_FOUND");
        return RUNS.status(run).toString();
    }

    private static String cancel(String arg) throws Exception {
        // The run stops counting toward MAX_CONCURRENT at once. The model call is not interrupted (the
        // broker has no cancel for it): its answer is dropped when it arrives, and until then it holds
        // one of System AI's own generation slots, so a retry may fail with the run error BUSY.
        RUNS.cancel(AgentActionPolicy.parseId(arg));
        return new JSONObject().put("ok", true).toString();
    }

    /**
     * Unlocked user, then Taku AI on with a route for App text processing (`AGENT_UNAVAILABLE` with a
     * reason), then the user's consents (`NOT_PERMITTED` when the scope cannot be granted,
     * `CONSENT_REQUIRED` with `needs`), then a usable model. Also for each rewrite.
     *
     * The readiness reads the App Permission Center without auditing it; this admission is recorded
     * there once ({@link AgentActionPolicy#scopeAudit}) when the scope decided it.
     */
    private static void admit(Context context, Request request) throws Failure {
        UserManager users = context.getSystemService(UserManager.class);
        if (users == null || !users.isUserUnlocked()) throw new Failure("USER_LOCKED");
        AgentActionPolicy.Readiness readiness = readiness(context, request.uid, request.packageName);
        Failure refused = null;
        try {
            AgentActionPolicy.admit(readiness, request.appName);
        } catch (Failure failure) {
            refused = failure;
        }
        if (AgentActionPolicy.scopeAudit(readiness, refused) != null) {
            // The recorded access decision: the center's own audited check, the same verdict.
            AppPermissionProvider.checkLocal(context, request.uid, AppPermissionCatalog.SCOPE_TAKU_AGENT_INVOKE);
        }
        if (refused != null) throw refused;
        try {
            // Same consumer, switch and route as the assistant's other one-shot text features.
            JSONObject model = NativeClient.exchange(new JSONObject().put("op", "systemAi").put("action", "resolve")
                    .put("consumer", CONSUMER).put("role", "text"), 15_000);
            if ("decision".equals(model.optString("kind"))) throw new IllegalStateException("decision model");
        } catch (Exception unavailable) {
            throw AgentActionPolicy.unavailable(AgentActionPolicy.REASON_UNAVAILABLE);
        }
    }

    /**
     * Reads what {@link AgentActionPolicy#missing} decides on, with an unaudited App Permission Center
     * peek. Registers the assistant's switch (off).
     */
    private static AgentActionPolicy.Readiness readiness(Context context, int uid, String packageName) {
        JSONObject verdict = AppPermissionProvider.checkLocal(context, uid, AppPermissionCatalog.SCOPE_TAKU_AGENT_INVOKE, false);
        AgentActionPolicy.ScopeState scope = verdict.optBoolean("allowed")
                ? AgentActionPolicy.ScopeState.ALLOWED
                : AppPermissionCatalog.isManagedApp(context, uid, packageName)
                        ? AgentActionPolicy.ScopeState.GRANTABLE : AgentActionPolicy.ScopeState.BLOCKED;
        Boolean enabled = null;
        boolean assistant = false;
        try {
            JSONObject config = register();
            enabled = config.optBoolean("enabled", false);
            JSONObject apps = config.optJSONObject("apps");
            assistant = apps != null && apps.optBoolean(CONSUMER, false);
        } catch (Exception unreachable) {
            // enabled stays null: AGENT_UNAVAILABLE "unavailable".
        }
        boolean route;
        try {
            route = !SceneRoutes.get(context, TEXT_SCENE).isEmpty();
        } catch (Exception unreadable) {
            route = false;
        }
        return new AgentActionPolicy.Readiness(scope, verdict.optString("mode", ""), enabled, assistant, route,
                centerDecided(verdict));
    }

    /** The verdict came from the App Permission Center's policy (not a trusted, unmanaged or failed check). */
    private static boolean centerDecided(JSONObject verdict) {
        String by = verdict.optString("by", "");
        return !by.isEmpty() && !by.equals("trusted") && !by.equals("ambiguous_or_missing_uid") && !by.startsWith("error:");
    }

    /** Lists the assistant under Taku AI apps (off until the user turns it on) and returns the System AI state. */
    private static JSONObject register() throws Exception {
        return NativeClient.exchange(new JSONObject().put("op", "systemAi").put("action", "register").put("consumer", CONSUMER));
    }

    /**
     * Grants what a card's Allow (or an Agent) asks for, only what is still missing: the posting app's
     * `taku.agent.invoke` through the App Permission Center store with the GUI's request
     * ({@link AppPermissionUiBridge}), and the assistant's Taku AI switch through `manageSystemAi
     * setApp` ({@link SystemAiUiBridge}). The scope goes first; if it fails nothing else changes.
     */
    private static String consent(Context context, int caller, String arg) throws Exception {
        AgentActionPolicy.Consent consent = AgentActionPolicy.parseConsent(arg);
        PackageManager packages = context.getPackageManager();
        if (!postedBy(packages, consent.uid, consent.packageName)) throw new Failure("PACKAGE_MISMATCH");
        String origin = AgentActionPolicy.consentOrigin(caller, isSystemUi(context, caller), consent.fromUser);
        org.json.JSONArray granted = new org.json.JSONArray();
        if (consent.grants.contains(AgentActionPolicy.NEED_SCOPE)) {
            JSONObject verdict = AppPermissionProvider.checkLocal(context, consent.uid,
                    AppPermissionCatalog.SCOPE_TAKU_AGENT_INVOKE, false);
            if (!verdict.optBoolean("allowed")) {
                if (!AppPermissionCatalog.isManagedApp(context, consent.uid, consent.packageName)) {
                    throw new Failure("NOT_PERMITTED");
                }
                // Only this app's switch, never the mode: in Block mode it is the one exception the
                // mode honours, and every other app's stored grant stays ineffective.
                AgentActionPolicy.checkScopeGrant(verdict.optString("mode", ""), origin);
                try {
                    AppPermissionUiBridge.execute(context, "setAppPermissionScope", new JSONObject()
                            .put("packageName", consent.packageName)
                            .put("scope", AppPermissionCatalog.SCOPE_TAKU_AGENT_INVOKE)
                            .put("allowed", true), origin);
                } catch (Exception refused) {
                    throw new Failure(code(refused));
                }
                if (!AppPermissionProvider.checkLocal(context, consent.uid, AppPermissionCatalog.SCOPE_TAKU_AGENT_INVOKE, false)
                        .optBoolean("allowed")) {
                    throw new Failure("CONSENT_FAILED");
                }
                granted.put(AgentActionPolicy.NEED_SCOPE);
            }
        }
        if (consent.grants.contains(AgentActionPolicy.NEED_AI)) {
            try {
                JSONObject apps = register().optJSONObject("apps");
                if (apps == null || !apps.optBoolean(CONSUMER, false)) {
                    SystemAiUiBridge.execute(context, "manageSystemAi", new JSONObject()
                            .put("operation", "setApp").put("app", CONSUMER).put("enabled", true));
                    granted.put(AgentActionPolicy.NEED_AI);
                }
            } catch (Exception refused) {
                throw new Failure(code(refused));
            }
        }
        return new JSONObject().put("ok", true).put("granted", granted).put("origin",
                AgentActionPolicy.ORIGIN_USER.equals(origin) ? "user" : "agent").toString();
    }

    /** A broker refusal such as `MANUAL_MODE_LOCKED` or `APP_NOT_FOUND`; anything else `CONSENT_FAILED`. */
    private static String code(Exception refused) {
        String message = refused.getMessage();
        return message != null && message.matches("[A-Z][A-Z0-9_]{2,60}") ? message : "CONSENT_FAILED";
    }

    /** SystemUI itself: platform-signed and exactly `com.android.systemui`. */
    private static boolean isSystemUi(Context context, int uid) {
        String[] names = context.getPackageManager().getPackagesForUid(uid);
        if (names == null) return false;
        for (String name : names) if ("com.android.systemui".equals(name)) return platformSigned(context, uid);
        return false;
    }

    private static String start(String result, Request request, String instructions, String prompt) throws Exception {
        Run run = RUNS.start(UUID.randomUUID().toString(), result, request);
        try {
            WORKER.execute(() -> execute(run, instructions, prompt));
        } catch (RuntimeException rejected) {
            RUNS.complete(run, null, "AGENT_FAILED");
            throw new Failure("AGENT_FAILED");
        }
        return new JSONObject().put("ok", true).put("id", run.id).toString();
    }

    private static void execute(Run run, String instructions, String prompt) {
        String text = null, error = null;
        try {
            JSONObject answer = NativeClient.exchange(new JSONObject().put("op", "systemAi").put("action", "agentAction")
                    .put("instructions", instructions).put("prompt", prompt), 60_000);
            text = AgentActionPolicy.finish(answer.optString("text", ""), run.result);
        } catch (Failure failure) {
            error = failure.code;
        } catch (NativeClient.Failure failure) {
            error = "rate_limited".equals(failure.getCode()) ? "BUSY" : "AGENT_FAILED";
        } catch (SocketTimeoutException timeout) {
            error = "TIMEOUT";
        } catch (Exception failure) {
            error = "AGENT_FAILED";
        }
        RUNS.complete(run, text, error);
    }

    private static boolean postedBy(PackageManager packages, int uid, String packageName) {
        String[] names = packages.getPackagesForUid(uid);
        if (names == null) return false;
        for (String name : names) if (packageName.equals(name)) return true;
        return false;
    }

    private static String label(PackageManager packages, String packageName, String fallback) {
        try {
            ApplicationInfo info = packages.getApplicationInfo(packageName, 0);
            String label = String.valueOf(packages.getApplicationLabel(info)).trim();
            if (!label.isEmpty()) return label;
        } catch (Exception ignored) {
        }
        return fallback;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        throw new UnsupportedOperationException("Use content call");
    }

    @Override
    public String getType(Uri uri) {
        return "application/json";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }
}
