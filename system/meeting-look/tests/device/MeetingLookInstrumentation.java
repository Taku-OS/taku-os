// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.meetinglooktest;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import org.json.JSONObject;

/** Real Activity/API checks on an isolated emulator, with no media/permissions/model requests. */
public final class MeetingLookInstrumentation extends Instrumentation {
    private static final String APP = "org.taku.tryon";
    private static final Uri API = Uri.parse("content://org.taku.tryon.api");
    private final JSONObject report = new JSONObject();
    private Activity activity;
    private File evidence;
    private int checks;

    @Override public void onCreate(Bundle arguments) { super.onCreate(arguments); start(); }
    @Override public void onStart() {
        boolean passed = false; Bundle result = new Bundle();
        try {
            String serial = android.os.Build.FINGERPRINT;
            check(serial.contains("generic") || serial.contains("emu"), "isolated_emulator_required");
            check(getTargetContext().getPackageManager().getPackageInfo(APP, 0).getLongVersionCode() >= 102,
                    "new_app_version_required");
            check(!mediaActive(), "existing_effect_session");
            checkMeetingProvider();
            android.content.pm.ServiceInfo originalHost = getTargetContext().getPackageManager().getServiceInfo(
                    new android.content.ComponentName("org.agentos.assistant", "org.agentos.surfaces.IslandViewHostService"), 0);
            check(originalHost.exported && "org.agentos.surfaces.permission.HOST_ISLAND_VIEW".equals(originalHost.permission),
                    "original_system_host_service_contract_missing");
            check(originalHost.applicationInfo.uid == 1000, "original_assistant_uid_changed");
            evidence = new File(getTargetContext().getExternalFilesDir(null), "meeting-look-ui-checks");
            check(evidence.isDirectory() || evidence.mkdirs(), "evidence_unavailable");
            Activity settings = startActivitySync(new Intent().setClassName(APP,
                    "org.taku.tryon.realtime.TryOnActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            activity = settings; waitForIdleSync();
            Bundle diagnostic = call("diagnostics", null);
            Class<?> summary = getTargetContext().getClassLoader().loadClass("org.taku.tryon.realtime.VideoDiagnosticSummary");
            Method describe = summary.getDeclaredMethod("text", JSONObject.class); describe.setAccessible(true);
            String expectedDiagnostic = (String)describe.invoke(null, new JSONObject(diagnostic.getString("json", "{}")));
            mainRead(() -> {
                java.util.ArrayList<View> candidates = new java.util.ArrayList<>();
                settings.getWindow().getDecorView().findViewsWithText(candidates, "Video diagnostics", View.FIND_VIEWS_WITH_TEXT);
                View button = null;
                for (View candidate : candidates) if (candidate instanceof android.widget.Button && candidate.hasOnClickListeners()) button = candidate;
                check(button != null && button.performClick(), "diagnostic_gui_button_missing");
                return true;
            });
            waitForIdleSync();
            android.view.accessibility.AccessibilityNodeInfo diagnosticRoot;
            long diagnosticDeadline = SystemClock.elapsedRealtime() + 5000;
            boolean sameDiagnostic = false;
            do {
                diagnosticRoot = getUiAutomation().getRootInActiveWindow();
                sameDiagnostic = diagnosticRoot != null && !diagnosticRoot.findAccessibilityNodeInfosByText(expectedDiagnostic).isEmpty();
                if (sameDiagnostic) break;
                SystemClock.sleep(50);
            } while (SystemClock.elapsedRealtime() < diagnosticDeadline);
            if (!sameDiagnostic) {
                report.put("expectedDiagnostic", expectedDiagnostic);
                report.put("observedDiagnosticRoot", diagnosticRoot == null ? "null" : diagnosticRoot.toString());
            }
            check(sameDiagnostic, "diagnostic_gui_api_observation_mismatch");
            check(!mediaActive(), "reading_diagnostics_started_media");
            saveView("diagnostic-settings.png");
            sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
            runOnMainSync(settings::finish);
            long settingsDeadline = SystemClock.elapsedRealtime() + 5000;
            while (!mainRead(settings::isDestroyed) && SystemClock.elapsedRealtime() < settingsDeadline) SystemClock.sleep(30);
            check(mainRead(settings::isDestroyed), "diagnostic_settings_did_not_finish");

            activity = startActivitySync(new Intent().setClassName(APP,
                    "org.taku.tryon.realtime.ZoomOutfitPrejoinActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("org.taku.tryon.extra.MEETING_LOOK_PROMPT", "I have an interview. Help me look the part.")
                    .putExtra("org.taku.tryon.extra.MEETING_TITLE", "Design interview")
                    .putExtra("org.taku.tryon.extra.MEETING_URL", "https://zoom.us/j/123456789"));
            waitForIdleSync();
            long until = SystemClock.elapsedRealtime() + 5000;
            Bundle initial;
            do { initial = call("zoomMeetingLookStatus", null); if (initial.getBoolean("active")) break;
                SystemClock.sleep(50); } while (SystemClock.elapsedRealtime() < until);
            check(initial.getBoolean("active"), "visible_state_unavailable");
            check("xmax".equals(initial.getString("previewProvider")), "visible_preview_provider_is_not_xmax");
            check("idle".equals(initial.getString("phase")), "navigation_started_preparation");
            // API36 fixture has no Taku Surfaces host. Production must report pending,
            // then visibly fall back to the Activity instead of claiming a host ACK.
            long hostDeadline = SystemClock.elapsedRealtime() + 6500;
            while ("pending".equals(initial.getString("presentation")) && SystemClock.elapsedRealtime() < hostDeadline) {
                SystemClock.sleep(50); initial = call("zoomMeetingLookStatus", null);
            }
            check("activity".equals(initial.getString("presentationOwner")), "missing_host_no_activity_fallback");
            check("expanded".equals(initial.getString("presentation")), "missing_host_fallback_not_visible");
            check(!initial.getString("systemIslandError", "").isEmpty(), "missing_host_error_not_reported");
            saveView("missing-host-fallback.png");
            check(respond(initial.getString("requestId"), "collapse", null).getBoolean("ok"), "fallback_collapse_failed");
            initial = call("zoomMeetingLookStatus", null);
            check("compact".equals(initial.getString("presentation")), "fallback_collapse_not_compact");
            check(initial.getString("draft", "").contains("interview"), "draft_not_prefilled");
            check(!initial.getBoolean("ready") && !initial.getBoolean("confirmed"), "idle_confirmation_enabled");
            check(initial.getBoolean("meetingContextProvided"), "real_meeting_context_dropped");
            check(!initial.toString().contains("123456789") && !initial.toString().contains("zoom.us/j/"),
                    "meeting_link_leaked_in_status");
            check(initial.getStringArrayList("allowedActions").contains("submit"), "submit_not_exposed");
            check(!initial.getStringArrayList("allowedActions").contains("confirm")
                    && !initial.getStringArrayList("allowedActions").contains("openZoom"), "unsafe_idle_actions");
            check(!mediaActive(), "navigation_started_media");
            saveView("compact-idle-message.png");

            final String compactDraft = initial.getString("draft");
            final String compactRequest = initial.getString("requestId");
            mainRead(() -> {
                Method add = activity.getClass().getDeclaredMethod("addUserMessage", String.class); add.setAccessible(true);
                add.invoke(activity, "Test message: prepare my interview outfit.");
                return true;
            });
            String historyBefore = mainRead(() -> texts((View) field(activity, "messages")));
            mainRead(() -> {
                View expand = clickable(activity.getWindow().getDecorView(), "Expand conversation");
                check(expand != null && expand.isShown(), "visible_gui_expand_missing");
                check(expand.performClick(), "gui_expand_not_handled");
                return true;
            });
            Bundle expanded = call("zoomMeetingLookStatus", null);
            check("expanded".equals(expanded.getString("presentation")), "gui_expand_api_mismatch");
            check(compactDraft.equals(expanded.getString("draft")), "expand_lost_draft");
            check(!compactRequest.equals(expanded.getString("requestId")), "expand_did_not_invalidate_id");
            check(historyBefore.equals(mainRead(() -> texts((View) field(activity, "messages")))), "expand_lost_history");
            check(!respond(compactRequest, "collapse", null).getBoolean("ok"), "pre_expand_id_accepted");
            check(!mediaActive(), "gui_expand_started_media");
            saveView("expanded-idle-message.png");
            String expandedRequest = expanded.getString("requestId");
            check(respond(expandedRequest, "collapse", null).getBoolean("ok"), "api_collapse_failed");
            Bundle collapsed = call("zoomMeetingLookStatus", null);
            check("compact".equals(collapsed.getString("presentation")), "api_collapse_gui_mismatch");
            check(!mainRead(() -> (Boolean) field(activity, "conversationExpanded")), "gui_still_expanded_after_api_collapse");
            check(compactDraft.equals(collapsed.getString("draft")), "collapse_lost_draft");
            check(historyBefore.equals(mainRead(() -> texts((View) field(activity, "messages")))), "collapse_lost_history");
            check(!expandedRequest.equals(collapsed.getString("requestId")), "collapse_did_not_invalidate_id");
            check(!respond(expandedRequest, "expand", null).getBoolean("ok"), "pre_collapse_id_accepted");
            check(!mediaActive(), "api_collapse_started_media");

            // Presentation-only recognition fixture: never create a recognizer or
            // send partial text as a recognized/paid request.
            mainRead(() -> {
                set(activity, "speechPhase", "listening"); set(activity, "inputMode", "voice");
                set(activity, "partial", "Test partial: I have an interview");
                return true;
            });
            Bundle listening = call("zoomMeetingLookStatus", null);
            check(listening.getStringArrayList("allowedActions").contains("expand"), "speech_cannot_expand");
            check(respond(listening.getString("requestId"), "expand", null).getBoolean("ok"), "speech_expand_failed");
            Bundle listeningExpanded = call("zoomMeetingLookStatus", null);
            check("expanded".equals(listeningExpanded.getString("presentation")), "speech_expand_state_mismatch");
            check("listening".equals(listeningExpanded.getString("phase")), "expand_reset_speech_phase");
            check("Test partial: I have an interview".equals(listeningExpanded.getString("partial")), "expand_lost_partial");
            check(respond(listeningExpanded.getString("requestId"), "collapse", null).getBoolean("ok"), "speech_collapse_failed");
            Bundle listeningCollapsed = call("zoomMeetingLookStatus", null);
            check("Test partial: I have an interview".equals(listeningCollapsed.getString("partial")), "collapse_lost_partial");
            check(!mediaActive(), "presentation_change_started_media");
            mainRead(() -> { set(activity, "speechPhase", ""); set(activity, "inputMode", "text"); set(activity, "partial", ""); return true; });
            initial = call("zoomMeetingLookStatus", null);
            mainRead(() -> {
                Method render = activity.getClass().getDeclaredMethod("render"); render.setAccessible(true);
                Method startVoice = activity.getClass().getDeclaredMethod("startVoice"); startVoice.setAccessible(true);
                check(((View) field(activity, "voiceButton")).isEnabled(), "idle_voice_button_should_be_available");
                for (String guardedField : new String[]{"pendingStart", "invalidDestination"}) {
                    boolean previous = (Boolean) field(activity, guardedField);
                    try {
                        set(activity, guardedField, true); render.invoke(activity);
                        check(!((View) field(activity, "voiceButton")).isEnabled(), guardedField + "_voice_button_enabled");
                        // One uninterrupted main-thread operation: restore the fixture before
                        // any queued service callback can observe a pending preparation.
                        startVoice.invoke(activity);
                        check(field(activity, "speech") == null, guardedField + "_created_recognizer");
                        check(!(Boolean) field(activity, "waitingSpeechPermission"), guardedField + "_requested_microphone_permission");
                    } finally {
                        set(activity, guardedField, previous); render.invoke(activity);
                    }
                    check(((View) field(activity, "voiceButton")).isEnabled(), guardedField + "_did_not_restore_idle_voice_button");
                }
                return true;
            });
            check(!mediaActive(), "voice_guards_started_media");

            // Lifecycle fixtures set only presentation/permission bookkeeping;
            // no SpeechRecognizer or permission request is created. The real
            // production handlers must invalidate callbacks from the old epoch.
            mainRead(() -> {
                set(activity, "speechPhase", "listening"); set(activity, "inputMode", "voice");
                set(activity, "partial", "Old meeting partial that must be discarded.");
                Method render = activity.getClass().getDeclaredMethod("render"); render.setAccessible(true); render.invoke(activity);
                View compactVoice = (View) field(activity, "compactVoice");
                check(compactVoice.isShown(), "native_compact_voice_not_visible");
                Object keepTalking = field(compactVoice, "keepTalking");
                check(keepTalking instanceof android.widget.Button, "keep_talking_not_native_button");
                View keep = (View) keepTalking;
                check(keep.isShown() && keep.hasOnClickListeners(), "keep_talking_native_action_missing");
                check("Switch to text input".contentEquals(keep.getContentDescription()), "switch_to_text_semantics_missing");
                check(keep.isEnabled(), "switch_to_text_unavailable_without_recognizer");
                check(field(activity, "speech") == null, "lifecycle_fixture_created_recognizer");
                return true;
            });
            Bundle lifecycleListening = call("zoomMeetingLookStatus", null);
            check(!lifecycleListening.getStringArrayList("allowedActions").contains("keepTalking"),
                    "keep_talking_exposed_without_recognition_provider");
            check(!respond(lifecycleListening.getString("requestId"), "keepTalking", null).getBoolean("ok"),
                    "keep_talking_accepted_without_recognition_provider");
            final String newMeetingTitle = "Follow-up interview";
            final String newMeetingDraft = "Use a navy jacket for this follow-up meeting.";
            mainRead(() -> {
                long previousEpoch = (Long) field(activity, "speechEpoch");
                set(activity, "waitingSpeechPermission", true);
                Method onNewIntent = activity.getClass().getDeclaredMethod("onNewIntent", Intent.class); onNewIntent.setAccessible(true);
                onNewIntent.invoke(activity, new Intent().setClassName(APP, "org.taku.tryon.realtime.ZoomOutfitPrejoinActivity")
                        .putExtra("org.taku.tryon.extra.MEETING_LOOK_PROMPT", newMeetingDraft)
                        .putExtra("org.taku.tryon.extra.MEETING_TITLE", newMeetingTitle)
                        .putExtra("org.taku.tryon.extra.MEETING_URL", "https://zoom.us/j/987654321"));
                check((Long) field(activity, "speechEpoch") > previousEpoch, "new_meeting_did_not_rotate_speech_epoch");
                check("".equals(field(activity, "speechPhase")), "new_meeting_retained_speech_phase");
                check("".equals(field(activity, "partial")), "new_meeting_retained_partial");
                check(field(activity, "speech") == null, "new_meeting_created_recognizer");
                check(!(Boolean) field(activity, "waitingSpeechPermission"), "new_meeting_retained_permission_wait");
                check("Meeting look".contentEquals(((TextView) field(activity, "screenTitle")).getText()), "current_meeting_page_label_missing");
                Object destination = field(activity, "destination");
                check(newMeetingTitle.equals(destination.getClass().getMethod("title").invoke(destination)), "new_meeting_destination_title_stale");
                check("https://zoom.us/j/987654321".equals(field(field(destination, "link"), "url")), "new_meeting_destination_link_stale");
                return true;
            });
            Bundle newMeeting = call("zoomMeetingLookStatus", null);
            check("idle".equals(newMeeting.getString("phase")), "new_meeting_not_idle");
            check("".equals(newMeeting.getString("partial")), "new_meeting_api_retained_partial");
            check(newMeetingDraft.equals(newMeeting.getString("draft")), "new_meeting_draft_not_updated");
            check(newMeeting.getBoolean("meetingContextProvided"), "new_meeting_context_lost");
            check(!mediaActive(), "new_meeting_started_media");
            mainRead(() -> {
                set(activity, "speechPhase", "listening"); set(activity, "inputMode", "voice");
                // Isolate an already-open page's voice lifecycle. A pending Agent
                // entry is intentionally closed on screen-off in the current contract.
                set(activity, "agentSubmitPending", false);
                set(activity, "partial", "Partial discarded when the screen turns off.");
                set(activity, "waitingSpeechPermission", true);
                Method render = activity.getClass().getDeclaredMethod("render"); render.setAccessible(true); render.invoke(activity);
                long previousEpoch = (Long) field(activity, "speechEpoch");
                // Call the real receiver directly; do not lock or alter the device.
                ((BroadcastReceiver) field(activity, "screenOff")).onReceive(activity, new Intent(Intent.ACTION_SCREEN_OFF));
                check((Long) field(activity, "speechEpoch") > previousEpoch, "screen_off_did_not_rotate_speech_epoch");
                check("".equals(field(activity, "speechPhase")), "screen_off_retained_speech_phase");
                check("".equals(field(activity, "partial")), "screen_off_retained_partial");
                check(field(activity, "speech") == null, "screen_off_created_recognizer");
                check(!(Boolean) field(activity, "waitingSpeechPermission"), "screen_off_retained_permission_wait");
                return true;
            });
            Bundle screenOff = call("zoomMeetingLookStatus", null);
            check("idle".equals(screenOff.getString("phase")) && "".equals(screenOff.getString("partial")), "screen_off_api_retained_speech");
            check(newMeetingDraft.equals(screenOff.getString("draft")), "screen_off_lost_text_draft");
            check(!mediaActive(), "screen_off_started_media");
            initial = call("zoomMeetingLookStatus", null);

            final String oldId = initial.getString("requestId");
            mainRead(() -> { ((EditText) field(activity, "composer")).setText("Make my outfit suitable for an interview."); return true; });
            Bundle typed = call("zoomMeetingLookStatus", null);
            check(typed.getString("draft").equals("Make my outfit suitable for an interview."), "gui_api_draft_mismatch");
            check(!oldId.equals(typed.getString("requestId")), "draft_did_not_invalidate_lease");
            check(!respond(oldId, "cancel", null).getBoolean("ok"), "stale_action_accepted");
            check(!respond(typed.getString("requestId"), "confirm", null).getBoolean("ok"), "confirm_without_result_accepted");
            check(!respond(typed.getString("requestId"), "openZoom", null).getBoolean("ok"), "open_without_confirmation_accepted");
            check(!respond(typed.getString("requestId"), "submit", "").getBoolean("ok"), "empty_submission_accepted");
            check(!mediaActive(), "invalid_action_started_media");
            saveView("typed-message.png");

            Bundle response = respond(typed.getString("requestId"), "text", null);
            check(response.getBoolean("ok"), "text_action_failed");
            check(!respond(typed.getString("requestId"), "text", null).getBoolean("ok"), "duplicate_action_accepted");
            Bundle fresh = call("zoomMeetingLookStatus", null);
            check(respond(fresh.getString("requestId"), "cancel", null).getBoolean("ok"), "cancel_failed");
            waitForIdleSync();
            check(!call("zoomMeetingLookStatus", null).getBoolean("active"), "closed_state_still_active");
            check(!mediaActive(), "closing_started_media");

            // Metadata-only fixtures use the actual production permission gate.
            // No Android permission dialog, recognizer, camera or cloud request is created.
            activity = openPermissionFixture();
            final Activity cancelledPermissionOwner = activity;
            final int cancelledPermissionCode = beginPermissionFixture("VOICE", "Keep this voice draft.");
            Bundle permissionWait = call("zoomMeetingLookStatus", null);
            check(permissionWait.getBoolean("active") && permissionWait.getBoolean("permissionPending"), "permission_wait_not_readable");
            check("permission_wait".equals(permissionWait.getString("phase"))
                    && "voice".equals(permissionWait.getString("permissionAction")), "permission_wait_phase_or_action_mismatch");
            ArrayList<String> permissionActions = permissionWait.getStringArrayList("allowedActions");
            check(permissionActions.contains("cancel") && permissionActions.contains("expand"), "permission_wait_navigation_missing");
            check(!permissionActions.contains("voice") && !permissionActions.contains("submit")
                    && !permissionActions.contains("confirm") && !permissionActions.contains("openZoom"), "permission_wait_exposes_media_actions");
            check(!respond(permissionWait.getString("requestId"), "voice", null).getBoolean("ok"), "permission_wait_started_second_voice_request");
            check(!respond(permissionWait.getString("requestId"), "submit", "Do not start this request.").getBoolean("ok"), "permission_wait_started_preview");
            mainRead(() -> {
                check(field(activity, "speech") == null, "permission_metadata_fixture_created_recognizer");
                check(!(Boolean) field(activity, "previewOwned") && !(Boolean) field(activity, "pendingStart"), "permission_metadata_fixture_started_camera");
                return true;
            });
            check(!mediaActive(), "permission_metadata_started_media");
            check(respond(permissionWait.getString("requestId"), "cancel", null).getBoolean("ok"), "permission_wait_cancel_failed");
            awaitStopped(cancelledPermissionOwner);
            deliverPermissionResult(cancelledPermissionOwner, cancelledPermissionCode, true);
            mainRead(() -> {
                check(!permissionPending(cancelledPermissionOwner), "cancelled_permission_gate_retained");
                check(field(cancelledPermissionOwner, "speech") == null, "late_grant_after_cancel_started_recognizer");
                return true;
            });
            check(!call("zoomMeetingLookStatus", null).getBoolean("active") && !mediaActive(), "late_grant_after_cancel_revived_page");

            activity = openPermissionFixture();
            final String preservedPermissionDraft = "Use a navy jacket after I explicitly retry.";
            final int deniedPermissionCode = beginPermissionFixture("PREVIEW", preservedPermissionDraft);
            Bundle waitingPreview = call("zoomMeetingLookStatus", null);
            check("preview".equals(waitingPreview.getString("permissionAction")), "preview_permission_action_missing");
            deliverPermissionResult(activity, deniedPermissionCode, false);
            Bundle deniedPermission = call("zoomMeetingLookStatus", null);
            check(!deniedPermission.getBoolean("permissionPending") && "idle".equals(deniedPermission.getString("phase")), "denial_kept_permission_wait");
            check(preservedPermissionDraft.equals(deniedPermission.getString("draft")), "denial_did_not_restore_exact_draft");
            check(deniedPermission.getString("userMessage", "").contains("tap Send to retry"), "denial_missing_explicit_retry_instruction");
            deliverPermissionResult(activity, deniedPermissionCode, true);
            mainRead(() -> {
                check(field(activity, "speech") == null && !(Boolean) field(activity, "pendingStart")
                        && !(Boolean) field(activity, "previewOwned"), "stale_denied_callback_started_media");
                return true;
            });
            check(!mediaActive(), "denial_or_stale_callback_started_media");

            final Activity stoppedPermissionOwner = activity;
            final int stoppedPermissionCode = beginPermissionFixture("VOICE", "Draft retained on real Stop.");
            runOnMainSync(stoppedPermissionOwner::finish);
            awaitStopped(stoppedPermissionOwner);
            deliverPermissionResult(stoppedPermissionOwner, stoppedPermissionCode, true);
            mainRead(() -> {
                check(!permissionPending(stoppedPermissionOwner), "framework_stop_retained_permission_gate");
                check(field(stoppedPermissionOwner, "speech") == null
                        && !(Boolean) field(stoppedPermissionOwner, "waitingSpeechPermission"), "framework_stop_late_grant_started_voice");
                return true;
            });
            check(!call("zoomMeetingLookStatus", null).getBoolean("active") && !mediaActive(), "framework_stop_did_not_detach_or_started_media");

            final String apiTitle = "Design: interview";
            final String apiUrl = "https://zoom.us/j/123456789";
            JSONObject carrier = new JSONObject().put("schema", "taku.zoom-meeting-look.v1")
                    .put("prompt", "Review a jacket for my interview; do not submit automatically.")
                    .put("meetingTitle", apiTitle).put("meetingUrl", apiUrl);
            Bundle opened = getTargetContext().getContentResolver().call(API, "zoomMeetingLookOpen", carrier.toString(), null);
            check(opened.getBoolean("ok"), "json_carrier_open_failed");
            waitForIdleSync();
            long apiDeadline = SystemClock.elapsedRealtime() + 5000;
            while (!call("zoomMeetingLookStatus", null).getBoolean("active") && SystemClock.elapsedRealtime() < apiDeadline)
                SystemClock.sleep(30);
            Class<?> gateway = getTargetContext().getClassLoader().loadClass("org.taku.tryon.realtime.ZoomMeetingLookGateway");
            Field ownerField = gateway.getDeclaredField("owner"); ownerField.setAccessible(true);
            activity = mainRead(() -> (Activity)((java.lang.ref.WeakReference<?>)ownerField.get(null)).get());
            check(activity != null, "json_carrier_did_not_use_visible_owner");
            mainRead(() -> {
                Object destination = field(activity, "destination");
                check(apiTitle.equals(destination.getClass().getMethod("title").invoke(destination)), "json_title_colon_changed");
                check(apiUrl.equals(field(field(destination, "link"), "url")), "json_https_url_colon_changed");
                return true;
            });
            Bundle apiState = call("zoomMeetingLookStatus", null);
            check(!apiState.getBoolean("ready") && !apiState.getBoolean("confirmed") && !mediaActive(), "json_open_started_media");
            check(!apiState.toString().contains(apiUrl), "json_invite_leaked_in_status");
            Bundle mixed = new Bundle(); mixed.putString("schema", "taku.zoom-meeting-look.v1");
            check(!getTargetContext().getContentResolver().call(API, "zoomMeetingLookOpen", carrier.toString(), mixed)
                    .getBoolean("ok"), "mixed_carriers_accepted");
            check(!getTargetContext().getContentResolver().call(API, "zoomMeetingLookOpen", "{\"prompt\":\"first\",\"prompt\":\"second\"}", null)
                    .getBoolean("ok"), "duplicate_json_fields_accepted");
            check(respond(apiState.getString("requestId"), "cancel", null).getBoolean("ok"), "json_entry_cancel_failed");
            awaitStopped(activity);
            check(!mediaActive(), "json_cancel_started_media");

            report.put("versionCode", getTargetContext().getPackageManager().getPackageInfo(APP, 0).getLongVersionCode()).put("guiApiSameDraft", true).put("diagnosticGuiApiParity", true).put("jsonCarrierPreservesUrlAndTitle", true).put("staleAndDuplicateRejected", true)
                    .put("missingHostVisibleFallback", true).put("fallbackCanCollapse", true).put("guiExpandApiCollapse", true)
                    .put("presentationKeepsDraftHistoryPartial", true).put("speechFixtureCreatedRecognizer", false)
                    .put("preparingAndInvalidMeetingBlockVoice", true)
                    .put("newMeetingAndScreenOffInvalidateSpeechEpoch", true)
                    .put("newMeetingUpdatesDraftAndContext", true).put("screenOffKeepsTextDraft", true)
                    .put("switchToTextNativeActionVisible", true).put("keepTalkingRequiresRecognitionProvider", true)
                    .put("permissionWaitGatewayState", true).put("permissionWaitRejectsMediaActions", true)
                    .put("permissionDenialRestoresDraft", true).put("permissionCancelAndFrameworkStopInvalidateGrant", true)
                    .put("permissionFixture", "Production gate metadata + Activity/Gateway handlers; no requestPermissions call")
                    .put("permissionPausedFrameworkFixture", false)
                    .put("confirmationRequiresOutput", true).put("navigationStartsMedia", false)
                    .put("cameraRequested", false).put("microphoneRequested", false).put("cloudRequested", false)
                    .put("imageKind", "Production Activity View.draw; no generated result or fake camera image");
            passed = true;
        } catch (Throwable failure) {
            try { report.put("failure", failure instanceof AssertionError ? failure.getMessage() : failure.toString()); }
            catch (Exception ignored) { }
        } finally {
            if (activity != null) runOnMainSync(activity::finish);
            try {
                report.put("passed", passed).put("checks", checks);
                if (evidence != null) try (FileOutputStream stream = new FileOutputStream(new File(evidence, "report.json"))) {
                    stream.write(report.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            } catch (Exception ignored) { }
            result.putString("report", report.toString());
            finish(passed ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
        }
    }

    private void checkMeetingProvider() throws Exception {
        JSONObject state = new JSONObject(call("status", null).getString("json")).getJSONObject("outfit");
        Bundle configuration = new Bundle();
        configuration.putString("mode", "outfit");
        configuration.putString("provider", "lucy");
        configuration.putString("region", "china");
        try {
            check(call("configure", configuration).getBoolean("ok"), "fixture_outfit_configuration_rejected");
            Bundle meeting = call("zoomMeetingLookStatus", null);
            JSONObject tryOn = new JSONObject(call("status", null).getString("json"));
            check("lucy".equals(tryOn.getJSONObject("outfit").getString("provider")), "outfit_provider_changed");
            check("xmax".equals(meeting.getString("previewProvider")), "meeting_inherited_outfit_provider");
            check("china".equals(meeting.getString("previewRegion")), "meeting_did_not_read_saved_region");
            check(meeting.containsKey("previewKeyConfigured") && meeting.getBoolean("previewKeyConfigured")
                            == tryOn.getBoolean("xmaxKeyConfigured"), "meeting_preview_used_wrong_key_store");
            check(meeting.containsKey("garmentImageKeyConfigured") && meeting.getBoolean("garmentImageKeyConfigured")
                            == tryOn.getBoolean("lucyKeyConfigured"), "meeting_photo_used_wrong_key_store");
            check(!mediaActive(), "provider_configuration_started_media");
        } finally {
            configuration.putString("provider", state.getString("provider"));
            configuration.putString("region", state.getString("region"));
            check(call("configure", configuration).getBoolean("ok"), "fixture_outfit_configuration_not_restored");
        }
    }

    private Bundle call(String method, Bundle extras) { return getTargetContext().getContentResolver().call(API, method, null, extras); }
    private Activity openPermissionFixture() throws Exception {
        Activity opened = startActivitySync(new Intent().setClassName(APP,
                "org.taku.tryon.realtime.ZoomOutfitPrejoinActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        waitForIdleSync();
        long until = SystemClock.elapsedRealtime() + 5000;
        while (!call("zoomMeetingLookStatus", null).getBoolean("active") && SystemClock.elapsedRealtime() < until)
            SystemClock.sleep(30);
        check(call("zoomMeetingLookStatus", null).getBoolean("active"), "permission_fixture_not_resumed");
        return opened;
    }
    private int beginPermissionFixture(String action, String draft) throws Exception {
        return mainRead(() -> {
            ((EditText) field(activity, "composer")).setText("");
            Object gate = field(activity, "permissionGate");
            Class<?> actionType = getTargetContext().getClassLoader().loadClass("org.taku.tryon.realtime.MeetingLookPermissionGate$Action");
            Object selected = null;
            for (Object value : actionType.getEnumConstants()) if (action.equals(value.toString())) selected = value;
            check(selected != null, "permission_fixture_action_missing");
            Method begin = gate.getClass().getDeclaredMethod("begin", actionType, String.class); begin.setAccessible(true);
            Object intent = begin.invoke(gate, selected, draft);
            set(activity, "waitingSpeechPermission", "VOICE".equals(action));
            Object interaction = field(activity, "interaction");
            Method consume = interaction.getClass().getDeclaredMethod("consume"); consume.setAccessible(true); consume.invoke(interaction);
            return (Integer) field(intent, "requestCode");
        });
    }
    private boolean permissionPending(Activity owner) throws Exception {
        Object gate = field(owner, "permissionGate");
        Method waiting = gate.getClass().getDeclaredMethod("waiting"); waiting.setAccessible(true);
        return (Boolean) waiting.invoke(gate);
    }
    private void deliverPermissionResult(Activity owner, int code, boolean granted) throws Exception {
        mainRead(() -> {
            Method callback = owner.getClass().getMethod("onRequestPermissionsResult", int.class, String[].class, int[].class);
            callback.invoke(owner, code, new String[]{"android.permission.RECORD_AUDIO"}, new int[]{granted ? 0 : -1});
            return true;
        });
    }
    private void awaitStopped(Activity owner) throws Exception {
        long until = SystemClock.elapsedRealtime() + 5000;
        while (mainRead(() -> (Boolean) field(owner, "visible")) && SystemClock.elapsedRealtime() < until) SystemClock.sleep(30);
        check(!mainRead(() -> (Boolean) field(owner, "visible")), "framework_stop_did_not_complete");
    }
    private Bundle respond(String id, String action, String text) {
        Bundle input = new Bundle(); input.putString("schema", "taku.zoom-meeting-look.v1");
        input.putString("requestId", id); input.putString("action", action);
        if (text != null) input.putString("text", text);
        return call("zoomMeetingLookRespond", input);
    }
    private boolean mediaActive() throws Exception {
        for (String name : new String[]{"CallTryOnService", "MeetingLegacyCallTryOnService"}) {
            Class<?> type = getTargetContext().getClassLoader().loadClass("org.taku.tryon.realtime." + name);
            Object state = type.getMethod("snapshot").invoke(null);
            if (state.getClass().getField("active").getBoolean(state)) return true;
        }
        return false;
    }
    private static Object field(Object instance, String name) throws Exception {
        Field field = instance.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(instance);
    }
    private static void set(Object instance, String name, Object value) throws Exception {
        Field field = instance.getClass().getDeclaredField(name); field.setAccessible(true); field.set(instance, value);
    }
    private static View clickable(View view, String description) {
        if (view.isShown() && description.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription()) && view.hasOnClickListeners()) return view;
        if (view instanceof ViewGroup) for (int index = 0; index < ((ViewGroup) view).getChildCount(); index++) {
            View found = clickable(((ViewGroup) view).getChildAt(index), description); if (found != null) return found;
        }
        return null;
    }
    private static String texts(View view) {
        StringBuilder result = new StringBuilder();
        if (view instanceof TextView) result.append(((TextView) view).getText()).append('\n');
        if (view instanceof ViewGroup) for (int index = 0; index < ((ViewGroup) view).getChildCount(); index++)
            result.append(texts(((ViewGroup) view).getChildAt(index)));
        return result.toString();
    }
    private <T> T mainRead(Callable<T> callable) throws Exception {
        FutureTask<T> task = new FutureTask<>(callable); runOnMainSync(task); return task.get();
    }
    private void saveView(String name) throws Exception {
        mainRead(() -> {
            View view = activity.getWindow().getDecorView();
            check(view.getWidth() > 0 && view.getHeight() > 0, "view_not_laid_out");
            Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
            view.draw(new Canvas(bitmap));
            try (FileOutputStream file = new FileOutputStream(new File(evidence, name))) {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, file);
            } finally { bitmap.recycle(); }
            return true;
        });
    }
    private void check(boolean condition, String failure) { checks++; if (!condition) throw new AssertionError(failure); }
}
