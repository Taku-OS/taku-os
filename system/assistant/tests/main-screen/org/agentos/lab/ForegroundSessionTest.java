package org.agentos.lab;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class ForegroundSessionTest {
    private static int checks;
    static ForegroundSession.State safe(){return new ForegroundSession.State(10123,0,"example.app","Main","window",1,2,1080,2400,0,"OK");}
    interface Checked {void run()throws Exception;}
    static void denied(String code,Checked run)throws Exception {
        try{run.run();throw new AssertionError("Expected "+code);}catch(IOException failure){if(!code.equals(failure.getMessage()))throw failure;checks++;}
    }
    static void check(boolean value){if(!value)throw new AssertionError();checks++;}
    public static void main(String[] args)throws Exception {
        var session=new ForegroundSession();var state=safe();
        denied("FOREGROUND_NOT_OWNED",()->session.requireOwner("a",state));
        var observed=session.observed("a",state,"pixels+tree",100);
        denied("FRAME_UNKNOWN",()->session.start("b",observed.id(),state,"pixels+tree",101));
        denied("FRAME_UNKNOWN",()->session.start("a","forged",state,"pixels+tree",101));
        denied("FRAME_CHANGED",()->session.start("a",observed.id(),state,"new pixels",101));
        denied("FRAME_EXPIRED",()->session.start("a",observed.id(),state,"pixels+tree",30100));
        session.start("a",observed.id(),state,"pixels+tree",102);
        check(session.owner().equals("a"));
        var other=session.observed("b",state,"pixels+tree",103);
        denied("FOREGROUND_BUSY",()->session.start("b",other.id(),state,"pixels+tree",104));
        final var consumed=session.observed("a",state,"pixels+tree",105);
        long epoch=session.consume("a",consumed.id(),state,"pixels+tree",106);
        denied("FRAME_UNKNOWN",()->session.consume("a",consumed.id(),state,"pixels+tree",107));
        session.requireEpoch(epoch);checks++;
        // Stop must return even when another thread owns the capture/dispatch monitor.
        CountDownLatch held=new CountDownLatch(1),release=new CountDownLatch(1);
        Thread input=new Thread(()->{synchronized(session){held.countDown();try{release.await();}catch(InterruptedException e){throw new AssertionError(e);}}});input.start();
        check(held.await(1,TimeUnit.SECONDS));session.stop("TAKEN_OVER");
        denied("FOREGROUND_STOPPED",()->session.requireEpoch(epoch));release.countDown();input.join(1000);check(!input.isAlive());
        List<ForegroundSession.State> changes=List.of(
            new ForegroundSession.State(10124,0,"example.app","Main","window",1,2,1080,2400,0,"OK"),
            new ForegroundSession.State(10123,1,"example.app","Main","window",1,2,1080,2400,0,"OK"),
            new ForegroundSession.State(10123,0,"other.app","Main","window",1,2,1080,2400,0,"OK"),
            new ForegroundSession.State(10123,0,"example.app","Other","window",1,2,1080,2400,0,"OK"),
            new ForegroundSession.State(10123,0,"example.app","Main","new",1,2,1080,2400,0,"OK"),
            new ForegroundSession.State(10123,0,"example.app","Main","window",2,2,1080,2400,0,"OK"),
            new ForegroundSession.State(10123,0,"example.app","Main","window",1,3,1080,2400,0,"OK"),
            new ForegroundSession.State(10123,0,"example.app","Main","window",1,2,2400,1080,1,"OK"));
        for(var changed:changes){
            var current=session.observed("a",state,"pixels+tree",100);
            session.start("a",current.id(),state,"pixels+tree",101);
            denied("FRAME_CHANGED",()->session.requireFrame("a",current.id(),changed,"pixels+tree",102));
            denied("FOREGROUND_CHANGED",()->session.requireOwner("a",changed));check(session.owner().isEmpty());
        }
        var revoked=session.observed("a",state,"pixels+tree",100);
        session.stop("STOPPED");
        denied("FRAME_REVOKED",()->session.start("a",revoked.id(),state,"pixels+tree",101));
        for(String protection:List.of("DEVICE_LOCKED","SCREEN_SECURE","SCREEN_OFF","FOREGROUND_UNAVAILABLE")) {
            var protectedState=new ForegroundSession.State(10123,0,"example.app","Main","window",1,2,1080,2400,0,protection);
            denied(protection,()->session.observed("a",protectedState,"must-not-return",100));
        }
        System.out.println("Foreground ownership/frame/interrupt checks: "+checks);
    }
}
