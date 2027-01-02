package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Confirmation of the exact, bounded details shown by one pending native call. */
final class PhoneConfirmation {
    /** The argument with which a call names the confirmation the user wanted changed. */
    static final String REVISES="revises";

    /** Who made a card, which sets how many facts it may hold. */
    enum Origin {
        /** The model's confirm_action, and the connector and Spotify cards: one fact per block of the bottom surface. */
        STANDARD(8),
        /**
         * A taku_service call the broker prepared, with every parameter it sends. The bottom surface
         * (BackgroundQuestion) has 8 blocks of 2,000 characters and shows a longer card 3 facts to a
         * block, so every fact stays on screen.
         */
        TAKU_SERVICE(24);

        final int maxFields;

        Origin(int maxFields) { this.maxFields=maxFields; }

        /** A pending card's origin: only the broker puts the takuService marker on a call it queues. */
        static Origin of(JSONObject params) { return params.has("takuService")?TAKU_SERVICE:STANDARD; }
    }

    /**
     * Lets the tools named here, whose cards the user can ask to change, name the confirmation they revise.
     * The one optional input: a first confirmation revises none.
     */
    static JSONArray revisable(JSONArray tools,Set<String> names) throws Exception {
        for(int i=0;i<tools.length();i++) {
            JSONObject tool=tools.getJSONObject(i);
            if(names.contains(tool.optString("name")))tool.getJSONObject("inputSchema").getJSONObject("properties")
                .put(REVISES,new JSONObject().put("type","string").put("maxLength",80)
                    .put("description","Only when the user chose to change an earlier confirmation and this is the changed version: that confirmation's confirmationId"));
        }
        return tools;
    }

    static JSONObject validate(Origin origin,JSONObject arguments) throws Exception {
        if(arguments==null)throw new IllegalArgumentException("Confirmation arguments required");
        String title=text(arguments,"title",120),summary=text(arguments,"summary",300);
        String confirmLabel=text(arguments,"confirmLabel",40);
        Object raw=arguments.get("fields");
        if(!(raw instanceof JSONArray))throw new IllegalArgumentException("Confirmation fields must be an array");
        JSONArray fields=(JSONArray)raw,copy=new JSONArray();
        if(fields.length()<1 || fields.length()>origin.maxFields)throw new IllegalArgumentException("Confirmation needs 1–"+origin.maxFields+" fields");
        for(int i=0;i<fields.length();i++) {
            if(!(fields.get(i) instanceof JSONObject))throw new IllegalArgumentException("Invalid confirmation field");
            JSONObject field=fields.getJSONObject(i);
            String label=text(field,"label",80),value=text(field,"value",500),style=text(field,"style",10);
            if(!Set.of("field","fact","notice").contains(style))throw new IllegalArgumentException("Invalid confirmation field style");
            copy.put(new JSONObject().put("label",label).put("value",value).put("style",style));
        }
        return new JSONObject().put("title",title).put("summary",summary).put("fields",copy).put("confirmLabel",confirmLabel);
    }

    static JSONObject answer(Origin origin,JSONObject arguments,JSONObject response) throws Exception {
        JSONObject snapshot=validate(origin,arguments);
        if(response==null)throw new IllegalArgumentException("Explicit confirmation decision required");
        String decision=text(response,"decision",10);
        if(!Set.of("confirm","modify","cancel").contains(decision))throw new IllegalArgumentException("Invalid confirmation decision");
        return new JSONObject().put("snapshot",snapshot).put("decision",decision).put("userProvided",true)
            .put("contentHash",contentHash(snapshot));
    }

    private static String text(JSONObject object,String key,int maximum) throws Exception {
        Object raw=object.get(key);
        if(!(raw instanceof String) || ((String)raw).isBlank() || ((String)raw).length()>maximum)
            throw new IllegalArgumentException("Invalid confirmation "+key);
        return (String)raw;
    }

    private static String contentHash(JSONObject snapshot) throws Exception {
        // Arrays fix key ordering and preserve visible field order, without delimiter ambiguity.
        JSONArray fields=new JSONArray(),source=snapshot.getJSONArray("fields");
        for(int i=0;i<source.length();i++) {
            JSONObject field=source.getJSONObject(i);
            fields.put(new JSONArray().put(field.getString("label")).put(field.getString("value")).put(field.getString("style")));
        }
        JSONArray canonical=new JSONArray().put("taku.confirm-action.v1").put(snapshot.getString("title"))
            .put(snapshot.getString("summary")).put(fields).put(snapshot.getString("confirmLabel"));
        byte[] digest=MessageDigest.getInstance("SHA-256").digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
        StringBuilder hex=new StringBuilder(64);
        for(byte b:digest)hex.append(Character.forDigit((b>>>4)&15,16)).append(Character.forDigit(b&15,16));
        return hex.toString();
    }
}
