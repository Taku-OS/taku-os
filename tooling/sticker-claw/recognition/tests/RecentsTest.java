package org.agentos.assistant;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.*;
import org.json.*;
import static org.agentos.assistant.StickerMatch.*;

public final class RecentsTest {
    private static int assertions;
    private static void ok(boolean c){ if(!c) throw new AssertionError("case "+assertions); assertions++; }
    interface Action {void run() throws Exception;}
    private static void refused(String code,Action op)throws Exception {
        try {op.run();throw new AssertionError("Expected "+code);}
        catch(IllegalArgumentException e){if(!e.getMessage().startsWith(code))throw e; assertions++;}
    }
    private static Pixels pixels(BufferedImage image) {
        int w=image.getWidth(),h=image.getHeight();
        return new Pixels(w,h,image.getRGB(0,0,w,h,null,0,w));
    }

    private static BufferedImage art(int n) {
        BufferedImage image=new BufferedImage(108,108,BufferedImage.TYPE_INT_ARGB);
        Graphics2D g=image.createGraphics();
        g.setColor(Color.getHSBColor(n/8f,.83f,.95f));
        g.fillOval(6,6,96,96);
        g.setColor(Color.WHITE);
        g.fillRect(15,40+3*n,78,13);
        g.setColor(Color.BLACK);
        g.fillRect(22,22,8,8);
        g.fillRect(78,22,8,8);
        g.dispose();
        return image;
    }
    private static Pixels page(int count,int columns,boolean clock,boolean maker,boolean rtl) {
        BufferedImage image=new BufferedImage(720,1280,BufferedImage.TYPE_INT_RGB);
        Graphics2D g=image.createGraphics();
        int clockX=rtl ? 689:30,clockY=1208;
        if(clock) {
            g.setColor(Color.WHITE);
            g.fillOval(clockX-15,clockY-15,30,30);
            g.setColor(Color.BLACK);
            g.fillRect(clockX-1,clockY-7,3,9);
            for(int i=0;i<=6;i++)g.fillRect(clockX+i-1,clockY+i-1,3,3);
        }
        int marker=rtl ? 720-360/columns : 360/columns, first=861;
        if(maker) {
            g.setColor(new Color(30,210,78));
            g.fillRoundRect(marker-14,first-14,28,28,10,10);
            g.setColor(Color.BLACK);
            g.fillRect(marker-6,first-1,13,3);
            g.fillRect(marker-1,first-6,3,13);
        }
        for(int i=1;i<=count;i++) {
            int col=rtl ? columns-1-i%columns : i%columns;
            int cx=(int)Math.round((col+.5)*720/columns),cy=first+14+120*(i/columns);
            g.drawImage(art((9-i)%8),cx-54,cy-54,null);
        }
        g.dispose();
        return pixels(image);
    }
    private static JSONObject node(String id,int x,int y,int w,int h,boolean active)throws Exception{
        return new JSONObject().put("resourceId","com.whatsapp:id/"+id)
                .put("state",new JSONObject().put("selected",active))
                .put("bounds",new JSONObject().put("left",x).put("right",x+w).put("top",y).put("bottom",y+h));
    }

    public static void main(String[] args)throws Exception{
        for(String code:List.of("UNKNOWN_WORKSPACE_ACTION","PERMISSION_DENIED","SCREEN_CHANGED","UI_INSPECT_PROTECTED"))
            refused(code,()->StickerScreen.result(new JSONObject().put("ok",false).put("code",code)));
        ok(StickerScreen.result(new JSONObject().put("ok",true).put("result",
                new JSONObject().put("displayId",7))).getInt("displayId")==7);
        String token=java.util.UUID.randomUUID().toString();
        String prefix="content://org.agentos.assistant.open-access/result/";
        ok(StickerScreen.validResultUri(prefix+token));
        ok(!StickerScreen.validResultUri(prefix+token+"?other=1"));
        ok(!StickerScreen.validResultUri(prefix+"../"+token));
        ok(!StickerScreen.validResultUri("content://other/result/"+token));
        String row="Row: 0 handle="+token+", modified_ms=1761234567890, source_bytes=112, source_sha256="+"a".repeat(64)+", extension=webp";
        String old=row.replace("Row: 0","Row: 1").replace("1761234567890","1750000000000").replace("a".repeat(64),"b".repeat(64));
        List<String> calls=new ArrayList<>();
        ok(StickerRecents.files(filter->{calls.add(filter);return row+"\n"+old;}).size()==2);
        ok(calls.equals(List.of("recent=32")));
        calls.clear();
        ok(StickerRecents.files(filter->{
            calls.add(filter);
            if(filter.equals("recent=32"))throw new IllegalArgumentException("RECENT_API_UNAVAILABLE");
            return row;
        }).size()==1);
        ok(calls.equals(List.of("recent=32","latest=32")));
        calls.clear();
        refused("USER_FOLDER_GRANT_REQUIRED",()->StickerRecents.files(filter->{
            calls.add(filter); throw new IllegalArgumentException("USER_FOLDER_GRANT_REQUIRED");
        }));
        ok(calls.equals(List.of("recent=32")));
        List<Sample> candidates=new ArrayList<>();
        for(int i=0;i<8;i++)candidates.add(new Sample(pixels(art(i)),i));
        for(boolean rtl:new boolean[]{false,true}) for(int columns:new int[]{5,6}) {
            for(int n:new int[]{1,3,8}) {
                Pixels screen=page(n,columns,true,true,rtl);
                List<Box> boxes=StickerScreen.structure(new JSONObject().put("truncated",true),screen);
                ok(boxes.size()==n);
                for(int j=0;j<n;j++) {
                    Evidence e=new Evidence(candidates.size());
                    e.add(screen,boxes.get(j),candidates);
                    ok(e.winner(j+1)==(8-j)%8);
                }
            }
        }
        refused("OPEN_RECENT_STICKERS",()->new StickerGrid(page(8,6,false,true,false),1.5).cells());
        refused("RECENTS_TOP_REQUIRED",()->new StickerGrid(page(8,6,true,false,false),1.5).cells());
        refused("CLIPPED_STICKER",()->new Box(0,0,100,38));
        refused("INSUFFICIENT_FOREGROUND",()->new Sample(new Pixels(64,64,new int[4096]),0));
        Box cell=new Box(0,0,108,108);
        Evidence phase=new Evidence(8);
        phase.add(new Pixels(108,108,new int[108*108]),cell,candidates);
        refused("NO_CONFIDENT_MATCH_1",()->phase.winner(1));
        phase.add(pixels(art(3)),cell,candidates);
        ok(phase.winner(1)==3);
        phase.add(pixels(art(0)),cell,candidates);
        refused("AMBIGUOUS_MATCH_1",()->phase.winner(1));
        // A duplicate visual candidate with different bytes is not resolved by array order.
        Evidence similar=new Evidence(2);
        similar.add(pixels(art(1)),cell,List.of(new Sample(pixels(art(1)),0),new Sample(pixels(art(1)),1)));
        refused("AMBIGUOUS_MATCH_2",()->similar.winner(2));

        Pixels screen=page(8,6,true,true,false);
        JSONObject icon=node("icon",12,1190,36,36,true);
        JSONArray nodes=new JSONArray()
                .put(node("stickers",200,700,100,50,true))
                .put(node("sticker_maker_button",15,815,90,90,false))
                .put(node("stickerContainer",246,820,108,108,false).put("contentDescription","same"))
                .put(node("stickerContainer",126,820,108,108,false).put("contentDescription","same"))
                .put(node("sticker_pack_preview_layout",0,1178,60,60,false).put("contentDescription","Recent stickers"))
                .put(icon);
        JSONObject ui=new JSONObject().put("truncated",false).put("nodes",nodes);
        List<Box> list=StickerScreen.structure(ui,screen);
        ok(list.size()==2 && list.get(0).l==126 && list.get(1).l==246);
        icon.getJSONObject("state").put("selected",false);
        refused("OPEN_RECENT_STICKERS",()->StickerScreen.structure(ui,screen));
        icon.getJSONObject("state").put("selected",true);
        nodes.put(node("stickerContainer",127,820,108,108,false));
        refused("OVERLAPPING_CELLS",()->StickerScreen.structure(ui,screen));
        System.out.println("Recents panel and image matching: "+assertions+" checks passed");
    }
}
