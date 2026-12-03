package org.agentos.proactivity.api;

import org.json.JSONObject;
import java.util.Set;

/** Public JSON wire format; implementations need not use the optional Android client. */
public final class ProactivityWire {
    public static final int VERSION=1, REQUEST=1, RESPONSE=100, MAX_BYTES=16384;
    public static final String PACKAGE="org.agentos.proactivity";
    public static final String SERVICE=PACKAGE+".ProactivityService";
    private ProactivityWire() {}
    public static long integer(JSONObject object,String key) throws Exception {
        Object value=object.get(key);
        if(!(value instanceof Number n) || !Double.isFinite(n.doubleValue()) || n.doubleValue()!=n.longValue())
            throw new IllegalArgumentException("Expected integer: "+key);
        return ((Number)value).longValue();
    }
    public static JSONObject parse(String payload) throws Exception {
        if(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>MAX_BYTES)throw new IllegalArgumentException("Request too large");
        int depth=0;boolean quoted=false,escaped=false;
        for(char c:payload.toCharArray()) {
            if(quoted){if(escaped)escaped=false;else if(c=='\\')escaped=true;else if(c=='\"')quoted=false;}
            else if(c=='\"')quoted=true;
            else if(c=='{' || c=='['){if(++depth>16)throw new IllegalArgumentException("Request nested too deeply");}
            else if(c=='}' || c==']')depth--;
        }
        return new JSONObject(payload);
    }
    public static JSONObject spec(ObserverSpec s) throws Exception {
        JSONObject value=new JSONObject().put("id",s.id()).put("name",s.name()).put("eventType",s.eventType())
            .put("quietMs",s.quietMs()).put("cooldownMs",s.cooldownMs()).put("maxRecords",s.maxRecords())
            .put("lookbackMs",s.lookbackMs()).put("title",s.title()).put("summary",s.summary());
        if(s.action()!=null)value.put("action",new JSONObject().put("id",s.action().id()).put("label",s.action().label())
            .put("targetPackage",s.action().targetPackage()).put("consentCode",s.action().consentCode()));
        // Omit the default so existing registrations keep their original fingerprint.
        if(!"task".equals(s.hintPresentation()))value.put("hintPresentation",s.hintPresentation());
        return value;
    }
    public static JSONObject presentation(String token,ActionPresentation card) throws Exception {
        presentationToken(token);
        org.json.JSONArray actions=new org.json.JSONArray();
        for(ActionPresentation.Action action:card.actions())actions.put(new JSONObject().put("id",action.id()).put("label",action.label()).put("primary",action.primary()));
        JSONObject value=new JSONObject().put("presentationToken",token).put("revision",card.revision())
            .put("title",card.title()).put("summary",card.summary()).put("actions",actions);
        // Keep the original five-field request shape for existing confirmation clients.
        if(!ActionPresentation.NEEDS_ACTION.equals(card.status()))value.put("status",card.status());
        return value;
    }
    public static ActionPresentation presentation(JSONObject value) throws Exception {
        keys(value,Set.of("presentationToken","revision","title","summary","actions","status"));
        if(value.length()!=5 && value.length()!=6 || value.length()==6 && !value.has("status"))
            throw new IllegalArgumentException("Unknown or missing presentation fields");
        presentationToken(string(value,"presentationToken"));
        org.json.JSONArray raw=value.getJSONArray("actions");
        if(raw.length()<1||raw.length()>3)throw new IllegalArgumentException("Presentation requires 1–3 actions");
        java.util.ArrayList<ActionPresentation.Action> actions=new java.util.ArrayList<>();
        for(int i=0;i<raw.length();i++) {
            JSONObject action=raw.getJSONObject(i);keys(action,Set.of("id","label","primary"));
            if(action.length()!=3||!(action.get("primary") instanceof Boolean))throw new IllegalArgumentException("Invalid presentation action fields");
            actions.add(new ActionPresentation.Action(string(action,"id"),string(action,"label"),action.getBoolean("primary")));
        }
        return new ActionPresentation(integer(value,"revision"),string(value,"title"),string(value,"summary"),actions,
            value.has("status")?string(value,"status"):ActionPresentation.NEEDS_ACTION);
    }
    public static void presentationToken(String token) {
        if(token==null||!token.matches("[A-Za-z0-9_-]{43}"))throw new IllegalArgumentException("Invalid presentation lease");
    }
    public static ObserverSpec spec(JSONObject p) throws Exception {
        keys(p,Set.of("id","name","eventType","quietMs","cooldownMs","maxRecords","lookbackMs","title","summary","action","hintPresentation"));
        if(p.length()!=9+(p.has("action")?1:0)+(p.has("hintPresentation")?1:0))
            throw new IllegalArgumentException("Unknown or missing rule fields");
        ObserverSpec.ActionSpec action=null;
        if(p.has("action")) {
            JSONObject a=p.getJSONObject("action");keys(a,Set.of("id","label","targetPackage","consentCode"));
            if(a.length()!=4)throw new IllegalArgumentException("Unknown or missing action fields");
            action=new ObserverSpec.ActionSpec(string(a,"id"),string(a,"label"),string(a,"targetPackage"),string(a,"consentCode"));
        }
        return new ObserverSpec(p.getString("id"),p.getString("name"),p.getString("eventType"),
            integer(p,"quietMs"),integer(p,"cooldownMs"),Math.toIntExact(integer(p,"maxRecords")),integer(p,"lookbackMs"),
            p.getString("title"),p.getString("summary"),action,p.has("hintPresentation")?string(p,"hintPresentation"):"task");
    }
    private static String string(JSONObject object,String key) throws Exception {
        Object value=object.get(key);
        if(!(value instanceof String))throw new IllegalArgumentException("Expected string: "+key);
        return (String)value;
    }
    private static void keys(JSONObject value,Set<String> allowed) {
        value.keys().forEachRemaining(key->{if(!allowed.contains(key))throw new IllegalArgumentException("Unknown rule field");});
    }
}
