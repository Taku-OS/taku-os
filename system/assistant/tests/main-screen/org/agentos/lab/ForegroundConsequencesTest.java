package org.agentos.lab;

import org.json.JSONArray;
import org.json.JSONObject;

public final class ForegroundConsequencesTest {
    private static int checks;
    private static JSONObject action(String name,String effect)throws Exception {
        return new JSONObject().put("action",name).put("effect",effect).put("x",10).put("y",10);
    }
    private static JSONObject node(String label)throws Exception {
        return new JSONObject().put("id","0.1").put("text",label).put("visible",true).put("enabled",true)
                .put("clickable",true).put("bounds",new JSONArray().put(0).put(0).put(50).put(50));
    }
    private static void check(boolean value){if(!value)throw new AssertionError("check "+checks);checks++;}
    public static void main(String[] args)throws Exception {
        for(String effect:new String[]{"payment","send","delete"})
            check(ForegroundConsequences.required(action("tap",effect),new JSONArray()));
        for(String label:new String[]{"Pay $20","Send","Delete item","確認付款","發送","删除","com.example:id/sendButton"})
            check(ForegroundConsequences.required(action("tap","navigate"),new JSONArray().put(node(label))));
        check(ForegroundConsequences.required(action("swipe","delete"),new JSONArray().put(node("Message"))));
        for(String label:new String[]{"Open conversation","Display settings","Sunday","首頁","Message history"})
            check(!ForegroundConsequences.required(action("tap","navigate"),new JSONArray().put(node(label))));
        check(!ForegroundConsequences.required(action("type","edit"),new JSONArray().put(node("Send"))));
        check(!ForegroundConsequences.required(action("swipe","navigate"),new JSONArray().put(node("Article"))));
        check(!ForegroundConsequences.required(action("tap","navigate"),new JSONArray().put(node("Pay").put("visible",false))));
        check(!ForegroundConsequences.required(action("tap","navigate"),new JSONArray().put(node("Delete").put("bounds",new JSONArray().put(100).put(100).put(150).put(150)))));
        JSONObject parent=node("");JSONObject child=node("Send").put("id","0.1.0").put("clickable",false);
        check(ForegroundConsequences.required(action("tap","navigate"),new JSONArray().put(parent).put(child)));
        check(ForegroundConsequences.target(new JSONArray().put(node("secret").put("sensitive",true)),action("tap","navigate")).isEmpty());
        System.out.println("Foreground ordinary/consequential action checks: "+checks);
    }
}
