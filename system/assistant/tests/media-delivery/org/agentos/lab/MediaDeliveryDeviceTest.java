package org.agentos.lab;

import java.nio.file.Files;
import java.nio.file.Path;
import org.json.*;

/** Isolated ART acceptance of the actual native dispatch/bridge, without replacing the system broker. */
public final class MediaDeliveryDeviceTest {
    public static void main(String[] args) throws Exception {
        JSONObject arguments = new JSONObject(Files.readString(Path.of(args[0])));
        JSONObject call = new JSONObject().put("tool","taku_phone__save_video")
                .put("threadId","a0000000-0000-4000-8000-000000000001").put("turnId","media-device-acceptance")
                .put("arguments",arguments);
        JSONObject invalid = new JSONObject(call.toString());
        invalid.put("arguments", new JSONObject(arguments.toString()).put("maxBytes", "invalid"));
        try { PhoneNativeTools.execute(invalid); throw new AssertionError("invalid limit accepted"); }
        catch (java.io.IOException expected) {
            if (!"MEDIA_SIZE_LIMIT_INVALID".equals(expected.getMessage())) throw expected;
        }
        JSONObject first = result(PhoneNativeTools.execute(call));
        JSONObject second = result(PhoneNativeTools.execute(call));
        if (first.getLong("bytes") < 16 || !first.getBoolean("scanned") || !second.getBoolean("reused")
                || !first.getString("mediaUri").equals(second.getString("mediaUri"))) throw new AssertionError("delivery/dedupe failed");
        boolean registered = false;
        JSONArray tools = PhoneNativeTools.definitions().getJSONObject(0).getJSONArray("tools");
        for (int i=0;i<tools.length();i++) if (tools.getJSONObject(i).getString("name").equals("save_video")) registered=true;
        if (!registered || !ProactiveEventSources.userGrantOnly("album_photo")
                || !ProactiveEventSources.allowed("org.agentos.assistant","album_photo")) throw new AssertionError("registry failed");
        System.out.println(new JSONObject().put("nativeDispatch",true).put("mediaToolRegistered",true)
                .put("albumPhotoRegistry",true).put("receipt",second));
    }
    private static JSONObject result(JSONObject reply) throws Exception {
        if (!reply.getBoolean("success")) throw new AssertionError("native delivery failed");
        return new JSONObject(reply.getJSONArray("contentItems").getJSONObject(0).getString("text"));
    }
}
