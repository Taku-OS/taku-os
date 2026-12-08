package org.agentos.lab;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pixel 9 regression (15:40:37): start() showed Take Over, the monitor saw no session owner yet,
 * hid the overlay, and the next heartbeat revoked the turn as TAKEN_OVER.
 */
public final class ForegroundOverlayGateTest {
    private static int checks;
    static void check(boolean value,String message){if(!value)throw new AssertionError(message);checks++;}
    public static void main(String[] args)throws Exception {
        var gate=new ForegroundOverlayGate();
        var session=new AtomicReference<>("");
        List<String> calls=Collections.synchronizedList(new ArrayList<>());
        ForegroundOverlayGate.Hide hide=owner->calls.add("hide:"+owner);

        // start(): overlay shown, then guard() runs for a while before SESSION.start().
        CountDownLatch shown=new CountDownLatch(1),guarded=new CountDownLatch(1);
        Thread start=new Thread(()->{
            try {
                gate.begin("agent:t:1",()->{calls.add("show:agent:t:1");return true;});
                shown.countDown();
                check(guarded.await(5,TimeUnit.SECONDS),"guard never released");
                session.set("agent:t:1");
            }catch(Exception failure){throw new RuntimeException(failure);}
            finally{gate.finish();}
        });
        start.start();
        check(shown.await(5,TimeUnit.SECONDS),"start never showed the overlay");
        // The monitor wakes several times while guard() is still running.
        for(int i=0;i<5;i++)check(!gate.hideIfIdle(session::get,hide),"monitor hid an overlay that is still starting");
        check(gate.owner().equals("agent:t:1"),"overlay owner lost during start");
        guarded.countDown();start.join(5000);
        check(!gate.hideIfIdle(session::get,hide),"monitor hid an owned overlay");
        check(calls.equals(List.of("show:agent:t:1")),"unexpected overlay calls "+calls);

        // Session ended: the next idle cleanup hides exactly once.
        session.set("");
        check(gate.hideIfIdle(session::get,hide),"idle overlay not hidden");
        check(!gate.hideIfIdle(session::get,hide)&&gate.owner().isEmpty(),"hid twice");
        check(calls.get(calls.size()-1).equals("hide:agent:t:1"),"hide targeted the wrong owner");

        // A failed show leaves nothing in flight, so cleanup is not blocked forever.
        try{gate.begin("agent:t:2",()->{throw new java.io.IOException("FOREGROUND_UI_UNAVAILABLE");});throw new AssertionError("show failure swallowed");}
        catch(java.io.IOException expected){checks++;}
        gate.begin("agent:t:3",()->true);gate.finish();
        check(gate.hideIfIdle(session::get,hide),"failed start left the gate blocked");

        // Every overlay call is serialized: a hide cannot overtake an in-flight heartbeat.
        gate.begin("agent:t:4",()->true);gate.finish();session.set("agent:t:4");
        CountDownLatch inHeartbeat=new CountDownLatch(1),release=new CountDownLatch(1);
        List<String> order=Collections.synchronizedList(new ArrayList<>());
        Thread heartbeat=new Thread(()->{try{gate.call(()->{order.add("beat-start");inHeartbeat.countDown();release.await(5,TimeUnit.SECONDS);order.add("beat-end");return null;});}catch(Exception e){throw new RuntimeException(e);}});
        heartbeat.start();check(inHeartbeat.await(5,TimeUnit.SECONDS),"heartbeat did not start");
        Thread stop=new Thread(()->{try{gate.hide(owner->order.add("hide"));}catch(Exception e){throw new RuntimeException(e);}});
        stop.start();Thread.sleep(100);release.countDown();heartbeat.join(5000);stop.join(5000);
        check(order.equals(List.of("beat-start","beat-end","hide")),"overlay calls interleaved "+order);
        System.out.println("Foreground overlay start/monitor race checks: "+checks);
    }
}
