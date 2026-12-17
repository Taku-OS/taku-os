package org.agentos.lab;

import org.json.*;
import java.io.IOException;
import java.util.*;

/** Execution is retained as a string separate from the visible card; neither can mutate the other. */
final class SpotifyApproval {
    record Prepared(String callJson, JSONObject card) {}
    static Prepared prepare(JSONObject params)throws Exception {
        String snapshot=params.toString();JSONObject call=new JSONObject(snapshot);
        if (!NativeBridge.matchesTool(call.optString("tool"), "spotify")) throw new IOException("SPOTIFY_INVALID_TOOL");
        JSONObject args=call.optJSONObject("arguments");
        validateLocalMutation(args);
        JSONArray fields=new JSONArray();
        for(String key:new String[]{"action","command","query","focus"})if(args.has(key)) {
            String value=String.valueOf(args.get(key));
            for(int offset=0;offset<value.length();offset+=500)fields.put(new JSONObject().put("style","field")
                .put("label",key+(offset==0?"":" (continued)")).put("value",value.substring(offset,Math.min(value.length(),offset+500))));
        }
        if(fields.length()>8)throw new IOException("SPOTIFY_CONFIRMATION_TOO_LARGE");
        JSONObject card=new JSONObject().put("title","Confirm spotify "+args.optString("action"))
            .put("summary","Confirm the Spotify action below. Search opens Spotify on the main screen and may start playback.")
            .put("fields",fields).put("confirmLabel","Confirm");
        return new Prepared(snapshot,PhoneConfirmation.validate(PhoneConfirmation.Origin.STANDARD,card));
    }

    private static final Set<String> LOCAL_COMMANDS = Set.of("play", "pause");
    private static final Set<String> SEARCH_FOCUS = Set.of("playlist", "any");

    static void validateLocalMutation(JSONObject args) throws Exception {
        if (args == null) throw new IOException("SPOTIFY_INVALID_ARGUMENT");
        switch (args.optString("action")) {
            case "local_control" -> validateLocalControl(args);
            case "local_play_search" -> validateLocalPlaySearch(args);
            default -> throw new IOException("SPOTIFY_UNSUPPORTED_ACTION");
        }
    }

    public static void validateLocalControl(JSONObject args) throws IOException {
        fields(args, "SPOTIFY", "command");
        String command = text(args, "command", 20, "SPOTIFY");
        if (!LOCAL_COMMANDS.contains(command)) throw new IOException("SPOTIFY_INVALID_ARGUMENT");
    }

    public static void validateLocalPlaySearch(JSONObject args) throws IOException {
        fields(args, "SPOTIFY", "query", "focus");
        text(args, "query", 200, "SPOTIFY");
        if (args.has("focus")) {
            String focus = text(args, "focus", 20, "SPOTIFY");
            if (!SEARCH_FOCUS.contains(focus)) throw new IOException("SPOTIFY_INVALID_ARGUMENT");
        }
    }

    static void gate(String mode,boolean approved)throws IOException {
        if(!Set.of("readOnly","ask","full").contains(mode))throw new IOException("SPOTIFY_PERMISSION_DENIED");
        if(mode.equals("readOnly"))throw new IOException("SPOTIFY_READ_ONLY");
        if(!approved)throw new IOException("SPOTIFY_CONFIRMATION_REQUIRED");
    }

    static JSONObject error(String code) throws JSONException { return new JSONObject().put("ok", false).put("code", code); }

    static JSONObject toolReply(JSONObject result, JSONObject handedOver) throws Exception {
        if (handedOver != null) result.put("handedOver", handedOver);
        return PhoneNativeTools.text(result.toString()).put("success", !Boolean.FALSE.equals(result.opt("ok")));
    }
    static String text(JSONObject args, String field, int max, String prefix) throws IOException {
        Object raw=args.opt(field);
        if (!(raw instanceof String value) || value.isBlank() || value.length()>max || value.indexOf('\0')>=0)
            throw new IOException(prefix+"_INVALID_ARGUMENT");
        return value;
    }
    private static void fields(JSONObject args, String prefix, String... fields) throws IOException {
        if(args==null || args.toString().length()>100_000)throw new IOException(prefix+"_INVALID_ARGUMENT");
        Set<String> allowed=new HashSet<>(Arrays.asList(fields));allowed.add("action");
        for(Iterator<String> it=args.keys();it.hasNext();)if(!allowed.contains(it.next()))throw new IOException(prefix+"_INVALID_ARGUMENT");
    }
    private SpotifyApproval() {}
}
