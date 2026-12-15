package org.agentos.lab;
import org.json.*;
public final class MediaDeliveryToolTest {
    static int checks;
    static void check(boolean value) { checks++; if (!value) throw new AssertionError("media tool contract"); }
    public static void main(String[] args) throws Exception {
        JSONArray tools = PhoneNativeTools.definitions().getJSONObject(0).getJSONArray("tools"); JSONObject save = null; int count=0;
        for(int i=0;i<tools.length();i++) if(tools.getJSONObject(i).getString("name").equals("save_video")){save=tools.getJSONObject(i);count++;}
        check(count==1); JSONObject schema=save.getJSONObject("inputSchema"),props=schema.getJSONObject("properties");
        check(schema.getJSONArray("required").toString().equals("[\"url\",\"stableId\"]"));
        check(!schema.getBoolean("additionalProperties"));
        check(props.getJSONObject("maxBytes").getLong("maximum")==268435456L);
        check(props.getJSONObject("stableId").getInt("maxLength")==200);
        check(!props.has("packageName") && !props.has("screenId"));
        check(PhoneNativeTools.toolName(new JSONObject().put("tool","taku_phone__save_video")).equals("save_video"));
        System.out.println("MediaDeliveryToolTest: "+checks+" checks passed");
    }
}
