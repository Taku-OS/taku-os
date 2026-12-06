package org.agentos.assistant;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Standard Android API; reads and confirms the same cached proposal used by the native UI. */
public final class MeetingLookRecommendationProvider extends ContentProvider {
    private static final String TRYON_CERT_SHA256 = "093755c8c6f8c0fd1fd9ceab905f53c139e257e1d019942faebcc6f30448c9f5";

    @Override public boolean onCreate() { return true; }

    private boolean authorized(int uid) throws Exception {
        return AppPermissionProvider.isAllowedLocal(getContext(), uid, AppPermissionCatalog.SCOPE_TAKU_CONTROL);
    }
    static String sha(byte[] bytes) throws Exception {
        StringBuilder out = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes))
            out.append(String.format(Locale.ROOT, "%02x", value & 255));
        return out.toString();
    }
    private boolean privileged(int uid) { return uid == android.os.Process.myUid() || uid == 0 || uid == 1000 || uid == 2000; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        int uid = Binder.getCallingUid();
        try {
            if (!authorized(uid)) return MeetingLookRecommendationBridge.failure("permission_denied", "");
        } catch (Exception denied) { return MeetingLookRecommendationBridge.failure("permission_denied", ""); }
        try {
            // Authenticate the actual caller before clearing identity or parsing request data.
            if (arg != null || method == null || !Set.of("describe", "begin", "status", "cancel", "confirm").contains(method))
                return MeetingLookRecommendationBridge.failure("invalid_request", "");
            Bundle input = extras == null ? new Bundle() : new Bundle(extras);
            if (!valid(method, input)) return MeetingLookRecommendationBridge.failure("invalid_request", "");
            long identity = Binder.clearCallingIdentity();
            try { return MeetingLookRecommendationBridge.call(uid, privileged(uid), method, input); }
            finally { Binder.restoreCallingIdentity(identity); }
        } catch (Exception failure) { return MeetingLookRecommendationBridge.failure("unavailable", ""); }
    }
    private static boolean valid(String method, Bundle input) {
        Set<String> allowed = new HashSet<>(); allowed.add("schema");
        if (method.equals("begin")) allowed.addAll(Set.of("text", "language", "meetingTitle", "previousProposalId"));
        if (Set.of("status", "cancel", "confirm").contains(method)) allowed.add("requestId");
        if (method.equals("confirm")) allowed.add("proposalId");
        for (String key : input.keySet()) if (!allowed.contains(key) || !(input.get(key) instanceof String)) return false;
        if (method.equals("describe")) return input.isEmpty() || MeetingLookRecommendationBridge.SCHEMA.equals(input.getString("schema"));
        if (!MeetingLookRecommendationBridge.SCHEMA.equals(input.getString("schema"))) return false;
        if (method.equals("begin")) {
            String text = input.getString("text"), language = input.getString("language"), title = input.getString("meetingTitle", ""), previous = input.getString("previousProposalId", "");
            return text != null && !text.isBlank() && text.length() <= 1000 && text.indexOf('\0') < 0
                    && ("en-US".equals(language) || "zh-CN".equals(language)) && title.length() <= 160 && title.indexOf('\0') < 0
                    && (previous.isEmpty() || MeetingLookRecommendationStore.id(previous));
        }
        return MeetingLookRecommendationStore.id(input.getString("requestId"))
                && (!method.equals("confirm") || MeetingLookRecommendationStore.id(input.getString("proposalId")));
    }
    @Override public String getType(Uri uri) { return "application/vnd.taku.meeting-look-recommendation+json"; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) { throw new UnsupportedOperationException(); }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
