// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

/** Host contract test for XmaxSessionClient.openWithTemporaryKey (Taku DevKit flow). */
public final class XmaxTemporaryKeyTest {
    private static final class FakeHttp implements XmaxSessionClient.Http {
        final List<String> calls = new ArrayList<>();
        int nextStatus = 200;
        boolean failDeleteWith401;

        @Override public JSONObject json(String method, String url, String key, JSONObject body, boolean cleanup)
                throws XmaxSessionClient.Failure {
            calls.add(method + " " + url + " key=" + key);
            if ("POST".equals(method) && url.endsWith("/session")) {
                nextStatus = 200;
                try {
                    JSONObject extra = new JSONObject()
                            .put("room_id", "room-1")
                            .put("rtc_user_id", "user-1")
                            .put("room_token", "tok-1")
                            .put("rtc_bot_id", "bot-1")
                            .put("rtc_app_id", XmaxSessionClient.APP_ID);
                    return new JSONObject()
                            .put("sessionUid", "sess-123")
                            .put("status", "ACTIVE")
                            .put("modelExtra", extra);
                } catch (Exception e) { throw new RuntimeException(e); }
            }
            if ("DELETE".equals(method) && url.contains("/session/sess-123")) {
                if (failDeleteWith401) {
                    nextStatus = 401;
                    throw new XmaxSessionClient.Failure("cloud_auth_failed", "cleanup", "http_rejected", 401);
                }
                nextStatus = 200;
                try { return new JSONObject().put("status", "CLOSED"); }
                catch (Exception e) { throw new RuntimeException(e); }
            }
            throw new AssertionError("Unexpected HTTP call: " + method + " " + url);
        }

        @Override public void upload(String url, Map<String, String> headers, byte[] bytes) {}
        @Override public void cancel() {}
        @Override public int lastStatus() { return nextStatus; }
    }

    private static void check(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }

    public static void main(String[] args) throws Exception {
        // 1. DevKit temporary key skips POST /temporary-api-key and skips PUT /temporary-api-key/.../inactive.
        FakeHttp http = new FakeHttp();
        XmaxSessionClient client = new XmaxSessionClient("global", http);
        XmaxSessionClient.Session session = client.openWithTemporaryKey("aaaaaaaaaaaa");
        check("sess-123".equals(session.id), "sessionUid mismatch");
        check(http.calls.size() == 1, "should only call POST /session, got " + http.calls);
        check(http.calls.get(0).equals("POST https://api.xmax.ai/open/api/v1/session key=aaaaaaaaaaaa"),
                "unexpected call: " + http.calls.get(0));

        check(client.close(), "close should succeed");
        check(http.calls.size() == 2, "close should only DELETE /session and skip deactivateKey, got " + http.calls);
        check(http.calls.get(1).equals("DELETE https://api.xmax.ai/open/api/v1/session/sess-123 key=aaaaaaaaaaaa"),
                "unexpected delete: " + http.calls.get(1));

        // 2. Expired DevKit temporary key on DELETE is treated as already closed without permanent key fallback.
        FakeHttp expiredHttp = new FakeHttp();
        expiredHttp.failDeleteWith401 = true;
        XmaxSessionClient expiredClient = new XmaxSessionClient("china", expiredHttp);
        expiredClient.openWithTemporaryKey("bbbbbbbbbbbb");
        check(expiredClient.close(), "expired devkit temp key should complete cleanup cleanly");
        check(expiredHttp.calls.size() == 2, "must not retry delete with null permanent key");

        System.out.println("XmaxTemporaryKeyTest: DevKit temporary key open/close checks passed");
    }
}
