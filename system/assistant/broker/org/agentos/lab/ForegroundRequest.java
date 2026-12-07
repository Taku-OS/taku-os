package org.agentos.lab;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Strict shared wire validation, independent of Android and tool-schema coercion. */
final class ForegroundRequest {
    static void validate(String operation,JSONObject args)throws Exception {
        Set<String> fields=new HashSet<>(Set.of("threadId","turnId"));
        switch(operation) {
            case "observe" -> { }
            case "start" -> {fields.addAll(Set.of("frameId","explicit"));text(args,"frameId",100);if(!Boolean.TRUE.equals(args.get("explicit")))throw new IOException("EXPLICIT_REQUEST_REQUIRED");}
            case "stop" -> fields.add("reason");
            case "audit" -> {fields.add("limit");if(args.has("limit"))integer(args,"limit",1,1000);}
            case "status" -> {
                fields.addAll(Set.of("recents","deniedPackages","revision"));
                if(args.has("recents")&&!(args.get("recents") instanceof Boolean))throw new IOException("INVALID_ARGUMENT");
                if(args.has("deniedPackages")){if(!(args.get("deniedPackages") instanceof JSONArray))throw new IOException("INVALID_ARGUMENT");text(args,"revision",64);}
            }
            case "act" -> {
                fields.addAll(Set.of("frameId","action","confirmationId"));text(args,"frameId",100);String action=text(args,"action",12);
                if(Set.of("tap","swipe","type").contains(action)) {
                    fields.addAll(Set.of("effect","confirmationDetails"));
                    if(!Set.of("navigate","edit","payment","send","delete").contains(text(args,"effect",10)))throw new IOException("INVALID_EFFECT");
                    if(args.has("confirmationDetails"))text(args,"confirmationDetails",500);
                }
                switch(action) {
                    case "tap", "swipe" -> {
                        fields.addAll(Set.of("x","y"));integer(args,"x",0,32768);integer(args,"y",0,32768);
                        if(action.equals("swipe")){fields.addAll(Set.of("toX","toY","durationMs"));integer(args,"toX",0,32768);integer(args,"toY",0,32768);integer(args,"durationMs",50,2000);}
                    }
                    case "type" -> {fields.addAll(Set.of("nodeId","text"));if(!text(args,"nodeId",200).matches("0(?:\\.[0-9]+)*"))throw new IOException("INVALID_NODE");if(!(args.get("text") instanceof String)||args.getString("text").length()>500)throw new IOException("INVALID_TEXT");}
                    case "open" -> {fields.add("packageName");if(!text(args,"packageName",200).matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"))throw new IOException("INVALID_PACKAGE");}
                    case "switch" -> {fields.add("taskId");integer(args,"taskId",0,Integer.MAX_VALUE);}
                    case "back", "home", "recents" -> { }
                    default -> throw new IOException("INVALID_ACTION");
                }
                if(args.has("confirmationId"))text(args,"confirmationId",100);
            }
            default -> throw new IOException("UNKNOWN_METHOD");
        }
        for(var keys=args.keys();keys.hasNext();)if(!fields.contains(keys.next()))throw new IOException("UNSUPPORTED_PARAMETER");
        if(args.has("threadId"))text(args,"threadId",200);
        if(args.has("turnId"))text(args,"turnId",200);
        if(args.has("threadId")!=args.has("turnId"))throw new IOException("TURN_REQUIRED");
    }
    private static String text(JSONObject args,String key,int limit)throws Exception {
        Object value=args.get(key);if(!(value instanceof String text)||text.isBlank()||text.length()>limit)throw new IOException("INVALID_ARGUMENT");return (String)value;
    }
    private static int integer(JSONObject args,String key,int min,int max)throws Exception {
        Object value=args.get(key);
        if(!(value instanceof Integer||value instanceof Long)||((Number)value).longValue()<min||((Number)value).longValue()>max)throw new IOException("INVALID_ARGUMENT");return ((Number)value).intValue();
    }
}
