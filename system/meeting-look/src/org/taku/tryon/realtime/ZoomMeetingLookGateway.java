// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Standard on-device access to the same visible meeting-look controls. */
public final class ZoomMeetingLookGateway {
    public static final String SCHEMA = "taku.zoom-meeting-look.v1";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static WeakReference<ZoomOutfitPrejoinActivity> owner = new WeakReference<>(null);

    private ZoomMeetingLookGateway() { }

    public static boolean handles(String method) {
        return "zoomMeetingLookOpen".equals(method) || "zoomMeetingLookStatus".equals(method)
                || "zoomMeetingLookRespond".equals(method);
    }

    public static void attach(ZoomOutfitPrejoinActivity activity) {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("main thread required");
        owner = new WeakReference<>(activity);
    }

    public static void detach(ZoomOutfitPrejoinActivity activity) {
        if (owner.get() == activity) owner.clear();
    }

    public static Bundle call(Context context, String method, String arg, Bundle extras, boolean authorized) {
        if (!authorized) return failure("permission_denied");
        try {
            if (!handles(method)) return failure("invalid_request");
            Bundle input = carrier(arg, extras);
            for (String key : input.keySet()) {
                if (!"schema".equals(key) && !("zoomMeetingLookOpen".equals(method)
                        && ("prompt".equals(key) || "meetingUrl".equals(key) || "meetingTitle".equals(key)))
                        && !("zoomMeetingLookRespond".equals(method)
                        && ("requestId".equals(key) || "action".equals(key) || "text".equals(key)
                                || "meetingUrl".equals(key) || "meetingTitle".equals(key))))
                    return failure("invalid_request");
                if (!(input.get(key) instanceof String)) return failure("invalid_request");
            }
            if (input.containsKey("schema") && !SCHEMA.equals(input.getString("schema")))
                return failure("invalid_request");
            if ("zoomMeetingLookRespond".equals(method)) {
                String id = input.getString("requestId"), action = input.getString("action");
                String text = input.getString("text");
                String meetingUrl = input.getString("meetingUrl"), meetingTitle = input.getString("meetingTitle");
                if (!SCHEMA.equals(input.getString("schema")) || id == null || id.isEmpty() || id.length() > 160
                        || action == null || action.isEmpty() || action.length() > 40
                        || text != null && (text.trim().isEmpty() || text.length() > 1000)
                        || input.containsKey("text") && !("submit".equals(action) || "movePreview".equals(action))
                        || "movePreview".equals(action) && text == null
                        || (input.containsKey("meetingUrl") || input.containsKey("meetingTitle")) && !"setMeeting".equals(action)
                        || "setMeeting".equals(action) && (meetingUrl == null || meetingUrl.isEmpty()
                                || meetingUrl.length() > 2048 || meetingTitle != null && meetingTitle.length() > 160))
                    return failure("invalid_request");
                return onMain(() -> {
                    ZoomOutfitPrejoinActivity activity = owner.get();
                    return activity == null ? failure("no_visible_meeting_look")
                            : activity.respondInteraction(id, action, text, meetingUrl, meetingTitle);
                }, false);
            }
            if ("zoomMeetingLookOpen".equals(method)) {
                String prompt = input.getString("prompt", "");
                if (prompt.length() > 1000 || prompt.indexOf(0) >= 0) return failure("invalid_request");
                ZoomMeetingLink link = new ZoomMeetingLink(input.getString("meetingUrl"), input.getString("meetingTitle"));
                // Navigation is deliberately independent from paid preparation. The Agent
                // must submit through the visible page's current request, just like its GUI.
                return onMain(() -> {
                    Intent entry = new Intent(context, ZoomOutfitPrejoinActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                    if (!prompt.trim().isEmpty()) {
                        entry.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
                        entry.putExtra(ZoomOutfitPrejoinActivity.EXTRA_PROMPT, prompt.trim());
                    }
                    if (link.url != null) entry.putExtra(ZoomMeetingDestination.EXTRA_URL, link.url);
                    if (!link.title.isEmpty()) entry.putExtra(ZoomMeetingDestination.EXTRA_TITLE, link.title);
                    context.startActivity(entry);
                    Bundle result = inactive();
                    result.putBoolean("opened", true);
                    result.putBoolean("startsCameraOrModel", false);
                    return result;
                }, true);
            }
            return onMain(() -> {
                ZoomOutfitPrejoinActivity activity = owner.get();
                Bundle result = activity == null ? inactive() : activity.interactionStatus();
                MeetingLegacyRealtimeCallConfiguration configuration =
                        MeetingLegacyRealtimeCallConfiguration.loadMeetingOutfit(context);
                result.putString("previewProvider", configuration.providerId());
                result.putString("previewRegion", configuration.environment);
                result.putBoolean("previewKeyConfigured", configuration.hasKey(context));
                result.putBoolean("garmentImageKeyConfigured", new org.taku.tryon.data.FalKeyStore(context).hasKey());
                return result;
            }, false);
        } catch (RuntimeException malformed) {
            return failure("invalid_request");
        }
    }

    private static Bundle onMain(Callable<Bundle> operation, boolean navigation) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try { return operation.call(); }
            catch (Exception unavailable) { return failure("interaction_unavailable"); }
        }
        FutureTask<Bundle> task = new FutureTask<>(operation);
        if (!MAIN.post(task)) return failure("interaction_unavailable");
        try { return task.get(2, TimeUnit.SECONDS); }
        catch (Exception unavailable) {
            // A navigation may already be executing. Never report a definite failure
            // that could cause a client to blindly repeat that side effect.
            task.cancel(false);
            return failure(navigation ? "navigation_unconfirmed" : "interaction_unavailable");
        }
    }

    private static Bundle carrier(String arg, Bundle extras) {
        if (arg == null) return extras == null ? new Bundle() : new Bundle(extras);
        if (extras != null && !extras.isEmpty()) throw new IllegalArgumentException("invalid_request");
        Bundle input = new Bundle();
        java.util.Set<String> fields = java.util.Set.of("schema", "prompt", "meetingUrl", "meetingTitle", "requestId", "action", "text");
        for (java.util.Map.Entry<String,Object> item : org.taku.tryon.api.ApiArguments.parse(arg,fields).entrySet()) {
            if (!(item.getValue() instanceof String)) throw new IllegalArgumentException("invalid_request");
            input.putString(item.getKey(), (String)item.getValue());
        }
        return input;
    }

    private static Bundle inactive() {
        Bundle result = new Bundle();
        result.putString("schema", SCHEMA);
        result.putBoolean("ok", true);
        result.putBoolean("active", false);
        result.putString("phase", "inactive");
        result.putString("presentation", "none");
        result.putString("requestId", "");
        result.putStringArrayList("allowedActions", new ArrayList<>());
        return result;
    }

    private static Bundle failure(String error) {
        Bundle result = inactive();
        result.putBoolean("ok", false);
        result.putString("error", error);
        return result;
    }
}
