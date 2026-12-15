package org.agentos.assistant;

import java.util.*;

public final class CalendarLogicTest {
    static int checks;
    static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    static void rejects(Runnable operation){try{operation.run();throw new AssertionError("Accepted invalid input");}catch(IllegalArgumentException expected){checks++;}}
    static CalendarLogic.Busy busy(long id,long start,long end){return new CalendarLogic.Busy(id,start,end,false,false,false,"synthetic");}
    public static void main(String[] args) throws Exception {
        var links=CalendarLogic.links("Join <https://meet.google.com/abc-defg-hij> https://us02web.zoom.us/j/123?pwd=a&amp;b=c.",
                "https://teams.microsoft.com/l/meetup-join/abc https://example.webex.com/meet/a https://meet.google.com/abc-defg-hij");
        check(links.size()==4,"deduplicated structured links");
        check(links.get(0).provider().equals("google_meet")&&links.get(1).url().endsWith("pwd=a&b=c"),"provider and HTML entities");
        check(CalendarLogic.links("https://meet.google.com.evil.test/a https://evilzoom.us/a https://evil@zoom.us/a javascript:alert(1) https://zoom.us").isEmpty(),"host suffix/userinfo/path validation");
        check(CalendarLogic.links("https://zoom.us/"+"a".repeat(2048)).isEmpty(),"URL bounded");
        check(CalendarLogic.links("https://teams.live.com/meet/a https://meet.jit.si/a https://foo.gotomeeting.com/a").size()==3,"other meeting providers");
        long base=1800000000000L,m=60000;
        var rows=List.of(busy(1,base+10*m,base+30*m),busy(2,base+20*m,base+40*m),busy(3,base+40*m,base+50*m),busy(4,base-20*m,base+5*m));
        var free=CalendarLogic.free(rows,base,base+60*m,5,false);
        check(free.equals(List.of(new CalendarLogic.Slot(base+5*m,base+10*m),new CalendarLogic.Slot(base+50*m,base+60*m))),"overlap, adjacency, clipping merged");
        check(CalendarLogic.conflicts(rows,base+30*m,base+40*m,-1,false).size()==1,"half-open boundary");
        check(CalendarLogic.conflicts(rows,base+30*m,base+40*m,2,false).isEmpty(),"exclude edited event");
        var optional=List.of(new CalendarLogic.Busy(1,base,base+60*m,true,false,false,"day"),new CalendarLogic.Busy(2,base,base+60*m,false,true,false,"declined"),new CalendarLogic.Busy(3,base,base+60*m,false,false,true,"available"));
        check(CalendarLogic.free(optional,base,base+60*m,60,false).size()==1,"declined/free/all-day excluded");
        check(CalendarLogic.free(optional,base,base+60*m,60,true).isEmpty(),"all-day configurable");
        check(CalendarLogic.free(List.of(),base,base+60*m,61,false).isEmpty(),"minimum duration");
        rejects(()->CalendarLogic.free(rows,base,base+1,0,false));
        rejects(()->CalendarLogic.range(base,base));rejects(()->CalendarLogic.range(-1,base));
        rejects(()->CalendarLogic.window(base,base+367L*86400000));
        rejects(()->CalendarLogic.event(" ",base,base+1,"UTC",false));
        rejects(()->CalendarLogic.event("x",base,base+1,"Fake/Zone",false));
        rejects(()->CalendarLogic.event("x",base,base+1,"UTC",true));
        rejects(()->CalendarLogic.text("x".repeat(501),500,true));
        rejects(()->CalendarLogic.text("nul\0",500,false));
        CalendarLogic.event("valid",base,base+1,"Asia/Shanghai",false);checks++;
        long day=base/86400000*86400000;CalendarLogic.event("day",day,day+86400000,"UTC",true);checks++;
        var shared=new DiningCalendarSelection.Calendar(1,"shared","owner@example.test","other@example.test","com.google",0,500,1,0);
        check(DiningCalendarSelection.writableSynced(shared)&&!DiningCalendarSelection.eligible(shared),"explicit shared calendar vs safe automatic primary");
        for(var c:List.of(new DiningCalendarSelection.Calendar(0,"","a","a","com.google",1,500,1,0),new DiningCalendarSelection.Calendar(1,"","a","a","LOCAL",1,500,1,0),new DiningCalendarSelection.Calendar(1,"","a","a","com.google",1,200,1,0),new DiningCalendarSelection.Calendar(1,"","a","a","com.google",1,500,0,0),new DiningCalendarSelection.Calendar(1,"","a","a","com.google",1,500,1,1)))check(!DiningCalendarSelection.writableSynced(c),"unsafe calendar rejected");
        Random random=new Random(713);
        for(int trial=0;trial<300;trial++) {
            List<CalendarLogic.Busy> generated=new ArrayList<>();boolean[] occupied=new boolean[60];
            for(int i=0;i<20;i++){int a=random.nextInt(80)-10,b=a+1+random.nextInt(15);generated.add(busy(i,base+a*m,base+b*m));for(int j=Math.max(a,0);j<Math.min(b,60);j++)occupied[j]=true;}
            var slots=CalendarLogic.free(generated,base,base+60*m,1,false);boolean[] returned=new boolean[60];
            for(var slot:slots)for(int j=(int)((slot.start()-base)/m);j<(slot.end()-base)/m;j++)returned[j]=true;
            for(int j=0;j<60;j++)check(returned[j]!=occupied[j],"random interval complement");
        }
        System.out.println("CalendarLogicTest: "+checks+" checks passed");
    }
}
