package org.agentos.lab;

import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONObject;

/** Pixel 9 regression: three observes of an animated MainActivity all failed with FRAME_CHANGED. */
public final class ForegroundFrameTest {
    private static int checks;
    static void check(boolean value,String message){if(!value)throw new AssertionError(message);checks++;}
    static ForegroundSession.State state(String activity,long focus){return new ForegroundSession.State(10291,0,"org.agentos.agent",activity,"w@0,0",1,focus,1080,2424,0,"OK");}
    static JSONArray tree(String text)throws Exception {
        return new JSONArray().put(new JSONObject().put("id","0").put("class","android.widget.FrameLayout").put("bounds",new JSONArray().put(0).put(0).put(1080).put(2424)))
                .put(new JSONObject().put("id","0.0").put("class","android.widget.TextView").put("text",text).put("bounds",new JSONArray().put(0).put(100).put(1080).put(200)));
    }
    static void changed(ForegroundSession.State a,ForegroundSession.State b,JSONArray x,JSONArray y)throws Exception {
        try{ForegroundFrame.requireSettled(a,b,x,y);throw new AssertionError("accepted a changed frame");}
        catch(IOException expected){check("FRAME_CHANGED".equals(expected.getMessage()),"wrong code");}
    }
    public static void main(String[] args)throws Exception {
        var main=state("MainActivity",7);
        // Pixel-only motion with a stable tree: one frame, observe/start/act all agree.
        String a=ForegroundFrame.content("aaaa",tree("Thinking")),b=ForegroundFrame.content("bbbb",tree("Thinking"));
        check(a.equals(b),"animation pixels changed the frame binding");
        ForegroundFrame.requireSettled(main,state("MainActivity",7),tree("Thinking"),tree("Thinking"));checks++;
        // A tree change is a different page, even in the same window.
        check(!ForegroundFrame.content("aaaa",tree("Thinking")).equals(ForegroundFrame.content("aaaa",tree("Done"))),"tree text ignored");
        changed(main,main,tree("Page A"),tree("Page B"));
        // Any WMS change between the reads: activity, focus epoch, rotation, lock.
        changed(main,state("Other",7),tree("x"),tree("x"));
        changed(main,state("MainActivity",8),tree("x"),tree("x"));
        changed(main,new ForegroundSession.State(10291,0,"org.agentos.agent","MainActivity","w@0,0",1,7,2424,1080,1,"OK"),tree("x"),tree("x"));
        changed(main,new ForegroundSession.State(10291,0,"org.agentos.agent","MainActivity","w@0,0",1,7,1080,2424,0,"DEVICE_LOCKED"),tree("x"),tree("x"));
        changed(main,new ForegroundSession.State(10999,0,"other.app","MainActivity","w@0,0",1,7,1080,2424,0,"OK"),tree("x"),tree("x"));
        // Without a describable tree, the frame stays bound to exact pixels.
        JSONArray empty=new JSONArray(),rootOnly=new JSONArray().put(tree("x").get(0));
        check(ForegroundFrame.pixelBound(empty)&&ForegroundFrame.pixelBound(rootOnly)&&!ForegroundFrame.pixelBound(tree("x")),"pixel binding threshold");
        check(!ForegroundFrame.content("aaaa",empty).equals(ForegroundFrame.content("bbbb",empty)),"empty tree ignores pixels");
        check(!ForegroundFrame.content("aaaa",rootOnly).equals(ForegroundFrame.content("bbbb",rootOnly)),"root-only tree ignores pixels");
        check(!ForegroundFrame.content("aaaa",tree("x")).equals(ForegroundFrame.content("aaaa",empty)),"binding modes collide");
        System.out.println("Foreground frame binding checks: "+checks);
    }
}
