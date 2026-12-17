package org.agentos.assistant;

import java.util.Locale;
import org.agentos.surfaces.SurfaceCodec;
import org.agentos.surfaces.SurfaceSpec;
import org.json.JSONArray;
import org.json.JSONObject;

public final class BackgroundQuestionTest {
    private static int checks;
    private static void check(boolean value,String message) { checks++;if(!value)throw new AssertionError(message); }
    private static JSONObject params() throws Exception {
        return new JSONObject().put("threadId","actual-thread").put("arguments",new JSONObject()
            .put("title","Review before booking").put("summary","Only these details will be submitted")
            .put("confirmLabel","Confirm reservation").put("fields",new JSONArray()
                .put(new JSONObject().put("label","Restaurant").put("value","Verified branch").put("style","field"))
                .put(new JSONObject().put("label","Time").put("value","2026-10-26 20:00").put("style","fact"))
                .put(new JSONObject().put("label","Allergy").put("value","Seafood allergy").put("style","notice"))));
    }
    private static void rejects(JSONObject params) throws Exception {
        try { BackgroundQuestion.fromPending("phone/confirmAction",params,Locale.ENGLISH); }
        catch(Exception expected){checks++;return;}throw new AssertionError("Invalid pending confirmation rendered");
    }
    public static void main(String[] unused) throws Exception {
        JSONObject pending=params();BackgroundQuestion question=BackgroundQuestion.fromPending("phone/confirmAction",pending,Locale.ENGLISH);
        SurfaceSpec surface=question.surface("ask-pending-key",7);
        check(surface.kind().equals("choice"),"Confirmation uses a choice surface");
        check(surface.placement().equals("bottom"),"Confirmation is pinned to bottom");
        check(surface.initialState().equals("expanded"),"Confirmation opens expanded");
        check(surface.tapActionId().isEmpty(),"Opening card must not answer");
        check(surface.title().equals("Review before booking") && surface.summary().equals("Only these details will be submitted"),"Actual title and summary");
        check(surface.blocks().size()==3 && surface.actions().size()==3,"All content and choices rendered");
        String[] types={"field","fact","notice"};
        for(int i=0;i<types.length;i++)check(surface.blocks().get(i).type().equals(types[i]),"Style preserved: "+types[i]);
        check(surface.blocks().get(2).text().equals("Seafood allergy"),"Actual notice value");
        check(surface.actions().get(0).label().equals("Confirm reservation") && surface.actions().get(0).primary(),"Provided confirmation button");
        check(surface.actions().get(1).label().equals("Edit details") && !surface.actions().get(1).primary(),"English edit button");
        check(surface.actions().get(2).label().equals("Not now") && !surface.actions().get(2).primary(),"English cancel button");
        for(int i=0;i<3;i++)check(question.response("answer-"+i,7,7).getString("decision").equals(new String[]{"confirm","modify","cancel"}[i]),"Decision mapping");
        for(String action:new String[]{"published","dismissed","expired","resume","","confirm","answer-3","answer--1"})check(question.response(action,7,7)==null,"No approval from "+action);
        check(question.response(null,7,7)==null,"No missing action");
        check(question.response("answer-0",6,7)==null,"Previous revision cannot approve");
        check(question.response("answer-0",8,7)==null,"Unshown revision cannot approve");
        pending.getJSONObject("arguments").put("title","Mutated title").getJSONArray("fields").getJSONObject(0).put("value","Mutated venue");
        check(question.surface("ask-pending-key",8).title().equals(surface.title()),"Presentation owns title snapshot");
        check(question.surface("ask-pending-key",8).blocks().get(0).text().equals("Verified branch"),"Presentation owns fields snapshot");
        SurfaceSpec chinese=BackgroundQuestion.fromPending("phone/confirmAction",params(),Locale.SIMPLIFIED_CHINESE).surface("cn",1);
        check(chinese.actions().get(1).label().equals("修改信息") && chinese.actions().get(2).label().equals("暂不操作"),"Chinese system actions");
        SurfaceSpec fallback=BackgroundQuestion.fromPending("phone/confirmAction",params(),Locale.FRENCH).surface("fr",1);
        check(fallback.actions().get(1).label().equals("Edit details"),"English default for other locales");

        JSONObject ask=new JSONObject().put("arguments",new JSONObject().put("question","Which time?").put("options",new JSONArray().put("19:00").put("20:00")));
        BackgroundQuestion choice=BackgroundQuestion.fromPending("phone/askUser",ask,Locale.ENGLISH);
        check(choice.surface("ask-user",1).placement().equals("bottom") && choice.surface("ask-user",1).initialState().equals("expanded"),"Questions remain expanded at bottom");
        check(choice.response("answer-1",1,1).getInt("optionIndex")==1,"ask_user remains index-based");
        check(choice.response("answer-2",1,1)==null,"Cannot answer an absent option");
        BackgroundQuestion approval=BackgroundQuestion.fromPending("phone/action/requestApproval",new JSONObject().put("reason","Allow local action?"),Locale.ENGLISH);
        check(approval.surface("ask-approval",1).placement().equals("bottom") && approval.surface("ask-approval",1).initialState().equals("expanded"),"Legacy approval remains expanded at bottom");
        check(approval.response("answer-0",1,1).getString("decision").equals("accept"),"Legacy accept remains compatible");
        check(approval.response("answer-1",1,1).getString("decision").equals("decline"),"Legacy decline remains compatible");
        check(!BackgroundQuestion.supports("unrecognized") && BackgroundQuestion.supports("phone/confirmAction"),"Pending method routing");
        for(Object bad:new Object[]{"",true,123,JSONObject.NULL}) {
            JSONObject invalid=params();invalid.getJSONObject("arguments").put("title",bad);rejects(invalid);
        }
        JSONObject invalid=params();invalid.getJSONObject("arguments").getJSONArray("fields").getJSONObject(0).put("style","html");rejects(invalid);
        invalid=params();invalid.getJSONObject("arguments").put("fields",new JSONArray());rejects(invalid);
        invalid=params();invalid.getJSONObject("arguments").put("confirmLabel","x".repeat(41));rejects(invalid);

        // More facts than the surface's 8 blocks share the last blocks, 3 at most, so none is left out.
        JSONArray nine=new JSONArray();
        for(int i=1;i<=9;i++)nine.put(new JSONObject().put("label","Field."+i).put("value","v"+i).put("style",i==1?"notice":"fact"));
        JSONObject nineFacts=params();nineFacts.getJSONObject("arguments").put("fields",nine);
        SurfaceSpec nineSurface=BackgroundQuestion.fromPending("phone/confirmAction",nineFacts,Locale.ENGLISH).surface("nine",1);
        check(nineSurface.blocks().size()==8,"Nine facts fit the surface's 8 blocks");
        check(nineSurface.blocks().get(0).type().equals("notice") && nineSurface.blocks().get(6).text().equals("v7"),"Leading facts keep their own blocks");
        check(nineSurface.blocks().get(7).type().equals("text") && nineSurface.blocks().get(7).text().equals("Field.8 v8\nField.9 v9"),"The last block holds the remaining facts");
        JSONArray longest=new JSONArray();
        for(int i=0;i<24;i++)longest.put(new JSONObject().put("label","L".repeat(80)).put("value","x".repeat(500)).put("style","fact"));
        JSONObject fullCard=params();fullCard.getJSONObject("arguments").put("fields",longest);
        SurfaceSpec fullSurface=BackgroundQuestion.fromPending("phone/confirmAction",fullCard,Locale.ENGLISH).surface("full",1);
        check(fullSurface.blocks().size()==8 && fullSurface.blocks().stream().allMatch(block->block.text().split("\n").length==3),"24 facts of the longest size show 3 to a block");
        longest.put(new JSONObject().put("label","Extra").put("value","y").put("style","fact"));rejects(fullCard);

        // Escaping can make a text six times longer: the worst card still publishes, its long texts marked as cut.
        JSONArray escaped=new JSONArray();
        for(int i=0;i<24;i++)escaped.put(new JSONObject().put("label","\"".repeat(80)).put("value","\u2028\"\\\u0001".repeat(125)).put("style","fact"));
        JSONObject worstCard=params();worstCard.getJSONObject("arguments").put("title","\"".repeat(120)).put("summary","\\".repeat(300)).put("fields",escaped);
        for(Locale locale:new Locale[]{Locale.ENGLISH,Locale.SIMPLIFIED_CHINESE}) {
            BackgroundQuestion cut=BackgroundQuestion.fromPending("phone/confirmAction",worstCard,locale);
            SurfaceSpec worst=cut.surface("worst",1);
            check(SurfaceCodec.encode(worst).length()<=SurfaceCodec.MAX_CHARS,"The worst card fits the surface payload");
            String mark=locale.getLanguage().equals("zh")?"…（已截断）":"… (truncated)";
            check(worst.blocks().size()==8 && worst.blocks().stream().allMatch(block->block.text().endsWith(mark)),"Cut texts say they were cut");
            // A cut card hides part of what confirming authorizes: it is confirmed only on the full card in the app.
            check(worst.actions().stream().map(SurfaceSpec.Action::id).toList().equals(java.util.List.of("answer-1","answer-2")),"A cut card offers no Confirm");
            check(cut.response("answer-0",1,1)==null,"A cut card cannot be confirmed");
            check(cut.response("answer-1",1,1).getString("decision").equals("modify")
                    && cut.response("answer-2",1,1).getString("decision").equals("cancel"),"A cut card can still be edited or put off");
            SurfaceSpec widest=cut.surface("w".repeat(80),9007199254740991L);
            check(SurfaceCodec.encode(widest).length()<=SurfaceCodec.MAX_CHARS && widest.actions().equals(worst.actions())
                    && widest.blocks().equals(worst.blocks()),"Every surface id and revision shows the same card");
        }
        JSONObject escapedApproval=new JSONObject().put("reason","Allow?").put("approvalDetails",new JSONArray());
        for(int i=0;i<8;i++)escapedApproval.getJSONArray("approvalDetails").put("\"".repeat(2000));
        SurfaceSpec approvalSurface=BackgroundQuestion.fromPending("phone/action/requestApproval",escapedApproval,Locale.ENGLISH).surface("approval",1);
        check(SurfaceCodec.encode(approvalSurface).length()<=SurfaceCodec.MAX_CHARS,"Escaped approval details fit the surface payload");
        BackgroundQuestion cutApproval=BackgroundQuestion.fromPending("phone/action/requestApproval",escapedApproval,Locale.ENGLISH);
        check(approvalSurface.blocks().get(0).text().endsWith("… (truncated)")
                && approvalSurface.actions().stream().map(SurfaceSpec.Action::id).toList().equals(java.util.List.of("answer-1"))
                && cutApproval.response("answer-0",1,1)==null
                && cutApproval.response("answer-1",1,1).getString("decision").equals("decline"),"A cut approval can only be declined");
        // A reason longer than a title is cut, and a cut title withholds approval like cut details.
        String shortcut="Allow running Shortcut daily-note (revision 3)? It can act in the held app on this exact screen allocation, contact websites, show notifications or read the clipboard.";
        BackgroundQuestion cutTitle=BackgroundQuestion.fromPending("phone/action/requestApproval",new JSONObject().put("reason",shortcut),Locale.ENGLISH);
        SurfaceSpec cutTitleSurface=cutTitle.surface("shortcut",1);
        check(shortcut.length()>160 && cutTitleSurface.title().length()==160 && cutTitleSurface.title().endsWith("… (truncated)")
                && cutTitleSurface.actions().stream().map(SurfaceSpec.Action::id).toList().equals(java.util.List.of("answer-1"))
                && cutTitle.response("answer-0",1,1)==null,"A cut approval title can only be declined");
        check(BackgroundQuestion.fromPending("phone/action/requestApproval",new JSONObject().put("reason","Allow?"),Locale.ENGLISH)
                .surface("short",1).actions().size()==2,"An approval shown whole can be allowed");
        // A vault fill injects a credential: cut, it can neither be approved nor always allowed.
        JSONObject longVault=new JSONObject().put("label","\u0001".repeat(1990)).put("destination","\u0001".repeat(2000))
            .put("canAlwaysAllow",true).put("fields",new JSONArray().put("\u0001".repeat(1990)));
        BackgroundQuestion cutVault=BackgroundQuestion.fromPending("phone/action/requestApproval",
            new JSONObject().put("vaultApproval",longVault),Locale.ENGLISH);
        SurfaceSpec vaultSurface=cutVault.surface("vault",1);
        check(SurfaceCodec.encode(vaultSurface).length()<=SurfaceCodec.MAX_CHARS
                && vaultSurface.actions().stream().map(SurfaceSpec.Action::id).toList().equals(java.util.List.of("answer-1"))
                && cutVault.response("answer-0",1,1)==null && cutVault.response("answer-2",1,1)==null,"A cut vault fill can only be denied");
        JSONObject shortVault=new JSONObject().put("label","Card").put("destination","shop.example").put("canAlwaysAllow",true)
            .put("fields",new JSONArray().put("number"));
        check(BackgroundQuestion.fromPending("phone/action/requestApproval",new JSONObject().put("vaultApproval",shortVault),Locale.ENGLISH)
                .surface("vault",1).actions().size()==3,"An uncut vault fill keeps its options");
        check(SurfaceCodec.encode(fullSurface).length()<=SurfaceCodec.MAX_CHARS
                && fullSurface.blocks().stream().noneMatch(block->block.text().contains("(truncated)")),"A plain 24-fact card is not cut");
        check(fullSurface.actions().get(0).id().equals("answer-0"),"An uncut card keeps Confirm");

        check(BackgroundTaskResult.message("failed","Execution timed out","I am about to book").equals("Execution timed out"),"Failure beats stale progress");
        check(BackgroundTaskResult.message("cancelled","Stopped by you","Booking in progress").equals("Stopped by you"),"Cancellation beats stale progress");
        check(BackgroundTaskResult.message("completed","Task completed","Request awaiting merchant confirmation").equals("Request awaiting merchant confirmation"),"Actual completed result preserved");
        check(BackgroundTaskResult.message("failed","","Explicit tool error").equals("Explicit tool error"),"Fallback when state has no explanation");
        check(BackgroundTaskResult.message("completed","Task completed",null).equals("Task completed"),"No final text fallback");
        System.out.println("BackgroundQuestionTest: "+checks+" checks passed");
    }
}
