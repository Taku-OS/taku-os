package org.agentos.assistant;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.agentos.surfaces.SurfaceCodec;
import org.agentos.surfaces.SurfaceSpec;
import org.json.JSONArray;
import org.json.JSONObject;

/** Pure presentation of a pending phone question; rendering or dismissal never answers it. */
final class BackgroundQuestion {
    /** SurfaceSpec's block limit; a block's 2,000 characters hold 3 facts of the longest size. */
    private static final int SURFACE_BLOCKS=8,FACTS_PER_BLOCK=3;
    /** The longest surface id and largest revision SurfaceSpec accepts: the card fits whichever surface shows it. */
    private static final String WIDEST_ID="x".repeat(80);
    private static final long LARGEST_REVISION=9007199254740991L;
    /** SurfaceSpec's title limit, which ask_user's question also states. */
    private static final int TITLE_LIMIT=160;
    private final String method,title,summary;
    private final List<SurfaceSpec.Action> actions;
    private final List<SurfaceSpec.Block> blocks;

    static boolean supports(String method) {
        return Set.of("phone/askUser","phone/confirmAction","phone/action/requestApproval").contains(method);
    }

    static BackgroundQuestion fromPending(String method,JSONObject params,Locale locale) throws Exception {
        if(!supports(method))throw new IllegalArgumentException("Unsupported phone question");
        boolean chinese=locale!=null && locale.getLanguage().equals("zh");
        JSONObject args;
        if(method.equals("phone/action/requestApproval")) {
            JSONObject vault=params.optJSONObject("vaultApproval");
            if(vault!=null) {
                return new BackgroundQuestion(vault,chinese);
            }
            String reason=params.optString("reason");
            if(reason.isBlank())reason=chinese?"允许这次后台操作吗？":"Allow this background action?";
            args=new JSONObject().put("question",reason).put("options",new JSONArray()
                .put(chinese?"允许这一次":"Allow once").put(chinese?"不允许":"Don't allow"));
            JSONArray details=params.optJSONArray("approvalDetails");
            if(details!=null)args.put("details",details);
        } else args=params.getJSONObject("arguments");
        return new BackgroundQuestion(method,args,chinese);
    }

    private BackgroundQuestion(JSONObject vault,boolean chinese) {
        this.method="phone/action/requestApproval";
        String label=vault.optString("label","Vault item");
        String hint=vault.optString("maskedHint","");
        String dest=vault.optString("destination","");
        boolean canAlways=vault.optBoolean("canAlwaysAllow",false);
        boolean mismatch=vault.optBoolean("originMismatchWarning",false);
        JSONArray fieldsArr=vault.optJSONArray("fields");
        List<String> fields=new ArrayList<>();
        if(fieldsArr!=null)for(int i=0;i<fieldsArr.length();i++){String f=fieldsArr.optString(i,"");if(!f.isEmpty())fields.add(f);}
        String nextTitle=chinese?"批准 Taku Vault 盲填":"Approve Taku Vault Fill";
        this.summary=chinese?"明文将由系统直接注入，Agent 全程不可见":"Injected directly by Taku OS — never visible to the agent";
        List<SurfaceSpec.Block> nextBlocks=new ArrayList<>();
        nextBlocks.add(new SurfaceSpec.Block("field",chinese?"目标站点 / 应用":"Destination",dest));
        nextBlocks.add(new SurfaceSpec.Block("fact",chinese?"凭据":"Credential",hint.isEmpty()?label:(label+" · "+hint)));
        nextBlocks.add(new SurfaceSpec.Block("fact",chinese?"填充字段":"Fields",String.join(", ",fields)));
        if(mismatch) {
            nextBlocks.add(new SurfaceSpec.Block("notice",chinese?"域名不匹配警告":"Origin Mismatch Warning",
                chinese?"当前页面与该凭据绑定的站点不一致，请仔细核对目标地址。":"Destination does not match this item's saved site/app. Verify carefully before approving."));
        }
        List<SurfaceSpec.Action> nextActions=new ArrayList<>();
        nextActions.add(new SurfaceSpec.Action("answer-0",chinese?"批准并填充":"Verify & Fill",true));
        if(canAlways) {
            nextActions.add(new SurfaceSpec.Action("answer-2",chinese?"始终允许此站点":"Always allow site",false));
        }
        nextActions.add(new SurfaceSpec.Action("answer-1",chinese?"拒绝":"Deny",false));
        Published published=published(method,nextTitle,summary,nextActions,nextBlocks,chinese);
        this.title=published.title();
        this.actions=published.actions();
        this.blocks=published.blocks();
    }

    private BackgroundQuestion(String method,JSONObject args,boolean chinese) throws Exception {
        this.method=method;
        List<SurfaceSpec.Action> nextActions=new ArrayList<>();
        List<SurfaceSpec.Block> nextBlocks=new ArrayList<>();
        String nextTitle;
        if(method.equals("phone/confirmAction")) {
            nextTitle=text(args,"title",120);summary=text(args,"summary",300);
            String confirmLabel=text(args,"confirmLabel",40);
            JSONArray fields=args.getJSONArray("fields");
            // PhoneConfirmation.Origin.TAKU_SERVICE: as many facts as the surface's blocks can show in full.
            if(fields.length()<1 || fields.length()>SURFACE_BLOCKS*FACTS_PER_BLOCK)throw new IllegalArgumentException("Invalid confirmation field count");
            List<SurfaceSpec.Block> facts=new ArrayList<>();
            for(int i=0;i<fields.length();i++) {
                JSONObject field=fields.getJSONObject(i);
                String style=text(field,"style",10);
                if(!Set.of("field","fact","notice").contains(style))throw new IllegalArgumentException("Invalid confirmation field style");
                facts.add(new SurfaceSpec.Block(style,text(field,"label",80),text(field,"value",500)));
            }
            nextBlocks.addAll(onSurfaceBlocks(facts));
            nextActions.add(new SurfaceSpec.Action("answer-0",confirmLabel,true));
            nextActions.add(new SurfaceSpec.Action("answer-1",chinese?"修改信息":"Edit details",false));
            nextActions.add(new SurfaceSpec.Action("answer-2",chinese?"暂不操作":"Not now",false));
        } else {
            // ask_user states its question limit; an approval's reason comes from the broker and is fitted below.
            nextTitle=text(args,"question",method.equals("phone/askUser")?TITLE_LIMIT:Integer.MAX_VALUE);summary=chinese?"选择后继续在后台处理":"Choose an option to continue in the background";
            JSONArray options=args.getJSONArray("options");
            if(options.length()<1 || options.length()>3)throw new IllegalArgumentException("Invalid question options");
            for(int i=0;i<options.length();i++) {
                Object option=options.get(i);
                if(!(option instanceof String) || ((String)option).isBlank() || ((String)option).length()>80)
                    throw new IllegalArgumentException("Invalid question option");
                nextActions.add(new SurfaceSpec.Action("answer-"+i,(String)option,i==0));
            }
            JSONArray details=args.optJSONArray("details");
            if(method.equals("phone/action/requestApproval")&&details!=null) {
                if(details.length()>8)throw new IllegalArgumentException("Invalid approval details");
                for(int i=0;i<details.length();i++) {
                    String detail=details.getString(i);
                    nextBlocks.add(new SurfaceSpec.Block("text","",detail));
                }
            }
        }
        Published published=published(method,nextTitle,summary,nextActions,nextBlocks,chinese);
        title=published.title();actions=published.actions();blocks=published.blocks();
    }

    /**
     * A card of more facts than the surface has blocks keeps its first facts in blocks of their own
     * and shares the last blocks, up to 3 facts each as "label value" lines, so none is left out.
     */
    private static List<SurfaceSpec.Block> onSurfaceBlocks(List<SurfaceSpec.Block> facts) {
        if(facts.size()<=SURFACE_BLOCKS)return facts;
        int[] sizes=new int[SURFACE_BLOCKS];
        java.util.Arrays.fill(sizes,1);
        for(int i=SURFACE_BLOCKS-1,extra=facts.size()-SURFACE_BLOCKS;extra>0;i--) {
            int added=Math.min(FACTS_PER_BLOCK-1,extra);
            sizes[i]+=added;extra-=added;
        }
        List<SurfaceSpec.Block> blocks=new ArrayList<>();
        int next=0;
        for(int size:sizes) {
            if(size==1){blocks.add(facts.get(next++));continue;}
            List<String> lines=new ArrayList<>();
            for(int i=0;i<size;i++){SurfaceSpec.Block fact=facts.get(next++);lines.add(fact.label()+" "+fact.text());}
            blocks.add(new SurfaceSpec.Block("text","",String.join("\n",lines)));
        }
        return blocks;
    }

    SurfaceSpec surface(String id,long revision) {
        return bare(id,revision,title,summary,actions).withBlocks(blocks);
    }

    private static SurfaceSpec bare(String id,long revision,String title,String summary,List<SurfaceSpec.Action> actions) {
        return SurfaceSpec.choice(id,revision,title,summary,actions).withPlacement("bottom").withInitialState("expanded");
    }

    private record Published(String title,List<SurfaceSpec.Action> actions,List<SurfaceSpec.Block> blocks) {}

    /**
     * The card as every surface shows it: a title within SurfaceSpec's limit, and blocks within the
     * payload limit. A card cut anywhere does not show everything approving it would authorize, so it
     * offers no action that approves: the user approves on the full card in the app.
     */
    private static Published published(String method,String title,String summary,List<SurfaceSpec.Action> actions,
            List<SurfaceSpec.Block> blocks,boolean chinese) {
        String mark=chinese?"…（已截断）":"… (truncated)";
        String shownTitle=title.length()<=TITLE_LIMIT?title:prefix(title,TITLE_LIMIT-mark.length())+mark;
        List<SurfaceSpec.Block> fitted=fitted(bare(WIDEST_ID,LARGEST_REVISION,shownTitle,summary,actions),blocks,mark);
        boolean cut=!shownTitle.equals(title) || !fitted.equals(blocks);
        List<SurfaceSpec.Action> offered=!cut?actions:actions.stream()
            .filter(action->!APPROVALS.contains(decision(method,index(action.id())))).toList();
        return new Published(shownTitle,List.copyOf(offered),List.copyOf(fitted));
    }

    /** The first [length] characters, without splitting a surrogate pair. */
    private static String prefix(String text,int length) {
        if(Character.isHighSurrogate(text.charAt(length-1)))length--;
        return text.substring(0,length);
    }

    /** Decisions that let the agent carry out the action the card describes. */
    private static final Set<String> APPROVALS=Set.of("confirm","accept","accept_always");

    /** What an action decides; null for an ask_user option, which only answers a question. */
    private static String decision(String method,int index) {
        if(method.equals("phone/askUser"))return null;
        if(method.equals("phone/confirmAction"))return List.of("confirm","modify","cancel").get(index);
        return index==2?"accept_always":index==0?"accept":"decline";
    }

    private static int index(String actionId) { return actionId.charAt(7)-'0'; }

    /**
     * The blocks as published. A surface payload holds at most SurfaceCodec.MAX_CHARS once encoded,
     * and escaping can make a text six times longer, so blocks that do not fit are shortened evenly,
     * longest first, and end with the truncation mark. The app shows the whole card.
     */
    private static List<SurfaceSpec.Block> fitted(SurfaceSpec bare,List<SurfaceSpec.Block> blocks,String mark) {
        // Blocks need text: measure the rest of the payload with one character per block.
        List<SurfaceSpec.Block> placeholders=new ArrayList<>();
        for(SurfaceSpec.Block block:blocks)placeholders.add(new SurfaceSpec.Block(block.type(),block.label(),"x"));
        int budget=SurfaceCodec.MAX_CHARS-SurfaceCodec.encode(bare.withBlocks(placeholders)).length()+blocks.size();
        int[] sizes=new int[blocks.size()];
        int total=0;
        for(int i=0;i<sizes.length;i++){sizes[i]=encoded(blocks.get(i).text());total+=sizes[i];}
        if(total<=budget)return blocks;
        int cap=evenCap(sizes,budget);
        List<SurfaceSpec.Block> fitted=new ArrayList<>();
        for(int i=0;i<sizes.length;i++) {
            SurfaceSpec.Block block=blocks.get(i);
            fitted.add(sizes[i]<=cap?block:new SurfaceSpec.Block(block.type(),block.label(),shortened(block.text(),cap,mark)));
        }
        return fitted;
    }

    /** The largest per-block size whose capped sum stays within the budget. */
    private static int evenCap(int[] sizes,int budget) {
        int low=0,high=java.util.Arrays.stream(sizes).max().orElse(0);
        while(low<high) {
            int middle=(low+high+1)>>>1;
            long sum=0;
            for(int size:sizes)sum+=Math.min(size,middle);
            if(sum<=budget)low=middle;else high=middle-1;
        }
        return low;
    }

    /** The longest prefix that, with the mark, encodes within [limit] and is no longer than the text. */
    private static String shortened(String text,int limit,String mark) {
        int low=0,high=text.length()-1;
        while(low<high) {
            int middle=(low+high+1)>>>1;
            if(middle+mark.length()<=text.length() && encoded(text.substring(0,middle)+mark)<=limit)low=middle;else high=middle-1;
        }
        if(low>0 && Character.isHighSurrogate(text.charAt(low-1)))low--;
        return text.substring(0,low)+mark;
    }

    private static int encoded(String text) { return JSONObject.quote(text).length()-2; }

    JSONObject response(String actionId,long eventRevision,long shownRevision) throws Exception {
        if(eventRevision!=shownRevision || actionId==null || !actionId.matches("answer-[0-2]"))return null;
        if(actions.stream().noneMatch(action->action.id().equals(actionId)))return null;
        int index=index(actionId);
        String decision=decision(method,index);
        return decision==null?new JSONObject().put("optionIndex",index):new JSONObject().put("decision",decision);
    }

    private static String text(JSONObject object,String key,int maximum) throws Exception {
        Object raw=object.get(key);
        if(!(raw instanceof String) || ((String)raw).isBlank() || ((String)raw).length()>maximum)
            throw new IllegalArgumentException("Invalid question "+key);
        return (String)raw;
    }
}
