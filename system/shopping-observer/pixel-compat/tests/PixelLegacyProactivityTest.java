// SPDX-License-Identifier: Apache-2.0
package org.agentos.proactivity.api;

import org.json.JSONObject;

public final class PixelLegacyProactivityTest {
    private static final String RESTORED="0.5.1-legacy-island-restore";
    private static int checks;
    private static void check(boolean value,String reason){checks++;if(!value)throw new AssertionError(reason);}
    private static JSONObject accepted()throws Exception{
        return new JSONObject().put("ok",true).put("type","accepted").put("result",new JSONObject()
            .put("observerId","org.agentos.shopping.tiktok").put("sourcePackage","org.agentos.shopping")
            .put("actionId","try_on").put("actionLabel","Try on").put("targetPackage","org.taku.tryon").put("consentCode","live_frame_try_on_v2")
            .put("presentationToken","test_lease").put("presentationId","test_id").put("presentationExpiresAt",123456));
    }
    public static void main(String[] args)throws Exception{
        ObserverSpec spec=new ObserverSpec("org.agentos.shopping.tiktok","Name","org.agentos.shopping.garment_ready",500,60000,1,60000,"Title","Summary",new PromptSpec("Try on","Not now"));
        JSONObject wire=PixelLegacyProactivity.spec(spec,8,"",15);
        check(!wire.has("prompt") && wire.getString("hintPresentation").equals("island"),"phone wire uses only old host fields");
        JSONObject plain=PixelLegacyProactivity.spec(spec,8,"",4);
        check(!plain.has("prompt") && !plain.has("action") && !plain.has("hintPresentation")
            && plain.getString("title").equals("Title") && plain.getString("summary").equals("Summary"),
            "ordinary hint retains the disclosure without claiming a Try on action");
        check(PixelLegacyProactivity.usesPlainView(8,4) && !PixelLegacyProactivity.usesPlainView(8,15)
            && !PixelLegacyProactivity.usesPlainView(9,4),"fallback is restricted to the verified package versions");
        JSONObject modernWire=PixelLegacyProactivity.spec(spec,9,"",4);
        check(modernWire.similar(ProactivityWire.spec(spec)) && ProactivityWire.spec(modernWire).equals(spec),
            "modern host receives the unmodified explicit-choice declaration");
        check(PixelLegacyProactivity.spec(spec,10,RESTORED,15).similar(wire),
            "restored host receives the original island action declaration");
        check(PixelLegacyProactivity.spec(spec,10,"0.5.1",15).similar(modernWire)
            && PixelLegacyProactivity.spec(spec,11,RESTORED,15).similar(modernWire),
            "legacy island protocol is pinned to both restored version identifiers");
        JSONObject modernReceipt=new JSONObject().put("ok",true).put("type","accepted").put("result",new JSONObject()
            .put("observerId",spec.id()).put("promptType","choice").put("actionId","accept"));
        check(PixelLegacyProactivity.receipt(modernReceipt,9,"")==modernReceipt,
            "modern host keeps its explicit acceptance without a legacy lease");
        check(!PixelLegacyProactivity.receipt(modernReceipt,8,"").getJSONObject("result").has("promptType"),
            "legacy host cannot claim a modern acceptance marker");
        JSONObject action=wire.getJSONObject("action");
        check(action.length()==4 && action.getString("id").equals("try_on") && action.getString("label").equals("Try on")
            && action.getString("targetPackage").equals("org.taku.tryon") && action.getString("consentCode").equals("live_frame_try_on_v2"),"legacy fixed action declaration");
        JSONObject raw=accepted(),mapped=PixelLegacyProactivity.receipt(raw,8,""),result=mapped.getJSONObject("result");
        check(result.getString("promptType").equals("choice") && result.getString("actionId").equals("accept"),"authenticated old action maps to modern choice marker");
        check(raw.getJSONObject("result").getString("actionId").equals("try_on"),"raw receipt remains unchanged");
        check(result.getString("presentationToken").equals("test_lease") && result.getString("presentationId").equals("test_id")
            && result.getLong("presentationExpiresAt")==123456,"genuine opaque presentation fields survive translation");
        check(PixelLegacyProactivity.receipt(raw,10,RESTORED).similar(mapped),
            "restored acceptance preserves the original presentation lease");
        check(PixelLegacyProactivity.receipt(raw,10,"0.5.1")==raw
            && PixelLegacyProactivity.receipt(raw,11,RESTORED)==raw,
            "other versions cannot translate a legacy receipt into a choice");
        for(String field:new String[]{"observerId","sourcePackage","actionId","actionLabel","targetPackage","consentCode"}){
            JSONObject invalid=accepted();invalid.getJSONObject("result").put(field,"different").put("promptType","choice");
            check(!PixelLegacyProactivity.receipt(invalid,8,"").getJSONObject("result").has("promptType")
                && !PixelLegacyProactivity.receipt(invalid,10,RESTORED).getJSONObject("result").has("promptType"),
                "unverified legacy field cannot authorize: "+field);
        }
        JSONObject viewed=accepted();viewed.getJSONObject("result").put("actionId","accept").remove("consentCode");
        check(!PixelLegacyProactivity.receipt(viewed,8,"").getJSONObject("result").has("promptType"),"Viewed never becomes a choice");
        JSONObject coerced=accepted().put("ok","true");
        check(!PixelLegacyProactivity.receipt(coerced,8,"").getJSONObject("result").has("promptType"),"ok must be an actual boolean");
        JSONObject published=accepted().put("type","published");
        check(!PixelLegacyProactivity.receipt(published,8,"").getJSONObject("result").has("promptType"),"publication is not a user gesture");
        System.out.println(checks+" Pixel legacy prompt-adapter assertions passed (offline)");
    }
}
