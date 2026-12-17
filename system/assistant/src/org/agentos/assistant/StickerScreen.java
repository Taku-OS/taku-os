package org.agentos.assistant;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.util.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.agentos.assistant.StickerMatch.*;

/** Read-only access to this turn's single Agent-owned WhatsApp display. Never reads the foreground. */
final class StickerScreen {
    private static final String OPEN="content://org.agentos.assistant.open-access";
    private static final String PACKAGE="com.whatsapp";
    private static final String ID=PACKAGE+":id/";
    private final JSONObject lease;
    private final int display, window;
    private final long revision;

    StickerScreen() throws Exception {
        String owner=System.getenv("CODEX_THREAD_ID");
        require(owner!=null && owner.matches("[0-9a-f-]{36}"),"THREAD_REQUIRED");
        JSONArray screens=call("list",new JSONObject().put("threadId",owner)).getJSONArray("screens");
        JSONObject selected=null;
        for(int i=0;i<screens.length();i++){
            JSONObject row=screens.getJSONObject(i);
            if(!PACKAGE.equals(row.optString("packageName")) || !"agent".equals(row.optString("controlOwner"))
                    || !owner.equals(row.optString("threadId")) || row.optBoolean("stopping")) continue;
            require(selected==null,"AMBIGUOUS_SCREEN");
            selected=row;
        }
        require(selected!=null && selected.optInt("userId",0)==0,"NO_HELD_WHATSAPP");
        lease=new JSONObject();
        for(String k:new String[]{"threadId","screenKey","generation","allocationId"}) lease.put(k,selected.getString(k));
        require(lease.getString("screenKey").matches("task-[0-9a-f]{20}"),"BAD_SCREEN_KEY");
        JSONObject observation=call("inspectUi",lease);
        display=observation.getJSONObject("screen").getInt("displayId");
        window=observation.getJSONObject("window").getInt("id");
        revision=observation.getJSONObject("screen").getLong("controlRevision");
        require(display>0 && window>=0,"INVALID_WORKSPACE");
        check(observation);
    }

    private static JSONObject call(String method,JSONObject args) throws Exception {
        byte[] response=StickerRecents.command(6_000_000,"call","--user","0","--uri",OPEN,
                "--method","workspaces/"+method,"--arg",args.toString());
        String result=new String(response,UTF_8);
        int at=result.indexOf("result=");
        require(at>=0,"WORKSPACE_UNAVAILABLE");
        JSONObject envelope=(JSONObject)new JSONTokener(result.substring(at+7)).nextValue();
        if(envelope.optBoolean("ok") && envelope.has("resultUri")) {
            // Large frames exceed the provider's inline 256 KiB limit. Follow only its own
            // one-use response URI, never a caller-supplied or accessibility-derived URI.
            String uri=envelope.getString("resultUri");
            require(validResultUri(uri),"INVALID_WORKSPACE_RESULT");
            byte[] body=StickerRecents.command(6_000_000,"read","--user","0","--uri",uri);
            envelope=new JSONObject(new String(body,UTF_8));
        }
        return result(envelope);
    }

    static JSONObject result(JSONObject envelope) throws Exception {
        if(!envelope.optBoolean("ok")) {
            String code=envelope.optString("code");
            throw new IllegalArgumentException(code.matches("[A-Z_]{2,64}")?code:"WORKSPACE_DENIED");
        }
        return envelope.getJSONObject("result");
    }

    static boolean validResultUri(String uri) {
        return uri!=null && uri.startsWith(OPEN+"/result/")
                && uri.substring((OPEN+"/result/").length()).matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    }

    private void check(JSONObject ui)throws Exception {
        JSONObject screen=ui.getJSONObject("screen"),top=ui.getJSONObject("window");
        for(String k:new String[]{"threadId","screenKey","generation","allocationId"})
            require(lease.getString(k).equals(screen.getString(k)),"SCREEN_CHANGED");
        require(display==screen.getInt("displayId") && revision==screen.getLong("controlRevision")
                && PACKAGE.equals(top.getString("packageName")) && top.getInt("id")==window,"SCREEN_CHANGED");
    }

    JSONObject inspect() throws Exception {
        JSONObject ui=call("inspectUi",lease);
        check(ui);
        return ui;
    }

    /** Keep only the cell bounds. WhatsApp labels are untrusted and never identify a sticker. */
    static List<Box> structure(JSONObject ui,Pixels frame) throws Exception {
        if(ui.optBoolean("truncated")) {
            // The 24 KiB budget often ends before the picker. Never use a partial set of nodes.
            require(frame.w==720 && frame.h==1280,"UNKNOWN_PANEL_SCALE");
            return new StickerGrid(frame,1.5).cells(); // VirtualDisplayHost, 240 dpi
        }
        JSONArray nodes=ui.getJSONArray("nodes");
        Box maker=null,tab=null;
        boolean selected=false,stickers=false;
        List<Box> cells=new ArrayList<>();
        for(int i=0;i<nodes.length();i++) {
            JSONObject node=nodes.getJSONObject(i);
            String key=node.optString("resourceId");
            boolean active=node.getJSONObject("state").optBoolean("selected");
            if(key.equals(ID+"stickers")) stickers=active;
            if(key.equals(ID+"sticker_maker_button")) maker=box(node);
            if(key.equals(ID+"sticker_pack_preview_layout") &&
                    Set.of("Recent stickers","最近使用的贴纸","最近使用的貼圖","Stickers recientes",
                            "Figurinhas recentes","Autocollants récents","最近使ったスタンプ").contains(node.optString("contentDescription"))) {
                tab=box(node);
                selected=active;
            }
            if(key.equals(ID+"stickerContainer")) cells.add(box(node));
        }
        if(tab==null && frame.w==720 && frame.h==1280)
            return new StickerGrid(frame,1.5).cells();
        if(tab!=null && !selected) {
            for(int i=0;i<nodes.length();i++) {
                JSONObject node=nodes.getJSONObject(i);
                if((ID+"icon").equals(node.optString("resourceId")) && node.getJSONObject("state").optBoolean("selected")) {
                    Box icon=box(node);
                    if(icon.l>=tab.l && icon.r<=tab.r && icon.t>=tab.t && icon.b<=tab.b) selected=true;
                }
            }
        }
        require(stickers && selected && tab!=null,"OPEN_RECENT_STICKERS");
        require(maker!=null && maker.inside(frame),"RECENTS_TOP_REQUIRED");
        require(!cells.isEmpty() && cells.size()<=32,"NO_RECENT_STICKERS");
        boolean rtl=maker.cx()>frame.w/2.0;
        cells.sort(Comparator.comparingInt((Box b)->b.t).thenComparingInt(b->rtl?-b.l:b.l));
        for(int i=0;i<Math.min(cells.size(),8);i++){
            Box b=cells.get(i);
            require(b.inside(frame) && b.b<=tab.t+2 && b.b>maker.cy(),"CLIPPED_STICKER");
            for(int j=0;j<i;j++){
                Box o=cells.get(j);
                require(b.l>=o.r || b.r<=o.l || b.t>=o.b || b.b<=o.t,"OVERLAPPING_CELLS");
            }
        }
        return cells;
    }

    private static Box box(JSONObject node)throws Exception {
        JSONObject b=node.getJSONObject("bounds");
        return new Box(b.getInt("left"),b.getInt("top"),b.getInt("right"),b.getInt("bottom"));
    }

    static Pixels decode(byte[] bytes,boolean png) {
        BitmapFactory.Options options=new BitmapFactory.Options();
        options.inJustDecodeBounds=true;
        BitmapFactory.decodeByteArray(bytes,0,bytes.length,options);
        int w=options.outWidth,h=options.outHeight;
        require(png ? (w==512 && h==512 && "image/png".equals(options.outMimeType))
                : (w>=320 && h>=480 && w<=4096 && h<=4096 && (long)w*h<=6_000_000
                   && "image/jpeg".equals(options.outMimeType)),"INVALID_IMAGE");
        options.inJustDecodeBounds=false;
        options.inPreferredConfig=Bitmap.Config.ARGB_8888;
        Bitmap image=BitmapFactory.decodeByteArray(bytes,0,bytes.length,options);
        require(image!=null && w==image.getWidth() && h==image.getHeight(),"INVALID_IMAGE");
        try {
            int[] pixels=new int[w*h];
            image.getPixels(pixels,0,w,0,0,w,h);
            return new Pixels(w,h,pixels);
        } finally {image.recycle();}
    }

    // Only the trusted workspace provider may supply pixels, including on backported builds.
    // A missing/denied action must stop selection before any candidate media is opened.
    Pixels frame() throws Exception {
        JSONObject frame=call("frame",lease);
        require(frame.getInt("displayId")==display,"SCREEN_CHANGED");
        byte[] raw=Base64.getDecoder().decode(frame.getString("frameBase64"));
        try {
            require(raw.length>0 && raw.length<=4_000_000,"WORKSPACE_FRAME_UNAVAILABLE");
            Pixels pixels=decode(raw,false);
            require(frame.optInt("width",pixels.w)==pixels.w && frame.optInt("height",pixels.h)==pixels.h,
                    "SCREEN_CHANGED");
            return pixels;
        } finally {Arrays.fill(raw,(byte)0);}
    }
}
