package ai.taku.lab.stickermedia;

import java.util.*;

public final class ScopeTest {
    private static int assertions;
    static void ok(boolean test){if(!test)throw new AssertionError(assertions);assertions++;}
    static void reject(Runnable call){
        try {call.run(); throw new AssertionError("Expected rejection");}
        catch(IllegalArgumentException expected){assertions++;}
    }
    public static void main(String[] args) {
        MediaScope recent=new MediaScope(Map.of("kind","stickers","recent","32"));
        ok(recent.recent && recent.latest==32);
        reject(()->new MediaScope(Map.of("kind","images","recent","2")));
        reject(()->new MediaScope(Map.of("kind","stickers","recent","0")));
        reject(()->new MediaScope(Map.of("kind","stickers","recent","33")));
        reject(()->new MediaScope(Map.of("kind","stickers","recent","3","latest","3")));
        reject(()->new MediaScope(Map.of("kind","stickers","from","1750000000000","before","1750003600001")));
        reject(()->MediaScope.budget(24L*1024*1024+1,10));
        reject(()->MediaScope.budget(12,33));
        String root=MediaScope.root("stickers");
        for(String path:new String[]{"a.webp","Sent/a.was","Sent/a.gif","x.png"})ok(recent.accepts(root+"/"+path,1750000000000L,400));
        for(String path:new String[]{"../a.webp","Sent/../../b.was","Sent/Sent/a.webp",".pending.png","a%2fb.webp","a.exe","x\\b.png","a\nb.png"})
            ok(!recent.accepts(root+"/"+path,1750000000000L,400));
        ok(!recent.accepts(MediaScope.root("images")+"/a.png",1750000000000L,400));
        ok(!recent.accepts(root+"/a.webp",1750000000000L,9L*1024*1024));
        for(boolean full:new boolean[]{true,false}) {
            List<StickerTree.Ref> rows=new ArrayList<>();
            for(int i=0;i<50;i++)StickerTree.appendLatest(rows,new StickerTree.Ref("stickers","id"+i,1750000000000L+i*600000L,42),32,full);
            ok(rows.size()==(full?32:6));
            ok(rows.get(0).docId.equals("id49"));
        }
        System.out.println("Media query and scope: "+assertions+" checks passed");
    }
}
