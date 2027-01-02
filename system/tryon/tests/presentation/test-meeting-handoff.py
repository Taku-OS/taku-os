#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exercise the service's real Apply / camera-close / restoration path with deterministic fake I/O."""
from pathlib import Path
import subprocess
import tempfile

src = Path(__file__).resolve().parents[2] / "app/src/org/taku/tryon/realtime"
service = (src / "CallTryOnService.java").read_text()
methods = service[service.index("    private void applyToCall()"):service.index("    private void startVideo()")]
fixture = r"""
package org.taku.tryon.realtime;

import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicBoolean;

public class CallTryOnService {
    static class TryOnController { static final String MEETING="meeting"; String mode=MEETING; }
    static class ScreenOutfitFeedback { static boolean unlocked(CallTryOnService s){return s.unlocked;} }
    static class SystemClock { static long elapsedRealtime(){return 17_000L;} }
    static class ShoppingPreviewWindow {
        boolean visible=true;
        Runnable callback;
        boolean canApplyToCall(){return visible;}
        void close(Runnable r){callback=r;}
    }
    static class Queue extends ArrayDeque<Runnable> {
        void execute(Runnable r){add(r);}
        void post(Runnable r){add(r);}
        void drain(){while(!isEmpty())remove().run();}
    }
    interface TryOnFrameBridge { boolean stop(); }
    static class CallTryOnBridge implements TryOnFrameBridge {
        static class Failure extends Exception {String code="start_failed";}
        final CallTryOnService s;
        CallTryOnBridge(CallTryOnService s){this.s=s;}
        boolean available(){s.checks++;return s.available;}
        void start(long budget) throws Failure {
            check(s.closed && s.localStopped && budget==164_000 && s.unlocked);
            if(s.reject)throw new Failure();
            s.starts++;
        }
        public boolean stop(){s.stops++;return s.restores;}
    }
    static class TryOnResultWindow { static void show(CallTryOnService s,String detail){ s.warned=true; } }
    final TryOnController request=new TryOnController();
    final CallHandoff handoff=new CallHandoff();
    final AtomicBoolean terminating=new AtomicBoolean();
    final Queue network=new Queue(), main=new Queue();
    final ShoppingPreviewWindow preview=new ShoppingPreviewWindow();
    ShoppingPreviewWindow window=preview;
    CallTryOnBridge callOutput;
    TryOnFrameBridge bridge=()->localStopped=true;
    Object identity;
    final CallTryOnService owner=this,journal=this;
    boolean checkingOutput,applying,closingPreview,waitingForCall,relayCleanup,closed,localStopped,warned,reject;
    boolean available=true,unlocked=true,resultShown=true,restores=true;
    int starts,stops,checks;
    String state="running",detail="",code="";
    long lastSource,began=1000,sessionLimitMs=180_000L;
    void cameraClosed(){closed=true;}
    void restored(boolean result){check(result==restores);}
    void showFeedback(){}
    void releaseIfClosed(){check(!relayCleanup);}
    void publish(){}
    void finish(String end,String message,String failure){
        if(terminating.compareAndSet(false,true)){state=end;code=failure;stopOutput();}
    }
    void advance(){network.drain();main.drain();}
    void stop(){finish("stopped","Done","user_stop");}
    static void check(boolean ok){if(!ok)throw new AssertionError();}
""" + methods + r"""
    public static void main(String[] ignored){
        for(String mode:new String[]{"character","outfit"}){
            var s=new CallTryOnService();s.request.mode=mode;s.applyToCall();s.advance();
            check(s.checks==0 && !s.applying && s.starts==0);
        }
        for(String failure:new String[]{"locked","no frame","hidden","unsupported","minimized","stopped"}){
            var s=new CallTryOnService();
            s.resultShown=!failure.equals("no frame");
            s.unlocked=!failure.equals("locked");
            s.preview.visible=!failure.equals("hidden");
            s.available=!failure.equals("unsupported");
            s.applyToCall();
            if(failure.equals("minimized"))s.preview.visible=false;
            if(failure.equals("stopped"))s.stop();
            s.advance();
            check(!s.applying && s.window==s.preview && s.starts==0);
        }
        for(String scenario:new String[]{"stop during close","lock after release","stop before start",
                "start denied","restore failed","success"}){
            var s=new CallTryOnService();
            s.applyToCall();s.applyToCall();s.advance();
            check(s.checks==1 && s.localStopped && s.window==null && s.starts==0);
            if(scenario.equals("stop during close"))s.stop();
            if(scenario.equals("lock after release"))s.unlocked=false;
            s.preview.callback.run();
            if(scenario.equals("stop before start"))s.stop();
            s.reject=scenario.equals("start denied");
            s.restores=!scenario.equals("restore failed");
            s.advance();s.advance();
            if(s.reject || s.terminating.get()){check(s.starts==0);continue;}
            check(s.starts==1 && s.state.equals("waiting_call"));
            check(s.handoff.phase()==CallHandoff.Phase.WAITING_FOR_VIDEO);
            s.stop();s.stop();check(s.relayCleanup);s.advance();
            check(s.stops==1 && !s.relayCleanup && s.warned==!s.restores);
            check(s.restores || s.code.equals("recovery_required"));
        }
        System.out.println("Meeting service: 14 Apply, private fallback, interrupted camera handoff and restoration scenarios passed");
    }
}
"""
with tempfile.TemporaryDirectory(prefix="tryon-call-test-") as work:
    java = Path(work) / "CallTryOnService.java"
    java.write_text(fixture)
    toast = Path(work) / "Toast.java"
    toast.write_text("""package android.widget;
public class Toast {
    public static final int LENGTH_LONG=1;
    public static Toast makeText(Object context,String text,int length){return new Toast();}
    public void show(){}
}
""")
    subprocess.run(["javac","--release","17","-d",work,java,toast,src/"CallHandoff.java"], check=True)
    subprocess.run(["java","-cp",work,"org.taku.tryon.realtime.CallTryOnService"], check=True, timeout=15)
