package org.agentos.lab;

import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** Known consequential controls can escalate an action; caller intent can never downgrade them. */
final class ForegroundConsequences {
    private static final Set<String> CONSEQUENCES=Set.of("payment","send","delete");
    private static final Pattern LABEL=Pattern.compile(
            "(?iu)(?:^|[^a-z])(?:pay|payment|purchase|checkout|transfer|send|submit|delete|remove|trash|erase)(?:$|[^a-z])"
            +"|付款|支付|轉帳|转账|匯款|汇款|發送|发送|傳送|传送|刪除|删除|清空|立即購買|立即购买");
    static boolean required(JSONObject args,JSONArray tree)throws Exception {
        if(CONSEQUENCES.contains(args.optString("effect")))return true;
        if(!Set.of("tap","swipe").contains(args.getString("action")))return false;
        return LABEL.matcher(target(tree,args).replaceAll("([a-z])([A-Z])","$1 $2")).find();
    }
    static String target(JSONArray tree,JSONObject args)throws Exception {
        if(!args.has("x"))return "";
        int x=args.getInt("x"),y=args.getInt("y");
        JSONObject selected=null;
        for(int i=0;i<tree.length();i++) {
            JSONObject node=tree.getJSONObject(i);JSONArray b=node.getJSONArray("bounds");
            if(node.optBoolean("visible")&&node.optBoolean("enabled")&&node.optBoolean("clickable")
                    &&x>=b.getInt(0)&&x<b.getInt(2)&&y>=b.getInt(1)&&y<b.getInt(3))selected=node;
        }
        if(selected==null)return "";
        String id=selected.getString("id");StringBuilder label=new StringBuilder();
        for(int i=0;i<tree.length();i++) {
            JSONObject node=tree.getJSONObject(i);String child=node.getString("id");
            if((child.equals(id)||child.startsWith(id+"."))&&!node.optBoolean("sensitive")&&node.optBoolean("visible"))
                label.append(' ').append(node.optString("text")).append(' ').append(node.optString("description"))
                        .append(' ').append(node.optString("viewId"));
        }
        return label.toString().trim();
    }
}
