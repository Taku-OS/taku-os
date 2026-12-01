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
 */
public final class AgentActionProvider extends ContentProvider {
    public static final String AUTHORITY = "org.agentos.assistant.agent-actions";
    private static final String CONSUMER = "org.agentos.assistant";
    private static final AgentActionPolicy.Runs RUNS = new AgentActionPolicy.Runs(SystemClock::elapsedRealtime);
    private static final ExecutorService WORKER = Executors.newFixedThreadPool(AgentActionPolicy.MAX_CONCURRENT, r -> {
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
                default: throw new Failure("UNKNOWN_METHOD");
            }
            out.putString("result", result);
        } catch (Failure failure) {
            out.putString("result", AgentActionPolicy.error(failure.code));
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
        // The model call is not interrupted: its answer is dropped when it arrives.
        RUNS.cancel(AgentActionPolicy.parseId(arg));
        return new JSONObject().put("ok", true).toString();
    }

    /** The App Permission Center grant, then a usable agent, in that order (also for each rewrite). */
    private static void admit(Context context, Request request) throws Failure {
        if (!AppPermissionProvider.isAllowedLocal(context, request.uid, AppPermissionCatalog.SCOPE_TAKU_AGENT_INVOKE)) {
            throw new Failure("NOT_PERMITTED");
        }
        UserManager users = context.getSystemService(UserManager.class);
        if (users == null || !users.isUserUnlocked()) throw new Failure("USER_LOCKED");
        try {
            // Same consumer, switch and route as the assistant's other one-shot text features.
            NativeClient.exchange(new JSONObject().put("op", "systemAi").put("action", "register").put("consumer", CONSUMER));
            JSONObject model = NativeClient.exchange(new JSONObject().put("op", "systemAi").put("action", "resolve")
                    .put("consumer", CONSUMER).put("role", "text"), 15_000);
            if ("decision".equals(model.optString("kind"))) throw new IllegalStateException("decision model");
        } catch (Exception unavailable) {
            throw new Failure("AGENT_UNAVAILABLE");
        }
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
