package org.agentos.lab;
import org.json.*;
public final class CalendarToolTest {
    public static void main(String[] args) throws Exception {
        int checks=0;JSONObject found=null;JSONArray definitions=PhoneNativeTools.definitions().getJSONObject(0).getJSONArray("tools");
        for(int i=0;i<definitions.length();i++)if(definitions.getJSONObject(i).optString("name").equals("calendar")) {
            if(found!=null)throw new AssertionError("duplicate calendar tool");found=definitions.getJSONObject(i);checks++;
        }
        if(found==null)throw new AssertionError("calendar tool missing");
        JSONObject schema=found.getJSONObject("inputSchema");
        if(schema.getJSONArray("required").length()!=1||!schema.getJSONArray("required").getString(0).equals("action")||schema.getBoolean("additionalProperties"))throw new AssertionError("calendar schema");checks++;
        if(schema.getJSONObject("properties").getJSONObject("action").getJSONArray("enum").length()!=10)throw new AssertionError("actions missing");checks++;
        for(String action:new String[]{"calendars","instances","get","conflicts","find_free_slots","oauth_status","create","update","delete","respond","RSVP","unknown"}) {
            boolean expected=java.util.Set.of("calendars","instances","get","conflicts","find_free_slots","oauth_status").contains(action);
            if(CalendarBridge.observation(new JSONObject().put("action",action))!=expected)throw new AssertionError(action);checks++;
        }
        if(CalendarBridge.observation(null)||CalendarBridge.observation(new JSONObject()))throw new AssertionError("missing action fail closed");checks++;
        JSONObject freeBusy = new JSONObject().put("action", "find_free_slots");
        for (Object emails : new Object[]{JSONObject.NULL, new JSONArray(), new JSONArray().put("person@example.org")}) {
            freeBusy.put("emails", emails);
            if (CalendarBridge.observation(freeBusy) || !CalendarBridge.requiresApproval(freeBusy))
                throw new AssertionError("emails must enter the approval gate");
            checks++;
        }
        System.out.println("CalendarToolTest: "+checks+" checks passed (production definitions and classification)");
    }
}
