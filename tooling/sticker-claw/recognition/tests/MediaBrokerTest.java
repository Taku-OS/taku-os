package org.agentos.assistant;

import java.util.UUID;

/** Exercise the Assistant API with the same date spread and bounds as the grant APK. */
public final class MediaBrokerTest {
    private static int checks;
    private static void check(boolean condition) {
        if(!condition)throw new AssertionError("broker case "+checks);
        checks++;
    }
    private static void denied(String code,Runnable call) {
        try { call.run(); throw new AssertionError("expected "+code); }
        catch(IllegalArgumentException|IllegalStateException e) {check(code.equals(e.getMessage()));}
    }
    private static void add(StickerMediaScope scope,long timestamp) {
        scope.accept(UUID.randomUUID().toString(),timestamp,4096,"b".repeat(64),"webp");
    }
    public static void main(String[] args) throws Exception {
        String id=UUID.randomUUID().toString();
        check(StickerMediaScope.job(id,null).equals(id));
        check(StickerMediaScope.job(id,id).equals(id));
        for(String invalid:new String[]{null,"",id+"/extra","../media",UUID.randomUUID().toString()}) {
            try { StickerMediaScope.job(invalid,id); throw new AssertionError("invalid job accepted"); }
            catch(java.io.FileNotFoundException expected) { check("STICKER_BAD_JOB".equals(expected.getMessage())); }
        }
        long now=1_780_000_000_000L;
        if(args.length==1 && args[0].equals("legacy")) {
            denied("STICKER_BAD_FILTERS",()->new StickerMediaScope("kind=stickers&recent=32"));
        } else {
            StickerMediaScope recent=new StickerMediaScope("recent=32&kind=stickers");
            check(recent.canonical.equals("kind=stickers&recent=32"));
            for(int i=0;i<32;i++)add(recent,now-i*86_400_000L);
            denied("STICKER_BAD_WINDOW",()->add(recent,now-32*86_400_000L));
            var unordered=new StickerMediaScope("kind=stickers&recent=2");
            add(unordered,now);
            denied("STICKER_BAD_WINDOW",()->add(unordered,now+1));
        }
        StickerMediaScope capped=new StickerMediaScope("kind=stickers&latest=32");
        add(capped,now);
        add(capped,now-3_599_999);
        denied("STICKER_BAD_WINDOW",()->add(capped,now-3_600_000));
        for(String query:new String[]{"kind=images&recent=32","kind=stickers&recent=33",
                "kind=stickers&recent=0","kind=stickers&latest=32&recent=32",
                "kind=stickers&recent=32&recent=32","kind=stickers&recent=32&path=Sent"})
            denied("STICKER_BAD_FILTERS",()->new StickerMediaScope(query));
        System.out.println("Assistant media filters: "+checks+" checks passed");
    }
}
