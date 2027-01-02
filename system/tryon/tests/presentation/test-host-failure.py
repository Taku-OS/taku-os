#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Actual deferred window failure, first-result reveal and presentation controls. No Android/model."""
from pathlib import Path
import os, re, subprocess, tempfile

MODULE = Path(__file__).resolve().parents[2]
SRC = MODULE / 'app/src/org/taku/tryon/realtime'
service = (SRC / 'CallTryOnService.java').read_text()
window = (SRC / 'ShoppingPreviewWindow.java').read_text()
controller = (SRC / 'TryOnController.java').read_text()
screen = (SRC / 'ScreenOutfitReference.java').read_text()
status = (SRC / 'ScreenOutfitStatus.java').read_text()

def block(source, pattern):
    match = re.search(pattern, source, re.M)
    assert match, pattern
    at = source.index('{', match.start()) + 1
    depth = 1
    while depth:
        depth += (source[at] == '{') - (source[at] == '}')
        at += 1
    return source[match.start():at]

def method(source, name):
    return block(source, r'^    (?:private )?void ' + name + r'\([^\n]*\)\s*\{')

fixture = r'''package org.taku.tryon.realtime;
import java.util.*;import java.util.concurrent.atomic.AtomicBoolean;import java.util.function.Consumer;import java.util.function.Predicate;
public final class CallTryOnService extends Context {
    static CallTryOnService current;
    static final Admission ADMISSION=new Admission();
    static final int STOP_FOREGROUND_REMOVE=1;
    final Handler main=new Handler();final Resource frames=new Resource();final Owner owner=new Owner();
    final Journal journal=new Journal();final Runnable tick=()->{};final Runnable verifyIsland=()->{};
    static boolean busy(){return false;}
    Request request=new Request("outfit",new Uri("content"),"",0,0,new Config(),-1,false);
    final AtomicBoolean terminating=new AtomicBoolean();
    ShoppingPreviewWindow window;LocalShoppingFrameBridge bridge;Object transport;Resource reference;
    boolean released,destroyed,resultShown;long began,revision,admissionGeneration,inputs,outputs;
    String state="starting",detail="",code="none";int stops,foregroundStops,videoStarts;
    static Snapshot last = new Snapshot("stopped","","none",false,180,0,0,"closed");
    boolean cleanupNeedsRetry,foregroundStarted,liveIsland,applying,closingPreview,relayCleanup;
    long sessionLimitMs=180_000L;
    volatile TryOnDevkitClient.Lease devkitLease;
    volatile long devkitConnectedElapsedMs;
    final AtomicBoolean devkitCompleted=new AtomicBoolean();
    void stopOutput(){}
    void applyToCall(){applying=true;}
    ScreenOutfitPreparation preparingIsland;
    String notifiedDetail,notifiedIsland;int posts;
    void notifyCamera(String label){notifiedIsland=label;notifiedDetail=detail;posts++;}
    void stopSelf(){stops++;}void stopForeground(int value){foregroundStops++;}
    void startVideo(){videoStarts++;}
''' + block(service, r'^    public static final class Snapshot\s*\{') + '\n'.join(method(service, n) for n in ['completeDevkitLeaseIfNeeded', 'publish', 'prepareIsland', 'clearPreparingIsland', 'showCamera', 'presentationFailed', 'finish', 'showFeedback', 'releaseIfClosed', 'releaseAdmission']) + block(service, r'^    private boolean acceptDevkitLease\(') + block(service, r'^    private boolean applyPresentation\(') + r'''
    static int checks;
    static void check(boolean value,String message){checks++;if(!value)throw new AssertionError(message);}
    static CallTryOnService fresh(){TryOnResultWindow.shows=0;TryOnResultWindow.last=null;return new CallTryOnService();}
    static ShoppingPreviewWindow open(Request request){
        current=fresh();current.request=request;current.foregroundStarted=true;
        current.prepareIsland();current.showCamera();
        ShoppingPreviewWindow w=current.window;w.host.ready();
        w.cameraReady();
        return w;
    }
    static void frame(ShoppingPreviewWindow w){w.frame();current.publish();}
    static void firstResults(){
        Context c=new Context();
        TryOnController.startScreenOutfit(c,new byte[]{1},10000,"outfit");
        Request original=TryOnController.previous;
        ShoppingPreviewWindow w=open(original);
        check("compact".equals(w.presentation()),"no generated result yet");
        ScreenOutfitPreparation preparing=current.preparingIsland;
        check(w.systemCompact && preparing!=null && current.notifiedIsland==null,"only Home owns preparing");
        current.detail="Connecting";current.publish();
        check(preparing==current.preparingIsland && preparing.binds==1 && current.notifiedIsland==null,
                "cloud progress does not restart the waiting animation or post a second island");
        current.applyPresentation("expand");current.applyPresentation("fullscreen");
        check("compact".equals(w.presentation()),"no blank video before first result");
        frame(w);
        check(current.notifiedIsland==null && current.preparingIsland==null && preparing.closes==1,
                "first generated frame withdraws Home's island");
        check("preview".equals(last.presentation)&&!w.automaticReveal,"screen first result stops at preview");
        frame(w);
        check("preview".equals(last.presentation),"another frame cannot take over");
        check(current.applyPresentation("fullscreen")&&"fullscreen".equals(last.presentation),"manual fullscreen");
        frame(w);
        check("fullscreen".equals(last.presentation),"subsequent frames respect manual fullscreen");
        w.setFullscreen(false);
        check("preview".equals(w.presentation()),"return to floating view");
        w.setCollapsed(true);
        check("compact".equals(last.presentation) && "Live · 3:00".equals(current.notifiedIsland),"minimize button posts island immediately");
        current.began-=24000;current.publish();
        check("Live · 2:36".equals(current.notifiedIsland),"countdown follows same session");
        frame(w);
        check("compact".equals(last.presentation),"results cannot reopen a minimized window");
        check(current.applyPresentation("expand")&&"preview".equals(last.presentation),"restore the same preview");
        check(current.notifiedIsland==null,"restore drops the island");
        w.actions.close();
        check(ScreenOutfitFeedback.shows==0,"no camera-off message until closed");
        check(preparing.closes==1,"closing live does not repeat the Home teardown");
        w.camera.complete();
        check(ScreenOutfitFeedback.shows==1,"closed feedback once");
        check(!last.active&&"closed".equals(last.presentation)&&!current.applyPresentation("fullscreen"),"close is terminal");
        check(!TryOnController.retry(c,null).ok() && TryOnController.previous==original,"no paid retry without confirmation");
        TryOnController.startScreenOutfit(c,new byte[]{1},10000,"outfit");
        check(TryOnController.previous!=original,"fresh user confirmation");
        w=open(TryOnController.previous);frame(w);
        check("preview".equals(last.presentation),"retry preserves screen source");
        w=open(original);w.deferAnimation=true;frame(w);
        Runnable opening=w.pending;
        frame(w);
        check(opening!=null&&opening==w.pending,"multiple frames only start one reveal animation");
        opening.run();
        check("preview".equals(w.presentation())&&!w.automaticReveal,"animated reveal stays floating");
        w=open(original);w.setCollapsed(true);frame(w);
        check("compact".equals(last.presentation) && current.preparingIsland==null &&
                "Live · 3:00".equals(current.notifiedIsland),"explicit early minimize hands over to Live");
        w=open(original);preparing=current.preparingIsland;
        preparing.stop.run();
        check(current.terminating.get() && "user_stop".equals(current.code) && preparing.closes==1,
                "Home stop immediately closes the preparing attempt");
        w.camera.complete();
        w=open(original);preparing=current.preparingIsland;
        w.actions.failed("camera");
        check(preparing.closes==1 && current.preparingIsland==null,"failure before the result withdraws Home");
        w.camera.complete();
        w=open(original);current.preparingIsland.unavailable.run();
        check(!w.systemCompact && current.preparingIsland==null && !current.terminating.get(),
                "Home unavailable enables local controls, without stopping camera");
        frame(w);w.setCollapsed(true);
        check(w.systemCompact && "Live · 3:00".equals(current.notifiedIsland),
                "Home availability is independent of the minimized Live island");
        ScreenOutfitIsland.enabled=false;
        w=open(original);
        check(w.systemCompact && current.preparingIsland!=null,"Home can post even when Try-On cannot");
        frame(w);w.setCollapsed(true);
        check(!w.systemCompact && current.notifiedIsland==null,"Live uses local controls without Try-On notifications");
        ScreenOutfitIsland.enabled=true;
        for(boolean live:new boolean[]{true,false}){
            Request outfit=new Request("outfit",new Uri("content"),"",0,0,new Config(),-1,live);
            w=open(outfit);
            check(w.systemCompact==!live && current.notifiedIsland==null && (current.preparingIsland==null)==live, "only LIVE skips Home");
            check(w.apply==null,"outfit cannot take over calls");
            frame(w);
            check((live?"fullscreen":"preview").equals(last.presentation),"only LIVE opens fullscreen");
            w=open(outfit);w.deferAnimation=true;frame(w);
            Runnable delayed=w.pending;
            w.deferAnimation=false;w.setCollapsed(true);delayed.run();frame(w);
            check("compact".equals(last.presentation),"late completion cannot override manual minimize");
        }
        w=open(new Request("character",new Uri("content"),"",0,0,new Config(),-1,false));
        check(w.systemCompact && current.preparingIsland!=null && w.apply==null,"character uses the same Home preparation");
        frame(w);check("preview".equals(last.presentation),"character keeps its preview");
        w=open(new Request("meeting",new Uri("content"),"",0,0,new Config(),-1,false));
        check(w.systemCompact && current.preparingIsland!=null && w.apply!=null,"review for a call");
        frame(w);check("preview".equals(last.presentation)&&!current.applying,"private first frame");
        w.setCollapsed(true);
        check("Private · 3:00".equals(current.notifiedIsland)&&!current.applying,"private while minimized");
        w.setCollapsed(false);
        check(!current.applyPresentation("apply")&&!current.applying,"external presentation cannot apply");
    }
    static void leaseSettlement() throws Exception {
        for (String id : List.of("lucy", "xmax")) {
            CallTryOnService s=fresh();
            s.finish("stopped","stopped","user_stop");
            check(!s.acceptDevkitLease(new TryOnDevkitClient.Lease(id)), "cancelled lease must not start RTC");
            s.completeDevkitLeaseIfNeeded();
            check((id+":connect_failed:0").equals(TryOnDevkitClient.events.poll(2, java.util.concurrent.TimeUnit.SECONDS)), "refund late lease once");
            check(s.devkitLease==null && s.devkitCompleted.get(), "release late lease");
        }
        CallTryOnService s=fresh();
        s.began=1;
        check(s.acceptDevkitLease(new TryOnDevkitClient.Lease("normal")), "live lease accepted");
        SystemClock.now=12000;
        s.devkitConnectedElapsedMs=SystemClock.elapsedRealtime()-250;
        s.finish("stopped","stopped","user_stop");
        s.completeDevkitLeaseIfNeeded();
        check("normal:completed:1".equals(TryOnDevkitClient.events.poll(2, java.util.concurrent.TimeUnit.SECONDS)), "bill connected time once");
    }
    public static void main(String[] ignored) throws Exception {
        leaseSettlement();
        SystemClock.now=1000;
        firstResults();
        String[] failures={"system_island_timeout","system_island_unavailable","system_island_disconnected",
            "system_island_binding_died","system_island_bind_failed","system_island_layout_failed",
            "system_island_error","system_island_invalid_display","system_island_missing_surface",
            "system_island_attach_failed","system_island_connection_lost","preview_host_failed"};
        for(String failure:failures){
            CallTryOnService s=fresh();s.showCamera();ShoppingPreviewWindow w=s.window;
            check(w.attaching&&!w.attached&&w.camera.starts==0,"deferred bind cannot start a camera");
            w.host.fail(failure);
            check(s.terminating.get()&&"failed".equals(s.state)&&failure.equals(s.code),"host failure reaches actual Service failed state and exact fixed code: "+failure);
            check(!"user_stop".equals(s.code)&&s.videoStarts==0,"host failure never masquerades as user stop or starts a model");
            check(s.journal.finishes==1&&failure.equals(s.journal.failure)&&s.owner.closeCalls==1,"actual finish records the exact diagnostic failure once");
            check(w.closing&&!w.closed&&TryOnResultWindow.shows==0&&!s.released,"failure card and admission wait for camera onClosed");
            w.host.fail(failure);w.host.ready();
            check(s.journal.finishes==1&&w.camera.starts==0&&TryOnResultWindow.shows==0,"late failed/READY callbacks cannot restart or duplicate termination");
            w.camera.complete();
            check(w.closed&&w.host.releases==1&&s.owner.cameraClosed&&s.released&&s.stops==1,"exact camera-close callback releases host and admission");
            check(TryOnResultWindow.shows==1&&TryOnResultWindow.last==s&&s.foregroundStops==1,"existing terminal failure card publishes once after close");
            check(s.detail.equals("The try-on window could not open. Camera is off. Please try again."),"product text is fixed and contains no raw host response");
            w.host.fail("system_island_error");w.camera.complete();
            check(TryOnResultWindow.shows==1&&s.journal.finishes==1,"closed owner cannot create another failure card");
        }
        for(String unknown:new String[]{null,"external_host_arbitrary_response https://private.example/secret"}){
            CallTryOnService s=fresh();s.showCamera();s.window.host.fail(unknown);
            check("preview_host_failed".equals(s.code)&&"preview_host_failed".equals(s.journal.failure),"unknown host data is normalized before state/diagnostic publication");
            check(!s.detail.contains("private.example"),"raw factory response never reaches product text");s.window.camera.complete();
        }
        CallTryOnService s=fresh();s.showCamera();s.window.cameraReady();s.window.frame();
        int before=s.window.renders;
        for (int i=1; i<=99; i++) {
            s.outputs=i;s.publish();s.window.actions.resultReady();
        }
        check(last.active && last.returnedFrames==99 && "running".equals(last.state),"frame counts remain current");
        check(s.window.renders==before,"extra frames do not redraw a stable toolbar");
        s.window.setFullscreen(true);s.publish();
        check(s.window.renders==before+1 && "fullscreen".equals(last.presentation),"presentation changes update toolbar");
        s.window.actions.close();
        check(!last.active && "closed".equals(last.presentation),"hide stale presentation before camera release");
        s.window.host.fail("system_island_timeout");s.window.camera.complete();
        check(!last.active && "closed".equals(last.presentation) && last.returnedFrames==99,"cleanup keeps final counters and closed state");
        check("stopped".equals(s.state)&&"user_stop".equals(s.code)&&TryOnResultWindow.shows==0,"real user close remains a normal stop with no failure card");
        s=fresh();s.showCamera();s.window.actions.failed("camera detail");s.window.camera.complete();
        check("failed".equals(s.state)&&"camera_stopped".equals(s.code)&&TryOnResultWindow.shows==1,"existing camera-failure mapping and card remain intact");
        System.out.println("Host failure actual window/service/card checks: "+checks);
    }
}
final class ShoppingPreviewWindow {
''' + block(window, r'^    interface Actions\s*\{') + r'''
    int renders;
    boolean systemCompact;
    Runnable apply;
    void enableCallReview(Runnable action){apply=action;}
    void setSystemCompact(boolean enabled){systemCompact=enabled;}
''' + block(window, r'^    private boolean screenOutfit\(') + r'''
    ShoppingIslandGeometry.Mode mode=ShoppingIslandGeometry.Mode.PREVIEW;
    final ShoppingIslandGeometry.Mode firstResultMode;
''' + block(window, r'^    String presentation\(') + r'''
    void render(CallTryOnService.Snapshot value){renders++;}
    final Host host=new Host();final Camera camera=new Camera();final Resource decoder=new Resource();Resource directRenderer=new Resource();
    final Params params=new Params();final Root root=new Root();final Handler main=new Handler();
    final ShoppingPreviewReveal firstReveal=new ShoppingPreviewReveal();final Runnable refreshGeometry=()->{};
    final Object configuration=new Object();final Context context;final Actions actions;
    boolean closed,closing,attached,attaching,directFrames,characterPreview,automaticReveal,geometryRefreshPosted;
    ShoppingPreviewWindow(Context c,Actions a,boolean direct,ShoppingIslandGeometry.Mode first){
        context=c;actions=a;directFrames=direct;firstResultMode=first;
    }
    void setCharacterModel(String label){characterPreview=true;}void scheduleGeometryRefresh(){}
    void cancelMediaHold(){}void cancelPresentation(){}void releaseOriginal(){}void updateLayout(){}
    // Run real mode transitions. Finish asynchronously only for tests of the opening animation.
    boolean generatedFrameShown,captureHidden,movingPresentation,collapsed,expanded;
    final ShoppingPreviewLayout.FloatingFrame floatingFrame=new ShoppingPreviewLayout.FloatingFrame();
    ShoppingIslandGeometry.Layout currentLayout;
    void cameraReady(){if(!characterPreview)showPreparingPill();revealFirstResult();}
    void frame(){generatedFrameShown=true;if(!screenOutfit())actions.resultReady();revealFirstResult();if(screenOutfit())actions.resultReady();}
    ShoppingIslandGeometry.Display display(){return new ShoppingIslandGeometry.Display(1080,2400,0,100,0,100,0,0,0,0);}
    ShoppingIslandGeometry.Layout compactLayout(){return ShoppingPreviewLayout.shoppingCompact(display(),3,false);}
    float density(){return 3;} int dp(int value){return value*3;} float previewRadius(){return 24;}
    boolean deferAnimation;Runnable pending;
    boolean animateAllowed(){return deferAnimation;}
    void layout(boolean initial){currentLayout=floatingFrame.layout(display(),density(),mode,characterPreview);}
    void applyBodyLayout(ShoppingIslandGeometry.Layout target,boolean full){}void configurePill(ShoppingIslandGeometry.Layout target){}
    ShoppingPreviewMotion.Frame currentFrame(){return null;}
    void applyMotion(ShoppingPreviewMotion.Frame frame){}
    void animatePresentation(long duration,java.util.function.Consumer<Float> step,Runnable done){pending=done;}
    ShoppingPreviewMotion.Frame closingFrame(ShoppingPreviewMotion.Frame from,ShoppingIslandGeometry.Layout a,int h,float p){return null;}
    ShoppingPreviewMotion.Frame openingFrame(ShoppingPreviewMotion.Frame from,ShoppingIslandGeometry.Layout a,ShoppingIslandGeometry.Layout b,float p){return null;}
''' + '\n'.join(method(window, n) for n in ['show', 'startAttachedCamera', 'showPreparingPill', 'reveal',
          'revealFirstResult', 'interruptAutomaticReveal', 'expand', 'setCollapsed', 'setFullscreen',
          'setFullscreenInternal', 'close']) + block(window, r'^    private void reveal\(Runnable completion\)') + r'''
}
class Host {
    Runnable ready;Consumer<String> failed;boolean closed;int releases;
    void attach(Params p,Runnable r,Consumer<String> f){ready=r;failed=f;}
    void fail(String code){failed.accept(code);}void ready(){ready.run();}
    void close(){if(!closed){closed=true;releases++;}}
}
class Camera {int starts;Runnable pending;void start(){starts++;}void close(Runnable r){pending=r;}void dispose(){}void complete(){Runnable r=pending;pending=null;if(r!=null)r.run();}}
class Owner {boolean closing,cameraClosed;int closeCalls;void cameraOpening(){cameraClosed=false;}void close(){closeCalls++;closing=true;}void cameraClosed(){cameraClosed=true;}boolean closed(){return closing&&cameraClosed;}}
class Journal {
    void progress(String phase,String state,long input,long output,int recovery){}
    int finishes;String failure;void finish(String phase,String state,String code,long input,long output,int recovery){finishes++;failure=CallTryOnFailures.safeCode(code);}void restored(boolean restored){if(!restored)throw new AssertionError();}}
class TryOnResultWindow {static int shows;static CallTryOnService last;static void dismissCurrent(){}static void show(Context c,String detail){CallTryOnService s=(CallTryOnService)c;if(!s.owner.cameraClosed)throw new AssertionError("card before camera closed");shows++;last=s;}}
class LocalShoppingFrameBridge {void stop(){}}
class Config {String cosplayModelLabel(){return "fixture";}}
record Uri(String getScheme){}
record Bundle(boolean ok){boolean getBoolean(String name){return ok;}}
class ScreenOutfitPreparation {
    int binds,closes;
    final Runnable stop,unavailable;
    ScreenOutfitPreparation(Context c,Runnable stop,Runnable unavailable) {this.stop=stop;this.unavailable=unavailable;}
    boolean bind(){binds++;return true;}
    void close(){closes++;}
}
class ScreenOutfitIsland {
    static boolean enabled=true;
    static boolean available(Context context){return enabled;}
}
class ScreenOutfitStatus {
''' + block(status,r'^    static String label\(') + r'''
}
class ScreenOutfitFeedback {
    static int shows;
    static void finished(Context c,Uri image,long expires,String state,String code) {shows++;}
}
class ScreenOutfitReference {
    private static final String SCHEME="taku-outfit";
    static Uri hold(byte[] jpeg,long expires,String mode){return new Uri(SCHEME);}
    static void discard(Uri uri){}
''' + block(screen,r'^    static boolean isScreen\(') + r'''
}
class Request {
    final String mode,prompt;final Uri reference;final long referenceExpires,referenceGeneration,preparedTikTokRevision;
    final Config configuration;final boolean admittedLiveOutfit;
    Request(String mode,Uri image,String prompt,long expires,long generation,Config config,long revision,boolean live){
        this.mode=mode;reference=image;this.prompt=prompt;referenceExpires=expires;referenceGeneration=generation;
        configuration=config;preparedTikTokRevision=revision;admittedLiveOutfit=live;
    }
}
class TryOnController {
    static final String CHARACTER="character",OUTFIT="outfit",MEETING="meeting";static Request previous;
    static Bundle result(boolean ok,String code){return new Bundle(ok);}
    static Bundle start(Context c,Request req){previous=req;return result(true,"starting");}
    static Config configuration(Context c,String mode){return new Config();}
''' + block(controller,r'^    private static void validateMode') + block(controller,r'^    static synchronized Bundle startScreenOutfit\(') + block(controller,r'^    public static synchronized Bundle retry\(Context context,Predicate') + r'''
}
class TryOnDevkitClient {
    static class Lease {final String leaseId; Lease(String id){leaseId=id;}}
    static final java.util.concurrent.BlockingQueue<String> events=new java.util.concurrent.LinkedBlockingQueue<>();
    static void completeSession(Context context,String id,String status,int seconds){events.add(id+":"+status+":"+seconds);}
}
class Context {Context getApplicationContext(){return this;} void unregisterComponentCallbacks(Object o){}}
class Resource {void close(){}void shutdown(){}void shutdownNow(){}}
class Handler {void post(Runnable r){r.run();} void postDelayed(Runnable r,long delay){}void removeCallbacks(Runnable r){}}
class Admission {void release(long generation){}}
class Params {float alpha=1;int flags;void setBlurBehindRadius(int radius){}}
class Root {void setAlpha(float value){}}
class WindowManager {static class LayoutParams {static final int FLAG_BLUR_BEHIND=4,FLAG_NOT_TOUCHABLE=16;}}
class Build {static class VERSION {static final int SDK_INT=37;}}
class SystemClock {static long now=1000;static long elapsedRealtime(){return now;}}
'''

home = os.environ.get('JAVA_HOME')
javac = str(Path(home)/'bin/javac') if home else 'javac'
java = str(Path(home)/'bin/java') if home else 'java'
with tempfile.TemporaryDirectory(prefix='taku-host-failure-') as temporary:
    source = Path(temporary)/'CallTryOnService.java'
    source.write_text(fixture)
    subprocess.run([javac,'--release','17','-encoding','UTF-8','-d',temporary,str(source),
                    str(SRC/'ShoppingPreviewReveal.java'),str(SRC/'CallTryOnFailures.java'),
                    str(SRC/'ShoppingPreviewLayout.java'),str(SRC/'ShoppingIslandGeometry.java'),
                    str(SRC/'ShoppingPreviewMotion.java')],check=True)
    subprocess.run([java,'-cp',temporary,'org.taku.tryon.realtime.CallTryOnService'],check=True,timeout=15)
