package org.agentos.lab;

import java.nio.file.*;
import java.lang.reflect.Field;
import java.util.*;
import org.json.*;

public final class FoodDeliveryHostTest {
    static int checks;
    interface Work { void run() throws Exception; }
    static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    static void rejects(Work work, String code) throws Exception {
        try { work.run(); } catch (Exception expected) {
            check(expected.getMessage() != null && expected.getMessage().contains(code), "Expected " + code + ": " + expected); return;
        }
        throw new AssertionError("Accepted " + code);
    }

    private static JSONObject search(String platform, String action) throws Exception {
        return new JSONObject().put("platform",platform).put("action",action).put("query","bowl & rice #1");
    }

    public static void main(String[] ignored) throws Exception {
        JSONObject definition=FoodDeliveryBridge.definition();
        check(definition.getString("name").equals("food_delivery")&&!definition.getJSONObject("inputSchema").getBoolean("additionalProperties"),"tool schema");
        Field field=AgentSkills.class.getDeclaredField("BUILTINS");field.setAccessible(true);
        List<?> builtins=(List<?>)field.get(null);
        for(String skill:new String[]{"taku-doordash","taku-uber-eats"}) {
            check(builtins.contains(skill),"registered "+skill);
            String source = Files.readString(Path.of("system/assistant/assets/skills", skill, "SKILL.md"));
            JSONObject metadata = AgentSkills.metadata(source);
            check(metadata.getString("name").equals(skill), "packaged skill metadata");
            String cart = source.substring(source.indexOf("## Prepare and check a cart")).replaceAll("\\s+", " ");
            check(cart.contains("record a cart snapshot") && cart.contains("line's item name, selected options and quantity"),
                    skill + " records original cart lines");
            check(cart.contains("Before every add, decrement or delete, use `taku_phone.confirm_action` in every permission mode")
                    && cart.contains("`decision:\"confirm\"` and `userProvided:true`"), skill + " requires explicit confirmation");
            check(cart.contains("After confirmation, re-read the cart immediately before each change")
                    && cart.contains("original snapshot plus the changes already verified in this task")
                    && cart.contains("stop and report what changed"), skill + " stops on a stale cart");
            check(cart.contains("remove only the quantity added by this task")
                    && cart.contains("decrement it back to its original quantity"), skill + " restores a pre-existing line");
            check(cart.contains("Delete the entire line only if it was absent from the original snapshot")
                    && cart.contains("its current quantity consists entirely of this task's addition"), skill + " removes only its new line");
        }
        JSONArray tools=PhoneNativeTools.definitions().getJSONObject(0).getJSONArray("tools");
        boolean found=false;for(int i=0;i<tools.length();i++) if(tools.getJSONObject(i).optString("name").equals("food_delivery")) found=true;
        check(found,"native tool registration");
        JSONObject schema = definition.getJSONObject("inputSchema");
        check(schema.getJSONObject("properties").length() == 3, "search fields only");
        check(schema.getJSONObject("properties").getJSONObject("action").getJSONArray("enum").length() == 2, "two actions");
        for (String platform : List.of("doordash", "ubereats")) {
            boolean doorDash = platform.equals("doordash");
            String expectedPackage = doorDash ? "com.dd.doordash" : "com.ubercab.eats";
            String expectedUrl = doorDash ? "https://www.doordash.com/search/store/bowl%20%26%20rice%20%231/"
                    : "https://www.ubereats.com/search?q=bowl+%26+rice+%231";
            int[] launches = {0};
            PhoneFoodDelivery.DeviceOps stubOps = (call, plan, pkg) -> {
                launches[0]++;
                check(pkg.equals(expectedPackage), "pinned app");
                check(expectedUrl.equals(plan.getJSONObject("intent").getString("url")), "encoded foreground route");
                return plan.put("launched", true).put("displayId", 0).put("backgroundScreenUsed", false);
            };
            JSONObject call = new JSONObject().put("tool", "taku_phone.food_delivery")
                    .put("threadId", "food-host").put("turnId", "turn");
            for (String action : List.of("prepare_search","open_search")) {
                JSONObject args = search(platform, action);
                call.put("arguments", args);
                rejects(() -> PhoneFoodDelivery.execute(call, "readOnly", true, stubOps), "READ_ONLY");
                rejects(() -> PhoneFoodDelivery.execute(call, "ask", false, stubOps), "CONFIRMATION_REQUIRED");
                rejects(() -> PhoneFoodDelivery.execute(call, "unknown", true, stubOps), "PERMISSION_MODE");
                for (String mode : List.of("ask", "full")) {
                    JSONObject plan = PhoneFoodDelivery.execute(call, mode, "ask".equals(mode), stubOps);
                    check(plan.getJSONObject("intent").getString("packageName").equals(expectedPackage), "package pin");
                    check(plan.getJSONObject("intent").getString("url").equals(expectedUrl), "encoded route");
                    check(plan.getBoolean("launched") == action.equals("open_search"), "only open dispatches");
                    check(!plan.getBoolean("submitted") && !plan.getBoolean("autoExecute"), "no order");
                }
                for (String key : List.of("approved", "url", "packageName", "orderId", "storeUrl")) {
                    rejects(() -> FoodDeliveryTool.validate(search(platform,action).put(key,true)), "UNSUPPORTED_FIELD");
                }
                for (String invalid : List.of(" ", "a".repeat(201), "a\nb")) {
                    rejects(() -> FoodDeliveryTool.validate(search(platform,action).put("query",invalid)), "INVALID_QUERY");
                }
            }
            check(launches[0] == 2, "one foreground call per approved open");
            for (String action : List.of("prepare_checkout_boundary", "open_reorder", "open_store",
                    "register_proactive_triggers", "publish_island_progress", "cart")) {
                rejects(() -> FoodDeliveryTool.validate(search(platform, action)), "ACTION");
            }
            call.put("arguments", search(platform, "prepare_search"));
            NativeBridge.phonePermissions.put("food-host", "readOnly");
            rejects(() -> PhoneNativeTools.execute(call), "READ_ONLY");
            NativeBridge.phonePermissions.put("food-host", "ask");
            rejects(() -> PhoneNativeTools.execute(call), "CONFIRMATION_REQUIRED");
            PhoneNativeTools.Dispatch dispatch = PhoneNativeTools.bindForDispatch(call, true);
            call.getJSONObject("arguments").put("action", "unsupported");
            JSONObject reply = dispatch.run();
            check(reply.getBoolean("success"), "approval uses frozen arguments");
            JSONObject plan = new JSONObject(reply.getJSONArray("contentItems").getJSONObject(0).getString("text"));
            check(!plan.getBoolean("launched") && !plan.getBoolean("submitted"), "prepare has no side effects");
            check(plan.getJSONObject("intent").getString("url").equals(expectedUrl), "dispatch route");
        }
        rejects(() -> FoodDeliveryTool.validate(search("other", "prepare_search")), "PLATFORM");
        System.out.println("FoodDeliveryHostTest: " + checks + " checks passed");
    }
}
